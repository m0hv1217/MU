package com.example.visualrecorder.streamtest

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.hive.HiveUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

data class StreamProbeLine(
    val ok: Boolean,
    val text: String
)

data class StreamProbeResult(
    val summary: List<StreamProbeLine>,
    val detail: List<String>,
    val verdictOk: Boolean,
    val verdict: String
)

object StreamTestFiles {
    const val APP_VERSION = "2.11"
    const val DIRECTORY_NAME = "streamtest"
    const val FILE_PREFIX = "streamtest_"

    fun root(context: Context): File {
        val base = context.getExternalFilesDir(DIRECTORY_NAME)
            ?: File(context.filesDir, DIRECTORY_NAME)
        if (!base.exists()) base.mkdirs()
        return base
    }

    fun logsDir(context: Context): File {
        val dir = File(root(context), "logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun timestamp(): String = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    fun clock(): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())

    fun dateTime(): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    fun uniqueFile(dir: File, base: String, ext: String): File {
        if (!dir.exists()) dir.mkdirs()
        var file = File(dir, "$base.$ext")
        var index = 2
        while (file.exists()) {
            file = File(dir, "${base}_${index}.$ext")
            index++
        }
        return file
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe >= 1024L * 1024L * 1024L ->
                String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
            safe >= 1024L * 1024L ->
                String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
        }
    }

    fun formatDuration(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        return String.format(Locale.US, "%02d:%02d", totalSec / 60L, totalSec % 60L)
    }

    fun formatTimer(ms: Long): String {
        val safe = ms.coerceAtLeast(0L)
        val totalSec = safe / 1000L
        val tenths = (safe % 1000L) / 100L
        return String.format(Locale.US, "%02d:%02d.%d", totalSec / 60L, totalSec % 60L, tenths)
    }

    fun testFileCount(root: File): Int =
        root.listFiles { f -> f.isFile && f.name.startsWith(FILE_PREFIX) }?.size ?: 0
}

object StreamTestProbe {

    const val PING_URL = "http://127.0.0.1:9100/api/streamtest/ping"
    const val PING_CONNECT_TIMEOUT_MS = 1500
    const val PING_READ_TIMEOUT_MS = 1500
    const val NODE_CONNECT_TIMEOUT_MS = 1500
    const val USB_ATTACH_PORT = 8935
    const val SHARE_PORT = 8899
    private const val LOG_SCREEN_LIMIT = 200

    private data class PingResult(
        val reachable: Boolean,
        val httpCode: Int?,
        val elapsedMs: Long,
        val app: String?,
        val name: String?,
        val version: String?,
        val platform: String?,
        val rawBody: String?,
        val error: String?
    )

    suspend fun probeUsb(context: Context): StreamProbeResult = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val detail = ArrayList<String>()
        val summary = ArrayList<StreamProbeLine>()

        val plugged = runCatching {
            ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        }.getOrElse { -1 }
        val usbConnected = plugged == BatteryManager.BATTERY_PLUGGED_USB
        summary += StreamProbeLine(
            ok = usbConnected,
            text = if (usbConnected) "设备连接：已检测到 USB 连接（USB 供电）" else "设备连接：未检测到 USB 连接"
        )
        detail += "步骤=设备连接；EXTRA_PLUGGED=$plugged；BATTERY_PLUGGED_USB=${BatteryManager.BATTERY_PLUGGED_USB}；" +
            "usbConnected=$usbConnected；备注=部分充电器也可能上报 USB"

        val ping = httpPing()
        val displayName = ping.name?.takeIf { it.isNotBlank() }
        val displayPlatform = ping.platform?.takeIf { it.isNotBlank() }
        val displayVersion = ping.version?.takeIf { it.isNotBlank() }
        val objectText = if (ping.reachable) {
            buildString {
                append(displayName ?: "电脑端助手")
                val meta = ArrayList<String>()
                if (displayPlatform != null) meta += displayPlatform
                if (displayVersion != null) meta += "助手 v$displayVersion"
                if (meta.isNotEmpty()) append("（${meta.joinToString("，")}）")
            }
        } else {
            "未识别到电脑端助手（可能接的是充电器，或电脑上助手没开/未接入）"
        }
        summary += StreamProbeLine(ok = ping.reachable, text = "连接对象：$objectText")
        detail += "步骤=9100探测；url=${PING_URL}；connectTimeoutMs=$PING_CONNECT_TIMEOUT_MS；" +
            "readTimeoutMs=$PING_READ_TIMEOUT_MS；httpCode=${ping.httpCode ?: "无"}；elapsedMs=${ping.elapsedMs}；" +
            "reachable=${ping.reachable}；app=${ping.app ?: "缺失"}；name=${ping.name ?: "缺失"}；" +
            "version=${ping.version ?: "缺失"}；platform=${ping.platform ?: "缺失"}；error=${ping.error ?: "无"}；" +
            "rawBody=${ping.rawBody ?: "空"}"

        val app = ctx as? MuApplication
        val usbAttachActive = app?.usbAttachActive?.get() == true
        val attachServerRunning = app?.attachServer?.isRunning == true
        val attachOn = usbAttachActive && attachServerRunning
        val statusText = "连接状态：USB 外接服务 $USB_ATTACH_PORT ${if (attachOn) "已开启" else "未开启"}；" +
            "探测通道 127.0.0.1:9100 ${if (ping.reachable) "通" else "不通"}（${ping.elapsedMs} ms）"
        summary += StreamProbeLine(ok = ping.reachable, text = statusText)
        detail += "步骤=外接/探测通道；usbAttachActive=$usbAttachActive；attachServer.isRunning=$attachServerRunning；" +
            "port=$USB_ATTACH_PORT；pingReachable=${ping.reachable}；pingElapsedMs=${ping.elapsedMs}"

        val softwareText = if (ping.reachable) {
            val name = displayName ?: "Windows 家庭助手"
            name + (displayVersion?.let { "（v$it）" } ?: "")
        } else {
            "未检测到支持的软件"
        }
        summary += StreamProbeLine(ok = ping.reachable, text = "支持的软件：$softwareText")
        detail += "步骤=支持的软件；判定条件=HTTP 200 且 app==assistant；result=$softwareText"

        val reasons = ArrayList<String>()
        if (!usbConnected) reasons += "未检测到 USB 连接"
        if (!ping.reachable) reasons += "未识别到电脑端助手（9100 不通）"
        val available = usbConnected && ping.reachable
        val verdict = if (available) {
            "USB 推流：可用"
        } else {
            "USB 推流：不可用（原因：${reasons.joinToString("；")}）"
        }
        summary += StreamProbeLine(ok = available, text = "结论：$verdict")
        detail += "结论=$verdict；available=$available；attachServiceOn=$attachOn"

        StreamProbeResult(summary, detail, available, verdict)
    }

    private fun httpPing(): PingResult {
        val startNs = System.nanoTime()
        var code: Int? = null
        var body: String? = null
        var error: String? = null
        var connection: HttpURLConnection? = null
        try {
            val url = URL(PING_URL)
            connection = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = PING_CONNECT_TIMEOUT_MS
                readTimeout = PING_READ_TIMEOUT_MS
                useCaches = false
                instanceFollowRedirects = false
            }
            code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        } catch (t: Throwable) {
            error = "${t.javaClass.simpleName}: ${t.message ?: "无错误信息"}"
        } finally {
            runCatching { connection?.disconnect() }
        }
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs).coerceAtLeast(0L)
        val json = body?.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()
        }
        val appValue = json?.optString("app")?.takeIf { it.isNotBlank() }
        val name = json?.optString("name")?.takeIf { it.isNotBlank() }
        val version = json?.optString("version")?.takeIf { it.isNotBlank() }
        val platform = json?.optString("platform")?.takeIf { it.isNotBlank() }
        val reachable = code == 200 && appValue == "assistant"
        if (code == 200 && !reachable && error == null) {
            error = "HTTP 200 但响应不是 app=assistant"
        }
        return PingResult(reachable, code, elapsedMs, appValue, name, version, platform, body, error)
    }

    suspend fun probeLan(context: Context, hiveState: HiveUiState): StreamProbeResult = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val detail = ArrayList<String>()
        val summary = ArrayList<StreamProbeLine>()

        var wifiConnected = false
        var ipv4: String? = null
        var wifiError: String? = null
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val network = cm?.activeNetwork
            val caps = if (network != null) cm?.getNetworkCapabilities(network) else null
            wifiConnected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            if (wifiConnected) {
                val link = cm?.getLinkProperties(network)
                ipv4 = link?.linkAddresses
                    ?.mapNotNull { it.address as? Inet4Address }
                    ?.firstOrNull { !it.isLoopbackAddress }
                    ?.hostAddress
            }
        } catch (t: Throwable) {
            wifiError = "${t.javaClass.simpleName}: ${t.message ?: "无错误信息"}"
        }

        val wifiText = when {
            !wifiConnected -> "Wi‑Fi：未连接 Wi‑Fi"
            ipv4.isNullOrBlank() -> "Wi‑Fi：已连接（未获取到 IPv4）"
            else -> "Wi‑Fi：已连接 $ipv4"
        }
        summary += StreamProbeLine(ok = wifiConnected, text = wifiText)
        detail += "步骤=Wi‑Fi；wifiConnected=$wifiConnected；ipv4=${ipv4 ?: "无"}；error=${wifiError ?: "无"}"

        val nodes = hiveState.discovered
        var reachableCount = 0
        if (nodes.isEmpty()) {
            summary += StreamProbeLine(
                ok = false,
                text = "未发现蜂群节点（蜂群未开启/未发现）"
            )
            detail += "步骤=蜂群节点；hiveState.enabled=${hiveState.enabled}；hiveState.running=${hiveState.running}；discovered=0"
        } else {
            nodes.forEach { node ->
                val t0 = System.nanoTime()
                var reachable = false
                var err: String? = null
                try {
                    Socket().use { socket ->
                        socket.connect(InetSocketAddress(node.address, node.port), NODE_CONNECT_TIMEOUT_MS)
                        reachable = true
                    }
                } catch (t: Throwable) {
                    err = "${t.javaClass.simpleName}: ${t.message ?: "无错误信息"}"
                }
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0).coerceAtLeast(0L)
                if (reachable) reachableCount++
                summary += StreamProbeLine(
                    ok = reachable,
                    text = "${node.name}（${node.address}:${node.port}）${if (reachable) "可达" else "不可达"}（$elapsedMs ms）"
                )
                detail += "步骤=蜂群节点；nodeId=${node.nodeId}；name=${node.name}；address=${node.address}；port=${node.port}；" +
                    "pairing=${node.pairing}；lastHeardMs=${node.lastHeardMs}；timeoutMs=$NODE_CONNECT_TIMEOUT_MS；" +
                    "reachable=$reachable；elapsedMs=$elapsedMs；error=${err ?: "无"}"
            }
            detail += "步骤=蜂群节点汇总；hiveState.enabled=${hiveState.enabled}；hiveState.running=${hiveState.running}；" +
                "discovered=${nodes.size}；reachable=$reachableCount"
        }

        val app = ctx as? MuApplication
        val shareRunning = app?.shareServer?.isRunning == true
        val sharePort = app?.shareServer?.currentInfo?.port ?: SHARE_PORT
        summary += StreamProbeLine(
            ok = shareRunning,
            text = "本机共享服务：${if (shareRunning) "已开启（端口 $sharePort）" else "未开启"}"
        )
        detail += "步骤=本机共享服务；shareServer.isRunning=$shareRunning；port=$sharePort；默认端口=$SHARE_PORT"

        val reasons = ArrayList<String>()
        if (!wifiConnected) reasons += "未连接 Wi‑Fi"
        if (nodes.isEmpty()) {
            reasons += if (hiveState.enabled || hiveState.running) "未发现蜂群节点" else "蜂群未开启/未发现节点"
        } else if (reachableCount == 0) {
            reasons += "蜂群节点均不可达"
        }
        val available = wifiConnected && reachableCount > 0
        val verdict = if (available) {
            "局域网推流：可用（Wi‑Fi ✓ + 有可达蜂群节点）"
        } else {
            "局域网推流：不可用（原因：${reasons.joinToString("；")}）"
        }
        summary += StreamProbeLine(ok = available, text = "结论：$verdict")
        detail += "结论=$verdict；available=$available；wifiConnected=$wifiConnected；reachableNodes=$reachableCount"

        StreamProbeResult(summary, detail, available, verdict)
    }

    @Suppress("DEPRECATION")
    suspend fun probeBluetooth(context: Context): StreamProbeResult = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val detail = ArrayList<String>()
        val summary = ArrayList<StreamProbeLine>()
        val permissionGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED
        detail += "步骤=权限；sdk=${Build.VERSION.SDK_INT}；BLUETOOTH_CONNECT granted=$permissionGranted"

        if (!permissionGranted) {
            summary += StreamProbeLine(false, "蓝牙状态：未授权（未检测）")
        } else {
            try {
                val adapter = BluetoothAdapter.getDefaultAdapter()
                if (adapter == null) {
                    summary += StreamProbeLine(false, "蓝牙：设备不支持蓝牙")
                    detail += "步骤=适配器；adapter=null"
                } else {
                    val enabled = adapter.isEnabled
                    summary += StreamProbeLine(enabled, "蓝牙：${if (enabled) "已开启" else "已关闭"}")
                    detail += "步骤=适配器；adapter=${adapter.name ?: "未命名"}；enabled=$enabled"
                    val bonded = runCatching { adapter.bondedDevices }.getOrNull()
                    if (bonded == null) {
                        summary += StreamProbeLine(false, "已配对设备：读取失败")
                        detail += "步骤=已配对设备；读取失败"
                    } else {
                        val names = bonded.map { device ->
                            device.name?.takeIf { it.isNotBlank() } ?: device.address
                        }.sorted()
                        val text = if (names.isEmpty()) {
                            "已配对设备：0 台"
                        } else {
                            "已配对设备：${bonded.size} 台（${names.joinToString("、")}）"
                        }
                        summary += StreamProbeLine(true, text)
                        detail += "步骤=已配对设备；count=${bonded.size}；devices=${names.joinToString(",")}"
                    }
                }
            } catch (t: Throwable) {
                val msg = "蓝牙状态：读取失败（${t.message ?: t.javaClass.simpleName}）"
                summary += StreamProbeLine(false, msg)
                detail += "步骤=适配器；error=${t.javaClass.name}: ${t.message ?: "无错误信息"}"
            }
        }

        summary += StreamProbeLine(false, "蓝牙推流通道：尚未开发")
        val verdict = "蓝牙推流：暂不可用（尚未开发）"
        summary += StreamProbeLine(false, "结论：$verdict")
        detail += "结论=$verdict；available=false"

        StreamProbeResult(summary, detail, false, verdict)
    }

    suspend fun probeLocal(context: Context): StreamProbeResult = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val detail = ArrayList<String>()
        val summary = ArrayList<StreamProbeLine>()
        val root = StreamTestFiles.root(ctx)
        val logs = StreamTestFiles.logsDir(ctx)
        val usable = runCatching { root.usableSpace }.getOrDefault(0L)
        var writable = false
        var writeError: String? = null
        try {
            if (!root.exists()) root.mkdirs()
            val probe = File(root, ".streamtest_write_probe_${System.currentTimeMillis()}")
            probe.writeText("ok", Charsets.UTF_8)
            writable = probe.exists() && probe.length() > 0L
            probe.delete()
        } catch (t: Throwable) {
            writeError = "${t.javaClass.simpleName}: ${t.message ?: "无错误信息"}"
        }
        val files = root.listFiles { f -> f.isFile && f.name.startsWith(StreamTestFiles.FILE_PREFIX) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
        val count = files.size
        val recentNames = files.take(10).joinToString(",") { it.name }

        summary += StreamProbeLine(
            ok = writable,
            text = "本地目录：${root.absolutePath} ${if (writable) "可写" else "不可写"}；" +
                "剩余空间 ${StreamTestFiles.formatBytes(usable)}；最近测试文件 $count 个"
        )
        val verdict = if (writable) {
            "本地保存：可用（最近测试文件 $count 个）"
        } else {
            "本地保存：不可用（目录不可写）"
        }
        detail += "步骤=本地目录；root=${root.absolutePath}；exists=${root.exists()}；canWrite=${root.canWrite()}；" +
            "writeProbe=$writable；writeError=${writeError ?: "无"}"
        detail += "步骤=空间；usableSpaceBytes=$usable；usableSpaceHuman=${StreamTestFiles.formatBytes(usable)}"
        detail += "步骤=测试文件计数；prefix=${StreamTestFiles.FILE_PREFIX}；count=$count；recent=$recentNames"
        detail += "步骤=日志目录；logs=${logs.absolutePath}"
        detail += "结论=$verdict；available=$writable"

        StreamProbeResult(summary, detail, writable, verdict)
    }

    fun saveDetailedLog(
        context: Context,
        detailLines: List<String>,
        screenSummary: List<String>,
        selectedCameraId: String,
        actualCameraId: String?
    ): File {
        val ctx = context.applicationContext
        val logs = StreamTestFiles.logsDir(ctx)
        val file = StreamTestFiles.uniqueFile(logs, "streamtest_log_${StreamTestFiles.timestamp()}", "txt")
        val content = buildString {
            appendLine("推流测试详细日志")
            appendLine("时间=${StreamTestFiles.dateTime()}")
            appendLine("app=${StreamTestFiles.APP_VERSION}")
            appendLine("model=${Build.MODEL}")
            appendLine("androidRelease=${Build.VERSION.RELEASE}")
            appendLine("androidSdk=${Build.VERSION.SDK_INT}")
            appendLine("selectedCameraId=${selectedCameraId.ifBlank { "(默认后置主摄)" }}")
            appendLine("actualCameraId=${actualCameraId ?: "(未绑定)"}")
            appendLine("streamtestRoot=${StreamTestFiles.root(ctx).absolutePath}")
            appendLine("logFile=${file.absolutePath}")
            appendLine()
            appendLine("==== 屏幕摘要（最多 $LOG_SCREEN_LIMIT 行，当前 ${screenSummary.size} 行）====")
            if (screenSummary.isEmpty()) appendLine("(暂无摘要)") else screenSummary.forEach { appendLine(it) }
            appendLine()
            appendLine("==== 详细探测记录（原始结果 / 设备 / 端口 / 地址 / 耗时 ms / 错误）====")
            if (detailLines.isEmpty()) appendLine("(尚无探测记录)") else detailLines.forEach { appendLine(it) }
        }
        file.writeText(content, Charsets.UTF_8)
        return file
    }
}
