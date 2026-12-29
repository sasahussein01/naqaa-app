package com.naqaa.app.engine

import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * أدوات وسائط أصلية: بصمة محتوى (SHA-256 متدفقة) لمفتاح الكاش،
 * فحص ملف (صوت/فيديو/مدة/أبعاد/دوران)، وصورة مصغرة من الفيديو.
 * كلها تعمل على ملفات محلية دون أي مكتبة خارجية.
 */
object MediaTools {

    /** بصمة SHA-256 لمحتوى الملف كاملًا + حجمه. تُستخدم مفتاحًا للكاش الدائم. */
    fun hashFile(path: String, onProgress: (Double) -> Unit = {}): Map<String, Any> {
        val file = File(path)
        require(file.isFile) { "الملف غير موجود: $path" }
        val digest = MessageDigest.getInstance("SHA-256")
        val total = file.length().coerceAtLeast(1L)
        var done = 0L
        file.inputStream().buffered(1 shl 16).use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
                done += n
                if (done % (4L shl 20) < buf.size) {
                    onProgress(done.toDouble() / total)
                }
            }
        }
        onProgress(1.0)
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        return mapOf("hash" to hex, "sizeBytes" to file.length())
    }

    /**
     * فحص ملف وسائط عبر MediaExtractor (+ MediaMetadataRetriever للمدة/الدوران).
     * يرجع: hasAudio, hasVideo, durationMs, audioMime, videoMime,
     * width, height, rotation, videoBitrate.
     */
    fun probeMedia(path: String): Map<String, Any?> {
        val file = File(path)
        require(file.isFile) { "الملف غير موجود: $path" }
        var hasAudio = false
        var hasVideo = false
        var audioMime: String? = null
        var videoMime: String? = null
        var width = 0
        var height = 0
        var rotation = 0
        var videoBitrate = 0
        var durationUs = 0L

        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (f.containsKey(MediaFormat.KEY_DURATION)) {
                    durationUs = maxOf(durationUs, f.getLong(MediaFormat.KEY_DURATION))
                }
                when {
                    mime.startsWith("audio/") && !hasAudio -> {
                        hasAudio = true
                        audioMime = mime
                    }
                    mime.startsWith("video/") && !hasVideo -> {
                        hasVideo = true
                        videoMime = mime
                        if (f.containsKey(MediaFormat.KEY_WIDTH)) {
                            width = f.getInteger(MediaFormat.KEY_WIDTH)
                        }
                        if (f.containsKey(MediaFormat.KEY_HEIGHT)) {
                            height = f.getInteger(MediaFormat.KEY_HEIGHT)
                        }
                        if (f.containsKey(MediaFormat.KEY_ROTATION)) {
                            rotation = f.getInteger(MediaFormat.KEY_ROTATION)
                        }
                        if (f.containsKey(MediaFormat.KEY_BIT_RATE)) {
                            videoBitrate = f.getInteger(MediaFormat.KEY_BIT_RATE)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            throw IOException("تعذر قراءة الملف — صيغته قد تكون غير مدعومة على جهازك (${e.message})")
        } finally {
            extractor.release()
        }

        if (durationUs <= 0 || (hasVideo && width <= 0)) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                if (durationUs <= 0) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.let { durationUs = it * 1000L }
                }
                if (width <= 0) {
                    width = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
                    )?.toIntOrNull() ?: 0
                    height = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
                    )?.toIntOrNull() ?: 0
                }
                if (rotation == 0) {
                    rotation = retriever.extractMetadata(
                        MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
                    )?.toIntOrNull() ?: 0
                }
            } catch (_: Exception) {
                // بيانات Extractor تكفي غالبًا
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }

        return mapOf(
            "hasAudio" to hasAudio,
            "hasVideo" to hasVideo,
            "durationMs" to durationUs / 1000L,
            "audioMime" to audioMime,
            "videoMime" to videoMime,
            "width" to width,
            "height" to height,
            "rotation" to rotation,
            "videoBitrate" to videoBitrate,
            "sizeBytes" to file.length()
        )
    }

    /** صورة مصغرة JPEG من الفيديو عند لحظة معينة (مصغّرة إلى 640px كحد أقصى). */
    fun extractThumbnail(videoPath: String, outPath: String, atMs: Long): String {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoPath)
            var frame: Bitmap? = retriever.getFrameAtTime(
                atMs.coerceAtLeast(0L) * 1000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            )
            if (frame == null) {
                frame = retriever.getFrameAtTime(
                    0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                )
            }
            val bmp = frame ?: throw IOException("تعذر أخذ صورة من الفيديو")
            val maxSide = 640
            val scaled = if (bmp.width > maxSide || bmp.height > maxSide) {
                val scale = maxSide.toDouble() / maxOf(bmp.width, bmp.height)
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bmp
            val out = File(outPath)
            out.parentFile?.mkdirs()
            FileOutputStream(out).use { stream ->
                scaled.compress(Bitmap.CompressFormat.JPEG, 82, stream)
            }
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            return out.absolutePath
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
}
