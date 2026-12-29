package com.naqaa.app.engine

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.view.Surface
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CancellationException
import kotlin.math.max
import kotlin.math.min

/**
 * تصدير فيديو جديد بنفس الصورة والصوت المختار (موسيقى/صوت/مزيج).
 *
 * الخطوات:
 * 1) مزج مسارَي الفصل بـgains المطلوبة إلى WAV مؤقت، ثم ترميز AAC ‏(M4A مؤقت).
 * 2) دمج (mux) في MP4 عبر MediaMuxer مع تشابك زمني بين الصوت والصورة:
 *    - نسخ مباشر لمسار الفيديو دون إعادة ترميز (الصورة مطابقة تمامًا وسرعة
 *      عالية) عندما يكون الترميز AVC/HEVC ولا يوجد قصّ.
 *    - إعادة ترميز AVC عبر MediaCodec ‏(فك ترميز → سطح OpenGL → ترميز)
 *      عند القصّ (دقة إطار) أو لترميزات لا يقبلها muxer الـMP4 مباشرة
 *      (مثل VP9/MPEG-4/WMV)، مع سقف 1920px للبعد الأطول.
 *
 * التقدم عبر onProgress(stage, fraction): ‏"videoAudio" ثم "videoMux".
 * الإلغاء تعاوني عبر isCancelled ويحذف المخرجات الجزئية.
 */
object VideoExport {

    class CancelledException : Exception("أُلغي تصدير الفيديو")

    private const val MAX_LONG_EDGE = 1920

    fun export(
        sourceVideoPath: String,
        vocalsPath: String,
        musicPath: String,
        vocalGain: Float,
        musicGain: Float,
        outPath: String,
        trimStartMs: Long = 0L,
        trimEndMs: Long = -1L,
        tempDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (String, Double) -> Unit = { _, _ -> }
    ): Map<String, Any> {
        val source = File(sourceVideoPath)
        require(source.isFile) { "ملف الفيديو الأصلي غير موجود" }
        require(File(vocalsPath).isFile && File(musicPath).isFile) {
            "مسارا الفصل غير موجودين"
        }
        tempDir.mkdirs()
        val stamp = System.nanoTime()
        val mixWav = File(tempDir, "naqaa_video_mix_$stamp.wav")
        val aacTemp = File(tempDir, "naqaa_video_audio_$stamp.m4a")
        val outFile = File(outPath)
        outFile.parentFile?.mkdirs()
        try {
            checkCancelled(isCancelled)
            onProgress("videoAudio", 0.02)
            KaraokeRecorder.exportMix(
                vocalsPath, musicPath, mixWav.absolutePath, vocalGain, musicGain
            )
            checkCancelled(isCancelled)
            try {
                Mp3Export.exportWavToM4a(
                    mixWav.absolutePath, aacTemp.absolutePath, 192_000,
                    onProgress = { frac -> onProgress("videoAudio", 0.02 + 0.23 * frac) },
                    isCancelled = isCancelled
                )
            } catch (e: CancellationException) {
                throw CancelledException()
            }
            checkCancelled(isCancelled)
            val info = remux(
                source, aacTemp, outFile, trimStartMs, trimEndMs, isCancelled
            ) { frac -> onProgress("videoMux", 0.25 + 0.75 * frac) }
            onProgress("videoMux", 1.0)
            return info + mapOf("path" to outFile.absolutePath)
        } catch (e: Exception) {
            outFile.delete() // لا نترك فيديو نصف مكتوب
            throw e
        } finally {
            mixWav.delete()
            aacTemp.delete()
        }
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancelledException()
    }

    // ------------------------------------------------------------------
    // الدمج: نسخ أو إعادة ترميز + صوت AAC متشابك زمنيًا
    // ------------------------------------------------------------------

    private fun remux(
        source: File,
        aacTemp: File,
        outFile: File,
        trimStartMs: Long,
        trimEndMs: Long,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit
    ): Map<String, Any> {
        var copyAttempted = false
        return try {
            remuxOnce(
                source, aacTemp, outFile, trimStartMs, trimEndMs,
                forceTranscode = false, isCancelled, onProgress
            ) { copyAttempted = true }
        } catch (e: CancelledException) {
            throw e
        } catch (e: Exception) {
            // نسخ المسار قد يرفضه muxer الجهاز لبعض الترميزات/الحاويات:
            // البديل الحقيقي إعادة الترميز بدل فشل التصدير كله.
            if (isCancelled()) throw CancelledException()
            if (!copyAttempted) throw e
            outFile.delete()
            remuxOnce(
                source, aacTemp, outFile, trimStartMs, trimEndMs,
                forceTranscode = true, isCancelled, onProgress
            )
        }
    }

    private fun remuxOnce(
        source: File,
        aacTemp: File,
        outFile: File,
        trimStartMs: Long,
        trimEndMs: Long,
        forceTranscode: Boolean,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit,
        onCopyAttempted: () -> Unit = {}
    ): Map<String, Any> {
        val videoExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var audio: PendingAudio? = null
        try {
            videoExtractor.setDataSource(source.absolutePath)
            var videoTrack = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val f = videoExtractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    videoFormat = f
                    break
                }
            }
            val format = videoFormat
                ?: throw IOException("لا يوجد مسار فيديو في الملف الأصلي")
            videoExtractor.selectTrack(videoTrack)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: ""
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                format.getInteger(MediaFormat.KEY_ROTATION)
            } else 0
            val sourceDurationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else 0L
            val trimStartUs = trimStartMs.coerceAtLeast(0L) * 1000L
            val trimEndUs = if (trimEndMs > 0) trimEndMs * 1000L else -1L
            val outDurationUs = when {
                trimEndUs > trimStartUs -> trimEndUs - trimStartUs
                sourceDurationUs > trimStartUs -> sourceDurationUs - trimStartUs
                else -> 0L
            }

            val canCopy = !forceTranscode &&
                (mime == MediaFormat.MIMETYPE_VIDEO_AVC ||
                mime == MediaFormat.MIMETYPE_VIDEO_HEVC) &&
                format.containsKey("csd-0") &&
                trimStartUs == 0L && trimEndUs < 0L

            muxer = MediaMuxer(
                outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            )
            if (rotation in intArrayOf(0, 90, 180, 270)) {
                muxer.setOrientationHint(rotation)
            }
            audio = PendingAudio(aacTemp)

            if (canCopy) onCopyAttempted()
            return if (canCopy) {
                val muxVideoTrack = muxer.addTrack(format)
                val muxAudioTrack = muxer.addTrack(audio.format)
                muxer.start()
                muxerStarted = true
                copyVideoSamples(
                    videoExtractor, format, muxer, muxVideoTrack,
                    audio, muxAudioTrack, outDurationUs, isCancelled, onProgress
                )
                audio.writeAll(muxer, muxAudioTrack)
                mapOf(
                    "transcoded" to false,
                    "width" to intOrZero(format, MediaFormat.KEY_WIDTH),
                    "height" to intOrZero(format, MediaFormat.KEY_HEIGHT),
                    "durationMs" to outDurationUs / 1000L
                )
            } else {
                val result = transcodeVideo(
                    videoExtractor, format, mime, muxer, audio,
                    trimStartUs, trimEndUs, outDurationUs, isCancelled, onProgress
                ) { muxerStarted = true }
                result + mapOf("transcoded" to true)
            }
        } finally {
            audio?.release()
            try { videoExtractor.release() } catch (_: Exception) {}
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop() } catch (_: Exception) {}
                }
                try { muxer.release() } catch (_: Exception) {}
            }
        }
    }

    private fun intOrZero(format: MediaFormat, key: String): Int =
        if (format.containsKey(key)) format.getInteger(key) else 0

    /** نسخ عينات الفيديو المضغوطة كما هي (دون أي تغيير في الصورة). */
    private fun copyVideoSamples(
        extractor: MediaExtractor,
        format: MediaFormat,
        muxer: MediaMuxer,
        muxVideoTrack: Int,
        audio: PendingAudio,
        muxAudioTrack: Int,
        durationUs: Long,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit
    ) {
        var buffer = ByteBuffer.allocateDirect(
            max(1 shl 20, intOrZero(format, MediaFormat.KEY_MAX_INPUT_SIZE))
        )
        val info = MediaCodec.BufferInfo()
        var samples = 0L
        while (true) {
            checkCancelled(isCancelled)
            val sampleSize = extractor.sampleSize
            if (sampleSize < 0) break
            if (sampleSize > buffer.capacity()) {
                buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
            }
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
            info.set(
                0, size, ptsUs,
                if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
            )
            buffer.position(0)
            buffer.limit(size)
            audio.writeUpTo(muxer, muxAudioTrack, ptsUs)
            muxer.writeSampleData(muxVideoTrack, buffer, info)
            samples++
            if (durationUs > 0) {
                onProgress(min(1.0, ptsUs.toDouble() / durationUs))
            }
            if (!extractor.advance()) break
        }
        if (samples == 0L) throw IOException("تعذر قراءة أي إطار من الفيديو الأصلي")
        onProgress(1.0)
    }

    /**
     * عينات AAC جاهزة للكتابة المتشابكة: تُقرأ عينة مقدمًا وتُكتب
     * عندما يصل زمن الفيديو إليها، فلا تتكدس كل العينات في muxer.
     */
    private class PendingAudio(aacFile: File) {
        private val extractor = MediaExtractor()
        val format: MediaFormat
        private var buffer: ByteBuffer = ByteBuffer.allocateDirect(64 * 1024)
        private val info = MediaCodec.BufferInfo()
        private var hasPending = false

        init {
            extractor.setDataSource(aacFile.absolutePath)
            var track = -1
            var found: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    track = i
                    found = f
                    break
                }
            }
            format = found ?: throw IOException("تعذر تجهيز صوت الفيديو")
            extractor.selectTrack(track)
            prime()
        }

        private fun prime() {
            val sampleSize = extractor.sampleSize
            if (sampleSize < 0) {
                hasPending = false
                return
            }
            if (sampleSize > buffer.capacity()) {
                buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
            }
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) {
                hasPending = false
                return
            }
            info.set(
                0, size, extractor.sampleTime.coerceAtLeast(0L),
                if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else 0
            )
            hasPending = true
        }

        fun writeUpTo(muxer: MediaMuxer, track: Int, ptsUs: Long) {
            while (hasPending && info.presentationTimeUs <= ptsUs) {
                buffer.position(0)
                buffer.limit(info.size)
                muxer.writeSampleData(track, buffer, info)
                if (!extractor.advance()) {
                    hasPending = false
                    break
                }
                prime()
            }
        }

        fun writeAll(muxer: MediaMuxer, track: Int) =
            writeUpTo(muxer, track, Long.MAX_VALUE)

        fun release() {
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------
    // إعادة الترميز: فك ترميز → OpenGL → ترميز AVC (للقصّ/الصيغ الأخرى)
    // ------------------------------------------------------------------

    private fun transcodeVideo(
        extractor: MediaExtractor,
        format: MediaFormat,
        mime: String,
        muxer: MediaMuxer,
        audio: PendingAudio,
        trimStartUs: Long,
        trimEndUs: Long,
        outDurationUs: Long,
        isCancelled: () -> Boolean,
        onProgress: (Double) -> Unit,
        onMuxerStarted: () -> Unit
    ): Map<String, Any> {
        val srcWidth = intOrZero(format, MediaFormat.KEY_WIDTH)
        val srcHeight = intOrZero(format, MediaFormat.KEY_HEIGHT)
        require(srcWidth > 0 && srcHeight > 0) { "أبعاد الفيديو غير معروفة" }
        val scale = min(1.0, MAX_LONG_EDGE.toDouble() / max(srcWidth, srcHeight))
        val outWidth = ((srcWidth * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val outHeight = ((srcHeight * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val fps = intOrZero(format, MediaFormat.KEY_FRAME_RATE).let {
            if (it in 1..60) it else 30
        }
        val srcBitrate = intOrZero(format, MediaFormat.KEY_BIT_RATE)
        val bitrate = when {
            srcBitrate > 0 -> (srcBitrate * scale * scale).toInt()
            else -> (outWidth.toLong() * outHeight * fps * 15 / 100).toInt()
        }.coerceIn(800_000, 16_000_000)

        if (trimStartUs > 0) {
            extractor.seekTo(trimStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        }

        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var gl: GlBridge? = null
        var muxVideoTrack = -1
        var muxAudioTrack = -1
        var muxerStarted = false
        var framesWritten = 0L
        try {
            val encoderFormat = MediaFormat.createVideoFormat(
                MediaFormat.MIMETYPE_VIDEO_AVC, outWidth, outHeight
            ).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
                )
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val encoderSurface = encoder.createInputSurface()
            encoder.start()

            gl = GlBridge(encoderSurface, outWidth, outHeight)
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, gl.decoderSurface, null, 0)
            decoder.start()

            val decoderInfo = MediaCodec.BufferInfo()
            val encoderInfo = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderDone = false
            var encoderDone = false
            var lastPtsUs = -1L
            var stallRounds = 0

            // تفريغ مخرجات المرمّز إلى muxer؛ يرجع true عند EOS
            fun drainEncoder(endOfStream: Boolean): Boolean {
                while (true) {
                    val index = encoder.dequeueOutputBuffer(encoderInfo, 10_000)
                    when {
                        index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (muxerStarted) throw IOException("تغيرت صيغة الفيديو مرتين")
                            muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                            muxAudioTrack = muxer.addTrack(audio.format)
                            muxer.start()
                            muxerStarted = true
                            onMuxerStarted()
                        }
                        index >= 0 -> {
                            val buf = encoder.getOutputBuffer(index)
                            val isConfig = (encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (buf != null && encoderInfo.size > 0 && !isConfig) {
                                if (!muxerStarted) {
                                    throw IOException("بيانات فيديو قبل بدء الدمج")
                                }
                                buf.position(encoderInfo.offset)
                                buf.limit(encoderInfo.offset + encoderInfo.size)
                                audio.writeUpTo(
                                    muxer, muxAudioTrack, encoderInfo.presentationTimeUs
                                )
                                muxer.writeSampleData(muxVideoTrack, buf, encoderInfo)
                                framesWritten++
                            }
                            val eos = (encoderInfo.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            encoder.releaseOutputBuffer(index, false)
                            if (eos) return true
                            if (!endOfStream) return false
                        }
                        else -> return false
                    }
                }
            }

            while (!encoderDone) {
                checkCancelled(isCancelled)
                var progressed = false

                if (!inputDone) {
                    val inIndex = decoder.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        progressed = true
                        val inBuf = decoder.getInputBuffer(inIndex)
                            ?: throw IOException("لا مخزن إدخال لفك ترميز الفيديو")
                        inBuf.clear()
                        val sampleTime = extractor.sampleTime
                        val sampleSize = extractor.sampleSize
                        if (sampleSize < 0 ||
                            (trimEndUs > 0 && sampleTime > trimEndUs)
                        ) {
                            decoder.queueInputBuffer(
                                inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            if (sampleSize > inBuf.capacity()) {
                                throw IOException("إطار فيديو أكبر من مخزن فك الترميز")
                            }
                            val size = extractor.readSampleData(inBuf, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(
                                    inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                inputDone = true
                            } else {
                                decoder.queueInputBuffer(
                                    inIndex, 0, size, sampleTime.coerceAtLeast(0L), 0
                                )
                                extractor.advance()
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    val outIndex = decoder.dequeueOutputBuffer(decoderInfo, 10_000)
                    if (outIndex >= 0) {
                        progressed = true
                        val ptsUs = decoderInfo.presentationTimeUs
                        val eos = (decoderInfo.flags and
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val pastEnd = trimEndUs > 0 && ptsUs > trimEndUs
                        if (decoderInfo.size > 0 && ptsUs >= trimStartUs && !pastEnd) {
                            decoder.releaseOutputBuffer(outIndex, true)
                            gl.drawFrame()
                            var outPtsUs = ptsUs - trimStartUs
                            if (outPtsUs <= lastPtsUs) outPtsUs = lastPtsUs + 1000L
                            lastPtsUs = outPtsUs
                            gl.setPresentationTime(outPtsUs * 1000L)
                            gl.swapBuffers()
                            if (outDurationUs > 0) {
                                onProgress(min(1.0, outPtsUs.toDouble() / outDurationUs))
                            }
                        } else {
                            decoder.releaseOutputBuffer(outIndex, false)
                        }
                        if (eos || pastEnd) {
                            decoderDone = true
                            encoder.signalEndOfInputStream()
                        }
                    }
                }

                if (drainEncoder(decoderDone)) {
                    encoderDone = true
                    progressed = true
                }
                if (progressed) {
                    stallRounds = 0
                } else if (++stallRounds > 3000) {
                    throw IOException("توقف تحويل الفيديو — جرّب ملفًا آخر")
                }
            }

            if (!muxerStarted || framesWritten == 0L) {
                throw IOException("تعذر تحويل الفيديو على هذا الجهاز")
            }
            audio.writeAll(muxer, muxAudioTrack)
            onProgress(1.0)
            return mapOf(
                "width" to outWidth,
                "height" to outHeight,
                "durationMs" to outDurationUs / 1000L
            )
        } finally {
            try { decoder?.stop() } catch (_: Exception) {}
            try { decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop() } catch (_: Exception) {}
            try { encoder?.release() } catch (_: Exception) {}
            gl?.release()
        }
    }

    /**
     * جسر OpenGL: سطح فك الترميز (SurfaceTexture) يُرسم على سطح إدخال
     * المرمّز. النمط القياسي من أمثلة Android ‏(Grafika).
     */
    private class GlBridge(
        encoderSurface: Surface,
        private val width: Int,
        private val height: Int
    ) {
        private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        private var textureId = 0
        private var program = 0
        private var positionHandle = 0
        private var texCoordHandle = 0
        private var mvpHandle = 0
        private var texMatrixHandle = 0
        private val surfaceTexture: SurfaceTexture
        val decoderSurface: Surface
        private val texMatrix = FloatArray(16)
        private val frameLock = Object()
        @Volatile private var frameAvailable = false

        init {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "EGL غير متاح" }
            val version = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, version, 0, version, 1)) {
                "تعذر تهيئة EGL"
            }
            val attribList = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(
                EGL14.eglChooseConfig(
                    eglDisplay, attribList, 0, configs, 0, 1, numConfigs, 0
                ) && numConfigs[0] > 0
            ) { "لا إعداد EGL مناسب" }
            val contextAttribs = intArrayOf(
                EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE
            )
            eglContext = EGL14.eglCreateContext(
                eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, contextAttribs, 0
            )
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "تعذر إنشاء سياق EGL" }
            val surfaceAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(
                eglDisplay, configs[0], encoderSurface, surfaceAttribs, 0
            )
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "تعذر إنشاء سطح EGL" }
            check(
                EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
            ) { "تعذر تفعيل سياق EGL" }

            textureId = createExternalTexture()
            surfaceTexture = SurfaceTexture(textureId)
            surfaceTexture.setOnFrameAvailableListener {
                synchronized(frameLock) {
                    frameAvailable = true
                    frameLock.notifyAll()
                }
            }
            decoderSurface = Surface(surfaceTexture)
            program = createProgram()
            positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
            texCoordHandle = GLES20.glGetAttribLocation(program, "aTextureCoord")
            mvpHandle = GLES20.glGetUniformLocation(program, "uMVPMatrix")
            texMatrixHandle = GLES20.glGetUniformLocation(program, "uSTMatrix")
        }

        private fun createExternalTexture(): Int {
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textures[0])
            GLES20.glTexParameterf(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR.toFloat()
            )
            GLES20.glTexParameterf(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR.toFloat()
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE
            )
            GLES20.glTexParameteri(
                GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE
            )
            return textures[0]
        }

        private fun loadShader(type: Int, source: String): Int {
            val shader = GLES20.glCreateShader(type)
            GLES20.glShaderSource(shader, source)
            GLES20.glCompileShader(shader)
            val status = IntArray(1)
            GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
            check(status[0] != 0) { "تعذر تجميع shader للفيديو" }
            return shader
        }

        private fun createProgram(): Int {
            val vertex = """
                uniform mat4 uMVPMatrix;
                uniform mat4 uSTMatrix;
                attribute vec4 aPosition;
                attribute vec4 aTextureCoord;
                varying vec2 vTextureCoord;
                void main() {
                    gl_Position = uMVPMatrix * aPosition;
                    vTextureCoord = (uSTMatrix * aTextureCoord).xy;
                }
            """.trimIndent()
            val fragment = """
                #extension GL_OES_EGL_image_external : require
                precision mediump float;
                varying vec2 vTextureCoord;
                uniform samplerExternalOES sTexture;
                void main() {
                    gl_FragColor = texture2D(sTexture, vTextureCoord);
                }
            """.trimIndent()
            val prog = GLES20.glCreateProgram()
            GLES20.glAttachShader(prog, loadShader(GLES20.GL_VERTEX_SHADER, vertex))
            GLES20.glAttachShader(prog, loadShader(GLES20.GL_FRAGMENT_SHADER, fragment))
            GLES20.glLinkProgram(prog)
            val status = IntArray(1)
            GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
            check(status[0] != 0) { "تعذر ربط برنامج رسم الفيديو" }
            return prog
        }

        /** انتظار إطار فك الترميز ثم رسمه على سطح المرمّز. */
        fun drawFrame() {
            synchronized(frameLock) {
                var waited = 0
                while (!frameAvailable && waited < 500) {
                    frameLock.wait(10)
                    waited++
                }
                frameAvailable = false
            }
            surfaceTexture.updateTexImage()
            surfaceTexture.getTransformMatrix(texMatrix)

            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)

            val identity = floatArrayOf(
                1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f,
                0f, 0f, 1f, 0f, 0f, 0f, 0f, 1f
            )
            GLES20.glUniformMatrix4fv(mvpHandle, 1, false, identity, 0)
            GLES20.glUniformMatrix4fv(texMatrixHandle, 1, false, texMatrix, 0)

            val vertices = floatArrayOf(
                -1f, -1f, 0f, 0f,
                1f, -1f, 1f, 0f,
                -1f, 1f, 0f, 1f,
                1f, 1f, 1f, 1f
            )
            val vertexBuffer = ByteBuffer
                .allocateDirect(vertices.size * 4)
                .order(java.nio.ByteOrder.nativeOrder())
                .asFloatBuffer()
                .put(vertices)
            vertexBuffer.position(0)
            GLES20.glEnableVertexAttribArray(positionHandle)
            GLES20.glVertexAttribPointer(
                positionHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer
            )
            vertexBuffer.position(2)
            GLES20.glEnableVertexAttribArray(texCoordHandle)
            GLES20.glVertexAttribPointer(
                texCoordHandle, 2, GLES20.GL_FLOAT, false, 16, vertexBuffer
            )
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(positionHandle)
            GLES20.glDisableVertexAttribArray(texCoordHandle)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        }

        fun setPresentationTime(nanos: Long) {
            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, nanos)
        }

        fun swapBuffers() {
            check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                "تعذر تسليم إطار الفيديو للمرمّز"
            }
        }

        fun release() {
            try { decoderSurface.release() } catch (_: Exception) {}
            try { surfaceTexture.release() } catch (_: Exception) {}
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(
                    eglDisplay, EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT
                )
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(eglDisplay, eglSurface)
                }
                if (eglContext != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(eglDisplay, eglContext)
                }
                EGL14.eglTerminate(eglDisplay)
            }
            eglDisplay = EGL14.EGL_NO_DISPLAY
            eglContext = EGL14.EGL_NO_CONTEXT
            eglSurface = EGL14.EGL_NO_SURFACE
        }
    }
}
