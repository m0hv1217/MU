package com.example.visualrecorder.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class StorageManager(private val context: Context) {

    private val resolver get() = context.contentResolver

    fun freeBytes(): Long = try {
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        stat.availableBytes
    } catch (t: Throwable) {
        Log.w(TAG, "读取剩余空间失败", t)
        0L
    }

    fun freeSpaceMb(): Long = freeBytes() / (1024 * 1024)

    fun hasEnoughSpace(): Boolean = freeBytes() >= MIN_FREE_BYTES

    /** 生成不重名的文件名（不含扩展名）。同一秒内重复触发时追加 _2、_3  */
    fun uniqueVideoName(baseName: String): String {
        var candidate = baseName
        var index = 2
        while (videoNameExists(candidate)) {
            candidate = "${baseName}_$index"
            index++
            if (index > 99) break
        }
        return candidate
    }

    fun videoContentValues(displayNameWithExt: String): ContentValues = ContentValues().apply {
        put(MediaStore.Video.Media.DISPLAY_NAME, displayNameWithExt)
        put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
        put(MediaStore.Video.Media.RELATIVE_PATH, ALBUM_PATH)
        put(MediaStore.Video.Media.IS_PENDING, 0)
    }

    fun videoNameExists(baseName: String): Boolean {
        val projection = arrayOf(MediaStore.Video.Media._ID)
        val selection = "${MediaStore.Video.Media.RELATIVE_PATH}=? AND ${MediaStore.Video.Media.DISPLAY_NAME}=?"
        val args = arrayOf(ALBUM_PATH, "$baseName.mp4")
        return try {
            resolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI, projection, selection, args, null
            )?.use { it.count > 0 } ?: false
        } catch (t: Throwable) {
            Log.w(TAG, "查询 MediaStore 重名失败", t)
            false
        }
    }

    fun sizeOf(uri: Uri): Long = try {
        resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (idx >= 0 && !cursor.isNull(idx)) cursor.getLong(idx) else 0L
            } else 0L
        } ?: 0L
    } catch (t: Throwable) {
        Log.w(TAG, "读取视频大小失败", t)
        0L
    }

    fun exists(uri: Uri): Boolean = try {
        resolver.query(uri, arrayOf(MediaStore.Video.Media._ID), null, null, null)?.use { it.count > 0 } ?: false
    } catch (t: Throwable) {
        false
    }

    /**
     * 把另一台设备下载到缓存的 mp4 完整写入本机 Movies/目-MU。
     * 写入失败会删除半成品 MediaStore 行，避免列表里出现打不开的视频。
     */
    fun importVideo(displayNameWithExt: String, input: java.io.InputStream, mimeType: String = "video/mp4"): Uri {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayNameWithExt)
            put(MediaStore.Video.Media.MIME_TYPE, mimeType)
            put(MediaStore.Video.Media.RELATIVE_PATH, ALBUM_PATH)
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: error("无法在媒体库创建视频文件")
        try {
            val output = resolver.openOutputStream(uri, "w") ?: error("无法打开媒体库视频写入流")
            output.use { sink -> input.copyTo(sink, 64 * 1024) }
            val completed = ContentValues().apply {
                put(MediaStore.Video.Media.IS_PENDING, 0)
            }
            resolver.update(uri, completed, null, null)
            return uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    /** 仅声音模式的录音入库：放进音频集合，但相对路径仍用同一个相册目录。 */
    fun importAudio(
        displayNameWithExt: String,
        input: java.io.InputStream,
        mimeType: String = "audio/mp4"
    ): Uri {
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayNameWithExt)
            put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
            put(MediaStore.Audio.Media.RELATIVE_PATH, AUDIO_ALBUM_PATH)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: error("无法在媒体库创建录音文件")
        try {
            val output = resolver.openOutputStream(uri, "w") ?: error("无法打开媒体库录音写入流")
            output.use { sink -> input.copyTo(sink, 64 * 1024) }
            val completed = ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }
            resolver.update(uri, completed, null, null)
            return uri
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
    }

    /** 压缩成品入库后把临时显示名改回事件原始文件名；失败返回 false。 */
    fun renameVideo(uri: Uri, displayNameWithExt: String): Boolean = try {        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayNameWithExt)
        }
        resolver.update(uri, values, null, null) > 0
    } catch (t: Throwable) {
        Log.w(TAG, "重命名视频失败", t)
        false
    }

    fun deleteVideo(uri: Uri): Boolean = try {
        if (uri.authority?.startsWith("media") == true || uri.toString().contains("media/external")) {
            resolver.delete(uri, null, null) > 0
        } else {
            val id = ContentUris.parseId(uri)
            resolver.delete(
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id), null, null
            ) > 0
        }
    } catch (t: Throwable) {
        Log.w(TAG, "删除视频失败", t)
        false
    }

    private companion object {
        const val TAG = "StorageManager"
        const val ALBUM_DIR = "目-MU"
        const val ALBUM_PATH = "Movies/$ALBUM_DIR/"
        /** 音频只能放在系统允许的目录里（Movies 会被拒），所以只看模式的声音单独一个文件夹。 */
        const val AUDIO_ALBUM_PATH = "Recordings/$ALBUM_DIR/"
        const val MIN_FREE_BYTES = 500L * 1024 * 1024

        val FILE_NAME_FORMAT = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

        fun baseNameAt(timestampMs: Long): String = "Event_" + FILE_NAME_FORMAT.format(Date(timestampMs))
    }
}
