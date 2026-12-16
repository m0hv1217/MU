package com.example.visualrecorder.ai

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 把识别结果"尽力而为"地推给电脑。
 *
 * 识别结果推 /ai 失败会自动重试（最多 3 次，间隔 1s、2s），仍失败也不阻塞录制——
 * 手机本地 `ai_outbox.jsonl` 已经留着最近 200 条，电脑下次用 `/api/v1/ai/recent` 补拉即可。
 * 共享状态上报 /status 走独立线程，不阻塞识别结果推送。
 */
object ResultPusher {

    private const val TAG = "ResultPusher"
    private const val TIMEOUT_MS = 4000
    private const val MAX_ATTEMPTS = 3

    /** 识别结果推送队列（独立单线程，重试期间不阻塞其它任务）。 */
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "result-pusher").apply { isDaemon = true }
    }

    /** 共享状态上报队列（独立单线程，绝不阻塞识别结果推送）。 */
    private val statusExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "result-status-pusher").apply { isDaemon = true }
    }

    @Volatile
    private var target: String = ""

    /** 设置里改了地址就调这里；空字符串表示关闭推送。 */
    fun setTarget(url: String) {
        target = url.trim()
        if (target.isNotEmpty()) Log.i(TAG, "识别结果将推送到：$target")
        else Log.i(TAG, "识别结果推送已关闭")
    }

    fun currentTarget(): String = target

    /** 后台推一条识别结果到 /ai；最多 3 次尝试（间隔 1s、2s），没设地址就直接跳过。 */
    fun push(payload: String) {
        val url = target
        if (url.isEmpty()) return
        executor.execute {
            var lastError: Throwable? = null
            for (attempt in 1..MAX_ATTEMPTS) {
                val error = runCatching { post(url, "/ai", payload) }.exceptionOrNull()
                if (error == null) {
                    if (attempt == 1) {
                        Log.i(TAG, "已推送一条识别结果给电脑")
                    } else {
                        Log.i(TAG, "重试 ${attempt - 1} 次后推送成功（已推送一条识别结果给电脑）")
                    }
                    return@execute
                }
                lastError = error
                if (attempt < MAX_ATTEMPTS) {
                    val waitMs = if (attempt == 1) 1000L else 2000L
                    Log.w(TAG, "推送识别结果失败（第 $attempt 次），${waitMs}ms 后重试：${error.javaClass.simpleName}: ${error.message}")
                    runCatching { Thread.sleep(waitMs) }
                }
            }
            Log.w(TAG, "推送 ${MAX_ATTEMPTS} 次失败（不影响录制，等电脑来拉）：${lastError?.javaClass?.simpleName}: ${lastError?.message}")
        }
    }

    /** 后台上报共享状态到 /status（独立队列）；失败重试 2 次，日志记录结果。 */
    fun pushStatus(payload: String) {
        val url = target
        if (url.isEmpty()) return
        statusExecutor.execute {
            var lastError: Throwable? = null
            for (attempt in 1..MAX_ATTEMPTS) {
                val error = runCatching { post(url, "/status", payload) }.exceptionOrNull()
                if (error == null) {
                    Log.i(TAG, "状态已上报给电脑")
                    return@execute
                }
                lastError = error
                if (attempt < MAX_ATTEMPTS) {
                    runCatching { Thread.sleep(if (attempt == 1) 1000L else 2000L) }
                }
            }
            Log.i(TAG, "状态上报失败：${lastError?.javaClass?.simpleName}: ${lastError?.message}")
        }
    }

    private fun post(base: String, path: String, payload: String) {
        val endpoint = base.trimEnd('/') + path
        val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) error("HTTP $code")
        } finally {
            runCatching { connection.disconnect() }
        }
    }
}
