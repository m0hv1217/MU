package com.example.visualrecorder.ai

import android.util.Log
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * 把识别结果"尽力而为"地推给电脑。
 *
 * 设计取舍：**失败绝不阻塞录制、也不重试队列**——手机本地 `ai_outbox.jsonl` 已经留着
 * 最近 200 条，电脑下次用 `/api/v1/ai/recent` 补拉即可拿到。所以这里只做"能推就推"。
 */
object ResultPusher {

    private const val TAG = "ResultPusher"
    private const val TIMEOUT_MS = 4000

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "result-pusher").apply { isDaemon = true }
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

    /** 后台推一条；没设地址就直接跳过。 */
    fun push(payload: String) {
        val url = target
        if (url.isEmpty()) return
        executor.execute {
            runCatching { post(url, payload) }
                .onSuccess { Log.i(TAG, "已推送一条识别结果给电脑") }
                .onFailure { Log.i(TAG, "推送失败（不影响录制，等电脑来拉）：${it.javaClass.simpleName}") }
        }
    }

    private fun post(base: String, payload: String) {
        val endpoint = base.trimEnd('/') + "/ai"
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
