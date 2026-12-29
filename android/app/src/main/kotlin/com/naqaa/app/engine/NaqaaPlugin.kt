package com.naqaa.app.engine

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.plugins.FlutterPlugin
import io.flutter.embedding.engine.plugins.activity.ActivityAware
import io.flutter.embedding.engine.plugins.activity.ActivityPluginBinding
import io.flutter.plugin.common.EventChannel
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.PluginRegistry
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * جسر Flutter لمحرك «نقاء».
 *
 * التسجيل من FlutterActivity:
 * ```
 * override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
 *     super.configureFlutterEngine(flutterEngine)
 *     NaqaaPlugin.register(flutterEngine, this)
 * }
 * ```
 *
 * القنوات:
 * - MethodChannel ‏"com.naqaa.app/engine"
 * - EventChannel ‏"com.naqaa.app/progress" ‏{stage, fraction, etaSeconds}
 * - EventChannel ‏"com.naqaa.app/playerState" ‏{state, positionMs, durationMs}
 */
class NaqaaPlugin :
    FlutterPlugin,
    ActivityAware,
    MethodChannel.MethodCallHandler,
    EventChannel.StreamHandler,
    PluginRegistry.ActivityResultListener {

    private var appContext: Context? = null
    private var activityRef: WeakReference<Activity>? = null
    private var methodChannel: MethodChannel? = null
    private var progressChannel: EventChannel? = null
    private var playerChannel: EventChannel? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool { r ->
        Thread(r, "naqaa-engine").apply { isDaemon = true }
    }

    // أكثر من مستمع (الرئيسية + الاستوديو) يستقبل التقدم في الوقت نفسه
    private val progressSinks =
        java.util.Collections.synchronizedSet(mutableSetOf<EventChannel.EventSink>())
    @Volatile private var playerSink: EventChannel.EventSink? = null

    private var separator: Separator? = null
    private val separateRunning = AtomicBoolean(false)
    private val videoExportRunning = AtomicBoolean(false)
    private val videoExportCancelled = AtomicBoolean(false)
    private val player = PlayerEngine()
    private val recorder = KaraokeRecorder()
    @Volatile private var pendingPickResult: MethodChannel.Result? = null

    init {
        player.onStateChanged = { state, positionMs, durationMs ->
            val sink = playerSink
            if (sink != null) {
                mainHandler.post {
                    sink.success(
                        mapOf(
                            "state" to state.name.lowercase(),
                            "positionMs" to positionMs,
                            "durationMs" to durationMs
                        )
                    )
                }
            }
        }
    }

    companion object {
        const val METHOD_CHANNEL = "com.naqaa.app/engine"
        const val PROGRESS_CHANNEL = "com.naqaa.app/progress"
        const val PLAYER_CHANNEL = "com.naqaa.app/playerState"
        private const val REQUEST_PICK_AUDIO = 0x4E51
        private const val REQUEST_RECORD_PERMISSION = 0x4E52

        /** ملف فُتح/شُورك إلى نقاء من تطبيق آخر، بانتظار سحب Dart له. */
        @Volatile var pendingSharedUri: Uri? = null

        /** يُستدعى من MainActivity عند الفتح وعند كل Intent جديد. */
        @JvmStatic
        fun handleIntent(intent: Intent?) {
            if (intent == null) return
            val uri = when (intent.action) {
                Intent.ACTION_VIEW -> intent.data
                Intent.ACTION_SEND ->
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                else -> null
            }
            if (uri != null) pendingSharedUri = uri
        }

        /** تسجيل القنوات في FlutterActivity عبر flutterEngine. */
        @JvmStatic
        fun register(flutterEngine: FlutterEngine, activity: Activity): NaqaaPlugin {
            val plugin = NaqaaPlugin()
            plugin.appContext = activity.applicationContext
            plugin.activityRef = WeakReference(activity)
            flutterEngine.plugins.add(plugin)
            // إن لم يكن ActivityAware قد ربط المستمع بعد (تسجيل متأخر)،
            // نجرّب واجهة FlutterActivity المباشرة؛ الحارس في
            // onActivityResult يمنع المعالجة المزدوجة.
            try {
                activity.javaClass
                    .getMethod("addActivityResultListener", PluginRegistry.ActivityResultListener::class.java)
                    .invoke(activity, plugin)
            } catch (_: Exception) {
                // الاعتماد على ActivityAware وحده
            }
            return plugin
        }
    }

    // ---------------- دورة حياة FlutterPlugin / ActivityAware ----------------

    override fun onAttachedToEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        appContext = binding.applicationContext
        methodChannel = MethodChannel(binding.binaryMessenger, METHOD_CHANNEL).also {
            it.setMethodCallHandler(this)
        }
        progressChannel = EventChannel(binding.binaryMessenger, PROGRESS_CHANNEL).also {
            it.setStreamHandler(this)
        }
        playerChannel = EventChannel(binding.binaryMessenger, PLAYER_CHANNEL).also {
            it.setStreamHandler(object : EventChannel.StreamHandler {
                override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
                    playerSink = events
                }
                override fun onCancel(arguments: Any?) {
                    playerSink = null
                }
            })
        }
    }

    override fun onDetachedFromEngine(binding: FlutterPlugin.FlutterPluginBinding) {
        methodChannel?.setMethodCallHandler(null)
        progressChannel?.setStreamHandler(null)
        progressSinks.clear()
        playerChannel?.setStreamHandler(null)
        methodChannel = null; progressChannel = null; playerChannel = null
        separator?.cancel()
        videoExportCancelled.set(true)
        player.release()
    }

    override fun onAttachedToActivity(binding: ActivityPluginBinding) {
        activityRef = WeakReference(binding.activity)
        binding.addActivityResultListener(this)
    }

    override fun onDetachedFromActivityForConfigChanges() {
        // يُعاد الربط في onReattachedToActivityForConfigChanges
    }

    override fun onReattachedToActivityForConfigChanges(binding: ActivityPluginBinding) {
        activityRef = WeakReference(binding.activity)
        binding.addActivityResultListener(this)
    }

    override fun onDetachedFromActivity() {
        activityRef = null
    }

    // ---------------- EventChannel التقدم ----------------

    override fun onListen(arguments: Any?, events: EventChannel.EventSink?) {
        if (events != null) progressSinks.add(events)
    }

    override fun onCancel(arguments: Any?) {
        // EventChannel لا يمرر الـsink عند الإلغاء؛ نمسح الكل عند انفصال المحرك
    }

    private fun sendProgress(progress: SeparationProgress) =
        sendProgress(progress.stage, progress.fraction, progress.etaSeconds)

    private fun sendProgress(stage: String, fraction: Double, etaSeconds: Double? = null) {
        if (progressSinks.isEmpty()) return
        val event = mapOf(
            "stage" to stage,
            "fraction" to fraction,
            "etaSeconds" to etaSeconds
        )
        mainHandler.post {
            synchronized(progressSinks) {
                progressSinks.forEach { sink ->
                    try { sink.success(event) } catch (_: Exception) {}
                }
            }
        }
    }

    // ---------------- MethodChannel ----------------

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        try {
            when (call.method) {
                "separate" -> separate(call, result)
                "cancelSeparate" -> {
                    separator?.cancel()
                    result.success(separateRunning.get())
                }
                "playerLoad" -> {
                    player.load(call.requiredString("vocalsPath"), call.requiredString("musicPath"))
                    result.success(playerStateMap())
                }
                "playerPlay" -> { player.play(); result.success(playerStateMap()) }
                "playerPause" -> { player.pause(); result.success(playerStateMap()) }
                "playerSeek" -> {
                    player.seekTo(call.requiredLong("positionMs"))
                    result.success(playerStateMap())
                }
                "playerSetGains" -> {
                    player.setGains(
                        call.requiredDouble("vocalGain").toFloat(),
                        call.requiredDouble("musicGain").toFloat()
                    )
                    result.success(playerStateMap())
                }
                "playerPosition" -> result.success(playerStateMap())
                "recordStart" -> recordStart(call, result)
                "recordStop" -> recordStop(result)
                "mixKaraoke" -> mixKaraoke(call, result)
                "exportMix" -> exportMix(call, result)
                "shareFile" -> shareFile(call, result)
                "saveToDownloads" -> saveToDownloads(call, result)
                "pickAudio" -> pickMedia("audio", result)
                "pickMedia" -> pickMedia(call.argument<String>("kind") ?: "any", result)
                "takeSharedMedia" -> {
                    val uri = pendingSharedUri
                    pendingSharedUri = null
                    if (uri == null) {
                        result.success(null)
                    } else {
                        executor.execute {
                            try {
                                postSuccess(result, copyPickedMedia(uri))
                            } catch (e: Exception) {
                                postError(result, "SHARED_FAILED",
                                    e.message ?: e.javaClass.simpleName)
                            }
                        }
                    }
                }
                "hashFile" -> hashFile(call, result)
                "probeMedia" -> probeMedia(call, result)
                "extractThumbnail" -> extractThumbnail(call, result)
                "exportVideo" -> exportVideo(call, result)
                "cancelVideoExport" -> {
                    videoExportCancelled.set(true)
                    result.success(videoExportRunning.get())
                }
                else -> result.notImplemented()
            }
        } catch (e: IllegalArgumentException) {
            result.error("BAD_ARGS", e.message, null)
        } catch (e: Exception) {
            result.error("ENGINE_ERROR", e.message ?: e.javaClass.simpleName, null)
        }
    }

    private fun playerStateMap(): Map<String, Any> = mapOf(
        "state" to player.currentState.name.lowercase(),
        "isPlaying" to player.isPlaying,
        "positionMs" to player.positionMs,
        "durationMs" to player.durationMs
    )

    private fun separate(call: MethodCall, result: MethodChannel.Result) {
        val config = SeparationConfig(
            inputPath = call.requiredString("inputPath"),
            outDir = call.requiredString("outDir"),
            modelVocFtPath = call.requiredString("modelVocFt"),
            modelFastPath = call.requiredString("modelFast"),
            // اختياري: غيابه = الطبقة المتوسطة (Voc_FT وحده)
            modelInstHq4Path = call.argument<String>("modelInstHq4"),
            trimStartMs = call.optionalLong("trimStartMs", 0L),
            trimEndMs = call.optionalLong("trimEndMs", -1L)
        )
        if (!separateRunning.compareAndSet(false, true)) {
            result.error("ALREADY_RUNNING", "فصل جارٍ بالفعل", null)
            return
        }
        val sep = Separator(appContext)
        separator = sep
        executor.execute {
            try {
                val r = sep.separateBlocking(config) { progress -> sendProgress(progress) }
                postSuccess(
                    result, mapOf(
                        "vocalsPath" to r.vocalsPath,
                        "musicPath" to r.musicPath,
                        "durationMs" to r.durationMs,
                        "peaksVocals" to r.peaksVocals,
                        "peaksMusic" to r.peaksMusic,
                        "modelUsed" to r.modelUsed,
                        "elapsedMs" to r.elapsedMs
                    )
                )
            } catch (e: SeparationCancelledException) {
                postError(result, "CANCELLED", "أُلغي الفصل")
            } catch (e: Exception) {
                postError(result, "SEPARATE_FAILED", e.message ?: e.javaClass.simpleName)
            } finally {
                separateRunning.set(false)
            }
        }
    }

    /** بصمة SHA-256 لمحتوى الملف (مفتاح الكاش الدائم) مع تقدم. */
    private fun hashFile(call: MethodCall, result: MethodChannel.Result) {
        val path = call.requiredString("path")
        executor.execute {
            try {
                val r = MediaTools.hashFile(path) { frac ->
                    sendProgress("hash", frac)
                }
                postSuccess(result, r)
            } catch (e: Exception) {
                postError(result, "HASH_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun probeMedia(call: MethodCall, result: MethodChannel.Result) {
        val path = call.requiredString("path")
        executor.execute {
            try {
                postSuccess(result, MediaTools.probeMedia(path))
            } catch (e: Exception) {
                postError(result, "PROBE_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun extractThumbnail(call: MethodCall, result: MethodChannel.Result) {
        val videoPath = call.requiredString("videoPath")
        val outPath = call.requiredString("outPath")
        val atMs = call.optionalLong("atMs", 1000L)
        executor.execute {
            try {
                val path = MediaTools.extractThumbnail(videoPath, outPath, atMs)
                postSuccess(result, mapOf("path" to path))
            } catch (e: Exception) {
                postError(result, "THUMBNAIL_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** تصدير فيديو بنفس الصورة والصوت المختار، مع تقدم وإلغاء. */
    private fun exportVideo(call: MethodCall, result: MethodChannel.Result) {
        val sourceVideoPath = call.requiredString("sourceVideoPath")
        val vocalsPath = call.requiredString("vocalsPath")
        val musicPath = call.requiredString("musicPath")
        val outPath = call.requiredString("outPath")
        val vocalGain = call.optionalDouble("vocalGain", 0.0).toFloat()
        val musicGain = call.optionalDouble("musicGain", 1.0).toFloat()
        val trimStartMs = call.optionalLong("trimStartMs", 0L)
        val trimEndMs = call.optionalLong("trimEndMs", -1L)
        if (!videoExportRunning.compareAndSet(false, true)) {
            result.error("ALREADY_RUNNING", "تصدير فيديو جارٍ بالفعل", null)
            return
        }
        videoExportCancelled.set(false)
        executor.execute {
            try {
                val cacheDir = appContext?.cacheDir
                    ?: throw IllegalStateException("لا Context")
                val r = VideoExport.export(
                    sourceVideoPath, vocalsPath, musicPath,
                    vocalGain, musicGain, outPath,
                    trimStartMs, trimEndMs, cacheDir,
                    isCancelled = { videoExportCancelled.get() }
                ) { stage, frac -> sendProgress(stage, frac) }
                postSuccess(result, r)
            } catch (e: VideoExport.CancelledException) {
                postError(result, "CANCELLED", "أُلغي تصدير الفيديو")
            } catch (e: Exception) {
                postError(
                    result, "VIDEO_EXPORT_FAILED",
                    e.message ?: e.javaClass.simpleName
                )
            } finally {
                videoExportRunning.set(false)
            }
        }
    }

    private fun recordStart(call: MethodCall, result: MethodChannel.Result) {
        val activity = activityRef?.get()
        if (activity != null &&
            activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_PERMISSION
            )
            result.error("PERMISSION_DENIED", "إذن الميكروفون غير ممنوح بعد", null)
            return
        }
        val outPath = call.argument<String>("outPath")
            ?: File(
                appContext?.cacheDir, "naqaa_record_${System.currentTimeMillis()}.wav"
            ).absolutePath
        recorder.start(outPath)
        result.success(mapOf("path" to outPath))
    }

    private fun recordStop(result: MethodChannel.Result) {
        executor.execute {
            try {
                val r = recorder.stop()
                postSuccess(
                    result, mapOf(
                        "path" to r.path,
                        "durationMs" to r.durationMs,
                        "frames" to r.frames
                    )
                )
            } catch (e: Exception) {
                postError(result, "RECORD_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun mixKaraoke(call: MethodCall, result: MethodChannel.Result) {
        val recordPath = call.requiredString("recordPath")
        val musicPath = call.requiredString("musicPath")
        val outPath = call.requiredString("outPath")
        val micGain = call.optionalDouble("micGain", 1.0).toFloat()
        val musicGain = call.optionalDouble("musicGain", 1.0).toFloat()
        val offsetMs = call.optionalLong("offsetMs", 0L)
        val format = call.argument<String>("format")
        val bitrate = call.optionalLong("bitrateKbps", 192L).toInt()
        executor.execute {
            try {
                val path = withFormatConversion(outPath, format, bitrate) { wavOut ->
                    KaraokeRecorder.mixKaraoke(
                        recordPath, musicPath, wavOut, micGain, musicGain, offsetMs
                    )
                }
                postSuccess(result, mapOf("path" to path))
            } catch (e: Exception) {
                postError(result, "MIX_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun exportMix(call: MethodCall, result: MethodChannel.Result) {
        val vocalsPath = call.requiredString("vocalsPath")
        val musicPath = call.requiredString("musicPath")
        val outPath = call.requiredString("outPath")
        val vocalGain = call.optionalDouble("vocalGain", 1.0).toFloat()
        val musicGain = call.optionalDouble("musicGain", 1.0).toFloat()
        val format = call.argument<String>("format")
        val bitrate = call.optionalLong("bitrateKbps", 192L).toInt()
        executor.execute {
            try {
                val path = withFormatConversion(outPath, format, bitrate) { wavOut ->
                    KaraokeRecorder.exportMix(vocalsPath, musicPath, wavOut, vocalGain, musicGain)
                }
                postSuccess(result, mapOf("path" to path))
            } catch (e: Exception) {
                postError(result, "EXPORT_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * إن كانت الصيغة WAV يُكتب مباشرة؛ وإلا يُمزج إلى WAV مؤقت
     * ثم يُحوَّل MP3 ‏(jump3r) أو M4A ‏(AAC) ويُحذف المؤقت.
     */
    private fun withFormatConversion(
        outPath: String, format: String?, bitrateKbps: Int,
        writeWav: (String) -> String
    ): String {
        val fmt = (format ?: File(outPath).extension).lowercase()
        if (fmt == "wav" || fmt.isEmpty()) return writeWav(outPath)
        val tempWav = File(
            appContext?.cacheDir, "naqaa_export_${System.nanoTime()}.wav"
        )
        try {
            writeWav(tempWav.absolutePath)
            return Mp3Export.export(tempWav.absolutePath, outPath, fmt, bitrateKbps)
        } finally {
            tempWav.delete()
        }
    }

    private fun shareFile(call: MethodCall, result: MethodChannel.Result) {
        val activity = activityRef?.get()
            ?: throw IllegalStateException("لا Activity متاحة للمشاركة")
        val file = File(call.requiredString("path"))
        require(file.isFile) { "ملف المشاركة غير موجود: ${file.path}" }
        val mime = call.argument<String>("mimeType") ?: mimeFor(file.extension)
        val title = call.argument<String>("title") ?: file.name
        val uri = shareableUri(activity, file, mime)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        activity.startActivity(Intent.createChooser(intent, title))
        result.success(true)
    }

    /** نسخ ملف إلى Downloads/Naqaa عبر MediaStore وإرجاع اسمه. */
    private fun saveToDownloads(call: MethodCall, result: MethodChannel.Result) {
        val activity = activityRef?.get()
            ?: throw IllegalStateException("لا Activity متاحة للحفظ")
        val file = File(call.requiredString("path"))
        require(file.isFile) { "الملف غير موجود: ${file.path}" }
        val mime = mimeFor(file.extension)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val isVideo = mime.startsWith("video/")
            val collection = if (isVideo) {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            } else {
                MediaStore.Downloads.EXTERNAL_CONTENT_URI
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    (if (isVideo) Environment.DIRECTORY_MOVIES
                    else Environment.DIRECTORY_DOWNLOADS) + "/Naqaa"
                )
            }
            val resolver = activity.contentResolver
            val uri = resolver.insert(collection, values)
                ?: throw IllegalStateException("تعذر إنشاء ملف في التنزيلات")
            resolver.openOutputStream(uri)?.use { output ->
                file.inputStream().use { input -> input.copyTo(output) }
            } ?: throw IllegalStateException("تعذر الكتابة في التنزيلات")
            result.success(
                mapOf(
                    "name" to file.name, "uri" to uri.toString(),
                    "folder" to if (isVideo) "الأفلام/Naqaa" else "التنزيلات/Naqaa"
                )
            )
        } else {
            @Suppress("DEPRECATION")
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "Naqaa"
            )
            dir.mkdirs()
            val dest = File(dir, file.name)
            file.copyTo(dest, overwrite = true)
            result.success(
                mapOf(
                    "name" to dest.name, "uri" to dest.absolutePath,
                    "folder" to "التنزيلات/Naqaa"
                )
            )
        }
    }

    /**
     * URI قابل للمشاركة: FileProvider إن كان معرّفًا في التطبيق
     * ‏(authority = "<package>.fileprovider")، وإلا نسخ إلى
     * Downloads عبر MediaStore ‏(API 29+)، وإلا file:// كحل أخير.
     */
    private fun shareableUri(activity: Activity, file: File, mime: String): Uri {
        try {
            val providerClass = Class.forName("androidx.core.content.FileProvider")
            val method = providerClass.getMethod(
                "getUriForFile", Context::class.java, String::class.java, File::class.java
            )
            val uri = method.invoke(
                null, activity, "${activity.packageName}.fileprovider", file
            ) as? Uri
            if (uri != null) return uri
        } catch (_: Exception) {
            // لا FileProvider معرّف: نتابع لبديل MediaStore
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/Naqaa"
                )
            }
            val resolver = activity.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { output ->
                    file.inputStream().use { input -> input.copyTo(output) }
                }
                return uri
            }
        }
        return Uri.fromFile(file)
    }

    private fun mimeFor(extension: String): String = when (extension.lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a", "aac" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg" -> "audio/ogg"
        "flac" -> "audio/flac"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "3gp" -> "video/3gpp"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        else -> "application/octet-stream"
    }

    private fun pickMedia(kind: String, result: MethodChannel.Result) {
        val activity = activityRef?.get()
            ?: throw IllegalStateException("لا Activity متاحة لاختيار ملف")
        if (pendingPickResult != null) {
            result.error("ALREADY_PICKING", "اختيار ملف جارٍ بالفعل", null)
            return
        }
        pendingPickResult = result
        val mimeTypes = when (kind) {
            "video" -> arrayOf("video/*")
            "audio" -> arrayOf("audio/*", "application/ogg", "application/x-flac")
            else -> arrayOf(
                "audio/*", "video/*", "application/ogg", "application/x-flac"
            )
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
        }
        try {
            activity.startActivityForResult(intent, REQUEST_PICK_AUDIO)
        } catch (e: Exception) {
            pendingPickResult = null
            throw e
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?): Boolean {
        if (requestCode != REQUEST_PICK_AUDIO) return false
        val result = pendingPickResult ?: return false
        pendingPickResult = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            result.success(null) // ألغى المستخدم الاختيار
            return true
        }
        executor.execute {
            try {
                val copied = copyPickedMedia(uri)
                postSuccess(result, copied)
            } catch (e: Exception) {
                postError(result, "PICK_FAILED", e.message ?: e.javaClass.simpleName)
            }
        }
        return true
    }

    /** نسخ الملف المختار إلى كاش التطبيق وإرجاع path+name+sizeBytes+mimeType. */
    private fun copyPickedMedia(uri: Uri): Map<String, Any> {
        val context = appContext ?: throw IllegalStateException("لا Context")
        var displayName = "audio_${System.currentTimeMillis()}"
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && cursor.moveToFirst()) {
                cursor.getString(nameIndex)?.let { displayName = it }
            }
        }
        val safeName = displayName.replace(Regex("[^\\p{L}\\p{N}._-]+"), "_")
            .ifBlank { "audio" }
        val dir = File(context.cacheDir, "naqaa_picked").apply { mkdirs() }
        var dest = File(dir, safeName)
        if (dest.exists()) {
            dest = File(dir, "${System.currentTimeMillis()}_$safeName")
        }
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("تعذر فتح الملف المختار")
        input.use { stream ->
            dest.outputStream().use { output -> stream.copyTo(output) }
        }
        return mapOf(
            "path" to dest.absolutePath,
            "name" to displayName,
            "sizeBytes" to dest.length(),
            "mimeType" to (context.contentResolver.getType(uri) ?: "")
        )
    }

    // ---------------- مساعدات ----------------

    private fun postSuccess(result: MethodChannel.Result, value: Any?) {
        mainHandler.post { result.success(value) }
    }

    private fun postError(result: MethodChannel.Result, code: String, message: String?) {
        mainHandler.post { result.error(code, message, null) }
    }

    private fun MethodCall.requiredString(name: String): String =
        argument<String>(name) ?: throw IllegalArgumentException("وسيط مفقود: $name")

    private fun MethodCall.requiredLong(name: String): Long =
        (argument<Number>(name) ?: throw IllegalArgumentException("وسيط مفقود: $name")).toLong()

    private fun MethodCall.requiredDouble(name: String): Double =
        (argument<Number>(name) ?: throw IllegalArgumentException("وسيط مفقود: $name")).toDouble()

    private fun MethodCall.optionalLong(name: String, default: Long): Long =
        argument<Number>(name)?.toLong() ?: default

    private fun MethodCall.optionalDouble(name: String, default: Double): Double =
        argument<Number>(name)?.toDouble() ?: default
}
