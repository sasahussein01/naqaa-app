package com.naqaa.app.engine

import android.app.ActivityManager
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** يُرمى عند إلغاء الفصل تعاونيًا عبر [Separator.cancel]. */
class SeparationCancelledException : Exception("أُلغي الفصل")

enum class ModelChoice { AUTO, VOC_FT, FAST_9703 }

/** حدث تقدم: stage من decode/separate/fallback/finalize/done. */
data class SeparationProgress(
    val stage: String,
    val fraction: Double, // 0..1
    val etaSeconds: Double? = null
)

data class SeparationConfig(
    val inputPath: String,
    val outDir: String,
    val modelVocFtPath: String,
    val modelFastPath: String,
    /**
     * نموذج الموسيقى Inst_HQ_4 للطبقة الكاملة (دمج نشاط). اختياري:
     * null أو ملف غائب/فاشل = الطبقة المتوسطة (Voc_FT وحده) دون كسر.
     */
    val modelInstHq4Path: String? = null,
    val peaksCount: Int = 240,
    val choice: ModelChoice = ModelChoice.AUTO,
    /** قصّ اختياري قبل الفصل: بداية المقطع بالملي ثانية (0 = من الأول). */
    val trimStartMs: Long = 0L,
    /** نهاية المقطع بالملي ثانية، أو -1 حتى نهاية الملف. */
    val trimEndMs: Long = -1L
)

data class SeparationResult(
    val vocalsPath: String,
    val musicPath: String,
    val durationMs: Long,
    val peaksVocals: List<Double>,
    val peaksMusic: List<Double>,
    /** "voc_ft+inst_hq4" (كاملة) أو "voc_ft" (متوسطة) أو "9703" (رجوع) */
    val modelUsed: String,
    val elapsedMs: Long,
    val sampleRate: Int = Separator.SAMPLE_RATE,
    val frames: Long = 0L
)

/**
 * محرك فصل الصوت عن الموسيقى على الجهاز (MDX-Net ONNX، بلا API).
 *
 * خط المعالجة متدفق بالكامل بذاكرة محدودة:
 * فك ترميز → ملف PCM16 مؤقت (ستيريو 44100) → STFT/inference على chunks
 * ‏256 إطارًا بقفزة 192 → تجميع موزون → iSTFT للمسار الأساسي إلى ملف
 * float مؤقت → (دمج نشاط في الطبقة الكاملة) → بوابة طيفية 8192/1024
 * على مسار الموسيقى → ملف float مؤقت للموسيقى → كتابة vocals.wav
 * وmusic.wav ‏PCM16 مع تطبيع ذروة مشترك إن تجاوزت 1.0، والصوت دائمًا
 * = الأصل − الموسيقى المبوّبة. لا يُحتفظ بطيف أو موجة الأغنية كاملة
 * في الذاكرة (أغنية 10 دقائق: ملفات مؤقتة على القرص، وعشرات
 * الميغابايت RAM عدا ORT).
 *
 * وصفة الدقة (قياس المهرجانات 2026-12-29، MAHRAGAN-ACCURACY-AR.md):
 * كل نموذج بـn_fft الذي تدرّب عليه رسميًا في UVR مع تعويضه الرسمي،
 * وبوابة خفيفة c=0.02 لكل الطبقات. ثلاث طبقات تلقائية يختار بينها
 * قياس زمن ثاني chunk لـVoc_FT (بعد إحماء) بحدّ 480 ثانية:
 *  1. كاملة: Voc_FT ‏7680×1.021 + Inst_HQ_4 ‏5120×1.01 بدمج نشاط
 *     w_max=0.35 (جلستان متعاقبتان لا متزامنتان)، ثم البوابة.
 *  2. متوسطة: Voc_FT وحده + البوابة (أيضًا عند غياب/فشل Inst_HQ_4).
 *  3. رجوع سريع: 9703 ‏6144×1.035 + البوابة، إن تنبّأ القياس بأن
 *     المتوسطة نفسها ستتجاوز الحدّ أو الذاكرة المتاحة < 2.2GB.
 * المستخدم لا يختار؛ وضع واحد تلقائي.
 */
class Separator(private val context: Context? = null) {

    @Volatile
    private var cancelled = false

    /** إلغاء تعاوني: يُفحص بين الـchunks وخطوات فك الترميز. */
    fun cancel() {
        cancelled = true
    }

    /**
     * نسخة suspend للراحة فقط؛ العمل نفسه حاجب (blocking) ويجب
     * استدعاؤه من خيط خلفي / Dispatchers.IO عند المستدعي.
     * لا تعتمد على مكتبة coroutines.
     */
    suspend fun separate(
        config: SeparationConfig,
        onProgress: (SeparationProgress) -> Unit = {}
    ): SeparationResult = separateBlocking(config, onProgress)

    fun separateBlocking(
        config: SeparationConfig,
        onProgress: (SeparationProgress) -> Unit = {}
    ): SeparationResult {
        cancelled = false
        val t0 = System.nanoTime()
        val input = File(config.inputPath)
        require(input.isFile) { "ملف الإدخال غير موجود: ${config.inputPath}" }
        val outDir = File(config.outDir)
        if (!outDir.exists()) outDir.mkdirs()
        require(outDir.isDirectory) { "مجلد الإخراج غير صالح: ${config.outDir}" }

        val mixTemp = File(outDir, ".naqaa_mix_pcm16.tmp")
        val musicTemp = File(outDir, ".naqaa_music_float.tmp")
        val vocTemp = File(outDir, ".naqaa_voc_float.tmp")
        val instTemp = File(outDir, ".naqaa_inst_float.tmp")
        val blendTemp = File(outDir, ".naqaa_blend_float.tmp")
        val vocalsFile = File(outDir, "vocals.wav")
        val musicFile = File(outDir, "music.wav")
        try {
            // 1) فك الترميز إلى ستيريو 44100 PCM16 في ملف مؤقت
            val frames = decodeToPcm16(
                input, mixTemp, config.trimStartMs, config.trimEndMs
            ) { frac ->
                onProgress(SeparationProgress("decode", 0.05 * frac, null))
            }
            if (frames <= 0L) throw IOException("لم يُفك أي صوت من الملف")
            checkCancelled()

            // 2) اختيار الطبقة والفصل المتدفق
            val vocFt = ModelSpec.VOC_FT.copy(path = config.modelVocFtPath)
            val fast = ModelSpec.FAST_9703.copy(path = config.modelFastPath)
            val instHq4 = config.modelInstHq4Path
                ?.takeIf { it.isNotEmpty() }
                ?.let { ModelSpec.INST_HQ4.copy(path = it) }
            val outcome = runWithAutoTiers(
                vocFt, instHq4, fast, config.choice, mixTemp, frames,
                vocTemp, instTemp, blendTemp, musicTemp, onProgress
            )

            // 3) كتابة WAV النهائية + peaks
            onProgress(SeparationProgress("finalize", 0.92, null))
            val (peaksV, peaksM) = writeFinalWavs(
                mixTemp, musicTemp, frames, outcome.peak, vocalsFile, musicFile,
                config.peaksCount.coerceAtLeast(1)
            ) { frac -> onProgress(SeparationProgress("finalize", 0.92 + 0.08 * frac, 0.0)) }

            onProgress(SeparationProgress("done", 1.0, 0.0))
            return SeparationResult(
                vocalsPath = vocalsFile.absolutePath,
                musicPath = musicFile.absolutePath,
                durationMs = frames * 1000L / SAMPLE_RATE,
                peaksVocals = peaksV,
                peaksMusic = peaksM,
                modelUsed = outcome.modelUsed,
                elapsedMs = (System.nanoTime() - t0) / 1_000_000L,
                frames = frames
            )
        } catch (e: Exception) {
            // لا نترك مخرجات نصف مكتوبة توهم بالنجاح
            if (e is SeparationCancelledException) {
                vocalsFile.delete(); musicFile.delete()
            }
            throw e
        } finally {
            mixTemp.delete()
            musicTemp.delete()
            vocTemp.delete()
            instTemp.delete()
            blendTemp.delete()
        }
    }

    private fun checkCancelled() {
        if (cancelled) throw SeparationCancelledException()
    }

    // ------------------------------------------------------------------
    // اختيار النموذج / الرجوع التلقائي
    // ------------------------------------------------------------------

    /**
     * معاملات كل نموذج كما في UVR الرسمي (model_data.json): n_fft الذي
     * تدرّب عليه النموذج فعلًا وتعويضه الرسمي، لا تقريبًا. البوابة
     * c=0.02 لكل الطبقات (البوابة القوية تضرّ المهرجان بالقياس).
     * primaryIsVocals=false لنموذج الموسيقى Inst_HQ_4: مساره الأساسي
     * موسيقى، ويُدمج مع صوت Voc_FT بدمج النشاط قبل البوابة.
     */
    private data class ModelSpec(
        val id: String, val path: String, val nFft: Int, val dimF: Int,
        val gateC: Float, val compensate: Float, val primaryIsVocals: Boolean
    ) {
        companion object {
            val VOC_FT = ModelSpec(
                "voc_ft", "", nFft = 7680, dimF = 3072,
                gateC = 0.02f, compensate = 1.021f, primaryIsVocals = true
            )
            val INST_HQ4 = ModelSpec(
                "inst_hq4", "", nFft = 5120, dimF = 2560,
                gateC = 0.02f, compensate = 1.01f, primaryIsVocals = false
            )
            val FAST_9703 = ModelSpec(
                "9703", "", nFft = 6144, dimF = 2048,
                gateC = 0.02f, compensate = 1.035f, primaryIsVocals = true
            )
        }
    }

    private enum class Tier { FULL, MEDIUM, FAST }

    private class RunOutcome(val modelUsed: String, val peak: Float)
    private class RestartWithFast : Exception()

    /**
     * الطبقات الثلاث التلقائية. تمريرة Voc_FT واحدة مشتركة بين الكاملة
     * والمتوسطة (قرار الطبقة بعد ثاني chunk لا يهدر عملًا)، وجلسة
     * Inst_HQ_4 تُفتح بعد إغلاق جلسة Voc_FT (متعاقبتان لا متزامنتان).
     * غياب Inst_HQ_4 أو فشل تمريرته = متوسطة بنفس صوت Voc_FT المحسوب.
     */
    private fun runWithAutoTiers(
        vocFt: ModelSpec, instHq4: ModelSpec?, fast: ModelSpec,
        choice: ModelChoice, mixTemp: File, frames: Long,
        vocTemp: File, instTemp: File, blendTemp: File, musicTemp: File,
        onProgress: (SeparationProgress) -> Unit
    ): RunOutcome {
        val vocExists = File(vocFt.path).isFile
        val fastExists = File(fast.path).isFile
        val hq4Exists = instHq4 != null && File(instHq4.path).isFile
        require(vocExists || fastExists) { "لا يوجد أي نموذج فصل في المسارات المعطاة" }

        fun runFastTier(): RunOutcome {
            if (!fastExists) throw IOException("نموذج 9703 غير موجود: ${fast.path}")
            runModelPass(fast, mixTemp, frames, vocTemp, 0.05, 0.89, onProgress)
            val peak = gateAndEmitMusic(
                mixTemp, frames, vocTemp, musicTemp, fast.gateC, 0.89, 0.92, onProgress
            )
            return RunOutcome(fast.id, peak)
        }

        val startFast = when (choice) {
            ModelChoice.FAST_9703 -> true
            ModelChoice.VOC_FT -> false
            ModelChoice.AUTO -> !vocExists ||
                (fastExists && availableMemoryBytes() < MIN_MEMORY_FOR_VOC_FT)
        }
        if (startFast) return runFastTier()
        if (!vocExists) throw IOException("نموذج Voc_FT غير موجود: ${vocFt.path}")

        // الطبقة المبدئية قبل القياس: كاملة إن وُجد HQ_4 (ملفات قصيرة
        // لا تصل لقياس ثاني chunk تكمل كاملة؛ زمنها صغير أصلًا).
        var tier = if (hq4Exists) Tier.FULL else Tier.MEDIUM
        val autoDecide = choice == ModelChoice.AUTO
        try {
            runModelPass(
                vocFt, mixTemp, frames, vocTemp, 0.05, 0.55, onProgress,
                initialExtraRatio = if (tier == Tier.FULL) HQ4_TIME_RATIO else 0.0,
                onSecondChunk = if (!autoDecide) null else { chunkSec, chunks ->
                    // توقّع المتوسطة والكاملة من زمن ثاني chunk كما في التقرير:
                    // كاملة = chunk × العدد × (1 + 5.2/6.5) × 1.15
                    val predictedMedium = chunkSec * chunks * 1.15
                    val predictedFull =
                        chunkSec * chunks * (1.0 + HQ4_TIME_RATIO) * 1.15
                    when {
                        (predictedMedium > MAX_PREDICTED_SECONDS ||
                            availableMemoryBytes() < MIN_MEMORY_FOR_VOC_FT) &&
                            fastExists -> throw RestartWithFast()
                        hq4Exists && predictedFull <= MAX_PREDICTED_SECONDS ->
                            tier = Tier.FULL
                        else -> tier = Tier.MEDIUM
                    }
                    if (tier == Tier.FULL) chunks * HQ4_TIME_RATIO else 0.0
                }
            )
        } catch (r: RestartWithFast) {
            onProgress(SeparationProgress("fallback", 0.05, null))
            return runFastTier()
        }

        if (tier == Tier.FULL && instHq4 != null) {
            try {
                runModelPass(instHq4, mixTemp, frames, instTemp, 0.55, 0.89, onProgress)
                blendActivity(mixTemp, frames, vocTemp, instTemp, blendTemp)
                val peak = gateAndEmitMusic(
                    mixTemp, frames, blendTemp, musicTemp, vocFt.gateC,
                    0.89, 0.92, onProgress
                )
                return RunOutcome("${vocFt.id}+${instHq4.id}", peak)
            } catch (e: SeparationCancelledException) {
                throw e
            } catch (e: Exception) {
                // فشل نموذج الموسيقى لا يكسر الفصل: متوسطة بصوت Voc_FT
                // المحسوب فعلًا، دون إعادة تمريرته.
                onProgress(SeparationProgress("fallback", 0.89, null))
            }
        }
        val peak = gateAndEmitMusic(
            mixTemp, frames, vocTemp, musicTemp, vocFt.gateC, 0.55, 0.92, onProgress
        )
        return RunOutcome(vocFt.id, peak)
    }

    /** الذاكرة المتاحة تقريبًا: /proc/meminfo ثم ActivityManager. */
    private fun availableMemoryBytes(): Long {
        try {
            File("/proc/meminfo").bufferedReader().useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("MemAvailable:")) {
                        val kb = line.filter { it.isDigit() }.toLongOrNull()
                        if (kb != null) return kb * 1024L
                    }
                }
            }
        } catch (_: Exception) { /* نتابع للبديل */ }
        val ctx = context
        if (ctx != null) {
            try {
                val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                val info = ActivityManager.MemoryInfo()
                am.getMemoryInfo(info)
                return info.availMem
            } catch (_: Exception) { /* نتابع */ }
        }
        return Long.MAX_VALUE
    }

    // ------------------------------------------------------------------
    // تمريرة نموذج واحد: chunks + استدلال → مسار أساسي float مؤقت
    // ------------------------------------------------------------------

    /**
     * يشغّل نموذجًا واحدًا على الخلطة ويكتب مساره الأساسي (صوتًا أو
     * موسيقى بحسب spec.primaryIsVocals، مضروبًا في تعويضه الرسمي)
     * ستيريو float interleaved إلى [stemTemp]. الجلسة تُغلق قبل العودة
     * دائمًا، فالطبقة الكاملة جلستان متعاقبتان لا متزامنتان.
     *
     * [onSecondChunk] يُستدعى بعد ثاني chunk (الأول إحماء) بزمنه وعدد
     * الـchunks الكلي لقرار الطبقة؛ يعيد عدد chunks مكافئة إضافية
     * متبقية بعد هذه التمريرة لحساب ETA (تمريرة HQ_4)، أو يرمي
     * [RestartWithFast]. [initialExtraRatio] تقدير ETA قبل القرار.
     */
    private fun runModelPass(
        spec: ModelSpec, mixTemp: File, frames: Long, stemTemp: File,
        progressFrom: Double, progressTo: Double,
        onProgress: (SeparationProgress) -> Unit,
        initialExtraRatio: Double = 0.0,
        onSecondChunk: ((chunkSec: Double, chunks: Int) -> Double)? = null
    ) {
        val totalStftFrames = (1L + frames / HOP).toInt()
        val starts = chunkStarts(totalStftFrames)
        val env = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            // تعطيل CPU memory arena يخفض RSS كثيرًا بكلفة زمن صغيرة؛
            // عبر reflection حتى يترجم الكود مع إصدارات ORT أقدم أيضًا.
            tryInvokeBoolean(this, "setCPUArenaAllocator", false)
            tryInvokeBoolean(this, "setMemoryPatternOptimization", false)
        }
        var session: OrtSession? = null
        val stemOut = BufferedOutputStream(FileOutputStream(stemTemp), 1 shl 16)
        try {
            session = env.createSession(spec.path, options)
            val inputName = session.inputNames.firstOrNull()
                ?: throw IOException("النموذج بلا مداخل: ${spec.path}")
            val shape = longArrayOf(1L, 4L, spec.dimF.toLong(), DIM_T.toLong())
            val inputBuffer = ByteBuffer
                .allocateDirect(4 * spec.dimF * DIM_T * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()

            val pipeline = Pipeline(spec, Pcm16StereoFile(mixTemp, frames), frames, stemOut)
            var chunkTimeSum = 0.0
            var chunkTimeCount = 0
            var extraChunks = initialExtraRatio * starts.size

            for ((index, start) in starts.withIndex()) {
                checkCancelled()
                val chunkT0 = System.nanoTime()
                pipeline.buildChunkInput(start, inputBuffer)
                inputBuffer.rewind()
                val tensor = OnnxTensor.createTensor(env, inputBuffer, shape)
                try {
                    session.run(mapOf(inputName to tensor)).use { result ->
                        val outTensor = result.get(0) as? OnnxTensor
                            ?: throw IOException("مخرج النموذج ليس tensor")
                        val outBuffer = outTensor.floatBuffer
                            ?: throw IOException("مخرج النموذج ليس float")
                        pipeline.addChunkOutput(start, outBuffer)
                    }
                } finally {
                    tensor.close()
                }
                val nextStart = if (index + 1 < starts.size) starts[index + 1] else totalStftFrames
                pipeline.emitPrimaryFramesUpTo(nextStart)
                val chunkSec = (System.nanoTime() - chunkT0) / 1e9

                // قرار الطبقة: بعد ثاني chunk (الأول إحماء)
                if (onSecondChunk != null && index == 1 && starts.size > 2) {
                    extraChunks = onSecondChunk(chunkSec, starts.size)
                }
                if (index >= 1) { chunkTimeSum += chunkSec; chunkTimeCount++ }
                val avg = if (chunkTimeCount > 0) chunkTimeSum / chunkTimeCount else chunkSec
                val eta = avg * (starts.size - index - 1 + extraChunks) * 1.15
                onProgress(
                    SeparationProgress(
                        "separate",
                        progressFrom + (progressTo - progressFrom) *
                            (index + 1).toDouble() / starts.size,
                        eta
                    )
                )
            }
            pipeline.finish()
            stemOut.flush()
        } finally {
            try { stemOut.close() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            try { options.close() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------
    // دمج النشاط (الطبقة الكاملة): V = (1-w)·V_ft + w·(mix − A_hq4)
    // ------------------------------------------------------------------

    /**
     * وزن نموذج الموسيقى w يتبع نشاط صوت Voc_FT: لكل إطار 1024 عينة
     * ratio = RMS(V_ft)/(RMS(mix)+1e-9) على القناتين معًا،
     * w = 0.35·clip((ratio−0.08)/0.25, 0, 1)، ثم تنعيم بمتوسط متحرك
     * 9 إطارات (boxcar، حواف nearest). حين الصوت صامت يذهب w لصفر،
     * فلا يترك نموذج الموسيقى بيتًا في مقدمة «صوت فقط» (بالقياس:
     * الدمج الساذج بلا نشاط انهار بصمت المقدمة من ‎-59.5 إلى ‎-44.2).
     * العينات بعد آخر إطار كامل تأخذ w الأخير (pad edge كما في القياس).
     */
    private fun blendActivity(
        mixTemp: File, frames: Long, vocTemp: File, instTemp: File, blendTemp: File
    ) {
        val mix = Pcm16StereoFile(mixTemp, frames)
        val voc = FloatStereoFile(vocTemp, frames)
        val inst = FloatStereoFile(instTemp, frames)
        try {
            // 1) أوزان الإطارات من RMS الصوت والخلطة
            val numW = max(1L, frames / ACTIVITY_FRAME).toInt()
            val wRaw = FloatArray(numW)
            val mixBlock = FloatArray(ACTIVITY_FRAME * 2)
            val vocBlock = FloatArray(ACTIVITY_FRAME * 2)
            for (i in 0 until numW) {
                checkCancelled()
                val start = i.toLong() * ACTIVITY_FRAME
                val count = min(ACTIVITY_FRAME.toLong(), frames - start).toInt()
                mix.readBlock(start, count, mixBlock)
                voc.readBlock(start, count, vocBlock)
                var sumMix = 0.0
                var sumVoc = 0.0
                for (j in 0 until count * 2) {
                    sumMix += mixBlock[j].toDouble() * mixBlock[j]
                    sumVoc += vocBlock[j].toDouble() * vocBlock[j]
                }
                val rmsMix = sqrt(sumMix / (count * 2))
                val rmsVoc = sqrt(sumVoc / (count * 2))
                val ratio = rmsVoc / (rmsMix + 1e-9)
                wRaw[i] = (ACTIVITY_W_MAX *
                    ((ratio - ACTIVITY_RATIO_LO) / ACTIVITY_RATIO_SPAN)
                        .coerceIn(0.0, 1.0)).toFloat()
            }
            // تنعيم boxcar 9 إطارات بحواف nearest (تكرار الطرف)
            val half = ACTIVITY_SMOOTH_FRAMES / 2
            val w = FloatArray(numW)
            for (i in 0 until numW) {
                var sum = 0f
                for (d in -half..half) {
                    sum += wRaw[(i + d).coerceIn(0, numW - 1)]
                }
                w[i] = sum / ACTIVITY_SMOOTH_FRAMES
            }

            // 2) الدمج عيّنة بعيّنة متدفقًا إلى ملف float مؤقت
            val out = BufferedOutputStream(FileOutputStream(blendTemp), 1 shl 16)
            try {
                val block = 8192
                val mixB = FloatArray(block * 2)
                val vocB = FloatArray(block * 2)
                val instB = FloatArray(block * 2)
                val outB = FloatArray(block * 2)
                val outBytes = ByteBuffer.allocate(block * 2 * 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                var done = 0L
                while (done < frames) {
                    checkCancelled()
                    val count = min(block.toLong(), frames - done).toInt()
                    mix.readBlock(done, count, mixB)
                    voc.readBlock(done, count, vocB)
                    inst.readBlock(done, count, instB)
                    for (i in 0 until count) {
                        val wi = w[min(((done + i) / ACTIVITY_FRAME).toInt(), numW - 1)]
                        val keep = 1f - wi
                        outB[2 * i] = keep * vocB[2 * i] +
                            wi * (mixB[2 * i] - instB[2 * i])
                        outB[2 * i + 1] = keep * vocB[2 * i + 1] +
                            wi * (mixB[2 * i + 1] - instB[2 * i + 1])
                    }
                    outBytes.clear()
                    outBytes.asFloatBuffer().put(outB, 0, count * 2)
                    out.write(outBytes.array(), 0, count * 2 * 4)
                    done += count
                }
                out.flush()
            } finally {
                try { out.close() } catch (_: Exception) {}
            }
        } finally {
            mix.close(); voc.close(); inst.close()
        }
    }

    // ------------------------------------------------------------------
    // البوابة الطيفية: A = mix − V؛ g = |SA|/(|SA| + c·|SV|)؛ A' = g·SA
    // ------------------------------------------------------------------

    /**
     * بوابة 8192/1024 على مسار الموسيقى كما في القياس تمامًا، ثم
     * V' = mix − A' ضمنيًا عند كتابة الملفات النهائية. يكتب A' ستيريو
     * float إلى [musicTemp] ويعيد ذروة max(|A'|,|V'|) للتطبيع المشترك.
     */
    private fun gateAndEmitMusic(
        mixTemp: File, frames: Long, vocalTemp: File, musicTemp: File,
        gateC: Float, progressFrom: Double, progressTo: Double,
        onProgress: (SeparationProgress) -> Unit
    ): Float {
        val mix = Pcm16StereoFile(mixTemp, frames)
        val voc = FloatStereoFile(vocalTemp, frames)
        val totalFrames = (1L + frames / HOP).toInt()
        val window = hannPeriodic(GATE_N_FFT)
        val fft = Fft(GATE_N_FFT)
        val re = FloatArray(GATE_N_FFT)
        val im = FloatArray(GATE_N_FFT)
        val timeL = FloatArray(GATE_N_FFT)
        val timeR = FloatArray(GATE_N_FFT)
        val mixL = FloatArray(GATE_N_FFT)
        val mixR = FloatArray(GATE_N_FFT)
        val vocL = FloatArray(GATE_N_FFT)
        val vocR = FloatArray(GATE_N_FFT)
        val mixBytes = ByteArray(GATE_N_FFT * 4)
        val vocBytes = ByteArray(GATE_N_FFT * 8)
        val bins = GATE_N_FFT / 2 + 1
        val gateVRe = FloatArray(2 * bins)
        val gateVIm = FloatArray(2 * bins)
        val musicOla = OlaRing(1 shl 18)
        var peak = 0f
        var nextEmitSample = 0L
        val emitBlock = FloatArray(8192 * 2)
        val emitBytes = ByteBuffer.allocate(8192 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        val mixBlock = FloatArray(8192 * 2)

        val musicOut = BufferedOutputStream(FileOutputStream(musicTemp), 1 shl 16)
        try {
            fun emitAvailable(limit: Long) {
                val upTo = min(frames, limit)
                while (nextEmitSample < upTo) {
                    val count = min(8192L, upTo - nextEmitSample).toInt()
                    mix.readBlock(nextEmitSample, count, mixBlock)
                    for (i in 0 until count) {
                        val s = nextEmitSample + i
                        val aL = musicOla.sample(s, 0)
                        val aR = musicOla.sample(s, 1)
                        peak = max(peak, max(abs(aL), abs(aR)))
                        peak = max(
                            peak,
                            max(abs(mixBlock[2 * i] - aL), abs(mixBlock[2 * i + 1] - aR))
                        )
                        emitBlock[2 * i] = aL
                        emitBlock[2 * i + 1] = aR
                    }
                    emitBytes.clear()
                    emitBytes.asFloatBuffer().put(emitBlock, 0, count * 2)
                    musicOut.write(emitBytes.array(), 0, count * 2 * 4)
                    nextEmitSample += count
                    musicOla.dropBefore(nextEmitSample)
                }
            }

            for (g in 0 until totalFrames) {
                checkCancelled()
                val a = g.toLong() * HOP - GATE_N_FFT / 2
                mix.readSegment(a, GATE_N_FFT, mixL, mixR, mixBytes)
                voc.readSegment(a, GATE_N_FFT, vocL, vocR, vocBytes)
                for (ch in 0 until 2) {
                    val vocSeg = if (ch == 0) vocL else vocR
                    val mixSeg = if (ch == 0) mixL else mixR
                    // طيف الصوت V
                    for (i in 0 until GATE_N_FFT) {
                        re[i] = vocSeg[i] * window[i]
                        im[i] = 0f
                    }
                    fft.forward(re, im, 0)
                    System.arraycopy(re, 0, gateVRe, ch * bins, bins)
                    System.arraycopy(im, 0, gateVIm, ch * bins, bins)
                    // طيف الموسيقى A = mix − V ثم البوابة عليه
                    for (i in 0 until GATE_N_FFT) {
                        re[i] = (mixSeg[i] - vocSeg[i]) * window[i]
                        im[i] = 0f
                    }
                    fft.forward(re, im, 0)
                    for (f in 0 until bins) {
                        val aRe = re[f]; val aIm = im[f]
                        val vRe = gateVRe[ch * bins + f]
                        val vIm = gateVIm[ch * bins + f]
                        val magA = sqrt(aRe * aRe + aIm * aIm)
                        val magV = sqrt(vRe * vRe + vIm * vIm)
                        val gain = magA / (magA + gateC * magV + 1e-12f)
                        re[f] = aRe * gain
                        im[f] = aIm * gain
                    }
                    for (f in 1 until GATE_N_FFT / 2) {
                        re[GATE_N_FFT - f] = re[f]
                        im[GATE_N_FFT - f] = -im[f]
                    }
                    fft.inverse(re, im, 0)
                    System.arraycopy(re, 0, if (ch == 0) timeL else timeR, 0, GATE_N_FFT)
                }
                musicOla.addFrame(a, timeL, timeR, window, GATE_N_FFT)
                emitAvailable((g + 1).toLong() * HOP - GATE_N_FFT / 2)
                if (g % 64 == 0 || g == totalFrames - 1) {
                    onProgress(
                        SeparationProgress(
                            "separate",
                            progressFrom + (progressTo - progressFrom) *
                                (g + 1).toDouble() / totalFrames,
                            0.0
                        )
                    )
                }
            }
            emitAvailable(frames)
            musicOut.flush()
            return peak
        } finally {
            try { musicOut.close() } catch (_: Exception) {}
            mix.close(); voc.close()
        }
    }

    private fun tryInvokeBoolean(target: Any, method: String, value: Boolean) {
        try {
            target.javaClass.getMethod(method, Boolean::class.javaPrimitiveType)
                .invoke(target, value)
        } catch (_: Exception) { /* غير متاح في هذا الإصدار */ }
    }

    private fun chunkStarts(totalFrames: Int): List<Int> {
        if (totalFrames <= DIM_T) return listOf(0)
        val starts = ArrayList<Int>()
        var s = 0
        while (s + DIM_T <= totalFrames) {
            starts.add(s)
            s += CHUNK_HOP
        }
        val last = totalFrames - DIM_T
        if (starts.last() != last) starts.add(last)
        return starts
    }

    companion object {
        const val SAMPLE_RATE = 44100
        const val HOP = 1024
        const val DIM_T = 256
        const val CHUNK_HOP = 192
        const val GATE_N_FFT = 8192
        private const val MAX_PREDICTED_SECONDS = 480.0
        private const val MIN_MEMORY_FOR_VOC_FT = 2_200_000_000L

        // نسبة زمن chunk ‏Inst_HQ_4 إلى Voc_FT بالقياس (5.2/6.5 ثانية)
        private const val HQ4_TIME_RATIO = 5.2 / 6.5

        // دمج النشاط: إطار 1024 عينة، w_max=0.35، عتبة 0.08 ومدى 0.25،
        // تنعيم boxcar ‏9 إطارات — كلها كما قِيست في تقرير المهرجانات.
        private const val ACTIVITY_FRAME = 1024
        private const val ACTIVITY_W_MAX = 0.35
        private const val ACTIVITY_RATIO_LO = 0.08
        private const val ACTIVITY_RATIO_SPAN = 0.25
        private const val ACTIVITY_SMOOTH_FRAMES = 9
    }

    // ==================================================================
    // خط تمريرة نموذج: تجميع طيف المسار الأساسي ← iSTFT ← ملف float
    // ==================================================================

    /**
     * STFT مركزي Hann بـn_fft النموذج، chunks ‏256 بقفزة 192 وأوزان
     * raised-cosine على التداخل، الحزم فوق dimF صفر، تعويض رسمي على
     * الطيف قبل iSTFT، وإصدار عينات المسار الأساسي متدفقًا إلى ملف
     * float مؤقت. البوابة/الدمج خطوات لاحقة مستقلة على الملفات.
     */
    private inner class Pipeline(
        private val spec: ModelSpec,
        private val mix: Pcm16StereoFile,
        private val totalSamples: Long,
        private val stemFloatOut: BufferedOutputStream
    ) {
        private val nFft = spec.nFft
        private val dimF = spec.dimF
        private val totalFrames = (1L + totalSamples / HOP).toInt()
        private val window = hannPeriodic(nFft)
        private val fftModel = Fft(nFft)
        private val re = FloatArray(max(nFft, GATE_N_FFT))
        private val im = FloatArray(max(nFft, GATE_N_FFT))
        private val timeL = FloatArray(max(nFft, GATE_N_FFT))
        private val timeR = FloatArray(max(nFft, GATE_N_FFT))
        // مقطع عينات chunk واحد وtmp بإطار-أولًا [t][4][dimF]
        private val segLen = (DIM_T - 1) * HOP + nFft
        private val segL = FloatArray(segLen)
        private val segR = FloatArray(segLen)
        private val segBytes = ByteArray(segLen * 4)
        private val tmp = FloatArray(DIM_T * 4 * dimF)

        // مجمّع طيف دائري: سعة 288 إطارًا تكفي span الـchunk (256) + هامش
        private val accCap = 288
        private val acc = FloatArray(accCap * 4 * dimF)
        private val accWeights = FloatArray(accCap)
        private var accBaseFrame = 0
        private var accHeadSlot = 0
        private var nextPrimaryFrameToEmit = 0
        private val chunkWeights = FloatArray(DIM_T).also { w ->
            // ramp جيبي 64 إطارًا على الطرفين كما في قياس الدقة:
            // r[i] = 0.5 - 0.5·cos(π·i/63)، i=0..63
            for (i in 0 until DIM_T) w[i] = 1f
            for (i in 0 until 64) {
                val r = (0.5 - 0.5 * cos(Math.PI * i / 63.0)).toFloat()
                w[i] = r
                w[DIM_T - 1 - i] = r
            }
        }

        private val primaryOla = OlaRing(1 shl 18)
        private var primaryFinalizedExclusive = Long.MIN_VALUE / 4
        private var nextEmitSample = 0L

        private val emitBlock = FloatArray(8192 * 2)
        private val emitBytes = ByteBuffer.allocate(8192 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)

        /** STFT لـchunk يبدأ عند إطار start وكتابته في مدخل النموذج [1,4,dimF,256]. */
        fun buildChunkInput(start: Int, input: java.nio.FloatBuffer) {
            mix.readSegment(start.toLong() * HOP - nFft / 2, segLen, segL, segR, segBytes)
            for (t in 0 until DIM_T) {
                val frame = start + t
                // أغنية أقصر من 256 إطارًا: حشو انعكاسي للإطارات
                val srcFrame = if (frame < totalFrames) frame else reflectIndex(frame.toLong(), totalFrames.toLong()).toInt()
                val off = (srcFrame - start) * HOP
                stftChannel(segL, off, window, nFft, fftModel)
                copyBins(t, 0)
                stftChannel(segR, off, window, nFft, fftModel)
                copyBins(t, 2)
            }
            transposeTmpToBuffer(input)
        }

        private fun copyBins(t: Int, channelBase: Int) {
            val reDst = (t * 4 + channelBase) * dimF
            val imDst = (t * 4 + channelBase + 1) * dimF
            System.arraycopy(re, 0, tmp, reDst, dimF)
            System.arraycopy(im, 0, tmp, imDst, dimF)
        }

        private fun stftChannel(seg: FloatArray, off: Int, win: FloatArray, n: Int, fft: Fft) {
            for (i in 0 until n) {
                re[i] = seg[off + i] * win[i]
                im[i] = 0f
            }
            fft.forward(re, im, 0)
        }

        // tmp[t][c][f] → buffer[c][f][t] ببلاطات صديقة للكاش
        private fun transposeTmpToBuffer(buffer: java.nio.FloatBuffer) {
            for (c in 0 until 4) {
                var f0 = 0
                while (f0 < dimF) {
                    val fEnd = min(f0 + 16, dimF)
                    var t0 = 0
                    while (t0 < DIM_T) {
                        val tEnd = min(t0 + 64, DIM_T)
                        for (t in t0 until tEnd) {
                            val tmpBase = (t * 4 + c) * dimF
                            for (f in f0 until fEnd) {
                                buffer.put((c * dimF + f) * DIM_T + t, tmp[tmpBase + f])
                            }
                        }
                        t0 = tEnd
                    }
                    f0 = fEnd
                }
            }
        }

        private fun transposeBufferToTmp(buffer: java.nio.FloatBuffer) {
            for (c in 0 until 4) {
                var f0 = 0
                while (f0 < dimF) {
                    val fEnd = min(f0 + 16, dimF)
                    var t0 = 0
                    while (t0 < DIM_T) {
                        val tEnd = min(t0 + 64, DIM_T)
                        for (t in t0 until tEnd) {
                            val tmpBase = (t * 4 + c) * dimF
                            for (f in f0 until fEnd) {
                                tmp[tmpBase + f] = buffer.get((c * dimF + f) * DIM_T + t)
                            }
                        }
                        t0 = tEnd
                    }
                    f0 = fEnd
                }
            }
        }

        /** إضافة مخرج chunk (طيف المسار الأساسي) إلى المجمّع بالوزن الجيبي. */
        fun addChunkOutput(start: Int, output: java.nio.FloatBuffer) {
            transposeBufferToTmp(output)
            val frameFloats = 4 * dimF
            for (t in 0 until DIM_T) {
                val frame = start + t
                if (frame >= totalFrames) break
                require(frame >= accBaseFrame && frame < accBaseFrame + accCap) {
                    "تجاوز مجمّع الطيف: frame=$frame base=$accBaseFrame"
                }
                val slot = (accHeadSlot + (frame - accBaseFrame)) % accCap
                val w = chunkWeights[t]
                val srcBase = t * frameFloats
                val dstBase = slot * frameFloats
                for (i in 0 until frameFloats) {
                    acc[dstBase + i] += tmp[srcBase + i] * w
                }
                accWeights[slot] += w
            }
        }

        /**
         * إصدار إطارات طيف المسار الأساسي المكتملة (< frameExclusive):
         * قسمة على مجموع الأوزان × التعويض الرسمي، الحزم فوق dimF
         * صفر، تناظر هرميتي، iSTFT تراكب-جمع، ثم كتابة العينات
         * المكتملة إلى ملف float المؤقت.
         */
        fun emitPrimaryFramesUpTo(frameExclusive: Int) {
            val limit = min(frameExclusive, totalFrames)
            while (nextPrimaryFrameToEmit < limit) {
                checkCancelled()
                val frame = nextPrimaryFrameToEmit
                val slot = (accHeadSlot + (frame - accBaseFrame)) % accCap
                val scale = spec.compensate / max(accWeights[slot], 1e-6f)
                val slotBase = slot * 4 * dimF
                for (ch in 0 until 2) {
                    java.util.Arrays.fill(re, 0, nFft, 0f)
                    java.util.Arrays.fill(im, 0, nFft, 0f)
                    val reSrc = slotBase + (ch * 2) * dimF
                    val imSrc = slotBase + (ch * 2 + 1) * dimF
                    for (f in 0 until dimF) {
                        re[f] = acc[reSrc + f] * scale
                        im[f] = acc[imSrc + f] * scale
                    }
                    // الحزمة الأخيرة (nFft/2) وما فوق dimF صفر؛ تناظر هرميتي للباقي
                    for (f in 1 until nFft / 2) {
                        re[nFft - f] = re[f]
                        im[nFft - f] = -im[f]
                    }
                    fftModel.inverse(re, im, 0)
                    System.arraycopy(re, 0, if (ch == 0) timeL else timeR, 0, nFft)
                }
                // تصفير خانة المجمّع وتقديم القاعدة
                java.util.Arrays.fill(acc, slotBase, slotBase + 4 * dimF, 0f)
                accWeights[slot] = 0f
                accHeadSlot = (accHeadSlot + 1) % accCap
                accBaseFrame++
                nextPrimaryFrameToEmit++

                primaryOla.addFrame(frame.toLong() * HOP - nFft / 2, timeL, timeR, window, nFft)
                primaryFinalizedExclusive = (frame + 1).toLong() * HOP - nFft / 2
                emitPrimaryAvailable(flush = false)
            }
        }

        fun finish() {
            emitPrimaryFramesUpTo(totalFrames)
            primaryFinalizedExclusive = totalSamples
            emitPrimaryAvailable(flush = true)
        }

        /** كتابة عينات المسار الأساسي المكتملة إلى ملف float المؤقت. */
        private fun emitPrimaryAvailable(flush: Boolean) {
            val limit = if (flush) totalSamples else min(totalSamples, primaryFinalizedExclusive)
            while (nextEmitSample < limit) {
                val count = min(8192L, limit - nextEmitSample).toInt()
                for (i in 0 until count) {
                    val s = nextEmitSample + i
                    emitBlock[2 * i] = primaryOla.sample(s, 0)
                    emitBlock[2 * i + 1] = primaryOla.sample(s, 1)
                }
                emitBytes.clear()
                emitBytes.asFloatBuffer().put(emitBlock, 0, count * 2)
                stemFloatOut.write(emitBytes.array(), 0, count * 2 * 4)
                nextEmitSample += count
                primaryOla.dropBefore(nextEmitSample)
            }
        }
    }

    /** مخزن تراكب-جمع دائري ستيريو مع مقام مجموع مربعات النافذة. */
    private class OlaRing(capacity: Int) {
        private val cap = capacity
        private val mask = (capacity - 1).toLong()
        private val dataL = FloatArray(capacity)
        private val dataR = FloatArray(capacity)
        private val denom = FloatArray(capacity)
        private var baseSample: Long? = null

        init { require(capacity > 0 && (capacity and (capacity - 1)) == 0) }

        fun addFrame(start: Long, left: FloatArray, right: FloatArray, window: FloatArray, length: Int) {
            if (baseSample == null) baseSample = start
            val base = baseSample!!
            require(start >= base && start + length <= base + cap) {
                "تجاوز مخزن OLA: start=$start base=$base cap=$cap"
            }
            for (i in 0 until length) {
                val slot = ((start + i) and mask).toInt()
                val w = window[i]
                dataL[slot] += left[i] * w
                dataR[slot] += right[i] * w
                denom[slot] += w * w
            }
        }

        fun sample(s: Long, channel: Int): Float {
            val slot = (s and mask).toInt()
            val d = max(denom[slot], 1e-10f)
            return (if (channel == 0) dataL[slot] else dataR[slot]) / d
        }

        fun dropBefore(s: Long) {
            val base = baseSample ?: return
            if (s <= base) return
            val end = min(s, base + cap)
            var cur = base
            while (cur < end) {
                val slot = (cur and mask).toInt()
                dataL[slot] = 0f; dataR[slot] = 0f; denom[slot] = 0f
                cur++
            }
            baseSample = s
        }
    }

    /** ملف PCM16 ستيريو خام (بلا ترويسة) بقراءة عشوائية وانعكاس حواف. */
    private class Pcm16StereoFile(file: File, val frames: Long) {
        private val raf = RandomAccessFile(file, "r")

        fun close() {
            try { raf.close() } catch (_: Exception) {}
        }

        fun readSegment(start: Long, length: Int, outL: FloatArray, outR: FloatArray, byteBuf: ByteArray) {
            val validStart = max(0L, start)
            val validEnd = min(frames, start + length)
            if (validEnd > validStart) {
                val count = (validEnd - validStart).toInt()
                raf.seek(validStart * 4)
                raf.readFully(byteBuf, 0, count * 4)
                val dstOff = (validStart - start).toInt()
                for (i in 0 until count) {
                    outL[dstOff + i] = pcm16(byteBuf, i * 4) / 32768f
                    outR[dstOff + i] = pcm16(byteBuf, i * 4 + 2) / 32768f
                }
            }
            // حواف منعكسة (reflect بلا تكرار نقطة الطرف)
            if (start < 0) {
                val edge = min(length.toLong(), -start).toInt()
                for (i in 0 until edge) {
                    copyReflected(start + i, start, length, outL, outR, i)
                }
            }
            if (start + length > frames) {
                val from = max(0L, frames - start).toInt()
                for (i in from until length) {
                    copyReflected(start + i, start, length, outL, outR, i)
                }
            }
        }

        private fun copyReflected(index: Long, segStart: Long, segLen: Int, outL: FloatArray, outR: FloatArray, dst: Int) {
            val mapped = reflectIndex(index, frames)
            val src = (mapped - segStart).toInt()
            if (src in 0 until segLen) {
                outL[dst] = outL[src]; outR[dst] = outR[src]
            } else {
                val buf = ByteArray(4)
                raf.seek(mapped * 4)
                raf.readFully(buf)
                outL[dst] = pcm16(buf, 0) / 32768f
                outR[dst] = pcm16(buf, 2) / 32768f
            }
        }

        /** قراءة كتلة interleaved؛ خارج النطاق أصفار. */
        fun readBlock(start: Long, count: Int, out: FloatArray) {
            java.util.Arrays.fill(out, 0, count * 2, 0f)
            val validStart = max(0L, start)
            val validEnd = min(frames, start + count)
            if (validEnd <= validStart) return
            val n = (validEnd - validStart).toInt()
            val buf = ByteArray(n * 4)
            raf.seek(validStart * 4)
            raf.readFully(buf)
            val dstOff = ((validStart - start) * 2).toInt()
            for (i in 0 until n) {
                out[dstOff + 2 * i] = pcm16(buf, i * 4) / 32768f
                out[dstOff + 2 * i + 1] = pcm16(buf, i * 4 + 2) / 32768f
            }
        }

        private fun pcm16(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or (b[off + 1].toInt() shl 8)
    }

    /**
     * ملف float ستيريو خام interleaved (بلا ترويسة، little-endian)
     * بقراءة عشوائية وانعكاس حواف — صيغة المسارات المؤقتة بين الخطوات.
     */
    private class FloatStereoFile(file: File, val frames: Long) {
        private val raf = RandomAccessFile(file, "r")

        fun close() {
            try { raf.close() } catch (_: Exception) {}
        }

        fun readSegment(start: Long, length: Int, outL: FloatArray, outR: FloatArray, byteBuf: ByteArray) {
            val validStart = max(0L, start)
            val validEnd = min(frames, start + length)
            if (validEnd > validStart) {
                val count = (validEnd - validStart).toInt()
                raf.seek(validStart * 8)
                raf.readFully(byteBuf, 0, count * 8)
                val floats = ByteBuffer.wrap(byteBuf, 0, count * 8)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                val dstOff = (validStart - start).toInt()
                for (i in 0 until count) {
                    outL[dstOff + i] = floats.get(2 * i)
                    outR[dstOff + i] = floats.get(2 * i + 1)
                }
            }
            // حواف منعكسة (reflect بلا تكرار نقطة الطرف)
            if (start < 0) {
                val edge = min(length.toLong(), -start).toInt()
                for (i in 0 until edge) {
                    copyReflected(start + i, start, length, outL, outR, i)
                }
            }
            if (start + length > frames) {
                val from = max(0L, frames - start).toInt()
                for (i in from until length) {
                    copyReflected(start + i, start, length, outL, outR, i)
                }
            }
        }

        private fun copyReflected(index: Long, segStart: Long, segLen: Int, outL: FloatArray, outR: FloatArray, dst: Int) {
            val mapped = reflectIndex(index, frames)
            val src = (mapped - segStart).toInt()
            if (src in 0 until segLen) {
                outL[dst] = outL[src]; outR[dst] = outR[src]
            } else {
                val buf = ByteArray(8)
                raf.seek(mapped * 8)
                raf.readFully(buf)
                val floats = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                outL[dst] = floats.get(0)
                outR[dst] = floats.get(1)
            }
        }

        /** قراءة كتلة interleaved؛ خارج النطاق أصفار. */
        fun readBlock(start: Long, count: Int, out: FloatArray) {
            java.util.Arrays.fill(out, 0, count * 2, 0f)
            val validStart = max(0L, start)
            val validEnd = min(frames, start + count)
            if (validEnd <= validStart) return
            val n = (validEnd - validStart).toInt()
            val buf = ByteArray(n * 8)
            raf.seek(validStart * 8)
            raf.readFully(buf)
            val dstOff = ((validStart - start) * 2).toInt()
            ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                .get(out, dstOff, n * 2)
        }
    }

    // ------------------------------------------------------------------
    // كتابة WAV النهائية من mix PCM16 + موسيقى float مؤقتة
    // ------------------------------------------------------------------

    private fun writeFinalWavs(
        mixTemp: File, musicTemp: File, frames: Long, peak: Float,
        vocalsFile: File, musicFile: File, peaksCount: Int,
        onProgress: (Double) -> Unit
    ): Pair<List<Double>, List<Double>> {
        val scale = if (peak > 1f) 1f / peak else 1f
        val peaksV = DoubleArray(peaksCount)
        val peaksM = DoubleArray(peaksCount)
        val mixRaf = RandomAccessFile(mixTemp, "r")
        val musicRaf = RandomAccessFile(musicTemp, "r")
        val vWriter = WavIo.Writer(vocalsFile, SAMPLE_RATE, 2)
        val mWriter = WavIo.Writer(musicFile, SAMPLE_RATE, 2)
        try {
            val block = 8192
            val mixBytes = ByteArray(block * 4)
            val musicBytes = ByteArray(block * 8)
            val musicFloats = FloatArray(block * 2)
            val vOut = FloatArray(block * 2)
            val mOut = FloatArray(block * 2)
            var done = 0L
            while (done < frames) {
                checkCancelled()
                val count = min(block.toLong(), frames - done).toInt()
                mixRaf.seek(done * 4); mixRaf.readFully(mixBytes, 0, count * 4)
                musicRaf.seek(done * 8); musicRaf.readFully(musicBytes, 0, count * 8)
                ByteBuffer.wrap(musicBytes, 0, count * 8)
                    .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                    .get(musicFloats, 0, count * 2)
                for (i in 0 until count) {
                    val mixL = ((mixBytes[i * 4].toInt() and 0xFF) or (mixBytes[i * 4 + 1].toInt() shl 8)) / 32768f
                    val mixR = ((mixBytes[i * 4 + 2].toInt() and 0xFF) or (mixBytes[i * 4 + 3].toInt() shl 8)) / 32768f
                    val aL = musicFloats[2 * i] * scale
                    val aR = musicFloats[2 * i + 1] * scale
                    val vL = mixL * scale - aL
                    val vR = mixR * scale - aR
                    mOut[2 * i] = aL; mOut[2 * i + 1] = aR
                    vOut[2 * i] = vL; vOut[2 * i + 1] = vR
                    val bucket = ((done + i) * peaksCount / frames).toInt().coerceIn(0, peaksCount - 1)
                    peaksM[bucket] = max(peaksM[bucket], max(abs(aL), abs(aR)).toDouble())
                    peaksV[bucket] = max(peaksV[bucket], max(abs(vL), abs(vR)).toDouble())
                }
                vWriter.writeFrames(vOut, count)
                mWriter.writeFrames(mOut, count)
                done += count
                onProgress(done.toDouble() / frames)
            }
        } finally {
            vWriter.close(); mWriter.close()
            mixRaf.close(); musicRaf.close()
        }
        return peaksV.toList() to peaksM.toList()
    }

    // ------------------------------------------------------------------
    // فك الترميز: MediaExtractor/MediaCodec → ستيريو 44100 PCM16
    // ------------------------------------------------------------------

    /**
     * فك ترميز المسار الصوتي الأول (يعمل لملفات الصوت والفيديو على السواء).
     * القصّ (trimStartMs/trimEndMs) بوابة على مخرجات فك الترميز فقط —
     * لا يغيّر وصفة الفصل نفسها. بلا قصّ المسار مطابق تمامًا للسابق.
     */
    private fun decodeToPcm16(
        input: File, mixTemp: File,
        trimStartMs: Long = 0L, trimEndMs: Long = -1L,
        onProgress: (Double) -> Unit
    ): Long {
        val trimStartUs = trimStartMs.coerceAtLeast(0L) * 1000L
        val trimEndUs = if (trimEndMs > 0) trimEndMs * 1000L else -1L
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        var resampler: StereoResampler? = null
        var totalOutFrames = 0L
        val out = BufferedOutputStream(FileOutputStream(mixTemp), 1 shl 16)
        val pcmBytes = ByteArray(8192 * 4)
        var pcmByteCount = 0

        fun writeStereo(interleaved: FloatArray, frameCount: Int) {
            var i = 0
            while (i < frameCount) {
                val room = (pcmBytes.size - pcmByteCount) / 4
                val n = min(room, frameCount - i)
                for (j in 0 until n) {
                    val l = WavIo.floatToPcm16(interleaved[2 * (i + j)])
                    val r = WavIo.floatToPcm16(interleaved[2 * (i + j) + 1])
                    pcmBytes[pcmByteCount++] = (l and 0xFF).toByte()
                    pcmBytes[pcmByteCount++] = ((l shr 8) and 0xFF).toByte()
                    pcmBytes[pcmByteCount++] = (r and 0xFF).toByte()
                    pcmBytes[pcmByteCount++] = ((r shr 8) and 0xFF).toByte()
                }
                if (pcmByteCount == pcmBytes.size) {
                    out.write(pcmBytes); pcmByteCount = 0
                }
                i += n
            }
            totalOutFrames += frameCount
        }

        try {
            extractor.setDataSource(input.absolutePath)
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) { trackIndex = i; format = f; break }
            }
            if (trackIndex < 0 || format == null) throw IOException("لا يوجد مسار صوتي في الملف")
            extractor.selectTrack(trackIndex)
            if (trimStartUs > 0) {
                extractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val fullDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else -1L
            val durationUs = when {
                trimEndUs > trimStartUs -> trimEndUs - trimStartUs
                fullDurationUs > trimStartUs -> fullDurationUs - trimStartUs
                else -> fullDurationUs
            }
            var sampleRate = if (format.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                format.getInteger(MediaFormat.KEY_SAMPLE_RATE) else SAMPLE_RATE
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            resampler = StereoResampler(sampleRate, SAMPLE_RATE) { buf, n -> writeStereo(buf, n) }
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            val stereoBlock = FloatArray(16384 * 2)

            while (!outputDone) {
                checkCancelled()
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                            ?: throw IOException("MediaCodec: لا مخزن إدخال")
                        inBuf.clear()
                        val sampleSize = extractor.sampleSize
                        if (trimEndUs > 0 && extractor.sampleTime >= trimEndUs) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else if (sampleSize > inBuf.capacity()) {
                            throw IOException("عينة صوت أكبر من مخزن فك الترميز")
                        }
                        val size = extractor.readSampleData(inBuf, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        val newRate = if (f.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                            f.getInteger(MediaFormat.KEY_SAMPLE_RATE) else sampleRate
                        channels = if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                            f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else channels
                        pcmEncoding = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING))
                            f.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                        if (newRate != sampleRate) {
                            resampler?.flush()
                            sampleRate = newRate
                            resampler = StereoResampler(sampleRate, SAMPLE_RATE) { buf, n -> writeStereo(buf, n) }
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            // بوابة القصّ: تخطي/اقتطاع إطارات خارج [البداية، النهاية)
                            val bytesPerSample = when (pcmEncoding) {
                                AudioFormat.ENCODING_PCM_FLOAT -> 4
                                AudioFormat.ENCODING_PCM_8BIT -> 1
                                else -> 2
                            }
                            val bytesPerFrame = bytesPerSample * max(1, channels)
                            val bufferFrames = info.size / bytesPerFrame
                            val bufferStartUs = info.presentationTimeUs
                            var skipFrames = 0
                            var keepFrames = bufferFrames
                            if (trimStartUs > 0 && bufferStartUs < trimStartUs) {
                                skipFrames = ((trimStartUs - bufferStartUs) *
                                    sampleRate / 1_000_000L).toInt()
                                    .coerceIn(0, bufferFrames)
                            }
                            if (trimEndUs > 0) {
                                val keepFromUs = max(bufferStartUs, trimStartUs)
                                val keepUs = trimEndUs - keepFromUs
                                keepFrames = if (keepUs <= 0) 0 else min(
                                    bufferFrames - skipFrames,
                                    (keepUs * sampleRate / 1_000_000L).toInt()
                                        .coerceAtLeast(0)
                                )
                            }
                            if (keepFrames > 0) {
                                outBuf.position(info.offset + skipFrames * bytesPerFrame)
                                outBuf.limit(
                                    info.offset + (skipFrames + keepFrames) * bytesPerFrame
                                )
                                decodePcmBlock(outBuf, pcmEncoding, channels, stereoBlock) { buf, n ->
                                    resampler?.push(buf, n)
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (durationUs > 0 && info.presentationTimeUs > trimStartUs) {
                            onProgress(
                                min(
                                    1.0,
                                    (info.presentationTimeUs - trimStartUs).toDouble() /
                                        durationUs
                                )
                            )
                        }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            resampler?.flush()
            if (pcmByteCount > 0) out.write(pcmBytes, 0, pcmByteCount)
            out.flush()
            onProgress(1.0)
            return totalOutFrames
        } finally {
            try { out.close() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }

    /** تحويل كتلة PCM مفكوكة إلى ستيريو float interleaved على دفعات. */
    private fun decodePcmBlock(
        buf: ByteBuffer, encoding: Int, channels: Int, outStereo: FloatArray,
        sink: (FloatArray, Int) -> Unit
    ) {
        buf.order(ByteOrder.nativeOrder())
        val bytesPerSample = when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_8BIT -> 1
            else -> throw IOException("ترميز PCM غير مدعوم من فك الترميز: $encoding")
        }
        val ch = max(1, channels)
        val totalFrames = buf.remaining() / (bytesPerSample * ch)
        var done = 0
        // stereoBlock بسعة 16384 إطارًا؛ نعالج على دفعات إن لزم
        while (done < totalFrames) {
            val n = min(16384, totalFrames - done)
            for (i in 0 until n) {
                var l = 0f; var r = 0f
                for (c in 0 until ch) {
                    val v = when (encoding) {
                        AudioFormat.ENCODING_PCM_16BIT -> buf.short / 32768f
                        AudioFormat.ENCODING_PCM_FLOAT -> buf.float
                        else -> ((buf.get().toInt() and 0xFF) - 128) / 128f
                    }
                    when {
                        ch == 1 -> { l = v; r = v }
                        c == 0 -> l = v
                        c == 1 -> r = v
                        c == 2 -> { l += 0.7071f * v; r += 0.7071f * v } // مركز تقريبي
                        else -> { l += 0.5f * v; r += 0.5f * v }
                    }
                }
                outStereo[2 * i] = l
                outStereo[2 * i + 1] = r
            }
            if (n > 0) sink(outStereo, n)
            done += n
        }
    }

    /**
     * إعادة معاينة ستيريو بنواة sinc مُنافذة (Blackman) متدفقة:
     * جودة جيدة ضد التعرج عند 48k→44.1k وغيرها، بلا مصفوفات كاملة.
     * عند تساوي المعدلين تمرير مباشر بلا أي تغيير.
     */
    private class StereoResampler(
        private val inRate: Int,
        private val outRate: Int,
        private val sink: (FloatArray, Int) -> Unit
    ) {
        private val bypass = inRate == outRate
        private val step = inRate.toDouble() / outRate
        private val cutoff = min(1.0, outRate.toDouble() / inRate) * 0.95
        private val radius = ceil(24.0 / cutoff).toInt().coerceIn(24, 96)

        // حلقة تاريخ إدخال: سعة ثابتة تكفي النواة + دفعات فك الترميز
        private val histCap = 1 shl 15
        private val hist = FloatArray(histCap * 2)
        private var histBase = 0L // فهرس أول إطار محفوظ
        private var totalIn = 0L
        private var nextOutPos = 0.0
        private var totalOut = 0L
        private val outBlock = FloatArray(4096 * 2)
        private var outCount = 0

        fun push(interleaved: FloatArray, frameCount: Int) {
            if (bypass) {
                sink(interleaved, frameCount)
                totalIn += frameCount; totalOut += frameCount
                return
            }
            var i = 0
            while (i < frameCount) {
                val room = histCap - (totalIn - histBase).toInt()
                val n = min(room, frameCount - i)
                for (j in 0 until n) {
                    val slot = ((totalIn + j) and (histCap - 1).toLong()).toInt()
                    hist[2 * slot] = interleaved[2 * (i + j)]
                    hist[2 * slot + 1] = interleaved[2 * (i + j) + 1]
                }
                totalIn += n
                i += n
                emitAvailable(flush = false)
                dropHistory()
            }
        }

        fun flush() {
            if (bypass) return
            emitAvailable(flush = true)
            if (outCount > 0) {
                sink(outBlock, outCount)
                outCount = 0
            }
        }

        private fun emitAvailable(flush: Boolean) {
            val expectedTotal = (totalIn.toDouble() * outRate / inRate).roundToLong()
            while (true) {
                if (flush) {
                    if (totalOut >= expectedTotal) break
                } else {
                    // نحتاج عينات حتى pos+radius قبل الإصدار
                    if (floor(nextOutPos).toLong() + radius >= totalIn) break
                }
                emitOne(nextOutPos)
                nextOutPos += step
                totalOut++
                if (outCount == 4096) {
                    sink(outBlock, outCount)
                    outCount = 0
                }
            }
        }

        private fun emitOne(pos: Double) {
            val start = ceil(pos - radius).toLong()
            val end = floor(pos + radius).toLong()
            var sumL = 0.0; var sumR = 0.0; var sumW = 0.0
            var k = start
            while (k <= end) {
                if (k in 0 until totalIn && k >= histBase) {
                    val x = (k - pos) * cutoff
                    val sinc = if (abs(x) < 1e-9) 1.0 else sin(Math.PI * x) / (Math.PI * x)
                    // نافذة Blackman على [-radius, radius]
                    val t = (k - pos) / radius
                    val win = 0.42 + 0.5 * cos(Math.PI * t) + 0.08 * cos(2 * Math.PI * t)
                    val w = sinc * win
                    val slot = (k and (histCap - 1).toLong()).toInt()
                    sumL += w * hist[2 * slot]
                    sumR += w * hist[2 * slot + 1]
                    sumW += w
                }
                k++
            }
            val inv = if (abs(sumW) > 1e-12) 1.0 / sumW else 0.0
            outBlock[2 * outCount] = (sumL * inv).toFloat()
            outBlock[2 * outCount + 1] = (sumR * inv).toFloat()
            outCount++
        }

        private fun dropHistory() {
            val keepFrom = floor(nextOutPos).toLong() - radius - 2
            if (keepFrom > histBase) histBase = min(keepFrom, totalIn)
        }
    }
}

/** نافذة Hann دورية: w[n] = 0.5 − 0.5·cos(2πn/N). */
internal fun hannPeriodic(n: Int): FloatArray {
    val w = FloatArray(n)
    for (i in 0 until n) w[i] = (0.5 - 0.5 * cos(2.0 * Math.PI * i / n)).toFloat()
    return w
}

/** انعكاس فهرس بلا تكرار نقطة الطرف (مثل reflect pad في PyTorch/NumPy). */
internal fun reflectIndex(index: Long, length: Long): Long {
    if (length <= 1L) return 0L
    val period = 2L * (length - 1L)
    var m = index % period
    if (m < 0) m += period
    if (m >= length) m = period - m
    return m
}

// ======================================================================
// WAV PCM16: قراءة/كتابة متدفقة مشتركة بين المحرك والمشغل والمسجل
// ======================================================================

internal object WavIo {

    data class Info(
        val sampleRate: Int, val channels: Int, val frames: Long,
        val dataOffset: Long, val bitsPerSample: Int
    )

    fun floatToPcm16(x: Float): Int =
        (x * 32768f).roundToInt().coerceIn(-32768, 32767)

    fun readInfo(file: File): Info {
        RandomAccessFile(file, "r").use { raf ->
            val header = ByteArray(12)
            if (raf.length() < 44) throw IOException("ملف WAV قصير جدًا: ${file.path}")
            raf.readFully(header)
            if (String(header, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(header, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) throw IOException("ليس ملف WAV: ${file.path}")
            var sampleRate = 0; var channels = 0; var bits = 0; var audioFormat = 0
            var dataOffset = -1L; var dataSize = -1L
            var pos = 12L
            val chunkHeader = ByteArray(8)
            while (pos + 8 <= raf.length()) {
                raf.seek(pos)
                raf.readFully(chunkHeader)
                val id = String(chunkHeader, 0, 4, Charsets.US_ASCII)
                val size = leInt(chunkHeader, 4).toLong() and 0xFFFFFFFFL
                when (id) {
                    "fmt " -> {
                        val fmt = ByteArray(min(size, 40L).toInt())
                        raf.readFully(fmt)
                        audioFormat = leShort(fmt, 0)
                        channels = leShort(fmt, 2)
                        sampleRate = leInt(fmt, 4)
                        bits = leShort(fmt, 14)
                        if (audioFormat == 65534 && fmt.size >= 26) {
                            // WAVE_FORMAT_EXTENSIBLE: أول بايتين من SubFormat
                            audioFormat = leShort(fmt, 24)
                        }
                    }
                    "data" -> {
                        dataOffset = pos + 8
                        dataSize = min(size, raf.length() - dataOffset)
                        break
                    }
                }
                pos += 8 + size + (size and 1L)
            }
            if (dataOffset < 0 || sampleRate <= 0 || channels <= 0) {
                throw IOException("WAV ناقص الترويسة: ${file.path}")
            }
            if (audioFormat != 1 || bits != 16) {
                throw IOException("WAV مدعوم PCM16 فقط (format=$audioFormat bits=$bits): ${file.path}")
            }
            val frames = dataSize / (2L * channels)
            return Info(sampleRate, channels, frames, dataOffset, bits)
        }
    }

    private fun leShort(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun leInt(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or ((b[off + 3].toInt() and 0xFF) shl 24)

    /** قارئ WAV PCM16 بقراءة عشوائية؛ القيم float في [-1,1]. */
    class Reader(path: String) {
        val file = File(path)
        val info: Info = readInfo(file)
        private val raf = RandomAccessFile(file, "r")
        private var byteBuf = ByteArray(8192 * 2 * 2)

        val sampleRate: Int get() = info.sampleRate
        val channels: Int get() = info.channels
        val frames: Long get() = info.frames
        val durationMs: Long get() = if (info.sampleRate > 0) info.frames * 1000L / info.sampleRate else 0L

        /**
         * قراءة count إطارًا بدءًا من startFrame إلى out interleaved
         * بقنوات الملف نفسه؛ خارج النطاق أصفار. يعيد الإطارات الحقيقية.
         */
        @Synchronized
        fun readFrames(startFrame: Long, count: Int, out: FloatArray, outOffset: Int = 0): Int {
            java.util.Arrays.fill(out, outOffset, outOffset + count * info.channels, 0f)
            val validStart = max(0L, startFrame)
            val validEnd = min(info.frames, startFrame + count)
            if (validEnd <= validStart) return 0
            val n = (validEnd - validStart).toInt()
            val bytesNeeded = n * info.channels * 2
            if (byteBuf.size < bytesNeeded) byteBuf = ByteArray(bytesNeeded)
            raf.seek(info.dataOffset + validStart * info.channels * 2L)
            raf.readFully(byteBuf, 0, bytesNeeded)
            val dst = outOffset + ((validStart - startFrame) * info.channels).toInt()
            for (i in 0 until n * info.channels) {
                out[dst + i] = leShortSigned(byteBuf, i * 2) / 32768f
            }
            return n
        }

        private fun leShortSigned(b: ByteArray, off: Int): Int =
            (b[off].toInt() and 0xFF) or (b[off + 1].toInt() shl 8)

        @Synchronized
        fun close() {
            try { raf.close() } catch (_: Exception) {}
        }
    }

    /** كاتب WAV PCM16 متدفق؛ تُرقَّع الترويسة عند الإغلاق. */
    class Writer(private val file: File, val sampleRate: Int, val channels: Int) {
        private val raf: RandomAccessFile
        private val buffer = ByteArray(65536)
        private var bufferCount = 0
        var framesWritten: Long = 0L
            private set
        private var closed = false

        init {
            file.parentFile?.mkdirs()
            raf = RandomAccessFile(file, "rw")
            raf.setLength(0)
            raf.write(ByteArray(44)) // ترويسة مؤقتة
        }

        fun writeFrames(interleaved: FloatArray, frameCount: Int, offset: Int = 0) {
            var i = 0
            val totalSamples = frameCount * channels
            while (i < totalSamples) {
                val room = (buffer.size - bufferCount) / 2
                val n = min(room, totalSamples - i)
                for (j in 0 until n) {
                    val s = floatToPcm16(interleaved[offset + i + j])
                    buffer[bufferCount++] = (s and 0xFF).toByte()
                    buffer[bufferCount++] = ((s shr 8) and 0xFF).toByte()
                }
                if (bufferCount == buffer.size) flushBuffer()
                i += n
            }
            framesWritten += frameCount
        }

        fun writeShorts(samples: ShortArray, count: Int, offset: Int = 0) {
            var i = 0
            while (i < count) {
                val room = (buffer.size - bufferCount) / 2
                val n = min(room, count - i)
                for (j in 0 until n) {
                    val s = samples[offset + i + j].toInt()
                    buffer[bufferCount++] = (s and 0xFF).toByte()
                    buffer[bufferCount++] = ((s shr 8) and 0xFF).toByte()
                }
                if (bufferCount == buffer.size) flushBuffer()
                i += n
            }
            framesWritten += count / channels
        }

        private fun flushBuffer() {
            if (bufferCount > 0) {
                raf.write(buffer, 0, bufferCount)
                bufferCount = 0
            }
        }

        fun close() {
            if (closed) return
            closed = true
            flushBuffer()
            val dataSize = framesWritten * channels * 2L
            val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            header.put("RIFF".toByteArray(Charsets.US_ASCII))
            header.putInt((36 + dataSize).toInt())
            header.put("WAVE".toByteArray(Charsets.US_ASCII))
            header.put("fmt ".toByteArray(Charsets.US_ASCII))
            header.putInt(16)
            header.putShort(1) // PCM
            header.putShort(channels.toShort())
            header.putInt(sampleRate)
            header.putInt(sampleRate * channels * 2)
            header.putShort((channels * 2).toShort())
            header.putShort(16)
            header.put("data".toByteArray(Charsets.US_ASCII))
            header.putInt(dataSize.toInt())
            raf.seek(0)
            raf.write(header.array())
            raf.close()
        }
    }
}
