package com.example.visualrecorder.video

import android.content.Context
import android.util.Log
import com.example.visualrecorder.camera.CameraController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 设置独立保存，避免为了一个开关改动现有参数模型的调用链。
 * 默认开启；关闭时 EventController 会完全走 v2 的只录触发后路径。
 */
object PrerollSettings {
    private const val PREFERENCES_NAME = "visual_recorder_preroll"
    private const val KEY_ENABLED = "keep_preroll_enabled"
    private const val DEFAULT_ENABLED = true

    private val _enabled = MutableStateFlow(DEFAULT_ENABLED)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    @Volatile
    private var loaded = false

    @Synchronized
    fun load(context: Context) {
        if (loaded) return
        val prefs = context.applicationContext.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        _enabled.value = prefs.getBoolean(KEY_ENABLED, DEFAULT_ENABLED)
        loaded = true
    }

    fun isEnabled(): Boolean = _enabled.value

    fun setEnabled(context: Context, enabled: Boolean) {
        load(context)
        _enabled.value = enabled
        context.applicationContext
            .getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
    }
}

/**
 * 在 SAMPLING 期间循环录 4 秒小段，只保留最近 3 段（约 12 秒）。
 *
 * 段文件只放在 cacheDir/preroll 下。触发放录时先停当前段并等待 Finalize，
 * 再把最近几段交给 EventController；合并结束后由 EventController 删除。
 */
class PrerollRecorder(
    private val camera: CameraController,
    cacheDir: File,
    private val segmentDurationMs: Long = SEGMENT_DURATION_MS,
    private val maxSegments: Int = MAX_SEGMENTS,
    private val onError: (Throwable) -> Unit = {}
) {
    private val directory = File(cacheDir, DIRECTORY_NAME)
    private val stateLock = Any()
    private val segments = ArrayDeque<File>()
    private var loopJob: Job? = null
    private val sequence = AtomicInteger(0)

    @Volatile
    private var running = false

    fun isRunning(): Boolean = synchronized(stateLock) {
        running && loopJob?.isActive == true
    }

    /** 必须在调用前确认相机和预览已成功启动。 */
    fun start(scope: CoroutineScope) {
        synchronized(stateLock) {
            if (running) return
            cleanupDirectoryLocked()
            segments.clear()
            directory.mkdirs()
            running = true
            sequence.set(0)
            loopJob = scope.launch(Dispatchers.IO) { recordLoop() }
        }
    }

    private suspend fun recordLoop() {
        val thisJob = currentCoroutineContext()[Job]
        var consecutiveFailures = 0
        try {
            while (currentCoroutineContext().isActive) {
                if (!synchronized(stateLock) { running }) break
                val file = File(
                    directory,
                    "preroll_${TIME_FORMAT.format(Date())}_${sequence.incrementAndGet()}.mp4"
                )
                val result = camera.recordSegmentToFile(file, segmentDurationMs)
                val error = result.exceptionOrNull()
                if (error == null) {
                    val video = result.getOrNull()
                    if (video != null && video.durationMs > 0L && file.exists() && file.length() > 0L) {
                        var removed: File? = null
                        synchronized(stateLock) {
                            segments.addLast(file)
                            while (segments.size > maxSegments) {
                                removed = segments.removeFirst()
                            }
                        }
                        removed?.delete()
                        consecutiveFailures = 0
                    } else {
                        file.delete()
                    }
                } else {
                    file.delete()
                    if (error is CancellationException) throw error
                    consecutiveFailures++
                    Log.w(TAG, "预录分段失败（连续 $consecutiveFailures 次）", error)
                    onError(error)
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        synchronized(stateLock) { running = false }
                        break
                    }
                    delay(ERROR_RETRY_DELAY_MS)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "预录循环异常", t)
            onError(t)
            synchronized(stateLock) { running = false }
        } finally {
            synchronized(stateLock) {
                if (loopJob === thisJob) {
                    loopJob = null
                }
            }
        }
    }

    /**
     * 停止当前段并等待它完成 Finalize，然后返回时间顺序的最近分段。
     * 返回的文件由调用方负责在合并/降级完成后删除。
     */
    suspend fun stopAndTakeSegments(): List<File> {
        val job = synchronized(stateLock) {
            running = false
            loopJob
        }
        // 取消尚未完成的当前段，避免触发瞬间还要干等最多 4 秒。
        // 已完成的最近段仍保留，当前段由 CameraController 的取消清理负责删除。
        job?.cancel()
        camera.stopActiveRecording()
        job?.join()
        return synchronized(stateLock) {
            segments.toList().also { segments.clear() }
        }.filter { it.exists() && it.length() > 0L }
    }

    /** 停止预录并把缓存目录中的所有临时段清理掉。 */
    suspend fun stopAndClear() {
        val files = stopAndTakeSegments()
        files.forEach { it.delete() }
        synchronized(stateLock) {
            segments.clear()
            cleanupDirectoryLocked()
        }
    }

    /** 拼接成功、失败或降级后都必须调用。 */
    fun deleteSegments(files: List<File>) {
        files.forEach { file -> runCatching { file.delete() } }
        synchronized(stateLock) { cleanupDirectoryLocked() }
    }

    fun requestStop() {
        synchronized(stateLock) { running = false }
        camera.stopActiveRecording()
    }

    private fun cleanupDirectoryLocked() {
        runCatching {
            directory.listFiles()?.forEach { file -> file.delete() }
        }.onFailure { Log.w(TAG, "清理预录缓存失败", it) }
    }

    private companion object {
        const val TAG = "PrerollRecorder"
        const val DIRECTORY_NAME = "preroll"
        const val SEGMENT_DURATION_MS = 4_000L
        const val MAX_SEGMENTS = 3
        const val MAX_CONSECUTIVE_FAILURES = 3
        const val ERROR_RETRY_DELAY_MS = 500L
        val TIME_FORMAT = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
    }
}