package com.example.visualrecorder.event

import android.content.Context
import android.net.Uri
import android.util.Log
import com.example.visualrecorder.camera.CameraController
import com.example.visualrecorder.storage.StorageManager
import com.example.visualrecorder.video.Mp4Concat
import com.example.visualrecorder.video.VideoTranscoder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.io.File
import java.util.UUID

/**
 * 监控模式：按段连续录制，每段录完**异步压缩**（若当前档位需要），
 * 停止后把同一批次的各段**无损拼接**成一个文件，再入库成一条事件。
 *
 * 为什么要分段：长时间单文件录制一旦中断就全丢；分段后每段独立，
 * 且压缩能在下一段录制的同时进行（用户原话："录像单位时间的内容后自动异步压缩…同时继续录像"）。
 *
 * 现实约束：CameraX 不支持无缝切段，相邻段之间有约 100–300ms 空隙，
 * 拼接处会有轻微跳帧；要逐帧无缝需改用编码器直录（M7 再评估）。
 */
class MonitorSession(
    private val context: Context,
    private val camera: CameraController,
    private val storage: StorageManager,
    private val scope: CoroutineScope,
    /** 每段的录制时长（秒）。 */
    private val segmentSeconds: Int,
    /** 需要压缩到的目标尺寸；null 表示当前档位是原生档，不压缩。 */
    private val compressionTarget: Pair<Int, Int>?,
    /** 状态回调：已录段数、压缩中数量、当前提示。 */
    private val onProgress: (segments: Int, compressing: Int, status: String) -> Unit,
    private val cameraMutex: Mutex
) {

    private val segmentFiles = mutableListOf<File>()
    private val compressJobs = mutableListOf<Deferred<File>>()

    @Volatile
    private var active = true

    fun requestStop() {
        active = false
    }

    /**
     * 录一段到缓存文件。返回是否成功（失败也继续下一段，不整体崩）。
     */
    private suspend fun recordOneSegment(index: Int): File? {
        val file = File(camera.cacheDirectory, "monitor_${UUID.randomUUID()}.mp4")
        val durationMs = segmentSeconds * 1000L
        // 录像通道有时还被预录环形缓冲占着（抛错文本含「已有录像正在进行」），
        // 这里重试几次，给它一点释放时间，别让整段录制直接失败。
        var attempt = 0
        while (attempt < 4) {
            val outcome = runCatching {
                cameraMutex.withLock { camera.recordSegmentToFile(file, durationMs, requireImageCapture = false) }
            }
            val segment = outcome.getOrNull()
            if (segment != null) {
                val video = segment.getOrNull()
                if (video != null && video.sizeBytes > 0L && file.exists()) return file
            }
            val message = outcome.exceptionOrNull()?.message
                ?: segment?.exceptionOrNull()?.message
                ?: ""
            attempt++
            Log.w(TAG, "录制第 ${index + 1} 段未成功（第 $attempt 次）：$message")
            delay(1500)
        }
        return null
    }

    /**
     * 主循环：一直录到达标或停止。
     * 返回拼接后的成品文件（没有段时返回 null）。
     */
    suspend fun run(): File? {
        var index = 0
        while (active) {
            onProgress(segmentFiles.size, compressJobs.count { !it.isCompleted }, "录制第 ${index + 1} 段…")
            val file = recordOneSegment(index)
            if (file == null) {
                onProgress(segmentFiles.size, compressJobs.count { !it.isCompleted }, "第 ${index + 1} 段录制失败，3 秒后重试")
                delay(3000)
                continue
            }
            index++
            segmentFiles += file

            // 每段录完立刻丢进后台压缩队列（不阻塞下一段录制）
            if (compressionTarget != null) {
                val (w, h) = compressionTarget
                val job = scope.async {
                    compressSegment(file, w, h)
                }
                compressJobs += job
            }
            onProgress(
                segmentFiles.size,
                compressJobs.count { !it.isCompleted },
                "已录 ${segmentFiles.size} 段（每段 ${segmentSeconds} 秒）"
            )
            delay(150)
        }

        onProgress(segmentFiles.size, compressJobs.count { !it.isCompleted }, "等待压缩完成…")
        val ready = mutableListOf<File>()
        compressJobs.forEach { job ->
            runCatching { ready += job.await() }
                .onFailure { Log.w(TAG, "监控分段压缩失败，回退原段", it) }
        }
        // 压缩失败的那些段用原文件兜底，保证不丢内容
        if (ready.size != segmentFiles.size) {
            ready.clear()
            segmentFiles.forEach { original ->
                val compressed = File(original.parentFile, original.nameWithoutExtension + "_c.mp4")
                ready += if (compressed.exists() && compressed.length() > 0) compressed else original
            }
        }
        return concatAll(ready)
    }

    private suspend fun compressSegment(source: File, width: Int, height: Int): File = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val out = File(source.parentFile, source.nameWithoutExtension + "_c.mp4")
        val result = VideoTranscoder.transcode(context, Uri.fromFile(source), width, height, out)
        if (result == null || !out.exists() || out.length() <= 0L) {
            // 压缩失败就保留原段（调用方会用原文件兜底）
            throw IllegalStateException("压缩失败：${source.name}")
        }
        source.delete()
        out
    }

    private suspend fun concatAll(files: List<File>): File? {
        if (files.isEmpty()) return null
        if (files.size == 1) return files.first()
        onProgress(files.size, 0, "正在拼接 ${files.size} 段…")
        val out = File(camera.cacheDirectory, "monitor_merged_${UUID.randomUUID()}.mp4")
        val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { Mp4Concat.concat(files, out) }.getOrNull()
        }
        if (result == null || !out.exists() || out.length() <= 0L) {
            Log.w(TAG, "监控拼接失败，保留分段")
            return null
        }
        // 拼接成功才清理分段，失败则保留以便用户手动取回
        files.forEach { runCatching { it.delete() } }
        return out
    }

    fun cleanupOnFailure() {
        // 拼接失败时把分段留在缓存里没意义，直接清掉避免占空间
        segmentFiles.forEach { runCatching { it.delete() } }
    }

    companion object {
        private const val TAG = "MonitorSession"
    }
}
