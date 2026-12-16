package com.example.visualrecorder.share

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaMetadataRetriever
import android.media.MediaRecorder
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.Size
import com.example.visualrecorder.ai.ResultPusher
import com.example.visualrecorder.data.EventStore
import com.example.visualrecorder.data.NodeIdentityStore
import com.example.visualrecorder.storage.StorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/** 服务端对外暴露的一条事件元数据，不包含本机私有文件路径。 */
internal data class SharedEvent(
    val fileName: String,
    val createdAtMs: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val trigger: String,
    val token: String
)

internal data class SharedFileContent(
    val contentLength: Long,
    val inputStream: InputStream
)

internal data class ShareBinding(val port: Int)

/** 配对后持久化的设备 token 信息（文件：files/share_paired.json）。 */
internal data class PairedDeviceToken(
    val deviceId: String,
    val deviceName: String,
    val createdAt: Long
)

/** 本机可录制的一档分辨率；fps 取设备声明的最高帧率上界，仅作协商提示。 */
internal data class CameraResolution(val w: Int, val h: Int, val fps: Int)

/** hello 能力表最多回这么多档分辨率，避免列表过长。 */
private const val MAX_CAMERA_RESOLUTIONS = 12

/**
 * 纯 JVM 的极简 HTTP/1.1 服务（GET + 少量 POST）。Android 层只负责把 EventStore/MediaStore 接到两个回调上，
 * 因此同一套协议可以在主机 JVM 单元测试里真实起 socket 验证。
 *
 * 协议 v1：GET /api/v1/hello、POST /api/v1/pair、带 token 的 /api/v1/events 与 /api/v1/file。
 * 同时保留旧版 ?code= 的 /api/events 与 /file，便于一版过渡。
 */
internal class ShareHttpEngine(
    private val pairingCode: String,
    private val eventSource: () -> List<SharedEvent>,
    private val fileSource: (SharedEvent) -> SharedFileContent?,
    /** 生成首帧 JPEG 的 Android 回调；纯 JVM 测试可注入固定字节。返回 null 表示取不到画面。 */
    private val thumbnailSource: (SharedEvent) -> ByteArray? = { null },
    /** 缩略图落盘目录；为空时只返回生成结果，不做磁盘缓存。 */
    private val thumbnailCacheDir: File? = null,
    private val nodeId: String = "0000000000000000",
    private val nodeName: String = "目-MU 节点",
    private val freeBytes: () -> Long = { 0L },
    private val cameraResolutions: () -> List<CameraResolution> = { emptyList() },
    /** 返回监控直播的最新 JPEG；空实现让纯 JVM 测试可以注入固定帧。 */
    private val liveFrameSource: () -> ByteArray? = { null },
    /** 实时画面的能力描述（返回 JSON 对象）；assistant 据此决定怎么看画面。 */
    private val streamInfoSource: () -> String = { "{}" },
    /** 蜂群分工用：这台机器现在能提供什么（返回一段 JSON 对象）。 */
    private val capabilitySource: () -> String = { "{}" },
    /** 实时推理结果（给共享页右侧面板用，返回一段 JSON 对象）。 */
    private val aiStatusSource: () -> String = { "{}" },
    /** 识别结果增量（since 游标 → JSON），给电脑/assistant 取用。 */
    private val aiRecentSource: (Long) -> String = { "{}" },
    /** 启动时恢复的已配对 token（进程重启后仍然有效）。 */
    initialPaired: Map<String, PairedDeviceToken> = emptyMap(),
    /** 配对列表变化时回调（持久化到文件）。 */
    private val onPairedChanged: (Map<String, PairedDeviceToken>) -> Unit = {}
) {
    private val running = AtomicBoolean(false)
    private val secureRandom = SecureRandom()
    private val ownerToken = generateToken()
    private val whitelistLock = Any()
    private val whitelist = LinkedHashMap<String, PairedDeviceToken>()
    /** 按文件名串行化生成，避免同一张缩略图被并发重复解码。 */
    private val thumbnailLocks = ConcurrentHashMap<String, Any>()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var clientExecutor: ExecutorService? = null

    init {
        require(PAIRING_CODE_REGEX.matches(pairingCode)) { "配对码必须是 4 或 6 位数字" }
        synchronized(whitelistLock) { whitelist.putAll(initialPaired) }
    }

    @Synchronized
    fun start(preferredPort: Int = DEFAULT_PORT): ShareBinding {
        check(!running.get()) { "共享服务已经在运行" }
        var bound: ServerSocket? = null
        var chosenPort = 0
        var lastError: Throwable? = null
        val lastPort = minOf(preferredPort + PORT_SCAN_COUNT, 65535)
        for (port in preferredPort..lastPort) {
            try {
                val candidate = ServerSocket()
                candidate.reuseAddress = true
                candidate.bind(InetSocketAddress(port))
                bound = candidate
                chosenPort = port
                break
            } catch (t: Throwable) {
                lastError = t
            }
        }
        val socket = bound ?: throw IllegalStateException(
            "端口 $preferredPort-${minOf(preferredPort + PORT_SCAN_COUNT, 65535)} 均被占用",
            lastError
        )

        serverSocket = socket
        running.set(true)
        clientExecutor = Executors.newFixedThreadPool(CLIENT_THREADS) { runnable ->
            Thread(runnable, "VisualRecorder-Share-Client").apply { isDaemon = true }
        }
        acceptThread = Thread({ acceptLoop(socket) }, "VisualRecorder-Share-Accept").apply {
            isDaemon = true
            start()
        }
        return ShareBinding(chosenPort)
    }

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        clientExecutor?.shutdownNow()
        clientExecutor = null
        acceptThread = null
    }

    /** 仅供同一进程内的共享页按钮调用本机管理端点，不会发给外部设备。 */
    fun managementToken(): String = ownerToken

    fun pairedDeviceCount(): Int = synchronized(whitelistLock) {
        whitelist.values.map { it.deviceId }.toSet().size
    }

    /** 供本机界面按钮使用；网络端点仍要求携带有效 token。 */
    fun clearWhitelistInternal(): Int = synchronized(whitelistLock) {
        val removed = whitelist.size
        whitelist.clear()
        onPairedChanged(LinkedHashMap(whitelist))
        removed
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            val client = try {
                socket.accept()
            } catch (t: Throwable) {
                if (running.get()) {
                    // 单个 accept 失败不应让用户看到服务还开着但实际上已经死了。
                    running.set(false)
                }
                break
            }
            try {
                clientExecutor?.execute {
                    client.use { handleClient(it) }
                } ?: client.close()
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        runCatching {
            socket.soTimeout = SOCKET_TIMEOUT_MS
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))
            val requestLine = reader.readLine() ?: return@runCatching
            var headerBytes = requestLine.length
            var headerCount = 0
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                headerBytes += line.length + 2
                headerCount++
                if (headerBytes > MAX_HEADER_BYTES || headerCount > MAX_HEADERS) break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
                }
            }

            val output = BufferedOutputStream(socket.getOutputStream())
            if (headerBytes > MAX_HEADER_BYTES || headerCount > MAX_HEADERS) {
                writeText(output, 431, "请求头过大")
                return@runCatching
            }
            val pieces = requestLine.split(' ', limit = 3)
            if (pieces.size < 2) {
                writeText(output, 400, "请求格式错误")
                return@runCatching
            }
            val method = pieces[0].uppercase()
            val target = pieces[1]
            if (target.length > MAX_TARGET_LENGTH) {
                writeText(output, 414, "请求地址过长")
                return@runCatching
            }
            val rawPath = target.substringBefore('?', missingDelimiterValue = target)
            val queryText = target.substringAfter('?', missingDelimiterValue = "")
            val query = parseQuery(queryText)

            val contentLength = try {
                headers["content-length"]?.toIntOrNull() ?: 0
            } catch (_: Throwable) {
                -1
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                writeText(output, 413, "请求体过大")
                return@runCatching
            }
            val requestBody = if (method == "POST" && contentLength > 0) {
                readBody(reader, contentLength)
            } else {
                ""
            }
            if (requestBody == null) {
                writeText(output, 400, "请求体不完整")
                return@runCatching
            }

            route(
                output = output,
                method = method,
                rawPath = rawPath,
                query = query,
                requestBody = requestBody,
                requestHeaders = headers
            )
            output.flush()
        }
    }

    private fun route(
        output: OutputStream,
        method: String,
        rawPath: String,
        query: Map<String, String>,
        requestBody: String,
        requestHeaders: Map<String, String> = emptyMap()
    ) {
        when (rawPath) {
            "/", "/index.html" -> {
                if (!requireMethod(output, method, "GET")) return
                writeBytes(
                    output = output,
                    status = 200,
                    contentType = "text/html; charset=utf-8",
                    bytes = INDEX_HTML.toByteArray(StandardCharsets.UTF_8)
                )
            }

            "/api/v1/hello" -> {
                if (!requireMethod(output, method, "GET")) return
                // hello 是"自我介绍"，不含任何隐私内容；允许网页直接读（方便双击 html 查看），
                // 事件列表/文件下载仍然要配对码换来的 token。
                writeBytes(
                    output = output,
                    status = 200,
                    contentType = "application/json; charset=utf-8",
                    bytes = helloJson().toByteArray(StandardCharsets.UTF_8),
                    extraHeaders = "Access-Control-Allow-Origin: *\r\n"
                )
            }

            "/api/v1/pair" -> {
                if (!requireMethod(output, method, "POST")) return
                val suppliedCode = jsonString(requestBody, "code") ?: query["code"]
                if (!isPairingCodeAuthorized(suppliedCode)) {
                    writeJsonError(output, 401, "配对码错误或缺失")
                    return
                }

                val deviceId = jsonString(requestBody, "deviceId")?.trim()
                val deviceName = jsonString(requestBody, "deviceName")?.trim()
                if (deviceId.isNullOrBlank() || deviceId.length > MAX_DEVICE_ID_LENGTH || deviceName == null) {
                    writeJsonError(output, 400, "请求格式错误")
                    return
                }
                val token = pairDevice(
                    deviceId = deviceId,
                    deviceName = deviceName.ifBlank { "未知设备" }
                )
                if (token == null) {
                    writeJsonError(output, 507, "白名单已满")
                    return
                }
                writeJson(
                    output,
                    200,
                    "{\"token\":\"${jsonEscape(token)}\",\"expiresAt\":0}"
                )
            }

            "/api/v1/events" -> {
                if (!requireMethod(output, method, "GET")) return
                when (authenticateToken(query["token"])) {
                    TokenAuth.MISSING -> {
                        writeJsonError(output, 401, "缺少 token")
                        return
                    }
                    TokenAuth.INVALID -> {
                        writeJsonError(output, 403, "该设备未被允许连接")
                        return
                    }
                    TokenAuth.OK -> Unit
                }
                val events = eventSource()
                pruneOrphanedThumbnails(events)
                val json = eventsJson(events)
                writeBytes(output, 200, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
            }

            "/api/v1/file" -> {
                if (!requireMethod(output, method, "GET")) return
                when (authenticateToken(query["token"])) {
                    TokenAuth.MISSING -> {
                        writeJsonError(output, 401, "缺少 token")
                        return
                    }
                    TokenAuth.INVALID -> {
                        writeJsonError(output, 403, "该设备未被允许连接")
                        return
                    }
                    TokenAuth.OK -> Unit
                }
                serveFile(output, query["name"], requestHeaders)
            }

            "/api/v1/thumb" -> {
                if (!requireMethod(output, method, "GET")) return
                when (authenticateToken(query["token"])) {
                    TokenAuth.MISSING -> {
                        writeJsonError(output, 401, "缺少 token")
                        return
                    }
                    TokenAuth.INVALID -> {
                        writeJsonError(output, 403, "该设备未被允许连接")
                        return
                    }
                    TokenAuth.OK -> Unit
                }
                serveThumbnail(output, query["name"])
            }

            "/api/v1/ai" -> {
                if (!requireMethod(output, method, "GET")) return
                // 兼容两种鉴权：新协议 token、旧协议 6 位配对码
                val authorized = when {
                    query["token"] != null -> authenticateToken(query["token"]) == TokenAuth.OK
                    else -> isPairingCodeAuthorized(query["code"])
                }
                if (!authorized) {
                    writeJsonError(output, 401, "缺少或错误的 token/配对码")
                    return
                }
                writeJson(output, 200, aiStatusSource())
            }

            "/api/v1/ai/recent" -> {
                if (!requireMethod(output, method, "GET")) return
                val authorized = when {
                    query["token"] != null -> authenticateToken(query["token"]) == TokenAuth.OK
                    else -> isPairingCodeAuthorized(query["code"])
                }
                if (!authorized) {
                    writeJsonError(output, 401, "缺少或错误的 token/配对码")
                    return
                }
                val since = query["since"]?.toLongOrNull() ?: 0L
                writeJson(output, 200, aiRecentSource(since))
            }
            "/api/v1/live.jpg" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!authorizedForRead(query)) {
                    writeJsonError(output, 401, "缺少或错误的 token/配对码")
                    return
                }
                serveLiveFrame(output)
            }

            "/api/v1/live.mjpg" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!authorizedForRead(query)) {
                    writeJsonError(output, 401, "缺少或错误的 token/配对码")
                    return
                }
                serveLiveMjpeg(output)
            }

            // 实时声音：整段取（WAV，方便直接播放）与连续流（PCM）
            "/api/v1/live.wav" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!authorizedForRead(query)) {
                    writeJsonError(output, 401, "缺少或错误的 token/配对码")
                    return
                }
                serveLiveAudioWav(output, query["seconds"]?.toIntOrNull() ?: 5)
            }

            "/api/v1/live.pcm" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!authorizedForRead(query)) {
                    writeJsonError(output, 401, "缺少或错误的 token/配对码")
                    return
                }
                serveLiveAudioPcm(output, query["max"]?.toIntOrNull() ?: 30)
            }

            "/api/v1/whitelist/clear" -> {
                if (!requireMethod(output, method, "POST")) return
                when (authenticateManagementToken(query["token"])) {
                    TokenAuth.MISSING -> {
                        writeJsonError(output, 401, "缺少 token")
                        return
                    }
                    TokenAuth.INVALID -> {
                        writeJsonError(output, 403, "该设备未被允许连接")
                        return
                    }
                    TokenAuth.OK -> Unit
                }
                val revoked = clearWhitelistInternal()
                writeJson(output, 200, "{\"ok\":true,\"revoked\":$revoked}")
            }

            // 旧路径保留一版：继续用 6 位码（也接受旧版 4 位码），返回结构不变。
            "/api/events" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!isPairingCodeAuthorized(query["code"])) {
                    writeLegacyUnauthorized(output)
                    return
                }
                val events = eventSource()
                pruneOrphanedThumbnails(events)
                val json = eventsJson(events)
                writeBytes(output, 200, "application/json; charset=utf-8", json.toByteArray(StandardCharsets.UTF_8))
            }

            "/file" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!isPairingCodeAuthorized(query["code"])) {
                    writeLegacyUnauthorized(output)
                    return
                }
                serveFile(output, query["name"], requestHeaders)
            }

            "/thumb" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!isPairingCodeAuthorized(query["code"])) {
                    writeLegacyUnauthorized(output)
                    return
                }
                serveThumbnail(output, query["name"])
            }

            "/live.jpg" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!isPairingCodeAuthorized(query["code"])) {
                    writeLegacyUnauthorized(output)
                    return
                }
                serveLiveFrame(output)
            }

            "/live.mjpg" -> {
                if (!requireMethod(output, method, "GET")) return
                if (!isPairingCodeAuthorized(query["code"])) {
                    writeLegacyUnauthorized(output)
                    return
                }
                serveLiveMjpeg(output)
            }

            else -> writeText(output, 404, "页面不存在")
        }
    }

    /**
     * 缩略图同样先按事件索引确认 name，再用 basename 校验兜底。缓存命中时不再触发解码回调。
     * 生成失败统一回纯文本 404，浏览器据此显示灰色占位块。
     */
    private fun serveThumbnail(output: OutputStream, requestedName: String?) {
        val safeName = safeRemoteFileName(requestedName)
        if (safeName == null) {
            writeText(output, 404, "无法生成缩略图")
            return
        }

        val events = runCatching { eventSource() }.getOrDefault(emptyList())
        pruneOrphanedThumbnails(events)
        val event = events.firstOrNull { it.fileName == safeName }
        if (event == null) {
            deleteThumbnailCache(safeName)
            writeText(output, 404, "无法生成缩略图")
            return
        }

        val lock = thumbnailLocks.computeIfAbsent(safeName) { Any() }
        synchronized(lock) {
            val directory = thumbnailCacheDir
            val cacheFile = directory?.let { File(it, "${safeName}.jpg") }
            if (cacheFile != null && cacheFile.isFile && cacheFile.length() > 0L) {
                val cached = runCatching { cacheFile.readBytes() }.getOrNull()
                if (cached != null && cached.isNotEmpty()) {
                    writeThumbnail(output, cached)
                    return
                }
                runCatching { cacheFile.delete() }
            }

            val generated = runCatching { thumbnailSource(event) }.getOrNull()
            if (generated == null || generated.isEmpty()) {
                writeText(output, 404, "无法生成缩略图")
                return
            }
            if (directory != null && cacheFile != null) {
                runCatching {
                    if (!directory.exists()) directory.mkdirs()
                    val temp = File.createTempFile("thumb-", ".tmp", directory)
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
            }
            writeThumbnail(output, generated)
        }
    }

    private fun writeThumbnail(output: OutputStream, bytes: ByteArray) {
        writeBytes(
            output = output,
            status = 200,
            contentType = "image/jpeg",
            bytes = bytes,
            cacheControl = "max-age=86400"
        )
    }

    private fun currentLiveFrame(): ByteArray? =
        runCatching { liveFrameSource() }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }

    private fun serveLiveFrame(output: OutputStream) {
        val frame = currentLiveFrame()
        if (frame == null) {
            writeText(output, 503, "实时画面未开启")
            return
        }
        writeBytes(
            output = output,
            status = 200,
            contentType = "image/jpeg",
            bytes = frame
        )
    }

    /**
     * MJPEG 长连接：每 [MJPEG_FRAME_INTERVAL_MS]（66ms ≈ 15 fps 上限）推最新 JPEG，
     * 最多连续推 5 分钟后断开。实际帧率受相机出帧与 JPEG 编码耗时限制，手机日志每 5 秒报一次真实值。
     * 不带 Content-Length，由 multipart 边界持续分帧；客户端断开时写 socket 会失败并自然结束。
     */
    private fun serveLiveMjpeg(output: OutputStream) {
        var frame = currentLiveFrame()
        if (frame == null) {
            writeText(output, 503, "实时画面未开启")
            return
        }

        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: multipart/x-mixed-replace; boundary=$MJPEG_BOUNDARY\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()

        val deadlineNanos = System.nanoTime() + MJPEG_MAX_DURATION_MS * 1_000_000L
        while (frame != null && System.nanoTime() < deadlineNanos) {
            val frameBytes = frame ?: break
            val partHeader = buildString {
                append("--").append(MJPEG_BOUNDARY).append("\r\n")
                append("Content-Type: image/jpeg\r\n")
                append("Content-Length: ").append(frameBytes.size).append("\r\n\r\n")
            }
            output.write(partHeader.toByteArray(StandardCharsets.ISO_8859_1))
            output.write(frameBytes)
            output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()

            try {
                Thread.sleep(MJPEG_FRAME_INTERVAL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            frame = currentLiveFrame()
        }
    }

    /**
     * 实时声音（整段）：返回最近 N 秒的 WAV（16k / 单声道 / 16bit），客户端可以直接播放。
     * 麦克风被「只听」录音占用时返回 409，不偷偷停掉用户的录音。
     */
    private fun serveLiveAudioWav(output: OutputStream, seconds: Int) {
        val source = com.example.visualrecorder.audio.LiveAudioSource
        if (!source.ensureRunning()) {
            val msg = source.errorText() ?: "麦克风打不开"
            writeJsonError(output, if (msg.contains("占用") || msg.contains("录音")) 409 else 503, msg)
            return
        }
        source.touch()
        // 麦克风刚开时缓冲是空的：最多等 2.5 秒攒数据，别让第一次请求必然失败
        var waitedMs = 0
        while (waitedMs < 2500) {
            val pcm = source.recentPcm(seconds)
            if (pcm != null && pcm.size >= com.example.visualrecorder.audio.LiveAudioSource.SAMPLE_RATE / 8) {
                writeBytes(output, 200, "audio/wav", wavBytes(pcm))
                return
            }
            runCatching { Thread.sleep(250) }
            waitedMs += 250
            source.touch()
        }
        writeJsonError(output, 503, "还没有采到声音（麦克风刚打开，请 1 秒后再试）")
    }

    /**
     * 实时声音（连续流）：不间断推 PCM（s16le / 16k / 单声道），最多 [maxSeconds] 秒后正常结束。
     * 用 Connection: close + 无 Content-Length，客户端读到断开为止。
     */
    private fun serveLiveAudioPcm(output: OutputStream, maxSeconds: Int) {
        val source = com.example.visualrecorder.audio.LiveAudioSource
        if (!source.ensureRunning()) {
            val msg = source.errorText() ?: "麦克风打不开"
            writeJsonError(output, if (msg.contains("占用") || msg.contains("录音")) 409 else 503, msg)
            return
        }
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("X-Audio-Format: pcm-s16le-16000-mono\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.flush()

        // 从"现在"开始播，不要把开流之前攒的旧数据一次性抛出去
        source.dropPending()

        val deadline = System.nanoTime() + maxSeconds.coerceIn(1, 300) * 1_000_000_000L
        while (System.nanoTime() < deadline) {
            source.touch()
            val chunk = source.takePending()
            if (chunk == null || chunk.isEmpty()) {
                runCatching { Thread.sleep(40) }
                continue
            }
            val bytes = ByteArray(chunk.size * 2)
            for (i in chunk.indices) {
                val v = chunk[i].toInt()
                bytes[i * 2] = (v and 0xFF).toByte()
                bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            }
            runCatching {
                output.write(bytes)
                output.flush()
            }.onFailure { return }      // 客户端断开就结束
        }
    }

    /** 44 字节 WAV 头 + PCM。 */
    private fun wavBytes(pcm: ShortArray): ByteArray {
        val sampleRate = com.example.visualrecorder.audio.LiveAudioSource.SAMPLE_RATE
        val dataSize = pcm.size * 2
        val header = ByteArray(44)
        fun putAscii(offset: Int, text: String) {
            for (i in text.indices) header[offset + i] = text[i].code.toByte()
        }
        fun putIntLe(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
            header[offset + 2] = ((value shr 16) and 0xFF).toByte()
            header[offset + 3] = ((value shr 24) and 0xFF).toByte()
        }
        fun putShortLe(offset: Int, value: Int) {
            header[offset] = (value and 0xFF).toByte()
            header[offset + 1] = ((value shr 8) and 0xFF).toByte()
        }
        putAscii(0, "RIFF")
        putIntLe(4, 36 + dataSize)
        putAscii(8, "WAVE")
        putAscii(12, "fmt ")
        putIntLe(16, 16)
        putShortLe(20, 1)                    // PCM
        putShortLe(22, 1)                    // 单声道
        putIntLe(24, sampleRate)
        putIntLe(28, sampleRate * 2)         // 字节率
        putShortLe(32, 2)                    // 块对齐
        putShortLe(34, 16)                   // 位深
        putAscii(36, "data")
        putIntLe(40, dataSize)

        val out = ByteArray(44 + dataSize)
        System.arraycopy(header, 0, out, 0, 44)
        for (i in pcm.indices) {
            val v = pcm[i].toInt()
            out[44 + i * 2] = (v and 0xFF).toByte()
            out[44 + i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun pruneOrphanedThumbnails(events: List<SharedEvent>) {        val directory = thumbnailCacheDir ?: return
        val expected = events.asSequence()
            .mapNotNull { safeRemoteFileName(it.fileName) }
            .map { "${it}.jpg" }
            .toSet()
        val files = directory.listFiles() ?: return
        files.forEach { file ->
            if (file.isFile && file.name.endsWith(".jpg") && file.name !in expected) {
                runCatching { file.delete() }
            }
        }
    }

    private fun deleteThumbnailCache(fileName: String) {
        val directory = thumbnailCacheDir ?: return
        runCatching { File(directory, "${fileName}.jpg").delete() }
    }

    /** 只允许事件索引里的裸文件名，杜绝 ../、绝对路径和目录分隔符。 */
    private fun safeRemoteFileName(name: String?): String? {
        if (name.isNullOrBlank() || name.length > MAX_FILE_NAME_LENGTH) return null
        if (name == "." || name == "..") return null
        if (name.any { it == '/' || it == '\\' || it.code == 0 || it.isISOControl() }) return null
        return name
    }

    private fun serveFile(
        output: OutputStream,
        requestedName: String?,
        requestHeaders: Map<String, String> = emptyMap()
    ) {
        if (requestedName.isNullOrBlank() || requestedName.length > MAX_FILE_NAME_LENGTH) {
            writeText(output, 400, "缺少有效的 name 参数")
            return
        }
        val event = eventSource().firstOrNull { it.fileName == requestedName }
        if (event == null) {
            writeText(output, 404, "文件不存在")
            return
        }
        val file = fileSource(event)
        if (file == null || file.contentLength <= 0L) {
            runCatching { file?.inputStream?.close() }
            writeText(output, 404, "视频文件已不在媒体库中")
            return
        }
        val total = file.contentLength
        val rangeHeader = requestHeaders["range"]
        if (rangeHeader.isNullOrBlank()) {
            writeFile(output, requestedName, file, null)
            return
        }
        val range = parseRange(rangeHeader, total)
        if (range == null) {
            // 越界或格式非法：按 RFC 7233 回 416，并带上真实大小，客户端据此可重发正确的 Range。
            runCatching { file.inputStream.close() }
            writeText(
                output = output,
                status = 416,
                message = "请求的字节范围无效",
                extraHeaders = "Content-Range: bytes */$total\r\nAccept-Ranges: bytes\r\n"
            )
            return
        }
        writeFile(output, requestedName, file, range)
    }

    /**
     * 只接受 `bytes=start-end` 与 `bytes=start-`（end 可省略）。
     * 起点/终点越界或格式非法一律返回 null，由调用方回 416。
     */
    private fun parseRange(header: String, total: Long): ByteRange? {
        val text = header.trim()
        if (!text.startsWith("bytes=", ignoreCase = true)) return null
        val spec = text.substring("bytes=".length).trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startText = spec.substring(0, dash).trim()
        val endText = spec.substring(dash + 1).trim()
        if (startText.isEmpty() || !startText.all { it.isDigit() }) return null
        if (endText.isNotEmpty() && !endText.all { it.isDigit() }) return null
        val start = startText.toLongOrNull() ?: return null
        val end = if (endText.isEmpty()) total - 1L else (endText.toLongOrNull() ?: return null)
        if (start >= total || end < start || end >= total) return null
        return ByteRange(start, end)
    }

    /** 闭区间字节范围；length 至少为 1。 */
    private data class ByteRange(val start: Long, val endInclusive: Long) {
        val length: Long get() = endInclusive - start + 1L
    }

    private fun requireMethod(output: OutputStream, actual: String, expected: String): Boolean {
        if (actual == expected) return true
        writeText(
            output = output,
            status = 405,
            message = "只支持 $expected",
            extraHeaders = "Allow: $expected\r\n"
        )
        return false
    }

    /** 只读接口的统一鉴权：带 token 用 token，否则用 6 位配对码。 */
    private fun authorizedForRead(query: Map<String, String>): Boolean = when {
        query["token"] != null -> authenticateToken(query["token"]) == TokenAuth.OK
        else -> isPairingCodeAuthorized(query["code"])
    }

    private fun isPairingCodeAuthorized(supplied: String?): Boolean {
        if (supplied == null) return false
        return MessageDigest.isEqual(
            supplied.toByteArray(StandardCharsets.UTF_8),
            pairingCode.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun authenticateToken(supplied: String?): TokenAuth {
        if (supplied.isNullOrBlank()) return TokenAuth.MISSING
        synchronized(whitelistLock) {
            return if (whitelist.containsKey(supplied)) TokenAuth.OK else TokenAuth.INVALID
        }
    }

    private fun authenticateManagementToken(supplied: String?): TokenAuth {
        if (supplied.isNullOrBlank()) return TokenAuth.MISSING
        // 只认本机 ownerToken：配对过的设备不能借此清空主人的全部配对
        return if (MessageDigest.isEqual(
                supplied.toByteArray(StandardCharsets.UTF_8),
                ownerToken.toByteArray(StandardCharsets.UTF_8)
            )
        ) {
            TokenAuth.OK
        } else {
            TokenAuth.INVALID
        }
    }

    private fun pairDevice(deviceId: String, deviceName: String): String? = synchronized(whitelistLock) {
        val oldTokens = whitelist.entries
            .filter { it.value.deviceId == deviceId }
            .map { it.key }
        val distinctDevices = whitelist.values.map { it.deviceId }.toSet()
        if (oldTokens.isEmpty() && distinctDevices.size >= MAX_WHITELIST_DEVICES) {
            return@synchronized null
        }
        oldTokens.forEach { whitelist.remove(it) }

        var token: String
        do {
            token = generateToken()
        } while (whitelist.containsKey(token))
        whitelist[token] = PairedDeviceToken(
            deviceId = deviceId,
            deviceName = deviceName,
            createdAt = System.currentTimeMillis()
        )
        onPairedChanged(LinkedHashMap(whitelist))
        token
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        val hex = "0123456789abcdef"
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                val value = byte.toInt() and 0xff
                append(hex[value ushr 4])
                append(hex[value and 0x0f])
            }
        }
    }

    private fun readBody(reader: BufferedReader, contentLength: Int): String? {
        if (contentLength == 0) return ""
        val chars = CharArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = reader.read(chars, offset, contentLength - offset)
            if (read < 0) return null
            offset += read
        }
        // InputStreamReader 使用 ISO-8859-1，每个字节对应一个 char；还原字节后按 UTF-8 解码。
        val rawBytes = String(chars).toByteArray(StandardCharsets.ISO_8859_1)
        return String(rawBytes, StandardCharsets.UTF_8)
    }

    private fun parseQuery(queryText: String): Map<String, String> {
        if (queryText.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (part in queryText.split('&')) {
            if (part.isEmpty()) continue
            val key = decodeUrlComponent(part.substringBefore('='))
            if (key.isEmpty()) continue
            val value = decodeUrlComponent(part.substringAfter('=', missingDelimiterValue = ""))
            result[key] = value
        }
        return result
    }

    private fun decodeUrlComponent(value: String): String = try {
        URLDecoder.decode(value, StandardCharsets.UTF_8.name())
    } catch (_: Throwable) {
        value
    }

    private fun helloJson(): String {
        val available = runCatching { freeBytes() }.getOrDefault(0L).coerceAtLeast(0L)
        // 探不到（无相机权限 / 无 Camera2 实现 / 厂商返回 null）就给空数组，绝不伪造一档看起来正常的分辨率。
        val sizes = runCatching { cameraResolutions() }.getOrDefault(emptyList<CameraResolution>())
        return buildString(320) {
            append('{')
            append("\"id\":\"").append(jsonEscape(nodeId)).append("\",")
            append("\"name\":\"").append(jsonEscape(nodeName)).append("\",")
            append("\"version\":1,")
            append("\"caps\":{")
            append("\"camera\":{\"resolutions\":").append(resolutionsJson(sizes)).append(',')
            // 如实反映「能不能推流」：本版本没有编码/推流链路（M3 未做），所以暂时是 false；
            // 等 M3b 把推流接进来后这里改 true。
            append("\"canStream\":").append(liveFrameSource() != null).append("},")
            append("\"stream\":").append(streamInfoSource()).append(",")
            // 中继（多路上行合流）由 M3b 提供，本版本没有中继线程池，故保持 0。
            append("\"relay\":{\"maxStreams\":0},")
            append("\"storage\":{\"freeBytes\":").append(available).append("},")
            append("\"compute\":{\"similarity\":true},")
            // 蜂群分工用：这台机器现在能提供什么（模型装没装、白名单几个人、采集模式、AI 开关）
            append("\"ai\":").append(capabilitySource())
            append("}}")
        }
    }

    /** 分辨率列表：按面积从大到小、同尺寸去重，返回全部（常用档位如 1080p/720p 不能被挤掉）。 */
    private fun resolutionsJson(sizes: List<CameraResolution>): String {
        val picked = sizes.asSequence()
            .filter { it.w > 0 && it.h > 0 }
            .distinctBy { it.w to it.h }
            .sortedWith(
                compareByDescending<CameraResolution> { it.w.toLong() * it.h.toLong() }
                    .thenByDescending { it.w }
            )
            .toList()
        if (picked.isEmpty()) return "[]"
        return picked.joinToString(separator = ",", prefix = "[", postfix = "]") { size ->
            "{\"w\":${size.w},\"h\":${size.h},\"fps\":${size.fps}}"
        }
    }

    private fun eventsJson(events: List<SharedEvent>): String {
        val sb = StringBuilder(128 + events.size * 180)
        sb.append('[')
        events.forEachIndexed { index, event ->
            if (index > 0) sb.append(',')
            sb.append('{')
            sb.append("\"fileName\":\"").append(jsonEscape(event.fileName)).append("\",")
            sb.append("\"createdAtMs\":").append(event.createdAtMs).append(',')
            sb.append("\"durationMs\":").append(event.durationMs).append(',')
            sb.append("\"sizeBytes\":").append(event.sizeBytes).append(',')
            sb.append("\"trigger\":\"").append(jsonEscape(event.trigger)).append("\"")
            sb.append('}')
        }
        sb.append(']')
        return sb.toString()
    }

    private fun jsonString(json: String, key: String): String? {
        val quotedKey = "\"$key\""
        var searchFrom = 0
        while (true) {
            val keyIndex = json.indexOf(quotedKey, searchFrom)
            if (keyIndex < 0) return null
            var index = keyIndex + quotedKey.length
            while (index < json.length && json[index].isWhitespace()) index++
            if (index >= json.length || json[index] != ':') {
                searchFrom = keyIndex + quotedKey.length
                continue
            }
            index++
            while (index < json.length && json[index].isWhitespace()) index++
            if (index >= json.length || json[index] != '"') return null
            index++
            val result = StringBuilder()
            while (index < json.length) {
                val ch = json[index++]
                when (ch) {
                    '"' -> return result.toString()
                    '\\' -> {
                        if (index >= json.length) return null
                        when (val escaped = json[index++]) {
                            '"', '\\', '/' -> result.append(escaped)
                            'b' -> result.append('\b')
                            'f' -> result.append('\u000C')
                            'n' -> result.append('\n')
                            'r' -> result.append('\r')
                            't' -> result.append('\t')
                            'u' -> {
                                if (index + 4 > json.length) return null
                                val code = json.substring(index, index + 4).toIntOrNull(16) ?: return null
                                result.append(code.toChar())
                                index += 4
                            }
                            else -> return null
                        }
                    }
                    else -> result.append(ch)
                }
            }
            return null
        }
    }

    private fun jsonEscape(value: String): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (ch.code < 0x20) {
                        append("\\u")
                        append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
        }
    }

    private fun writeJsonError(output: OutputStream, status: Int, message: String) {
        writeJson(output, status, "{\"error\":\"${jsonEscape(message)}\"}")
    }

    private fun writeJson(output: OutputStream, status: Int, json: String) {
        writeBytes(
            output = output,
            status = status,
            contentType = "application/json; charset=utf-8",
            bytes = json.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun writeLegacyUnauthorized(output: OutputStream) {
        writeText(
            output = output,
            status = 401,
            message = "配对码错误或缺失。请回到手机上的「共享」页查看（401）。",
            extraHeaders = "WWW-Authenticate: PairingCode realm=\"VisualRecorder\"\r\n"
        )
    }

    private fun writeFile(
        output: OutputStream,
        fileName: String,
        file: SharedFileContent,
        range: ByteRange? = null
    ) {
        val total = file.contentLength
        val encodedName = URLEncoder.encode(fileName, StandardCharsets.UTF_8.name()).replace("+", "%20")
        val asciiFallback = fileName.map { ch ->
            if (ch.isLetterOrDigit() || ch == '.' || ch == '_' || ch == '-') ch else '_'
        }.joinToString("").take(120).ifBlank { "video.mp4" }
        val headers = buildString {
            if (range == null) {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Length: ").append(total).append("\r\n")
            } else {
                append("HTTP/1.1 206 Partial Content\r\n")
                append("Content-Length: ").append(range.length).append("\r\n")
                append("Content-Range: bytes ").append(range.start).append('-')
                    .append(range.endInclusive).append('/').append(total).append("\r\n")
            }
            append("Accept-Ranges: bytes\r\n")
            append("Content-Type: video/mp4\r\n")
            append("Content-Disposition: attachment; filename=\"")
                .append(asciiFallback.replace("\"", "_")).append("\"; filename*=UTF-8''")
                .append(encodedName).append("\r\n")
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))

        val start = range?.start ?: 0L
        file.inputStream.use { input ->
            // 断点续传必须按偏移跳过，不能把整个文件读进内存再截断。
            if (start > 0L && !skipFully(input, start)) {
                output.flush()
                return
            }
            var remaining = range?.length ?: total
            val buffer = ByteArray(STREAM_BUFFER_BYTES)
            while (remaining > 0L) {
                val want = minOf(remaining, buffer.size.toLong()).toInt()
                val read = input.read(buffer, 0, want)
                if (read < 0) break
                if (read == 0) continue
                output.write(buffer, 0, read)
                remaining -= read
            }
        }
        output.flush()
    }

    /** InputStream.skip 允许「少跳」，必须循环到目标偏移，否则会把错位的字节发出去。 */
    private fun skipFully(input: InputStream, count: Long): Boolean {
        var remaining = count
        val scratch = ByteArray(STREAM_BUFFER_BYTES)
        while (remaining > 0L) {
            val skipped = runCatching { input.skip(remaining) }.getOrDefault(0L)
            if (skipped > 0L) {
                remaining -= skipped
                continue
            }
            val want = minOf(remaining, scratch.size.toLong()).toInt()
            val read = input.read(scratch, 0, want)
            if (read < 0) return false
            if (read == 0) continue
            remaining -= read
        }
        return true
    }

    private fun writeText(
        output: OutputStream,
        status: Int,
        message: String,
        extraHeaders: String = ""
    ) {
        writeBytes(
            output = output,
            status = status,
            contentType = "text/plain; charset=utf-8",
            bytes = (message + "\n").toByteArray(StandardCharsets.UTF_8),
            extraHeaders = extraHeaders
        )
    }

    private fun writeBytes(
        output: OutputStream,
        status: Int,
        contentType: String,
        bytes: ByteArray,
        extraHeaders: String = "",
        cacheControl: String = "no-store"
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(statusText(status)).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Cache-Control: ").append(cacheControl).append("\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append(extraHeaders)
            append("Connection: close\r\n\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }

    private fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        414 -> "URI Too Long"
        416 -> "Range Not Satisfiable"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        507 -> "Insufficient Storage"
        else -> "Error"
    }

    private enum class TokenAuth { OK, MISSING, INVALID }

    private companion object {
        const val DEFAULT_PORT = 8899
        const val PORT_SCAN_COUNT = 10
        const val CLIENT_THREADS = 4
        const val SOCKET_TIMEOUT_MS = 15_000
        const val MAX_HEADER_BYTES = 32 * 1024
        const val MAX_HEADERS = 100
        const val MAX_TARGET_LENGTH = 2048
        const val MAX_BODY_BYTES = 16 * 1024
        const val MAX_FILE_NAME_LENGTH = 180
        const val MAX_DEVICE_ID_LENGTH = 128
        const val MAX_WHITELIST_DEVICES = 16
        const val STREAM_BUFFER_BYTES = 64 * 1024
        const val MJPEG_BOUNDARY = "frame"
        const val MJPEG_FRAME_INTERVAL_MS = 66L
        const val MJPEG_MAX_DURATION_MS = 5L * 60L * 1000L
        val PAIRING_CODE_REGEX = Regex("^(?:\\d{4}|\\d{6})$")
    }
}

private const val THUMBNAIL_WIDTH = 320
private const val THUMBNAIL_JPEG_QUALITY = 80

/** 删除索引中已不存在的文件名对应缓存；只碰 thumbs 目录下的 .jpg。 */
private fun pruneThumbnailCacheDirectory(directory: File, activeFileNames: Set<String>) {
    val expected = activeFileNames.mapTo(HashSet()) { "${it}.jpg" }
    directory.listFiles()?.forEach { file ->
        if (file.isFile && file.name.endsWith(".jpg") && file.name !in expected) {
            runCatching { file.delete() }
        }
    }
}

data class ShareServerInfo(
    val port: Int,
    val pairingCode: String,
    val localIp: String?,
    /** 本机可录制的分辨率档数；0 表示没探到，界面就不显示能力摘要。 */
    val cameraResolutionCount: Int = 0
) {
    val address: String? get() = localIp?.let { "http://$it:$port" }
}

/** 把 CameraX 写进 MediaStore 的私有索引，适配为共享协议需要的只读数据源。 */
class ShareServer(
    context: Context,
    private val eventStore: EventStore,
    private val storage: StorageManager
) {
    private val appContext = context.applicationContext
    private val identityStore = NodeIdentityStore(appContext)
    private val appSettings = com.example.visualrecorder.settings.AppSettings(appContext)
    private var engine: ShareHttpEngine? = null
    @Volatile private var activePort: Int = 0
    @Volatile private var managementToken: String? = null
    @Volatile private var activePairingCode: String? = null
    @Volatile private var activeIdentityId: String = ""
    @Volatile private var activeIdentityName: String = ""
    /** 共享服务当前信息；启动成功时赋值，停止时清空（Activity 重建后据此恢复界面）。 */
    @Volatile var currentInfo: ShareServerInfo? = null
        private set
    val isRunning: Boolean get() = currentInfo != null
    private val pairedFile = File(appContext.filesDir, "share_paired.json")
    private val pairedExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VisualRecorder-Share-Paired").apply { isDaemon = true }
    }
    private val statusTimerLock = Any()
    private var statusTimer: Timer? = null
    private val thumbnailCacheDir = File(appContext.cacheDir, "thumbs")
    @Volatile private var eventStoreObserver: FileObserver? = null
    @Volatile private var cacheCleanupExecutor: ExecutorService? = null

    /**
     * 实时画面来源由界面层在开/关「监控直播」时注入/清空。
     * 这里保存动态 lambda，而不是启动时冻结某一帧。
     */
    @Volatile
    var liveFrameProvider: (() -> ByteArray?)? = null

    /** 实时推理结果的提供者：由界面层注入（读 controller 的最新分析结论）。 */
    @Volatile
    var aiStatusProvider: (() -> String)? = null

    /**
     * 蜂群分工用：用一段 JSON 说清"这台机器现在能提供什么"。
     *
     * 只读、不含隐私内容（没有文件名、没有人脸/声纹特征本身），只说明"具备什么能力 + 白名单里有几个人"。
     */
    private fun capabilityJson(): String = runCatching {
        val eventCount = runCatching { runBlocking(Dispatchers.IO) { eventStore.load().size } }.getOrDefault(0)
        val models = com.example.visualrecorder.ai.ModelStore(appContext).list()
        val hasYolo = models.any { it.name.contains("yolo", true) }
        val hasFace = models.any { it.name.contains("det_", true) || it.name.contains("face", true) }
        val hasVoice = models.any {
            it.name.contains("campplus", true) || it.name.contains("speaker", true) || it.name.contains("3dspeaker", true)
        }
        val faceWhitelist = countWhitelistEntries(File(appContext.filesDir, "face_whitelist.json"))
        val voiceWhitelist = countWhitelistEntries(File(appContext.filesDir, "voice_whitelist.json"))
        val settings = runBlocking(Dispatchers.IO) {
            runCatching { appSettings.settings.first() }.getOrNull()
        }
        val aiEnabled = settings?.aiEnabled ?: true
        val mode = when (settings?.captureMode) {
            com.example.visualrecorder.settings.CaptureMode.VISION_ONLY -> "vision"
            com.example.visualrecorder.settings.CaptureMode.AUDIO_ONLY -> "audio"
            else -> "both"
        }
        val provides = buildList {
            add("video")
            add("audio")
            if (hasYolo && aiEnabled) add("personCount")
            if (hasFace && aiEnabled) {
                add("faceCount")
                if (faceWhitelist > 0) add("faceName")
            }
            if (hasVoice && aiEnabled) {
                add("speakerPrint")
                if (voiceWhitelist > 0) add("speakerName")
            }
        }
        "{" +
            "\"aiEnabled\":" + aiEnabled + "," +
            "\"captureMode\":\"" + mode + "\"," +
            "\"events\":" + eventCount + "," +
            "\"models\":{\"yolo\":" + hasYolo + ",\"face\":" + hasFace + ",\"voiceprint\":" + hasVoice + "}," +
            "\"whitelist\":{\"faces\":" + faceWhitelist + ",\"voices\":" + voiceWhitelist + "}," +
            "\"provides\":[" + provides.joinToString(",") { "\"" + it + "\"" } + "]" +
            "}"
    }.getOrElse { "{}" }

    private fun countWhitelistEntries(file: File): Int = runCatching {
        if (!file.exists()) 0 else org.json.JSONArray(file.readText()).length()
    }.getOrDefault(0)

    /** 读取持久化的配对 token；坏文件当空处理，最多 64 条。 */
    private fun loadPairedTokens(): Map<String, PairedDeviceToken> {
        if (!pairedFile.exists()) return emptyMap()
        return runCatching {
            val root = org.json.JSONObject(pairedFile.readText())
            val result = LinkedHashMap<String, PairedDeviceToken>()
            val keys = root.keys()
            while (keys.hasNext() && result.size < 64) {
                val token = keys.next()
                if (token.isBlank()) continue
                val obj = root.optJSONObject(token) ?: continue
                result[token] = PairedDeviceToken(
                    deviceId = obj.optString("deviceId"),
                    deviceName = obj.optString("deviceName"),
                    createdAt = obj.optLong("createdAt")
                )
            }
            result
        }.onFailure {
            Log.w(TAG, "读取配对文件失败，按空处理", it)
        }.getOrDefault(emptyMap())
    }

    /** 把配对 token 快照写到 files/share_paired.json（独立单线程，先写 .tmp 再 rename）。 */
    private fun persistPairedTokens(tokens: Map<String, PairedDeviceToken>) {
        val snapshot = tokens.entries.take(64).associate { it.key to it.value }
        runCatching {
            pairedExecutor.execute {
                runCatching {
                    val root = org.json.JSONObject()
                    for ((token, entry) in snapshot) {
                        root.put(token, org.json.JSONObject().apply {
                            put("deviceId", entry.deviceId)
                            put("deviceName", entry.deviceName)
                            put("createdAt", entry.createdAt)
                        })
                    }
                    val tmp = File(pairedFile.parentFile, pairedFile.name + ".tmp")
                    tmp.writeText(root.toString())
                    if (pairedFile.exists()) pairedFile.delete()
                    if (!tmp.renameTo(pairedFile)) {
                        pairedFile.writeText(root.toString())
                        tmp.delete()
                    }
                }.onFailure { Log.w(TAG, "写入配对文件失败", it) }
            }
        }.onFailure { Log.w(TAG, "提交配对文件写入失败", it) }
    }

    private fun buildShareStatusJson(): String? {
        val info = currentInfo ?: return null
        return org.json.JSONObject().apply {
            put("t", "mu-status")
            put("share", true)
            put("port", info.port)
            put("code", activePairingCode ?: info.pairingCode)
            put("id", activeIdentityId)
            put("name", activeIdentityName)
            put("ts", System.currentTimeMillis())
        }.toString()
    }

    /** 共享期间每 30 秒重发一次 share:true（daemon 定时器，stop() 停）。 */
    private fun startStatusTimer() {
        synchronized(statusTimerLock) {
            statusTimer?.cancel()
            statusTimer = Timer("mu-share-status", true).apply {
                scheduleAtFixedRate(object : TimerTask() {
                    override fun run() {
                        val json = buildShareStatusJson() ?: return
                        ResultPusher.pushStatus(json)
                    }
                }, 30_000L, 30_000L)
            }
        }
    }

    private fun stopStatusTimer() {
        synchronized(statusTimerLock) {
            statusTimer?.cancel()
            statusTimer = null
        }
    }

    suspend fun start(): Result<ShareServerInfo> = withContext(Dispatchers.IO) {
        runCatching {
            // 仅当确实有引擎在跑时才先停，避免重开时误发 share:false 状态
            if (engine != null) stop()
            startEventStoreObserver()
            val identity = identityStore.getOrCreate(defaultNodeName())
            val code = 100000 + SecureRandom().nextInt(900000)
            val resolutions = probeCameraResolutions()
            // 共享服务未运行期间删除的事件不会触发 FileObserver；启动时先对账一次。
            val initialEventNames = eventStore.load()
                .map { it.fileName }
                .filter { it.isNotBlank() }
                .toSet()
            pruneThumbnailCacheDirectory(thumbnailCacheDir, initialEventNames)
            val newEngine = ShareHttpEngine(
                pairingCode = code.toString(),
                eventSource = {
                    runBlocking(Dispatchers.IO) { eventStore.load() }.map { event ->
                        SharedEvent(
                            fileName = event.fileName,
                            createdAtMs = event.createdAtMs,
                            durationMs = event.durationMs,
                            sizeBytes = event.sizeBytes,
                            trigger = event.trigger,
                            token = event.uri
                        )
                    }
                },
                fileSource = { event ->
                    val uri = runCatching { Uri.parse(event.token) }.getOrNull()
                    if (uri == null) {
                        null
                    } else {
                        val actualSize = storage.sizeOf(uri).takeIf { it > 0L } ?: event.sizeBytes
                        val stream = runCatching { appContext.contentResolver.openInputStream(uri) }.getOrNull()
                        if (actualSize <= 0L || stream == null) {
                            null
                        } else {
                            SharedFileContent(actualSize, stream)
                        }
                    }
                },
                thumbnailSource = { event -> renderThumbnail(event) },
                thumbnailCacheDir = thumbnailCacheDir,
                nodeId = identity.id,
                nodeName = identity.name,
                freeBytes = { storage.freeBytes() },
                cameraResolutions = { resolutions },
                liveFrameSource = { liveFrameProvider?.invoke() },
                streamInfoSource = {
                    // 如实说明：现在给的是 MJPEG 快照流（约 5 帧/秒、640×480），不是低延迟视频
                    val live = liveFrameProvider != null
                    "{\"kind\":\"mjpeg\",\"available\":" + live +
                        ",\"pathStill\":\"/api/v1/live.jpg\",\"pathStream\":\"/api/v1/live.mjpg\"" +
                        ",\"approxFps\":15,\"fpsNote\":\"15 是配置上限；真实帧率看手机日志「实时画面 N fps」\"" +
                        ",\"maxWidth\":640,\"maxHeight\":480" +
                        ",\"auth\":\"token 或 6 位配对码\"" +
                        ",\"audio\":{\"pathWav\":\"/api/v1/live.wav\",\"pathPcm\":\"/api/v1/live.pcm\"" +
                        ",\"format\":\"pcm-s16le-16000-mono\",\"note\":\"按需开麦克风，30 秒没人取自动关\"}" +
                        ",\"note\":\"快照流；要低延迟 30fps 视频需要后续推流链路（尚未实现）\"}"
                },
                capabilitySource = { capabilityJson() },
                aiStatusSource = { aiStatusProvider?.invoke() ?: EMPTY_AI_STATUS },
                aiRecentSource = { since ->
                    val (latest, items) = com.example.visualrecorder.ai.AiOutbox.recent(since)
                    "{\"latest\":" + latest + ",\"count\":" + items.length() + ",\"items\":" + items + "}"
                },
                initialPaired = loadPairedTokens(),
                onPairedChanged = { tokens -> persistPairedTokens(tokens) }
            )
            val binding = newEngine.start()
            engine = newEngine
            activePort = binding.port
            managementToken = newEngine.managementToken()
            activePairingCode = code.toString()
            activeIdentityId = identity.id
            activeIdentityName = identity.name
            // 多机自动发现：广播自己的「真实端口 + 能力摘要」，关共享时在 stop() 里停掉
            Discovery.start(
                nodeId = identity.id,
                nodeName = identity.name,
                actualPort = binding.port,
                extraJson = { capabilityJson() }
            )
            val info = ShareServerInfo(
                port = binding.port,
                pairingCode = code.toString(),
                localIp = findLanIpv4(appContext),
                cameraResolutionCount = resolutions.size
            )
            currentInfo = info
            // 状态上报：开启时立刻发一次，之后每 30 秒重发
            buildShareStatusJson()?.let { ResultPusher.pushStatus(it) }
            startStatusTimer()
            info
        }.onFailure {
            stop()
        }
    }

    fun stop() {
        val wasRunning = engine != null || currentInfo != null
        stopStatusTimer()
        if (wasRunning) {
            ResultPusher.pushStatus(org.json.JSONObject().apply {
                put("t", "mu-status")
                put("share", false)
                put("ts", System.currentTimeMillis())
            }.toString())
        }
        currentInfo = null
        activePairingCode = null
        activeIdentityId = ""
        activeIdentityName = ""
        Discovery.stop()
        // 关共享要立刻释放麦克风：只靠 30 秒空闲看门狗的话，用户关了共享还会被听半分钟
        com.example.visualrecorder.audio.LiveAudioSource.stop()
        activePort = 0
        managementToken = null
        eventStoreObserver?.stopWatching()
        eventStoreObserver = null
        cacheCleanupExecutor?.shutdownNow()
        cacheCleanupExecutor = null
        val current = engine
        engine = null
        current?.stop()
    }

    fun pairedDeviceCount(): Int = engine?.pairedDeviceCount() ?: 0

    /**
     * EventStore 用「临时文件 + 重命名」更新 events.json。监听这个目录里的落盘动作，
     * 一有变化就按最新索引清理孤立的缩略图；删除事件的代码不需要额外知道缓存实现。
     */
    private fun startEventStoreObserver() {
        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "VisualRecorder-Thumb-Cache-Cleaner").apply { isDaemon = true }
        }
        cacheCleanupExecutor = executor
        val observer = object : FileObserver(
            appContext.filesDir.absolutePath,
            FileObserver.CREATE or FileObserver.DELETE or FileObserver.MODIFY or
                FileObserver.MOVED_TO or FileObserver.CLOSE_WRITE
        ) {
            override fun onEvent(event: Int, path: String?) {
                if (path != "events.json" && path != "events.json.tmp") return
                runCatching {
                    executor.execute {
                        runCatching {
                            val activeNames = runBlocking(Dispatchers.IO) { eventStore.load() }
                                .mapNotNull { it.fileName.takeIf(String::isNotBlank) }
                                .toSet()
                            pruneThumbnailCacheDirectory(thumbnailCacheDir, activeNames)
                        }
                    }
                }
            }
        }
        eventStoreObserver = observer
        observer.startWatching()
    }

    /** MediaMetadataRetriever 取首帧  等比缩放到宽 320（高补成偶数） JPEG 80。 */
    private fun renderThumbnail(event: SharedEvent): ByteArray? {
        val uri = runCatching { Uri.parse(event.token) }.getOrNull() ?: return null
        var descriptor: ParcelFileDescriptor? = null
        val retriever = MediaMetadataRetriever()
        var frame: Bitmap? = null
        var scaled: Bitmap? = null
        return try {
            descriptor = appContext.contentResolver.openFileDescriptor(uri, "r") ?: return null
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

    /**
     * 共享页按钮走本机回环地址调用同一套 /api/v1/whitelist/clear 端点。
     * 管理 token 只存在于当前进程内，不暴露给局域网设备。
     */
    suspend fun clearWhitelistViaApi(): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val port = activePort
            val token = managementToken
            require(port > 0 && !token.isNullOrBlank()) { "共享服务未运行" }
            val encodedToken = URLEncoder.encode(token, StandardCharsets.UTF_8.name()).replace("+", "%20")
            val connection = (URL("http://127.0.0.1:$port/api/v1/whitelist/clear?token=$encodedToken")
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 5_000
                readTimeout = 10_000
                useCaches = false
                instanceFollowRedirects = false
                doOutput = true
                setFixedLengthStreamingMode(0)
            }
            try {
                connection.outputStream.use { }
                val status = connection.responseCode
                val text = (if (status in 200..299) connection.inputStream else connection.errorStream)
                    ?.bufferedReader(StandardCharsets.UTF_8)
                    ?.use { it.readText() }
                    .orEmpty()
                if (status != HttpURLConnection.HTTP_OK) {
                    throw IllegalStateException("清空端点返回 HTTP $status")
                }
                Regex("\"revoked\"\\s*:\\s*(\\d+)")
                    .find(text)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.toIntOrNull()
                    ?: 0
            } finally {
                connection.disconnect()
            }
        }
    }

    /**
     * 探本机主摄（后置优先）能录制的分辨率。
     *
     * 走 Camera2：cameraIdList  后置优先的 CameraCharacteristics
     *  SCALER_STREAM_CONFIGURATION_MAP  getOutputSizes(MediaRecorder)。
     * 任何一步拿不到就返回空列表（不伪造 1080p/720p 之类看起来正常的假数据）。
     */
    private fun probeCameraResolutions(): List<CameraResolution> = runCatching {
        val manager = appContext.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@runCatching emptyList<CameraResolution>()
        val characteristics = manager.cameraIdList.mapNotNull { id ->
            runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
        }
        if (characteristics.isEmpty()) return@runCatching emptyList<CameraResolution>()

        // 预览页用的是后摄，共享出去的分辨率也以后摄为准；没有后摄才退回第一颗。
        val primary = characteristics.firstOrNull {
            it.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: characteristics.first()

        val map = primary.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return@runCatching emptyList<CameraResolution>()
        val sizes: Array<Size> = map.getOutputSizes(MediaRecorder::class.java)
            ?: return@runCatching emptyList<CameraResolution>()
        if (sizes.isEmpty()) return@runCatching emptyList<CameraResolution>()

        // fps 取设备声明的最高帧率上界，只作协商提示，不代表「这一档一定跑得到」。
        val fpsRanges = primary.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        var fps = 30
        if (fpsRanges != null) {
            for (range in fpsRanges) {
                val upper = range.upper
                if (upper != null && upper > fps) fps = upper
            }
        }

        sizes.asSequence()
            .filter { it.width > 0 && it.height > 0 }
            .distinctBy { it.width to it.height }
            .sortedWith(
                compareByDescending<Size> { it.width.toLong() * it.height.toLong() }
                    .thenByDescending { it.width }
            )
            // 不截断：手机动不动就有十几二十档，截断了会把 1080p/720p 这类常用档位挤掉
            .map { CameraResolution(w = it.width, h = it.height, fps = fps) }
            .toList()
    }.getOrElse { emptyList<CameraResolution>() }

    private fun defaultNodeName(): String {
        val model = runCatching { Build.MODEL?.trim().orEmpty() }.getOrDefault("")
        return model.ifBlank { "目-MU 节点" }
    }

    /**
     * 选出「同一局域网内其它设备能访问到」的 IPv4。
     *
     * 两个坑都要躲开：
     * 1) 不能用 activeNetwork 手机同时开着流量时它指向蜂窝网，地址是运营商内网（100.64/10）或公网，电脑连不上；
     * 2) 三星等机型上 Wi-Fi 网口（如 swlan0）不一定出现在 ConnectivityManager.allNetworks 里，
     *    所以先直接读系统网卡（NetworkInterface），再退回 ConnectivityManager。
     */
    private fun findLanIpv4(context: Context): String? = runCatching {
        val fromInterfaces = runCatching {
            java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())
                .asSequence()
                .filter { it.isUp && !it.isLoopback }
                .flatMap { iface -> java.util.Collections.list(iface.inetAddresses).asSequence() }
                .filterIsInstance<Inet4Address>()
                .mapNotNull { it.hostAddress }
                .toList()
        }.getOrElse { emptyList() }

        val fromManager = runCatching {
            val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val result = ArrayList<String>()
            manager?.allNetworks?.forEach { network ->
                manager.getLinkProperties(network)?.linkAddresses?.forEach { link ->
                    val address = link.address
                    if (address is Inet4Address) address.hostAddress?.let { result.add(it) }
                }
            }
            result
        }.getOrElse { emptyList() }

        (fromInterfaces + fromManager)
            .filter { it.isNotBlank() && !it.startsWith("127.") && !it.startsWith("169.254.") }
            .distinct()
            .sortedBy { lanRank(it) }
            .firstOrNull()
    }.getOrNull()

    /** 越小越优先：家用网段优先；公网/运营商网段排到最后。 */
    private fun lanRank(address: String): Int = when {
        address.startsWith("192.168.") -> 0
        address.startsWith("10.") -> 1
        isPrivate172(address) -> 2
        address.startsWith("100.") -> 8
        else -> 5
    }

    private fun isPrivate172(address: String): Boolean {
        val parts = address.split('.')
        if (parts.size < 2 || parts[0] != "172") return false
        val second = parts[1].toIntOrNull() ?: return false
        return second in 16..31
    }

    private companion object {
        const val TAG = "ShareServer"

        /** 共享仍存活但 Activity 已销毁（aiStatusProvider 为空）时的兜底状态；键与 MainActivity 保持一致。 */
        val EMPTY_AI_STATUS: String = org.json.JSONObject().apply {
            put("summary", "")
            put("personCount", org.json.JSONObject.NULL)
            put("faceCount", org.json.JSONObject.NULL)
            put("faceName", "")
            put("faceScore", org.json.JSONObject.NULL)
            put("speakerName", "")
            put("captureMode", "")
            put("aiEnabled", false)
            put("updatedAt", "")
        }.toString()
    }
}

private val INDEX_HTML: String = """
<!doctype html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>目-MU  局域网共享</title>
<style>
  :root { color-scheme: light; }
  * { box-sizing: border-box; }
  body { margin: 0; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", "Microsoft YaHei", sans-serif;
         background: #f2f5f7; color: #1f2d33; }
  main { max-width: 780px; margin: 0 auto; padding: 20px 14px 42px; }
  h1 { margin: 0 0 6px; font-size: 24px; }
  .muted { color: #607d8b; font-size: 13px; line-height: 1.6; }
  .panel { background: #fff; border-radius: 14px; padding: 16px; margin-top: 14px;
           box-shadow: 0 1px 5px rgba(0,0,0,.08); }
  .row { display: flex; gap: 8px; align-items: stretch; }
  input { flex: 1; min-width: 0; border: 1px solid #b8c7ce; border-radius: 9px;
          padding: 11px 12px; font-size: 17px; letter-spacing: 2px; background: #fff; }
  button { border: 0; border-radius: 9px; padding: 11px 18px; background: #00695c; color: #fff;
           font-size: 15px; font-weight: 600; cursor: pointer; }
  button:disabled { opacity: .55; }
  #status { min-height: 22px; margin-top: 10px; color: #455a64; font-size: 13px; white-space: pre-wrap; }
  #events { display: grid; gap: 10px; margin-top: 14px; }
  .event { border: 1px solid #e0e7ea; border-radius: 11px; padding: 12px;
           display: grid; grid-template-columns: 160px minmax(0, 1fr); gap: 12px; align-items: start; }
  .thumb { width: 160px; height: 90px; border-radius: 6px; overflow: hidden; background: #e7ecef;
           color: #90a4ae; display: flex; align-items: center; justify-content: center; font-size: 12px; }
  .thumb img { display: block; width: 160px; height: 90px; object-fit: cover; }
  .event-main { min-width: 0; }
  .name { font-weight: 700; word-break: break-all; }
  .meta { margin-top: 5px; color: #607d8b; font-size: 12px; line-height: 1.7; }
  .download { display: inline-block; margin-top: 9px; color: #00695c; font-weight: 700;
              text-decoration: none; border: 1px solid #00695c; border-radius: 7px; padding: 7px 12px; }
  .empty { text-align: center; color: #78909c; padding: 22px 8px; }
  .live-head { display: flex; gap: 12px; align-items: flex-start; justify-content: space-between; }
  .live-title { font-size: 17px; font-weight: 700; }
  .live-actions { display: flex; gap: 8px; flex-shrink: 0; }
  .live-actions button { padding: 9px 13px; }
  .secondary { background: #455a64; }
  .live-placeholder { margin-top: 12px; padding: 28px 14px; text-align: center; color: #607d8b;
                      background: #eef3f5; border: 1px dashed #b7c8cf; border-radius: 10px;
                      font-size: 14px; line-height: 1.7; }
  .live-frame { display: block; width: 100%; max-height: 60vh; margin-top: 12px; object-fit: contain;
                border-radius: 10px; background: #0b0f12; }
  /* 画面与推理结果左右并排；窄屏自动上下堆叠 */
  .live-split { display: grid; grid-template-columns: minmax(0, 1fr) 248px; gap: 14px; margin-top: 12px;
                align-items: start; }
  .live-left { min-width: 0; }
  .live-left .live-placeholder, .live-left .live-frame { margin-top: 0; }
  .live-right { background: #f4f8f9; border: 1px solid #d7e3e7; border-radius: 10px; padding: 12px;
                font-size: 13px; }
  .ai-title { font-weight: 700; font-size: 14px; margin-bottom: 6px; color: #26424c; }
  .ai-summary { color: #1565c0; font-weight: 600; line-height: 1.6; margin-bottom: 10px;
                word-break: break-all; }
  .ai-grid { display: grid; grid-template-columns: auto minmax(0, 1fr); gap: 4px 10px; margin: 0; }
  .ai-grid dt { color: #607d8b; }
  .ai-grid dd { margin: 0; font-weight: 600; color: #26424c; word-break: break-all; }
  .ai-hint { margin-top: 10px; color: #78909c; font-size: 12px; line-height: 1.6; }
  @media (max-width: 760px) {
    .live-split { grid-template-columns: minmax(0, 1fr); }
  }
  @media (max-width: 520px) {
    .live-head { display: block; }
    .live-actions { margin-top: 10px; }
    .event { grid-template-columns: 1fr; }
    .thumb { width: 100%; height: auto; aspect-ratio: 16 / 9; }
    .thumb img { width: 100%; height: 100%; }
  }
</style>
</head>
<body>
<main>
  <h1>目-MU  共享</h1>
  <div class="muted">这是「视觉事件记录」在局域网内提供的只读共享页。输入手机「共享」页显示的 6 位配对码，然后读取事件列表。视频只会直接传给你，不经过云端。</div>

  <section class="panel live-panel" aria-labelledby="live-title">
    <div class="live-head">
      <div>
        <div id="live-title" class="live-title">实时画面</div>
        <div class="muted">轻量快照流，约 2 帧/秒，仅在本机开启「监控直播」时可用。</div>
      </div>
      <div class="live-actions">
        <button id="live-open" type="button">看实时画面</button>
        <button id="live-refresh" class="secondary" type="button">刷新</button>
      </div>
    </div>
    <div class="live-split">
      <div class="live-left">
        <div id="live-placeholder" class="live-placeholder">实时画面未开启（在手机上打开『监控直播』后这里会自动出现画面）</div>
        <img id="live" class="live-frame" alt="手机实时画面" hidden>
      </div>
      <aside class="live-right" aria-labelledby="ai-title">
        <div id="ai-title" class="ai-title">模型推理结果</div>
        <div id="ai-summary" class="ai-summary">等待手机汇报…</div>
        <dl class="ai-grid">
          <dt>人数</dt><dd id="ai-people">—</dd>
          <dt>人脸</dt><dd id="ai-faces">—</dd>
          <dt>认人</dt><dd id="ai-facename">—</dd>
          <dt>声纹</dt><dd id="ai-speaker">—</dd>
          <dt>采集模式</dt><dd id="ai-mode">—</dd>
          <dt>更新时间</dt><dd id="ai-time">—</dd>
        </dl>
        <div id="ai-hint" class="ai-hint">点「看实时画面」后开始每 2 秒刷新一次。</div>
      </aside>
    </div>
  </section>

  <section class="panel">
    <div class="row">
      <input id="code" inputmode="numeric" maxlength="6" autocomplete="one-time-code" placeholder="6 位配对码" aria-label="配对码">
      <button id="load" type="button">查看事件</button>
    </div>
    <div id="status"></div>
  </section>

  <section id="events"></section>
</main>
<script>
(function () {
  var input = document.getElementById('code');
  var loadButton = document.getElementById('load');
  var status = document.getElementById('status');
  var events = document.getElementById('events');
  var liveImage = document.getElementById('live');
  var livePlaceholder = document.getElementById('live-placeholder');
  var liveOpenButton = document.getElementById('live-open');
  var liveRefreshButton = document.getElementById('live-refresh');
  var loadedCode = '';
  var nextCode = new URLSearchParams(window.location.search).get('code') || localStorage.getItem('vr_share_code') || '';
  var liveActive = false;
  var liveCheckInFlight = false;
  var liveHeartbeatTimer = null;
  var liveRetryTimer = null;
  var suppressLiveImageError = false;
  var LIVE_OFF_MESSAGE = '实时画面未开启（在手机上打开『监控直播』后这里会自动出现画面）';
  input.value = nextCode;

  function setStatus(text) {
    status.textContent = text || '';
  }

  function formatSize(bytes) {
    if (!bytes || bytes <= 0) return '大小未知';
    if (bytes < 1024 * 1024) return (bytes / 1024).toFixed(0) + ' KB';
    return (bytes / (1024 * 1024)).toFixed(1) + ' MB';
  }

  function formatDuration(ms) {
    if (!ms || ms <= 0) return '时长未知';
    return (ms / 1000).toFixed(1) + ' 秒';
  }

  function formatTime(ms) {
    if (!ms || ms <= 0) return '时间未知';
    var d = new Date(ms);
    var pad = function (n) { return n < 10 ? '0' + n : '' + n; };
    return d.getFullYear() + '-' + pad(d.getMonth() + 1) + '-' + pad(d.getDate()) + ' ' +
           pad(d.getHours()) + ':' + pad(d.getMinutes()) + ':' + pad(d.getSeconds());
  }

  // 用户要求：「显示视频封面缩略图…（放之后更新一起做）」→ 先把页面上的预览关掉。
  // 服务端 /api/v1/thumb 与 /thumb 已经实现并可用，把下面这个开关改成 true 即可启用。
  var SHOW_THUMBNAILS = true;

  function isValidCode(code) {
    return /^(\d{4}|\d{6})$/.test(code);
  }

  function currentLiveCode() {
    var code = input.value.trim();
    return isValidCode(code) ? code : '';
  }

  function clearTimers() {
    if (liveHeartbeatTimer) {
      clearInterval(liveHeartbeatTimer);
      liveHeartbeatTimer = null;
    }
    if (liveRetryTimer) {
      clearTimeout(liveRetryTimer);
      liveRetryTimer = null;
    }
  }

  function disconnectLiveImage() {
    suppressLiveImageError = true;
    liveActive = false;
    liveImage.hidden = true;
    // 赋一个非流地址，让浏览器关闭旧的 MJPEG 连接。
    liveImage.src = 'about:blank';
    setTimeout(function () { suppressLiveImageError = false; }, 0);
  }

  function showLiveOff(message) {
    clearTimers();
    disconnectLiveImage();
    livePlaceholder.hidden = false;
    livePlaceholder.textContent = message || LIVE_OFF_MESSAGE;
    liveOpenButton.textContent = '看实时画面';
  }

  function scheduleLiveRetry() {
    if (liveRetryTimer) clearTimeout(liveRetryTimer);
    var code = currentLiveCode();
    if (!code) return;
    liveRetryTimer = setTimeout(function () {
      liveRetryTimer = null;
      checkLive(false);
    }, 2000);
  }

  function beginLiveHeartbeat(code) {
    if (liveHeartbeatTimer) clearInterval(liveHeartbeatTimer);
    liveHeartbeatTimer = setInterval(function () {
      if (!liveActive) return;
      fetch('/live.jpg?code=' + encodeURIComponent(code), { cache: 'no-store' })
        .then(function (response) {
          if (response.status === 503) {
            showLiveOff(LIVE_OFF_MESSAGE);
            scheduleLiveRetry();
          }
        })
        .catch(function () {
          // 网络短暂抖动时保留最后一帧；图片自身的 error 回调会负责重试。
        });
    }, 3000);
    beginAiPolling(code);
  }

  // ---- 模型推理结果面板：每 2 秒问一次手机"现在算出了什么" ----
  var aiTimer = null;
  function beginAiPolling(code) {
    if (aiTimer) clearInterval(aiTimer);
    pollAi(code);
    aiTimer = setInterval(function () { pollAi(code); }, 2000);
  }

  function setAiText(id, text) {
    var el = document.getElementById(id);
    if (el) el.textContent = text;
  }

  function pollAi(code) {
    fetch('/api/v1/ai?code=' + encodeURIComponent(code), { cache: 'no-store' })
      .then(function (response) {
        if (!response.ok) throw new Error('bad status ' + response.status);
        return response.json();
      })
      .then(function (data) {
        var summary = data.summary || '';
        setAiText('ai-summary', summary || '（这一轮还没有分析结论）');
        setAiText('ai-people', (data.personCount === null || typeof data.personCount === 'undefined') ? '—' : (data.personCount + ' 个'));
        setAiText('ai-faces', (data.faceCount === null || typeof data.faceCount === 'undefined') ? '—' : (data.faceCount + ' 张'));
        setAiText('ai-facename', data.faceName || '—');
        setAiText('ai-speaker', data.speakerName || '—');
        var modeText = data.captureMode === 'vision' ? '只看' : (data.captureMode === 'audio' ? '只听' : '视听');
        setAiText('ai-mode', modeText);
        setAiText('ai-time', data.updatedAt || '—');
        setAiText('ai-hint', data.aiEnabled === false
          ? '智能分析总开关是关的，所以没有结果。'
          : '每 2 秒刷新一次；数值来自手机端本地计算的模型。');
      })
      .catch(function () {
        setAiText('ai-hint', '暂时读不到推理结果（画面关掉后也会停）。');
      });
  }

  function startLiveMjpeg(code) {
    clearTimers();
    liveActive = true;
    livePlaceholder.hidden = true;
    liveImage.hidden = false;
    liveOpenButton.textContent = '重新连接';
    liveImage.src = '/live.mjpg?code=' + encodeURIComponent(code) + '&t=' + Date.now();
    beginLiveHeartbeat(code);
  }

  function checkLive(showBusy) {
    var code = currentLiveCode();
    if (!code) {
      showLiveOff(LIVE_OFF_MESSAGE);
      if (showBusy) {
        setStatus('请先输入手机共享页显示的配对码，再查看实时画面。');
        input.focus();
      }
      return;
    }
    if (liveCheckInFlight) return;
    if (liveActive && !showBusy) return;

    if (showBusy) {
      clearTimers();
      disconnectLiveImage();
      livePlaceholder.hidden = false;
      livePlaceholder.textContent = '正在连接手机实时画面';
    }
    liveCheckInFlight = true;
    liveOpenButton.disabled = true;
    liveRefreshButton.disabled = true;

    fetch('/live.jpg?code=' + encodeURIComponent(code), { cache: 'no-store' })
      .then(function (response) {
        if (response.status === 200) {
          startLiveMjpeg(code);
          return;
        }
        if (response.status === 503) {
          showLiveOff(LIVE_OFF_MESSAGE);
          scheduleLiveRetry();
          return;
        }
        if (response.status === 401 || response.status === 403) {
          showLiveOff('配对码错误或已失效，请重新读取事件列表。');
          return;
        }
        throw new Error('实时画面请求失败：HTTP ' + response.status);
      })
      .catch(function (error) {
        showLiveOff((error && error.message ? error.message : '实时画面连接失败') + '，可点刷新重试。');
        scheduleLiveRetry();
      })
      .finally(function () {
        liveCheckInFlight = false;
        liveOpenButton.disabled = false;
        liveRefreshButton.disabled = false;
      });
  }

  liveImage.addEventListener('error', function () {
    if (suppressLiveImageError) return;
    showLiveOff(LIVE_OFF_MESSAGE);
    scheduleLiveRetry();
  });

  function addEvent(item) {
    var card = document.createElement('article');
    card.className = 'event';

    if (SHOW_THUMBNAILS) {
      var thumb = document.createElement('div');
      thumb.className = 'thumb';
      var image = document.createElement('img');
      image.setAttribute('loading', 'lazy');
      image.width = 160;
      image.height = 90;
      image.alt = (item.fileName || '视频') + ' 首帧预览';
      // 当前页面使用兼容配对码鉴权，因此缩略图走旧 /thumb 路由；新页面可用 /api/v1/thumb?token=。
      image.src = '/thumb?code=' + encodeURIComponent(loadedCode) + '&name=' + encodeURIComponent(item.fileName || '');
      image.addEventListener('error', function () {
        if (image.parentNode === thumb) thumb.removeChild(image);
        thumb.textContent = '无预览';
      });
      thumb.appendChild(image);
      card.appendChild(thumb);
    }

    var main = document.createElement('div');
    main.className = 'event-main';

    var name = document.createElement('div');
    name.className = 'name';
    name.textContent = item.fileName || '未命名视频';
    main.appendChild(name);

    var meta = document.createElement('div');
    meta.className = 'meta';
    meta.textContent = formatTime(item.createdAtMs) + '  ' + formatDuration(item.durationMs) + '  ' + formatSize(item.sizeBytes);
    main.appendChild(meta);

    var link = document.createElement('a');
    link.className = 'download';
    link.textContent = '下载 MP4';
    link.download = item.fileName || 'video.mp4';
    link.href = '/file?code=' + encodeURIComponent(loadedCode) + '&name=' + encodeURIComponent(item.fileName || '');
    main.appendChild(link);

    card.appendChild(main);
    events.appendChild(card);
  }

  function loadEvents() {
    var code = input.value.trim();
    if (!/^(\d{4}|\d{6})$/.test(code)) {
      setStatus('请输入手机共享页显示的 6 位数字配对码（旧版可能为 4 位）。');
      input.focus();
      return;
    }
    loadButton.disabled = true;
    setStatus('正在读取事件列表');
    events.textContent = '';
    fetch('/api/events?code=' + encodeURIComponent(code), { cache: 'no-store' })
      .then(function (response) {
        if (response.status === 401) throw new Error('配对码错误或已失效。请核对手机上的 6 位数字。');
        if (!response.ok) throw new Error('读取失败：HTTP ' + response.status);
        return response.json();
      })
      .then(function (items) {
        loadedCode = code;
        localStorage.setItem('vr_share_code', code);
        checkLive(false);
        if (!Array.isArray(items) || items.length === 0) {
          var empty = document.createElement('div');
          empty.className = 'empty';
          empty.textContent = '这台手机还没有可共享的事件。';
          events.appendChild(empty);
          setStatus('读取成功，列表为空。');
          return;
        }
        items.forEach(addEvent);
        setStatus('读取成功，共 ' + items.length + ' 条。点击下载 MP4 保存。');
      })
      .catch(function (error) {
        loadedCode = '';
        setStatus(error && error.message ? error.message : '读取失败，请检查网络。');
      })
      .finally(function () {
        loadButton.disabled = false;
      });
  }

  loadButton.addEventListener('click', loadEvents);
  liveOpenButton.addEventListener('click', function () { checkLive(true); });
  liveRefreshButton.addEventListener('click', function () { checkLive(true); });
  input.addEventListener('keydown', function (event) {
    if (event.key === 'Enter') loadEvents();
  });
  if (/^(\d{4}|\d{6})$/.test(nextCode)) loadEvents();
})();
</script>
</body>
</html>
""".trimIndent()







