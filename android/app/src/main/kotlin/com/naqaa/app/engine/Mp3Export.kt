package com.naqaa.app.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.math.max
import kotlin.math.min

/**
 * تصدير صوتي:
 * - MP3 عبر jump3r ‏(de.sciss:jump3r:1.0.5، منفذ Java خالص لـLAME)
 *   من خلال محوّل reflection صغير يعزل واجهة المكتبة؛ الاعتمادية
 *   مطلوبة وقت التشغيل (انظر README).
 * - AAC/M4A عبر MediaCodec + MediaMuxer من Android SDK.
 * - WAV بنسخ/إعادة كتابة PCM16.
 *
 * الإدخال دائمًا WAV ‏PCM16 (مخرجات المحرك)، والعمل متدفق على كتل.
 */
object Mp3Export {

    /** تصدير حسب format ‏("mp3"/"m4a"/"aac"/"wav") أو امتداد outPath. */
    fun export(
        wavPath: String, outPath: String,
        format: String? = null, bitrateKbps: Int = 192
    ): String {
        val fmt = (format ?: File(outPath).extension).lowercase()
        return when (fmt) {
            "mp3" -> exportWavToMp3(wavPath, outPath, bitrateKbps)
            "m4a", "aac" -> exportWavToM4a(wavPath, outPath, bitrateKbps * 1000)
            "wav" -> {
                val src = File(wavPath); val dst = File(outPath)
                if (src.absolutePath != dst.absolutePath) {
                    dst.parentFile?.mkdirs()
                    src.inputStream().use { input ->
                        dst.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                dst.absolutePath
            }
            else -> throw IllegalArgumentException("صيغة تصدير غير مدعومة: $fmt")
        }
    }

    /** WAV ‏PCM16 → MP3 ‏(CBR، joint stereo للستيريو) عبر jump3r/LAME. */
    fun exportWavToMp3(
        wavPath: String, outPath: String,
        bitrateKbps: Int = 192, quality: Int = 2
    ): String {
        val reader = WavIo.Reader(wavPath)
        val outFile = File(outPath)
        outFile.parentFile?.mkdirs()
        val encoder = Jump3rEncoder(
            channels = if (reader.channels >= 2) 2 else 1,
            sampleRate = reader.sampleRate,
            bitrateKbps = bitrateKbps.coerceIn(32, 320),
            quality = quality.coerceIn(0, 9)
        )
        try {
            BufferedOutputStream(FileOutputStream(outFile), 1 shl 16).use { out ->
                val block = 8192
                val interleaved = FloatArray(block * 2)
                val raw = FloatArray(block * 8)
                val left = ShortArray(block)
                val right = ShortArray(block)
                var done = 0L
                while (done < reader.frames) {
                    val count = min(block.toLong(), reader.frames - done).toInt()
                    readStereo(reader, done, count, raw, interleaved)
                    for (i in 0 until count) {
                        left[i] = WavIo.floatToPcm16(interleaved[2 * i]).toShort()
                        right[i] = WavIo.floatToPcm16(interleaved[2 * i + 1]).toShort()
                    }
                    encoder.encode(left, right, count, out)
                    done += count
                }
                encoder.flush(out)
            }
        } finally {
            encoder.close()
            reader.close()
        }
        return outFile.absolutePath
    }

    /**
     * WAV ‏PCM16 → AAC-LC داخل M4A عبر MediaCodec/MediaMuxer.
     * onProgress/isCancelled اختيارية (لتصدير الفيديو): الإلغاء يرمي
     * CancellationException ويترك للمستدعي حذف المخرجات الجزئية.
     */
    fun exportWavToM4a(
        wavPath: String, outPath: String, bitrate: Int = 192_000,
        onProgress: ((Double) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): String {
        val reader = WavIo.Reader(wavPath)
        val outFile = File(outPath)
        outFile.parentFile?.mkdirs()
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC, reader.sampleRate, 2
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val info = MediaCodec.BufferInfo()
            var trackIndex = -1
            var muxerStarted = false
            var inputDone = false
            var outputDone = false
            var framesFed = 0L
            val block = 4096
            val interleaved = FloatArray(block * 2)
            val raw = FloatArray(block * 8)

            while (!outputDone) {
                if (isCancelled?.invoke() == true) {
                    throw java.util.concurrent.CancellationException("أُلغي الترميز")
                }
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inIndex)
                            ?: throw IOException("MediaCodec: لا مخزن إدخال")
                        inBuf.clear()
                        if (framesFed >= reader.frames) {
                            codec.queueInputBuffer(
                                inIndex, 0, 0,
                                framesFed * 1_000_000L / reader.sampleRate,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            val count = min(
                                min(block.toLong(), reader.frames - framesFed).toInt(),
                                inBuf.capacity() / 4
                            )
                            readStereo(reader, framesFed, count, raw, interleaved)
                            for (i in 0 until count * 2) {
                                val s = WavIo.floatToPcm16(interleaved[i])
                                inBuf.put((s and 0xFF).toByte())
                                inBuf.put(((s shr 8) and 0xFF).toByte())
                            }
                            codec.queueInputBuffer(
                                inIndex, 0, count * 4,
                                framesFed * 1_000_000L / reader.sampleRate, 0
                            )
                            framesFed += count
                            if (reader.frames > 0) {
                                onProgress?.invoke(
                                    framesFed.toDouble() / reader.frames
                                )
                            }
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) throw IOException("تغيرت صيغة AAC مرتين")
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        if (outBuf != null && info.size > 0 &&
                            (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                        ) {
                            if (!muxerStarted) throw IOException("بيانات AAC قبل بدء muxer")
                            outBuf.position(info.offset)
                            outBuf.limit(info.offset + info.size)
                            muxer.writeSampleData(trackIndex, outBuf, info)
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            outputDone = true
                        }
                    }
                }
            }
            return outFile.absolutePath
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            reader.close()
        }
    }

    private fun readStereo(
        reader: WavIo.Reader, startFrame: Long, count: Int,
        raw: FloatArray, outStereo: FloatArray
    ) {
        when (reader.channels) {
            2 -> reader.readFrames(startFrame, count, outStereo)
            1 -> {
                reader.readFrames(startFrame, count, raw)
                for (i in 0 until count) {
                    outStereo[2 * i] = raw[i]
                    outStereo[2 * i + 1] = raw[i]
                }
            }
            else -> {
                val buf = if (raw.size >= count * reader.channels) raw
                    else FloatArray(count * reader.channels)
                reader.readFrames(startFrame, count, buf)
                for (i in 0 until count) {
                    outStereo[2 * i] = buf[i * reader.channels]
                    outStereo[2 * i + 1] = buf[i * reader.channels + 1]
                }
            }
        }
    }

    /**
     * محوّل jump3r ‏(de.sciss.jump3r.mp3.Lame) عبر reflection:
     * يعزل الكود عن تفاصيل واجهة المكتبة ويعطي خطأ واضحًا إن غابت
     * الاعتمادية. الواجهة المستهدفة هي واجهة LAME الكلاسيكية:
     * lame_init / lame_init_params / lame_encode_buffer /
     * lame_encode_flush / lame_close على LameGlobalFlags.
     */
    private class Jump3rEncoder(
        channels: Int, sampleRate: Int, bitrateKbps: Int, quality: Int
    ) {
        private val lame: Any
        private val gfp: Any
        private val encodeBuffer: Method
        private val encodeFlush: Method
        private val closeMethod: Method?
        private val mp3Buffer = ByteArray(1_048_576)

        init {
            val lameClass = try {
                Class.forName("de.sciss.jump3r.mp3.Lame")
            } catch (e: ClassNotFoundException) {
                throw IOException(
                    "مكتبة jump3r غير موجودة — أضف implementation(\"de.sciss:jump3r:1.0.5\")", e
                )
            }
            lame = lameClass.getDeclaredConstructor().newInstance()
            val init = findMethod(lameClass, "lame_init", 0)
            gfp = invoke(init, lame)
                ?: throw IOException("jump3r: lame_init أعاد null")

            setField(gfp, "num_channels", channels)
            setField(gfp, "in_samplerate", sampleRate)
            setField(gfp, "out_samplerate", sampleRate)
            setField(gfp, "brate", bitrateKbps)
            setField(gfp, "quality", quality)
            setModeField(gfp, channels)

            val initParams = findMethod(lameClass, "lame_init_params", 1)
            val rc = (invoke(initParams, lame, gfp) as? Number)?.toInt() ?: 0
            if (rc < 0) throw IOException("jump3r: lame_init_params فشل ($rc)")

            encodeBuffer = lameClass.methods.firstOrNull {
                it.name == "lame_encode_buffer" && it.parameterCount in 6..7
            } ?: throw IOException("jump3r: لا lame_encode_buffer")
            encodeFlush = lameClass.methods.firstOrNull {
                it.name == "lame_encode_flush" && it.parameterCount in 3..4
            } ?: throw IOException("jump3r: لا lame_encode_flush")
            closeMethod = lameClass.methods.firstOrNull {
                it.name == "lame_close" && it.parameterCount == 1
            }
        }

        fun encode(left: ShortArray, right: ShortArray, count: Int, out: BufferedOutputStream) {
            if (count <= 0) return
            val needed = (count * 1.25).toInt() + 7200
            val buffer = if (mp3Buffer.size >= needed) mp3Buffer else ByteArray(needed)
            val written = if (encodeBuffer.parameterCount == 7) {
                // (gfp, left, right, nsamples, mp3buf, offset, size)
                invoke(encodeBuffer, lame, gfp, left, right, count, buffer, 0, buffer.size)
            } else {
                // (gfp, left, right, nsamples, mp3buf, size)
                invoke(encodeBuffer, lame, gfp, left, right, count, buffer, buffer.size)
            } as? Number ?: throw IOException("jump3r: مخرج encode غير صالح")
            val n = written.toInt()
            if (n < 0) throw IOException("jump3r: lame_encode_buffer فشل ($n)")
            if (n > 0) out.write(buffer, 0, n)
        }

        fun flush(out: BufferedOutputStream) {
            val buffer = ByteArray(max(mp3Buffer.size, 7200))
            val written = if (encodeFlush.parameterCount == 4) {
                invoke(encodeFlush, lame, gfp, buffer, 0, buffer.size)
            } else {
                invoke(encodeFlush, lame, gfp, buffer, buffer.size)
            } as? Number ?: throw IOException("jump3r: مخرج flush غير صالح")
            val n = written.toInt()
            if (n < 0) throw IOException("jump3r: lame_encode_flush فشل ($n)")
            if (n > 0) out.write(buffer, 0, n)
        }

        fun close() {
            try {
                closeMethod?.let { invoke(it, lame, gfp) }
            } catch (_: Exception) { /* إغلاق أفضل جهد */ }
        }

        private fun findMethod(cls: Class<*>, name: String, params: Int): Method =
            cls.methods.firstOrNull { it.name == name && it.parameterCount == params }
                ?: throw IOException("jump3r: لا دالة $name")

        private fun invoke(method: Method, target: Any, vararg args: Any?): Any? {
            return try {
                method.invoke(target, *args)
            } catch (e: InvocationTargetException) {
                throw IOException("jump3r: ${method.name} فشل: ${e.cause?.message}", e.cause)
            }
        }

        private fun setField(target: Any, name: String, value: Int) {
            try {
                val field = target.javaClass.getField(name)
                when (field.type) {
                    Int::class.javaPrimitiveType, Int::class.javaObjectType ->
                        field.setInt(target, value)
                    Long::class.javaPrimitiveType -> field.setLong(target, value.toLong())
                    Float::class.javaPrimitiveType -> field.setFloat(target, value.toFloat())
                    Double::class.javaPrimitiveType -> field.setDouble(target, value.toDouble())
                }
            } catch (_: NoSuchFieldException) {
                // حقل غير موجود في هذا الإصدار: القيمة الافتراضية تكفي
            }
        }

        private fun setModeField(target: Any, channels: Int) {
            try {
                val field = target.javaClass.getField("mode")
                if (field.type.isEnum) {
                    val wanted = if (channels == 1) "MONO" else "JOINT_STEREO"
                    val constants = field.type.enumConstants ?: return
                    val value = constants.firstOrNull {
                        (it as Enum<*>).name == wanted
                    } ?: constants.firstOrNull {
                        (it as Enum<*>).name == "STEREO"
                    }
                    if (value != null) field.set(target, value)
                } else if (field.type == Int::class.javaPrimitiveType) {
                    // MPEG_mode في LAME: STEREO=0, JOINT_STEREO=1, MONO=3
                    field.setInt(target, if (channels == 1) 3 else 1)
                }
            } catch (_: NoSuchFieldException) {
                // الوضع الافتراضي
            }
        }
    }
}
