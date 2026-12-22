package com.example.visualrecorder.hive.android

import android.util.Log
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.audio.LiveAudioSource
import com.example.visualrecorder.hive.core.HiveMediaProvider
import com.example.visualrecorder.hive.core.HiveMediaResult
import kotlinx.coroutines.runBlocking

/**
 * 无线蜂群版手机麦克风 / 摄像头（v2.13）的 Android 媒体实现。
 *
 * 前置口径（文档 / QA 均按此）：
 * - 麦克风：只复用 [LiveAudioSource] 单例（subscribe/take/touch/ensureRunning，30 秒无人取自动停），
 *   **不新建 AudioRecord**。要求 MU 在前台，或已打开设置里的「USB 外接（给电脑当麦克风/摄像头）」；
 *   Android 14 后台无前台服务时录不到 → 返回中文错误（503 unavailable）。
 * - 摄像头：复用 USB 外接同一个拍照路径（`app.attachHost.ensureAttachCamera()` + `latestAttachFrame()`，
 *   最多等 [FRAME_WAIT_TIMEOUT_MS]）。**不用插线，但必须先在 MU 设置页打开「USB 外接」开关**；
 *   不放宽 attachActive、不新增前台服务类型。
 */
class HiveMedia(private val app: MuApplication) : HiveMediaProvider {

    private val micLock = Any()
    private var micSub: LiveAudioSource.Subscription? = null

    override fun micChunk(ms: Int): HiveMediaResult {
        if (ms <= 0) return HiveMediaResult.Fail("ms 不合法", retryable = false)
        synchronized(micLock) {
            return try {
                captureMic(ms)
            } catch (e: SecurityException) {
                Log.w(TAG, "mic.chunk 被系统拦截", e)
                HiveMediaResult.Fail("手机在后台，请解锁并回到 MU（或打开设置里的「USB 外接」）", retryable = true)
            } catch (t: Throwable) {
                Log.w(TAG, "mic.chunk 失败", t)
                HiveMediaResult.Fail("读取麦克风失败：${t.message ?: t.javaClass.simpleName}", retryable = true)
            }
        }
    }

    override fun cameraJpeg(): HiveMediaResult {
        val host = app.attachHost
            ?: return HiveMediaResult.Fail("请先把 MU 打开一次", retryable = true)
        if (!app.usbAttachActive.get()) {
            return HiveMediaResult.Fail("手机上请先在设置里打开「USB 外接」开关（不用插线）", retryable = true)
        }
        val ensured = try {
            runBlocking { host.ensureAttachCamera() }
        } catch (e: SecurityException) {
            Log.w(TAG, "camera.snapshot 被系统拦截", e)
            return HiveMediaResult.Fail("手机把相机拦住了，请解锁并回到 MU", retryable = true)
        } catch (t: Throwable) {
            Log.w(TAG, "camera.snapshot 打开相机失败", t)
            return HiveMediaResult.Fail("相机打开失败：${t.message ?: t.javaClass.simpleName}", retryable = true)
        }
        if (ensured.isFailure) {
            return HiveMediaResult.Fail(ensured.exceptionOrNull()?.message ?: "相机不可用", retryable = true)
        }
        val deadline = System.currentTimeMillis() + FRAME_WAIT_TIMEOUT_MS
        var frame = runCatching { host.latestAttachFrame() }.getOrNull()
        while (frame == null && System.currentTimeMillis() < deadline) {
            if (!app.usbAttachActive.get()) {
                return HiveMediaResult.Fail("USB 外接已关闭", retryable = true)
            }
            try {
                Thread.sleep(40L)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return HiveMediaResult.Fail("等待相机画面被中断", retryable = true)
            }
            frame = runCatching { host.latestAttachFrame() }.getOrNull()
        }
        if (frame == null || frame.isEmpty()) {
            return HiveMediaResult.Fail("无画面", retryable = true)
        }
        return HiveMediaResult.Bytes(frame)
    }

    /** 取够 ms 毫秒的 16 kHz 单声道 s16le PCM（恰好 32*ms 字节）；等待上限 ms+800 ms。 */
    private fun captureMic(ms: Int): HiveMediaResult {
        val wantBytes = 2 * LiveAudioSource.SAMPLE_RATE * ms / 1000
        val wantSamples = wantBytes / 2
        LiveAudioSource.touch()
        if (!LiveAudioSource.isRunning() && !LiveAudioSource.ensureRunning()) {
            return HiveMediaResult.Fail(LiveAudioSource.errorText() ?: "麦克风打不开", retryable = true)
        }
        val sub = micSub ?: LiveAudioSource.subscribe().also { micSub = it }
        val out = ShortArray(wantSamples)
        var filled = 0
        // 已有积压：只保留最新 200 ms，避免麦克风被别的消费者开着时一次返回几秒前的旧声音
        val maxCarrySamples = LiveAudioSource.SAMPLE_RATE / 5
        val first = sub.take()
        if (first != null && first.isNotEmpty()) {
            val start = if (first.size > maxCarrySamples) first.size - maxCarrySamples else 0
            val copy = minOf(first.size - start, wantSamples)
            System.arraycopy(first, start, out, 0, copy)
            filled = copy
        }
        val deadline = System.currentTimeMillis() + ms + 800L
        var micRestarts = 0
        while (filled < wantSamples) {
            if (System.currentTimeMillis() >= deadline) {
                return HiveMediaResult.Fail("麦克风没在出声（可能被占用、没权限或被系统静音）", retryable = true)
            }
            LiveAudioSource.touch()
            if (!LiveAudioSource.isRunning()) {
                if (micRestarts >= 1) {
                    return HiveMediaResult.Fail(
                        LiveAudioSource.errorText() ?: "麦克风没在出声（可能被占用、没权限或被系统静音）",
                        retryable = true
                    )
                }
                micRestarts++
                try {
                    Thread.sleep(30L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return HiveMediaResult.Fail("麦克风读取被中断", retryable = true)
                }
                if (!LiveAudioSource.isRunning() && !LiveAudioSource.ensureRunning()) {
                    return HiveMediaResult.Fail(LiveAudioSource.errorText() ?: "麦克风打不开", retryable = true)
                }
            }
            val chunk = sub.take()
            if (chunk == null || chunk.isEmpty()) {
                try {
                    Thread.sleep(10L)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return HiveMediaResult.Fail("麦克风读取被中断", retryable = true)
                }
                continue
            }
            val copy = minOf(chunk.size, wantSamples - filled)
            System.arraycopy(chunk, 0, out, filled, copy)
            filled += copy
        }
        return HiveMediaResult.Bytes(pcm16Le(out))
    }

    /** 16-bit 小端 PCM 字节。 */
    private fun pcm16Le(samples: ShortArray): ByteArray {
        val bytes = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val v = samples[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    companion object {
        private const val TAG = "HiveMedia"
        private const val FRAME_WAIT_TIMEOUT_MS = 2_000L
    }
}