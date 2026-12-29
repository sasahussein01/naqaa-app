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
    val peaksCount: Int = 240,
    val choice: ModelChoice = ModelChoice.AUTO
)

data class SeparationResult(
    val vocalsPath: String,
    val musicPath: String,
    val durationMs: Long,
    val peaksVocals: List<Double>,
    val peaksMusic: List<Double>,
    /** "voc_ft" أو "9703" */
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
 * ‏256 إطارًا بقفزة 192 → تجميع موزون → iSTFT للصوت → بوابة طيفية
 * ‏8192 على مسار الموسيقى → iSTFT للموسيقى → ملف float مؤقت لمسار
 * الموسيقى فقط → كتابة vocals.wav وmusic.wav ‏PCM16 مع تطبيع ذروة
 * مشترك إن تجاوزت 1.0. لا يُحتفظ بطيف أو موجة الأغنية كاملة في الذاكرة
 * (أغنية 10 دقائق: ملفات مؤقتة على القرص، وعشرات الميغابايت RAM عدا ORT).
 *
 * الوضع التلقائي: يبدأ بـVoc_FT، يقيس زمن ثاني chunk (بعد إحماء)،
 * فإن تنبأ بزمن كلي > 480 ثانية أو كانت الذاكرة المتاحة < 2.2GB
 * أعاد البدء بنموذج 9703 السريع. المستخدم لا يختار.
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
        val vocalsFile = File(outDir, "vocals.wav")
        val musicFile = File(outDir, "music.wav")
        try {
            // 1) فك الترميز إلى ستيريو 44100 PCM16 في ملف مؤقت
            val frames = decodeToPcm16(input, mixTemp) { frac ->
                onProgress(SeparationProgress("decode", 0.05 * frac, null))
            }
            if (frames <= 0L) throw IOException("لم يُفك أي صوت من الملف")
            checkCancelled()

            // 2) اختيار النموذج والفصل المتدفق
            val vocFt = ModelSpec.VOC_FT.copy(path = config.modelVocFtPath)
            val fast = ModelSpec.FAST_9703.copy(path = config.modelFastPath)
            val outcome = runWithAutoFallback(vocFt, fast, config.choice, mixTemp, frames, musicTemp, onProgress)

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
                modelUsed = outcome.spec.id,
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
        }
    }

    private fun checkCancelled() {
        if (cancelled) throw SeparationCancelledException()
    }

    // ------------------------------------------------------------------
    // اختيار النموذج / الرجوع التلقائي
    // ------------------------------------------------------------------

    private data class ModelSpec(
        val id: String, val path: String, val nFft: Int, val dimF: Int, val gateC: Float
    ) {
        companion object {
            val VOC_FT = ModelSpec("voc_ft", "", nFft = 6144, dimF = 3072, gateC = 0.08f)
            val FAST_9703 = ModelSpec("9703", "", nFft = 4096, dimF = 2048, gateC = 0.25f)
        }
    }

    private class RunOutcome(val spec: ModelSpec, val peak: Float)
    private class RestartWithFast : Exception()

    private fun runWithAutoFallback(
        vocFt: ModelSpec, fast: ModelSpec, choice: ModelChoice,
        mixTemp: File, frames: Long, musicTemp: File,
        onProgress: (SeparationProgress) -> Unit
    ): RunOutcome {
        val vocExists = File(vocFt.path).isFile
        val fastExists = File(fast.path).isFile
        require(vocExists || fastExists) { "لا يوجد أي نموذج فصل في المسارات المعطاة" }

        val startFast = when (choice) {
            ModelChoice.FAST_9703 -> true
            ModelChoice.VOC_FT -> false
            ModelChoice.AUTO -> !vocExists ||
                (fastExists && availableMemoryBytes() < MIN_MEMORY_FOR_VOC_FT)
        }
        if (startFast) {
            if (!fastExists) throw IOException("نموذج 9703 غير موجود: ${fast.path}")
            return runModel(fast, mixTemp, frames, musicTemp, onProgress, allowFallback = false)
        }
        if (!vocExists) throw IOException("نموذج Voc_FT غير موجود: ${vocFt.path}")
        return try {
            runModel(
                vocFt, mixTemp, frames, musicTemp, onProgress,
                allowFallback = choice == ModelChoice.AUTO && fastExists
            )
        } catch (r: RestartWithFast) {
            onProgress(SeparationProgress("fallback", 0.05, null))
            runModel(fast, mixTemp, frames, musicTemp, onProgress, allowFallback = false)
        }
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
    // تشغيل نموذج واحد: chunks + استدلال + خط بوابة متدفق
    // ------------------------------------------------------------------

    private fun runModel(
        spec: ModelSpec, mixTemp: File, frames: Long, musicTemp: File,
        onProgress: (SeparationProgress) -> Unit, allowFallback: Boolean
    ): RunOutcome {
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
        val musicOut = BufferedOutputStream(FileOutputStream(musicTemp), 1 shl 16)
        try {
            session = env.createSession(spec.path, options)
            val inputName = session.inputNames.firstOrNull()
                ?: throw IOException("النموذج بلا مداخل: ${spec.path}")
            val shape = longArrayOf(1L, 4L, spec.dimF.toLong(), DIM_T.toLong())
            val inputBuffer = ByteBuffer
                .allocateDirect(4 * spec.dimF * DIM_T * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer()

            val pipeline = Pipeline(spec, Pcm16StereoFile(mixTemp, frames), frames, musicOut)
            var chunkTimeSum = 0.0
            var chunkTimeCount = 0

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
                pipeline.emitVocalFramesUpTo(nextStart)
                val chunkSec = (System.nanoTime() - chunkT0) / 1e9

                // قرار الرجوع: بعد ثاني chunk (الأول إحماء)
                if (allowFallback && index == 1 && starts.size > 2) {
                    val predicted = chunkSec * starts.size * 1.15
                    if (predicted > MAX_PREDICTED_SECONDS ||
                        availableMemoryBytes() < MIN_MEMORY_FOR_VOC_FT
                    ) {
                        throw RestartWithFast()
                    }
                }
                if (index >= 1) { chunkTimeSum += chunkSec; chunkTimeCount++ }
                val avg = if (chunkTimeCount > 0) chunkTimeSum / chunkTimeCount else chunkSec
                val eta = avg * (starts.size - index - 1) * 1.15
                onProgress(
                    SeparationProgress(
                        "separate",
                        0.05 + 0.85 * (index + 1).toDouble() / starts.size,
                        eta
                    )
                )
            }
            pipeline.finish()
            musicOut.flush()
            return RunOutcome(spec, max(pipeline.peakMusic, pipeline.peakVocals))
        } finally {
            try { musicOut.close() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            try { options.close() } catch (_: Exception) {}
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
    }

    // ==================================================================
    // خط المعالجة المتدفق: تجميع طيف الصوت ← iSTFT ← بوابة ← iSTFT
    // ==================================================================

    private inner class Pipeline(
        private val spec: ModelSpec,
        private val mix: Pcm16StereoFile,
        private val totalSamples: Long,
        private val musicFloatOut: BufferedOutputStream
    ) {
        private val nFft = spec.nFft
        private val dimF = spec.dimF
        private val totalFrames = (1L + totalSamples / HOP).toInt()
        private val window = hannPeriodic(nFft)
        private val gateWindow = hannPeriodic(GATE_N_FFT)
        private val fftModel = Fft(nFft)
        private val fftGate = Fft(GATE_N_FFT)
        private val re = FloatArray(GATE_N_FFT)
        private val im = FloatArray(GATE_N_FFT)
        private val timeL = FloatArray(GATE_N_FFT)
        private val timeR = FloatArray(GATE_N_FFT)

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
        private var nextVocalFrameToEmit = 0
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

        private val vocalOla = OlaRing(1 shl 18)
        private val musicOla = OlaRing(1 shl 18)
        private var vocalFinalizedExclusive = Long.MIN_VALUE / 4
        private var musicFinalizedExclusive = Long.MIN_VALUE / 4
        private var nextGateFrame = 0
        private var nextEmitSample = 0L

        private val gateMixL = FloatArray(GATE_N_FFT)
        private val gateMixR = FloatArray(GATE_N_FFT)
        private val gateBytes = ByteArray(GATE_N_FFT * 4)
        private val gateVRe = FloatArray(2 * (GATE_N_FFT / 2 + 1))
        private val gateVIm = FloatArray(2 * (GATE_N_FFT / 2 + 1))

        private val emitBlock = FloatArray(8192 * 2)
        private val emitBytes = ByteBuffer.allocate(8192 * 2 * 4).order(ByteOrder.LITTLE_ENDIAN)
        private val mixBlock = FloatArray(8192 * 2)

        var peakMusic = 0f
            private set
        var peakVocals = 0f
            private set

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

        /** إضافة مخرج chunk (طيف الصوت) إلى المجمّع بالوزن الجيبي. */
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
         * إصدار إطارات طيف الصوت المكتملة (< frameExclusive):
         * قسمة على مجموع الأوزان، الحزمة المحذوفة صفر، iSTFT تراكب-جمع،
         * ثم تشغيل البوابة وإصدار عينات الموسيقى كلما اكتملت.
         */
        fun emitVocalFramesUpTo(frameExclusive: Int) {
            val limit = min(frameExclusive, totalFrames)
            while (nextVocalFrameToEmit < limit) {
                checkCancelled()
                val frame = nextVocalFrameToEmit
                val slot = (accHeadSlot + (frame - accBaseFrame)) % accCap
                val denom = max(accWeights[slot], 1e-6f)
                val slotBase = slot * 4 * dimF
                for (ch in 0 until 2) {
                    java.util.Arrays.fill(re, 0, nFft, 0f)
                    java.util.Arrays.fill(im, 0, nFft, 0f)
                    val reSrc = slotBase + (ch * 2) * dimF
                    val imSrc = slotBase + (ch * 2 + 1) * dimF
                    for (f in 0 until dimF) {
                        re[f] = acc[reSrc + f] / denom
                        im[f] = acc[imSrc + f] / denom
                    }
                    // الحزمة الأخيرة (nFft/2) صفر؛ تناظر هرميتي للباقي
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
                nextVocalFrameToEmit++

                vocalOla.addFrame(frame.toLong() * HOP - nFft / 2, timeL, timeR, window, nFft)
                vocalFinalizedExclusive = (frame + 1).toLong() * HOP - nFft / 2
                processGateAvailable(flush = false)
                emitMusicAvailable(flush = false)
            }
        }

        fun finish() {
            emitVocalFramesUpTo(totalFrames)
            vocalFinalizedExclusive = totalSamples
            processGateAvailable(flush = true)
            musicFinalizedExclusive = totalSamples
            emitMusicAvailable(flush = true)
        }

        // ---------------- البوابة الطيفية على مسار الموسيقى ----------------
        // A = mix − V؛ ‏g = |SA|/(|SA| + c·|SV| + 1e-12)؛ ‏SA' = g·SA؛
        // iSTFT إلى A'، وأخيرًا V' = mix − A' عند الإصدار.

        private fun processGateAvailable(flush: Boolean) {
            while (nextGateFrame < totalFrames) {
                val a = nextGateFrame.toLong() * HOP - GATE_N_FFT / 2
                val b = a + GATE_N_FFT
                if (!flush) {
                    val maxMapped = when {
                        a < 0 -> max(b - 1, -a)
                        b > totalSamples -> totalSamples - 1
                        else -> b - 1
                    }
                    if (vocalFinalizedExclusive <= maxMapped) break
                }
                checkCancelled()
                processGateFrame(nextGateFrame)
                nextGateFrame++
                musicFinalizedExclusive = nextGateFrame.toLong() * HOP - GATE_N_FFT / 2
                emitMusicAvailable(flush = false)
                val nextA = nextGateFrame.toLong() * HOP - GATE_N_FFT / 2
                vocalOla.dropBefore(max(0L, nextA))
            }
        }

        private fun processGateFrame(g: Int) {
            val a = g.toLong() * HOP - GATE_N_FFT / 2
            mix.readSegment(a, GATE_N_FFT, gateMixL, gateMixR, gateBytes)
            val bins = GATE_N_FFT / 2 + 1
            for (ch in 0 until 2) {
                // طيف الصوت V (انعكاس عند الحواف كما في STFT مركزي)
                for (i in 0 until GATE_N_FFT) {
                    val mapped = reflectIndex(a + i, totalSamples)
                    re[i] = vocalOla.sample(mapped, ch) * gateWindow[i]
                    im[i] = 0f
                }
                fftGate.forward(re, im, 0)
                System.arraycopy(re, 0, gateVRe, ch * bins, bins)
                System.arraycopy(im, 0, gateVIm, ch * bins, bins)
                // طيف الموسيقى A = mix − V
                val mixSeg = if (ch == 0) gateMixL else gateMixR
                for (i in 0 until GATE_N_FFT) {
                    val mapped = reflectIndex(a + i, totalSamples)
                    val v = vocalOla.sample(mapped, ch)
                    re[i] = (mixSeg[i] - v) * gateWindow[i]
                    im[i] = 0f
                }
                fftGate.forward(re, im, 0)
                // تطبيق البوابة على SA
                val c = spec.gateC
                for (f in 0 until bins) {
                    val aRe = re[f]; val aIm = im[f]
                    val vRe = gateVRe[ch * bins + f]; val vIm = gateVIm[ch * bins + f]
                    val magA = sqrt(aRe * aRe + aIm * aIm)
                    val magV = sqrt(vRe * vRe + vIm * vIm)
                    val gain = magA / (magA + c * magV + 1e-12f)
                    re[f] = aRe * gain
                    im[f] = aIm * gain
                }
                for (f in 1 until GATE_N_FFT / 2) {
                    re[GATE_N_FFT - f] = re[f]
                    im[GATE_N_FFT - f] = -im[f]
                }
                fftGate.inverse(re, im, 0)
                System.arraycopy(re, 0, if (ch == 0) timeL else timeR, 0, GATE_N_FFT)
            }
            musicOla.addFrame(a, timeL, timeR, gateWindow, GATE_N_FFT)
        }

        /** إصدار عينات A' المكتملة إلى ملف float المؤقت وتتبع الذروة. */
        private fun emitMusicAvailable(flush: Boolean) {
            val limit = if (flush) totalSamples else min(totalSamples, musicFinalizedExclusive)
            while (nextEmitSample < limit) {
                val count = min(8192L, limit - nextEmitSample).toInt()
                mix.readBlock(nextEmitSample, count, mixBlock)
                for (i in 0 until count) {
                    val s = nextEmitSample + i
                    val aL = musicOla.sample(s, 0)
                    val aR = musicOla.sample(s, 1)
                    val vL = mixBlock[2 * i] - aL
                    val vR = mixBlock[2 * i + 1] - aR
                    peakMusic = max(peakMusic, max(abs(aL), abs(aR)))
                    peakVocals = max(peakVocals, max(abs(vL), abs(vR)))
                    emitBlock[2 * i] = aL
                    emitBlock[2 * i + 1] = aR
                }
                emitBytes.clear()
                emitBytes.asFloatBuffer().put(emitBlock, 0, count * 2)
                musicFloatOut.write(emitBytes.array(), 0, count * 2 * 4)
                nextEmitSample += count
                musicOla.dropBefore(nextEmitSample)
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

    private fun decodeToPcm16(input: File, mixTemp: File, onProgress: (Double) -> Unit): Long {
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
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else -1L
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
                        if (sampleSize > inBuf.capacity()) {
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
                            decodePcmBlock(outBuf, pcmEncoding, channels, stereoBlock) { buf, n ->
                                resampler?.push(buf, n)
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (durationUs > 0 && info.presentationTimeUs > 0) {
                            onProgress(min(1.0, info.presentationTimeUs.toDouble() / durationUs))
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
