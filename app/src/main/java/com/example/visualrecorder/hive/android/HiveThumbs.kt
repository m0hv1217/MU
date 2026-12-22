package com.example.visualrecorder.hive.android

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * 事件缩略图生成（不依赖 ShareServer 是否开启）。
 * 缓存目录规则与 ShareServer 一致：`cacheDir/thumbs/<fileName>.jpg`；
 * 同一文件名用 per-file 锁串行；URI 无效/解码失败/任何异常统一返回 null。
 */
object HiveThumbs {
    private const val THUMBNAIL_WIDTH = 320
    private const val THUMBNAIL_JPEG_QUALITY = 80
    private const val MAX_CACHE_NAME_LENGTH = 200

    private val locks = ConcurrentHashMap<String, Any>()

    private fun safeCacheName(fileName: String): String? {
        if (fileName.isBlank() || fileName.length > MAX_CACHE_NAME_LENGTH) return null
        if (fileName == "." || fileName == "..") return null
        if (fileName.any { it == '/' || it == '\\' || it.code == 0 || it.isISOControl() }) return null
        return fileName
    }

    /**
     * 取缩略图 JPEG 字节：先查 `cacheDir/thumbs/<fileName>.jpg`，未命中用
     * MediaMetadataRetriever 从 uri 取一帧（>1.5s 取第 1 秒、否则第 0 帧），
     * 等比缩放宽 320（高补偶数）压 JPEG 80，并原子落缓存。
     */
    fun renderThumb(ctx: Context, uri: String, fileName: String): ByteArray? {
        val safeName = safeCacheName(fileName) ?: return null
        if (uri.isBlank()) return null
        val lock = locks.computeIfAbsent(safeName) { Any() }
        synchronized(lock) {
            val dir = File(ctx.cacheDir, "thumbs")
            val cacheFile = File(dir, "$safeName.jpg")
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                val cached = runCatching { cacheFile.readBytes() }.getOrNull()
                if (cached != null && cached.isNotEmpty()) return cached
                runCatching { cacheFile.delete() }
            }
            val generated = renderFromUri(ctx, uri) ?: return null
            runCatching {
                if (!dir.exists()) dir.mkdirs()
                val temp = File.createTempFile("thumb-", ".tmp", dir)
                try {
                    temp.writeBytes(generated)
                    if (!temp.renameTo(cacheFile)) {
                        cacheFile.writeBytes(generated)
                        temp.delete()
                    }
                } finally {
                    if (temp.exists()) runCatching { temp.delete() }
                }
            }
            return generated
        }
    }

    private fun renderFromUri(ctx: Context, uri: String): ByteArray? {
        val parsed = runCatching { Uri.parse(uri) }.getOrNull() ?: return null
        var descriptor: ParcelFileDescriptor? = null
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            descriptor = ctx.contentResolver.openFileDescriptor(parsed, "r") ?: return null
            retriever.setDataSource(descriptor.fileDescriptor)
            // 只取一帧：超过 1.5 秒的片子取第 1 秒（避开编码器预热帧），太短就取第 0 帧。
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val grabUs = if (durationMs >= 1500L) 1_000_000L else 0L
            frame = retriever.getFrameAtTime(grabUs, MediaMetadataRetriever.OPTION_CLOSEST)
                ?: retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: return null
            val source = frame ?: return null
            if (source.width <= 0 || source.height <= 0) return null
            var targetHeight = (source.height.toDouble() * THUMBNAIL_WIDTH / source.width).roundToInt()
            if (targetHeight < 2) targetHeight = 2
            if (targetHeight % 2 != 0) targetHeight += 1
            scaled = Bitmap.createScaledBitmap(source, THUMBNAIL_WIDTH, targetHeight, true)
            ByteArrayOutputStream().use { output ->
                if (!scaled!!.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, output)) {
                    null
                } else {
                    output.toByteArray()
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            if (scaled != null && scaled !== frame) runCatching { scaled?.recycle() }
            runCatching { frame?.recycle() }
            runCatching { retriever.release() }
            runCatching { descriptor?.close() }
        }
    }
}