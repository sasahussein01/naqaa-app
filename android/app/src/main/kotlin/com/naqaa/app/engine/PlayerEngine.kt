package com.naqaa.app.engine

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.IOException
import kotlin.math.max
import kotlin.math.min

/**
 * مشغّل مسارين WAV ‏PCM16 متزامنين (صوت + موسيقى) بمزيج حي عبر
 * AudioTrack واحد: تُقرأ الكتل من الملفين وتُمزج بـgains ‏0..1
 * لحظة بلحظة، فتغيير المنزلقات يسري فورًا بلا إعادة تحميل.
 *
 * الحالات: idle / ready / playing / paused / completed / error.
 * الكتابة غير حاجبة (WRITE_NON_BLOCKING) في خيط داخلي واحد دائم،
 * فيعمل pause/seek فورًا دون كتل عالقة أو مكررة.
 */
class PlayerEngine {

    enum class State { IDLE, READY, PLAYING, PAUSED, COMPLETED, ERROR }

    /** callback حالة؛ قد يُستدعى من خيط التشغيل أو خيط الاستدعاء. */
    var onStateChanged: ((state: State, positionMs: Long, durationMs: Long) -> Unit)? = null
    var onCompletion: (() -> Unit)? = null

    private val lock = Object()

    @Volatile private var state: State = State.IDLE
    @Volatile private var vocalGain = 1f
    @Volatile private var musicGain = 1f
    @Volatile private var playing = false
    @Volatile private var released = false
    @Volatile private var generation = 0 // يبطل الكتلة المعلقة عند seek/load/stop

    private var vocals: WavIo.Reader? = null
    private var music: WavIo.Reader? = null
    private var track: AudioTrack? = null
    private var worker: Thread? = null

    private var sampleRate = Separator.SAMPLE_RATE
    @Volatile private var totalFrames = 0L
    @Volatile private var readFrame = 0L // الإطار التالي غير المكتوب بعد
    @Volatile private var baseFrame = 0L // إطار يقابل playbackHead عند baseHead
    @Volatile private var baseHead = 0L
    @Volatile private var pausedPositionFrame = 0L

    val currentState: State get() = state
    val isPlaying: Boolean get() = state == State.PLAYING
    val durationMs: Long
        get() = if (sampleRate > 0) totalFrames * 1000L / sampleRate else 0L
    val positionMs: Long
        get() = if (sampleRate > 0) currentPositionFrame() * 1000L / sampleRate else 0L

    private fun currentPositionFrame(): Long {
        val t = track
        return when (state) {
            State.PLAYING -> {
                if (t == null) pausedPositionFrame
                else {
                    val head = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                    var delta = head - baseHead
                    if (delta < 0) delta += 0x100000000L // التفاف عدّاد 32-bit
                    (baseFrame + delta).coerceIn(0L, totalFrames)
                }
            }
            State.COMPLETED -> totalFrames
            else -> pausedPositionFrame
        }
    }

    /** تحميل مسارين (يوقف أي تشغيل حالي). معدل العينة يجب أن يتطابق. */
    fun load(vocalsPath: String, musicPath: String) {
        synchronized(lock) {
            playing = false
            generation++
            val v = WavIo.Reader(vocalsPath)
            val m = try {
                WavIo.Reader(musicPath)
            } catch (e: Exception) {
                v.close(); throw e
            }
            if (v.sampleRate != m.sampleRate) {
                v.close(); m.close()
                throw IOException("معدلا عينة المسارين مختلفان: ${v.sampleRate} / ${m.sampleRate}")
            }
            vocals?.close(); music?.close()
            track?.release(); track = null
            vocals = v; music = m
            sampleRate = v.sampleRate
            totalFrames = max(v.frames, m.frames)
            readFrame = 0L
            pausedPositionFrame = 0L
            baseFrame = 0L; baseHead = 0L
            released = false
            createTrackLocked()
            setStateLocked(State.READY)
        }
    }

    private fun createTrackLocked() {
        val minBuffer = AudioTrack.getMinBufferSize(
            sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = max(minBuffer, sampleRate) // ~0.25s ستيريو PCM16
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (t.state != AudioTrack.STATE_INITIALIZED) {
            t.release()
            throw IOException("تعذر إنشاء AudioTrack")
        }
        track = t
    }

    fun play() {
        synchronized(lock) {
            checkLoaded()
            if (state == State.PLAYING) return
            if (state == State.COMPLETED) seekLocked(0L)
            val t = track ?: run { createTrackLocked(); track!! }
            // قاعدة الموضع = الموضع المسموع الحالي؛ readFrame يبقى متقدمًا
            // بمقدار المخزن عند الاستئناف من pause فلا يتكرر صوت.
            baseFrame = pausedPositionFrame
            baseHead = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
            playing = true
            t.play()
            setStateLocked(State.PLAYING)
            ensureWorkerLocked()
        }
    }

    fun pause() {
        synchronized(lock) {
            if (state != State.PLAYING) return
            pausedPositionFrame = currentPositionFrame()
            playing = false
            track?.pause()
            setStateLocked(State.PAUSED)
        }
    }

    fun seekTo(positionMs: Long) {
        synchronized(lock) {
            checkLoaded()
            val frame = (positionMs * sampleRate / 1000L).coerceIn(0L, totalFrames)
            seekLocked(frame)
        }
    }

    private fun seekLocked(frame: Long) {
        generation++ // إبطال أي كتلة معلقة في الخيط
        track?.pause()
        track?.flush()
        pausedPositionFrame = frame
        readFrame = frame
        baseFrame = frame
        baseHead = track?.playbackHeadPosition?.toLong()?.and(0xFFFFFFFFL) ?: 0L
        if (state == State.PLAYING) {
            track?.play()
            setStateLocked(State.PLAYING)
        } else {
            setStateLocked(
                if (frame >= totalFrames && totalFrames > 0) State.COMPLETED else State.PAUSED
            )
        }
    }

    /** gains حية 0..1 لكل مسار. */
    fun setGains(vocal: Float, music: Float) {
        vocalGain = vocal.coerceIn(0f, 1f)
        musicGain = music.coerceIn(0f, 1f)
    }

    fun getGains(): Pair<Float, Float> = vocalGain to musicGain

    fun stop() {
        synchronized(lock) {
            playing = false
            generation++
            track?.pause()
            track?.flush()
            pausedPositionFrame = 0L
            readFrame = 0L
            setStateLocked(if (vocals != null) State.READY else State.IDLE)
        }
    }

    fun release() {
        synchronized(lock) {
            released = true
            playing = false
            generation++
            track?.release(); track = null
            vocals?.close(); vocals = null
            music?.close(); music = null
            totalFrames = 0L
            pausedPositionFrame = 0L
            setStateLocked(State.IDLE)
        }
    }

    private fun checkLoaded() {
        if (vocals == null || music == null) throw IllegalStateException("لم يُحمَّل أي مسار بعد")
    }

    private fun ensureWorkerLocked() {
        if (worker == null || !worker!!.isAlive) {
            worker = Thread({ workerLoop() }, "naqaa-player").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun setStateLocked(newState: State) {
        state = newState
        onStateChanged?.invoke(newState, positionMs, durationMs)
    }

    private fun workerLoop() {
        val blockFrames = 1024
        val vBuf = FloatArray(blockFrames * 2)
        val mBuf = FloatArray(blockFrames * 2)
        val raw = FloatArray(blockFrames * 8)
        val outShorts = ShortArray(blockFrames * 2)
        var pendingGen = -1
        var pendingStart = 0L
        var pendingCount = 0
        var pendingWritten = 0 // بعدد الـshorts
        var activeGen = -1
        try {
            while (!released) {
                activeGen = generation
                if (!playing) {
                    Thread.sleep(20)
                    continue
                }
                val t: AudioTrack?
                val v: WavIo.Reader?
                val m: WavIo.Reader?
                synchronized(lock) {
                    t = track; v = vocals; m = music
                }
                if (t == null || v == null || m == null) {
                    Thread.sleep(20)
                    continue
                }
                if (pendingGen != generation) {
                    // كتلة جديدة من readFrame
                    val startFrame = readFrame
                    if (startFrame >= totalFrames) {
                        if (currentPositionFrame() >= totalFrames - 1) {
                            synchronized(lock) {
                                if (playing && readFrame >= totalFrames) {
                                    playing = false
                                    generation++
                                    pausedPositionFrame = totalFrames
                                    track?.pause()
                                    setStateLocked(State.COMPLETED)
                                    onCompletion?.invoke()
                                }
                            }
                        } else {
                            Thread.sleep(30)
                        }
                        continue
                    }
                    val count = min(blockFrames.toLong(), totalFrames - startFrame).toInt()
                    readStereo(v, startFrame, count, raw, vBuf)
                    readStereo(m, startFrame, count, raw, mBuf)
                    val vg = vocalGain
                    val mg = musicGain
                    for (i in 0 until count * 2) {
                        outShorts[i] = WavIo.floatToPcm16(vBuf[i] * vg + mBuf[i] * mg).toShort()
                    }
                    pendingGen = generation
                    pendingStart = startFrame
                    pendingCount = count
                    pendingWritten = 0
                }
                val totalShorts = pendingCount * 2
                if (pendingWritten < totalShorts) {
                    val n = t.write(
                        outShorts, pendingWritten, totalShorts - pendingWritten,
                        AudioTrack.WRITE_NON_BLOCKING
                    )
                    when {
                        n > 0 -> pendingWritten += n
                        n == 0 -> Thread.sleep(5) // المخزن ممتلئ
                        pendingGen != generation -> pendingGen = -1 // seek/load أثناء الكتابة
                        else -> throw IOException("AudioTrack.write فشل: $n")
                    }
                }
                if (pendingWritten >= totalShorts) {
                    synchronized(lock) {
                        if (pendingGen == generation) {
                            readFrame = pendingStart + pendingCount
                        }
                    }
                    pendingGen = -1
                }
            }
        } catch (e: InterruptedException) {
            // خروج هادئ
        } catch (e: Exception) {
            synchronized(lock) {
                // خطأ من جيل قديم (load/seek أثناء العمل) لا يفسد الحالة الجديدة
                if (!released && activeGen == generation) {
                    playing = false
                    setStateLocked(State.ERROR)
                } else if (!released && playing) {
                    worker = null
                    ensureWorkerLocked()
                }
            }
        }
    }

    /** قراءة مسار وتحويله ستيريو interleaved (مونو يُكرَّر). */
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
}
