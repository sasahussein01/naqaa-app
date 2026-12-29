package com.naqaa.app.engine

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.File
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class RecordResult(val path: String, val durationMs: Long, val frames: Long)

/**
 * تسجيل كاريوكي: ميكروفون 44100 مونو PCM16 إلى WAV أثناء تشغيل
 * الموسيقى (التشغيل نفسه مسؤولية PlayerEngine)، ثم مزج التسجيل
 * مع الموسيقى أو تصدير مزيج الصوت/الموسيقى الحالي إلى WAV.
 *
 * كل المزج متدفق على كتل، مع تمريرة أولى لقياس الذروة فلا قصّ
 * (clipping) إن تجاوز المزيج 1.0: يُقسَّم الكل على الذروة.
 * يتطلب إذن RECORD_AUDIO ممنوحًا قبل [start].
 */
class KaraokeRecorder {

    private val lock = Object()

    @Volatile private var recording = false
    private var recorder: AudioRecord? = null
    private var thread: Thread? = null
    private var writer: WavIo.Writer? = null
    private var outputFile: File? = null
    @Volatile private var framesRecorded = 0L

    val isRecording: Boolean get() = recording

    /** بدء التسجيل إلى outPath ‏(WAV مونو 44100 PCM16). */
    fun start(outPath: String) {
        synchronized(lock) {
            if (recording) throw IllegalStateException("التسجيل جارٍ بالفعل")
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuffer <= 0) throw IOException("AudioRecord غير مدعوم بهذه الإعدادات")
            val bufferSize = max(minBuffer * 2, SAMPLE_RATE) // ~0.5s مونو PCM16
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                throw SecurityException("تعذر تهيئة الميكروفون — تحقق من إذن RECORD_AUDIO")
            }
            val file = File(outPath)
            file.parentFile?.mkdirs()
            val w = WavIo.Writer(file, SAMPLE_RATE, 1)
            recorder = rec
            writer = w
            outputFile = file
            framesRecorded = 0L
            recording = true
            rec.startRecording()
            thread = Thread({ recordLoop(rec, w) }, "naqaa-recorder").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun recordLoop(rec: AudioRecord, w: WavIo.Writer) {
        val buffer = ShortArray(4096)
        try {
            while (recording) {
                val n = rec.read(buffer, 0, buffer.size)
                when {
                    n > 0 -> {
                        w.writeShorts(buffer, n)
                        framesRecorded += n
                    }
                    n == AudioRecord.ERROR_INVALID_OPERATION ||
                        n == AudioRecord.ERROR_BAD_VALUE -> break
                    else -> Thread.sleep(5)
                }
            }
        } catch (_: InterruptedException) {
            // إيقاف
        } catch (_: Exception) {
            // يُغلق الملف في stop() بما كُتب
        }
    }

    /** إيقاف التسجيل وإغلاق WAV. يعيد المسار والمدة. */
    fun stop(): RecordResult {
        val rec: AudioRecord?
        val w: WavIo.Writer?
        val file: File?
        val th: Thread?
        synchronized(lock) {
            if (!recording && writer == null) throw IllegalStateException("لا تسجيل جارٍ")
            recording = false
            rec = recorder; w = writer; file = outputFile; th = thread
            recorder = null; writer = null; outputFile = null; thread = null
        }
        try { rec?.stop() } catch (_: Exception) {}
        if (th != null && th != Thread.currentThread()) {
            th.join(2000)
        }
        try { rec?.release() } catch (_: Exception) {}
        w?.close()
        val frames = w?.framesWritten ?: framesRecorded
        return RecordResult(
            path = file?.absolutePath ?: throw IOException("لا ملف تسجيل"),
            durationMs = frames * 1000L / SAMPLE_RATE,
            frames = frames
        )
    }

    companion object {
        const val SAMPLE_RATE = 44100

        /**
         * مزج تسجيل (مونو/ستيريو WAV) مع موسيقى ستيريو إلى WAV ستيريو.
         * offsetMs موجب = صوت التسجيل يبدأ بعد بدء الموسيقى بهذا القدر
         * (لتعويض زمن الاستجابة)، وسالب = الموسيقى تتأخر بالنسبة للتسجيل.
         * gains ‏0..2 مسموحة؛ الذروة فوق 1.0 تُطبَّع بقسمة الكل عليها.
         */
        fun mixKaraoke(
            recordPath: String, musicPath: String, outPath: String,
            micGain: Float = 1f, musicGain: Float = 1f, offsetMs: Long = 0L
        ): String {
            val record = WavIo.Reader(recordPath)
            val music = WavIo.Reader(musicPath)
            try {
                require(record.sampleRate == music.sampleRate) {
                    "معدلا العينة مختلفان: تسجيل ${record.sampleRate} / موسيقى ${music.sampleRate}"
                }
                val rate = music.sampleRate
                val offsetFrames = offsetMs * rate / 1000L
                val recordStart = max(0L, offsetFrames)
                val musicStart = max(0L, -offsetFrames)
                val total = max(recordStart + record.frames, musicStart + music.frames)
                mixTwoTracks(
                    a = record, aStart = recordStart, aGain = micGain,
                    b = music, bStart = musicStart, bGain = musicGain,
                    totalFrames = total, sampleRate = rate, outPath = outPath
                )
                return File(outPath).absolutePath
            } finally {
                record.close(); music.close()
            }
        }

        /**
         * تصدير مزيج حالي من مساري الصوت والموسيقى بـgains المنزلقات
         * إلى WAV ستيريو، مع تطبيع ذروة مشترك إن لزم.
         */
        fun exportMix(
            vocalsPath: String, musicPath: String, outPath: String,
            vocalGain: Float, musicGain: Float
        ): String {
            val vocals = WavIo.Reader(vocalsPath)
            val music = WavIo.Reader(musicPath)
            try {
                require(vocals.sampleRate == music.sampleRate) {
                    "معدلا العينة مختلفان: صوت ${vocals.sampleRate} / موسيقى ${music.sampleRate}"
                }
                mixTwoTracks(
                    a = vocals, aStart = 0L, aGain = vocalGain,
                    b = music, bStart = 0L, bGain = musicGain,
                    totalFrames = max(vocals.frames, music.frames),
                    sampleRate = vocals.sampleRate, outPath = outPath
                )
                return File(outPath).absolutePath
            } finally {
                vocals.close(); music.close()
            }
        }

        /** مزج مسارين WAV ‏(أي قنوات) إلى ستيريو، تمريرتا ذروة وكتابة. */
        private fun mixTwoTracks(
            a: WavIo.Reader, aStart: Long, aGain: Float,
            b: WavIo.Reader, bStart: Long, bGain: Float,
            totalFrames: Long, sampleRate: Int, outPath: String
        ) {
            val block = 8192
            val aBuf = FloatArray(block * 2)
            val bBuf = FloatArray(block * 2)
            val raw = FloatArray(block * 8)
            val outBuf = FloatArray(block * 2)

            fun renderBlock(start: Long, count: Int, scale: Float): Float {
                readStereoAt(a, start - aStart, count, raw, aBuf)
                readStereoAt(b, start - bStart, count, raw, bBuf)
                var peak = 0f
                for (i in 0 until count * 2) {
                    val v = (aBuf[i] * aGain + bBuf[i] * bGain) * scale
                    outBuf[i] = v
                    peak = max(peak, abs(v))
                }
                return peak
            }

            // تمريرة 1: الذروة
            var peak = 0f
            var done = 0L
            while (done < totalFrames) {
                val count = min(block.toLong(), totalFrames - done).toInt()
                peak = max(peak, renderBlock(done, count, 1f))
                done += count
            }
            val scale = if (peak > 1f) 1f / peak else 1f

            // تمريرة 2: الكتابة
            val writer = WavIo.Writer(File(outPath), sampleRate, 2)
            try {
                done = 0L
                while (done < totalFrames) {
                    val count = min(block.toLong(), totalFrames - done).toInt()
                    renderBlock(done, count, scale)
                    writer.writeFrames(outBuf, count)
                    done += count
                }
            } finally {
                writer.close()
            }
        }

        /** قراءة ستيريو عند موضع قد يكون سالبًا (قبل بدء المسار = صمت). */
        private fun readStereoAt(
            reader: WavIo.Reader, startFrame: Long, count: Int,
            raw: FloatArray, outStereo: FloatArray
        ) {
            java.util.Arrays.fill(outStereo, 0, count * 2, 0f)
            val validStart = max(0L, startFrame)
            val validEnd = min(reader.frames, startFrame + count)
            if (validEnd <= validStart) return
            val n = (validEnd - validStart).toInt()
            val dstOff = ((validStart - startFrame) * 2).toInt()
            when (reader.channels) {
                2 -> {
                    val tmp = FloatArray(n * 2)
                    reader.readFrames(validStart, n, tmp)
                    System.arraycopy(tmp, 0, outStereo, dstOff, n * 2)
                }
                1 -> {
                    reader.readFrames(validStart, n, raw)
                    for (i in 0 until n) {
                        outStereo[dstOff + 2 * i] = raw[i]
                        outStereo[dstOff + 2 * i + 1] = raw[i]
                    }
                }
                else -> {
                    val buf = if (raw.size >= n * reader.channels) raw
                        else FloatArray(n * reader.channels)
                    reader.readFrames(validStart, n, buf)
                    for (i in 0 until n) {
                        outStereo[dstOff + 2 * i] = buf[i * reader.channels]
                        outStereo[dstOff + 2 * i + 1] = buf[i * reader.channels + 1]
                    }
                }
            }
        }
    }
}
