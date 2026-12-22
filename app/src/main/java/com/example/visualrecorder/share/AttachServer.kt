package com.example.visualrecorder.share

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.audio.LiveAudioSource
import com.example.visualrecorder.camera.CameraCatalog
import com.example.visualrecorder.settings.AppSettings
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.BufferedOutputStream
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * USB 外接（给电脑当麦克风/摄像头/扬声器）的手机侧 HTTP 服务。
 *
 * 安全边界：
 *  - 只绑回环 127.0.0.1:8935（不监听 Wi-Fi / 局域网），电脑侧必须经 adb forward 访问；
 *  - 只在 MuApplication.usbAttachActive=true 时监听，关闭立刻 close ServerSocket 释放 8935；
 *  - 不写文件、不改手机数据/配置；唯一写入型端点 POST /attach/speaker 只把请求体 PCM 流式写入 AudioTrack。
 *
 * 端点：
 *  - GET  /attach/hello          200 JSON（麦克风/摄像头能力、扬声器能力 speaker）
 *  - GET  /attach/mic.pcm        200 application/octet-stream，16k/s16le/mono 连续 PCM
 *  - GET  /attach/camera.jpg     200 image/jpeg 最新一帧（每次请求先 ensureAttachCamera）
 *  - GET  /attach/camera.mjpg    200 multipart/x-mixed-replace; boundary=frameboundary
 *  - POST /attach/speaker        200 text/plain，裸 PCM 流（pcm-s16le-48000-mono）边收边用 AudioTrack 播放
 *
 * 注意：ShareServer 的 HTTP 工具都是 private，这里按最简 HTTP/1.1 自己解析，不复用。
 */
class AttachServer(context: Context) {

    private val appContext = context.applicationContext
    private val app = appContext as? MuApplication
    private val appSettings = AppSettings(appContext)

    private val running = AtomicBoolean(false)
    private val startLock = Any()

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var acceptThread: Thread? = null
    @Volatile private var clientExecutor: ExecutorService? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    /** 扬声器流互斥；同一时间只允许一路 POST /attach/speaker。 */
    private val speakerActive = AtomicBoolean(false)
    private val speakerLock = Any()
    private var speakerSessionSeq = 0L
    @Volatile private var activeSpeakerSession = 0L

    val isRunning: Boolean get() = running.get()

    /** 启动监听（幂等）。只绑 127.0.0.1:8935；未开启 USB 外接时拒绝启动。 */
    fun start(): Result<Unit> = synchronized(startLock) {
        if (running.get() && serverSocket != null) return Result.success(Unit)
        if (app?.usbAttachActive?.get() != true) {
            return Result.failure(IllegalStateException("USB 外接未开启"))
        }
        return try {
            val socket = ServerSocket()
            socket.reuseAddress = true
            // 只绑回环：局域网 IP 访问不到这个端口，只能经 USB adb forward
            socket.bind(InetSocketAddress(InetAddress.getByName(LOOPBACK), PORT), 16)
            serverSocket = socket
            running.set(true)
            clientExecutor = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "MU-Attach-Client").apply { isDaemon = true }
            }
            acceptThread = Thread({ acceptLoop(socket) }, "MU-Attach-Accept").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "USB 外接服务已监听 $LOOPBACK:$PORT")
            Result.success(Unit)
        } catch (t: Throwable) {
            running.set(false)
            serverSocket = null
            runCatching { clientExecutor?.shutdownNow() }
            clientExecutor = null
            Log.w(TAG, "USB 外接服务启动失败", t)
            Result.failure(IllegalStateException("USB 外接端口 $PORT 启动失败：${t.message ?: "未知原因"}", t))
        }
    }

    /** 停止监听并关闭所有活动连接（含 MJPEG/PCM/扬声器长连接），释放 8935。 */
    fun stop() {
        // 复位互斥并关闭 clients 里的全部 socket；扬声器线程阻塞在 reader.read 时随之中断，
        // 随后在 finally 里 pause/flush/stop/release AudioTrack。
        speakerActive.set(false)
        val wasRunning = running.getAndSet(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        val snapshot = clients.toList()
        clients.clear()
        snapshot.forEach { runCatching { it.close() } }
        runCatching { clientExecutor?.shutdownNow() }
        clientExecutor = null
        if (wasRunning) Log.i(TAG, "USB 外接服务已停止，端口 $PORT 已释放")
    }

    private fun isActive(): Boolean =
        running.get() && (app?.usbAttachActive?.get() ?: true)

    private fun acceptLoop(socket: ServerSocket) {
        try {
            while (isActive()) {
                val client = try {
                    socket.accept()
                } catch (t: Throwable) {
                    break
                }
                if (!isActive()) {
                    runCatching { client.close() }
                    break
                }
                clients.add(client)
                try {
                    clientExecutor?.execute {
                        try {
                            handleClient(client)
                        } catch (t: Throwable) {
                            Log.w(TAG, "处理 USB 外接请求失败", t)
                        } finally {
                            clients.remove(client)
                            runCatching { client.close() }
                        }
                    } ?: runCatching {
                        clients.remove(client)
                        client.close()
                    }
                } catch (_: RejectedExecutionException) {
                    clients.remove(client)
                    runCatching { client.close() }
                }
            }
        } finally {
            runCatching { socket.close() }
            if (serverSocket === socket) {
                serverSocket = null
                running.set(false)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.soTimeout = SOCKET_READ_TIMEOUT_MS
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.ISO_8859_1))
        val requestLine = reader.readLine() ?: return
        var headerBytes = requestLine.length
        var headerCount = 0
        var chunkedBody = false
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            headerBytes += line.length + 2
            headerCount++
            if (headerBytes > MAX_HEADER_BYTES || headerCount > MAX_HEADERS) break
            val colon = line.indexOf(':')
            if (colon > 0 &&
                line.substring(0, colon).trim().equals("Transfer-Encoding", ignoreCase = true)
            ) {
                val tokens = line.substring(colon + 1).split(',')
                if (tokens.any { it.trim().equals("chunked", ignoreCase = true) }) {
                    chunkedBody = true
                }
            }
            // 外接端点通常无请求体；POST /attach/speaker 的 body 由 route 从同一个 reader 流式读取
            // （BufferedReader 可能已预读 body，不能另开 socket.getInputStream()）。
        }
        val output = BufferedOutputStream(socket.getOutputStream())
        if (headerBytes > MAX_HEADER_BYTES || headerCount > MAX_HEADERS) {
            writeJsonError(output, 431, "请求头过大")
            output.flush()
            return
        }
        val pieces = requestLine.split(' ', limit = 3)
        if (pieces.size < 2) {
            writeJsonError(output, 400, "请求格式错误")
            output.flush()
            return
        }
        val method = pieces[0].uppercase()
        val target = pieces[1]
        if (target.length > MAX_TARGET_LENGTH) {
            writeJsonError(output, 414, "请求地址过长")
            output.flush()
            return
        }
        if (chunkedBody) {
            writeJsonError(output, 400, "不支持分块请求体")
            output.flush()
            return
        }
        val path = target.substringBefore('?', missingDelimiterValue = target)
        route(output, reader, method, path)
        output.flush()
    }

    private fun route(output: OutputStream, reader: BufferedReader, method: String, path: String) {
        when (path) {
            "/attach/hello" -> {
                if (!requireGet(output, method)) return
                serveHello(output)
            }
            "/attach/mic.pcm" -> {
                if (!requireGet(output, method)) return
                serveMicPcm(output)
            }
            "/attach/camera.jpg" -> {
                if (!requireGet(output, method)) return
                serveCameraJpg(output)
            }
            "/attach/camera.mjpg" -> {
                if (!requireGet(output, method)) return
                serveCameraMjpg(output)
            }
            "/attach/speaker" -> {
                if (!requirePost(output, method)) return
                serveSpeaker(output, reader)
            }
            else -> writeJsonError(output, 404, "未知路径")
        }
    }

    private fun requireGet(output: OutputStream, method: String): Boolean {
        if (method == "GET") return true
        writeBytes(
            output = output,
            status = 405,
            contentType = "application/json; charset=utf-8",
            bytes = "{\"error\":\"只支持 GET\"}".toByteArray(StandardCharsets.UTF_8),
            extraHeaders = "Allow: GET\r\n"
        )
        return false
    }

    private fun requirePost(output: OutputStream, method: String): Boolean {
        if (method == "POST") return true
        writeBytes(
            output = output,
            status = 405,
            contentType = "application/json; charset=utf-8",
            bytes = "{\"error\":\"只支持 POST\"}".toByteArray(StandardCharsets.UTF_8),
            extraHeaders = "Allow: POST\r\n"
        )
        return false
    }
    // ---------------- /attach/hello ----------------

    private fun serveHello(output: OutputStream) {
        if (!isActive()) {
            writeJsonError(output, 503, "USB 外接已关闭")
            return
        }
        val host = app?.attachHost
        // hello 真的试一次 ensureRunning：成功 → available=true（交 30s 看门狗）；
        // 失败 → false + errorText()（未授权归「未授予麦克风权限」）。
        val micOk = LiveAudioSource.ensureRunning()
        val micError = if (micOk) "" else (LiveAudioSource.errorText() ?: "麦克风打不开")

        val options = runCatching { CameraCatalog.enumerate(appContext) }.getOrDefault(emptyList())
        val fromHost = host?.attachCameraId()?.trim().orEmpty()
        val selectedId = fromHost.ifBlank {
            runBlocking {
                runCatching { appSettings.settings.first().cameraId }.getOrDefault("")
            }.trim()
        }
        // 设置里选「默认」时 camera_id 为空，实际使用的就是 CameraSelector.DEFAULT_BACK_CAMERA；
        // 不要拿枚举排序后的第一颗（超广角）冒充默认，否则标签会错。
        val picked = if (selectedId.isBlank()) null else options.firstOrNull { it.id == selectedId }
        val cameraId = if (selectedId.isBlank()) "" else (picked?.id ?: selectedId)
        val cameraLabel = if (selectedId.isBlank()) {
            "默认（后置主摄）"
        } else {
            picked?.label ?: "摄像头 #$selectedId"
        }

        var cameraAvailable = false
        var cameraError = ""
        when {
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) !=
                PackageManager.PERMISSION_GRANTED -> {
                cameraError = "未授予相机权限"
            }
            host == null -> {
                cameraError = "手机界面已关闭"
            }
            else -> {
                val ensured = runBlocking { host.ensureAttachCamera() }
                if (ensured.isSuccess) {
                    cameraAvailable = true
                } else {
                    cameraError = ensured.exceptionOrNull()?.message ?: "相机不可用"
                }
            }
        }

        var frame = host?.latestAttachFrame()
        if (cameraAvailable && frame == null) {
            // 刚绑上相机时第一帧还在路上：最多等 1.5s，让 hello 能带上真实宽高；没帧仍是 0×0
            val deadline = System.currentTimeMillis() + FIRST_FRAME_WAIT_MS
            while (frame == null && System.currentTimeMillis() < deadline && isActive()) {
                runCatching { Thread.sleep(50) }
                frame = host?.latestAttachFrame()
            }
        }
        val (width, height) = jpegSize(frame)

        val json = buildString(448) {
            append("{\"ok\":true")
            append(",\"app\":\"").append(jsonEscape(appVersionName())).append('"')
            append(",\"model\":\"").append(jsonEscape(Build.MODEL)).append('"')
            append(",\"name\":\"").append(jsonEscape(Build.MODEL)).append('"')
            append(",\"androidSdk\":").append(Build.VERSION.SDK_INT)
            append(",\"mic\":{\"available\":").append(micOk)
            append(",\"sampleRate\":").append(LiveAudioSource.SAMPLE_RATE)
            append(",\"channels\":1,\"bits\":16,\"error\":\"")
                .append(jsonEscape(micError)).append("\"}")
            append(",\"camera\":{\"available\":").append(cameraAvailable)
            append(",\"cameraId\":\"").append(jsonEscape(cameraId)).append('"')
            append(",\"label\":\"").append(jsonEscape(cameraLabel)).append('"')
            append(",\"width\":").append(width)
            append(",\"height\":").append(height)
            append(",\"error\":\"").append(jsonEscape(cameraError)).append("\"}")
            append(",\"speaker\":{\"available\":true,\"sampleRate\":").append(SPEAKER_SAMPLE_RATE)
            append(",\"channels\":1,\"bits\":16}}")
        }
        writeJson(output, 200, json)
    }

    // ---------------- /attach/mic.pcm ----------------

    private fun serveMicPcm(output: OutputStream) {
        if (!isActive()) {
            writeJsonError(output, 503, "USB 外接已关闭")
            return
        }
        if (!LiveAudioSource.isRunning() && !LiveAudioSource.ensureRunning()) {
            writeJsonError(output, 503, LiveAudioSource.errorText() ?: "麦克风打不开")
            return
        }
        // 每个客户端一个独立订阅：和共享页的 takePending/recentPcm 互不抢数据
        val subscription = LiveAudioSource.subscribe()
        try {
            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: application/octet-stream\r\n")
                append("X-Audio-Format: pcm-s16le-16000-mono\r\n")
                append("Cache-Control: no-store\r\n")
                append("X-Content-Type-Options: nosniff\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()
            while (isActive()) {
                LiveAudioSource.touch()
                if (!LiveAudioSource.isRunning()) {
                    if (!LiveAudioSource.ensureRunning()) break
                }
                val chunk = subscription.take()
                if (chunk == null || chunk.isEmpty()) {
                    runCatching { Thread.sleep(20) }
                    continue
                }
                output.write(pcm16LeBytes(chunk))
                output.flush()
            }
        } catch (_: Throwable) {
            // 客户端断开 / 服务关闭：结束本次流
        } finally {
            subscription.close()
            // 无客户端只停自己的订阅；仅当共享服务没在跑且没有其他订阅者时才真正停麦
            if (LiveAudioSource.subscriberCount() == 0 && app?.shareServer?.isRunning != true) {
                LiveAudioSource.stop()
            }
        }
    }

    // ---------------- /attach/speaker (POST) ----------------

    /**
     * 裸 PCM 流（pcm-s16le-48000-mono）边收边播。
     *
     * 响应头在读取 body 之前写出并 flush（无 Content-Length）；请求体只能从 handleClient
     * 传入的同一个 BufferedReader 读取（头读取可能已预读 body）。按 EOF 结束。
     */
    private fun serveSpeaker(output: OutputStream, reader: BufferedReader) {
        if (!isActive()) {
            writeJsonError(output, 503, "USB 外接已关闭")
            return
        }
        val session = synchronized(speakerLock) {
            if (speakerActive.get()) {
                0L
            } else {
                speakerSessionSeq += 1L
                activeSpeakerSession = speakerSessionSeq
                speakerActive.set(true)
                speakerSessionSeq
            }
        }
        if (session == 0L) {
            Log.i(TAG, "speaker busy")
            writeJsonError(output, 409, "扬声器占用中")
            return
        }

        val created = try {
            createSpeakerTrack()
        } catch (t: Throwable) {
            releaseSpeakerSession(session)
            Log.w(TAG, "speaker create failed", t)
            writeJsonError(output, 503, "手机无法创建播放器")
            return
        }
        val track = created.first
        val bufferSize = created.second

        var totalBytes = 0L
        var endReason = "eof"
        try {
            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: text/plain; charset=utf-8\r\n")
                append("Cache-Control: no-store\r\n")
                append("Connection: close\r\n\r\n")
            }
            output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()

            track.play()
            Log.i(TAG, "speaker start 48000/1/16 buffer=$bufferSize")

            val chars = CharArray(SPEAKER_READ_CHARS)
            val bytes = ByteArray(SPEAKER_READ_CHARS)
            var carry = -1
            loop@ while (isActive()) {
                val n = reader.read(chars, 0, chars.size)
                if (n < 0) {
                    endReason = "eof"
                    break
                }
                if (n == 0) continue

                // ISO-8859-1 下 1 char = 1 byte；用 carry 保证每次写 AudioTrack 的都是偶数长度。
                var outLen = 0
                var i = 0
                if (carry >= 0) {
                    bytes[outLen++] = carry.toByte()
                    carry = -1
                    bytes[outLen++] = (chars[0].code and 0xFF).toByte()
                    i = 1
                }
                while (i + 1 < n) {
                    bytes[outLen++] = (chars[i].code and 0xFF).toByte()
                    bytes[outLen++] = (chars[i + 1].code and 0xFF).toByte()
                    i += 2
                }
                if (i < n) {
                    carry = chars[i].code and 0xFF
                }
                if (outLen > 0) {
                    val written = track.write(bytes, 0, outLen)
                    if (written < 0) {
                        Log.i(TAG, "speaker write failed result=$written")
                        endReason = "write_error"
                        break@loop
                    }
                    totalBytes += written.toLong()
                }
            }
            if (!isActive()) endReason = "service_stopped"
        } catch (t: Throwable) {
            endReason = if (!isActive()) "service_stopped" else t.javaClass.simpleName
            Log.i(TAG, "speaker stream ended: $endReason")
        } finally {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.stop() }
            runCatching { track.release() }
            releaseSpeakerSession(session)
            Log.i(TAG, "speaker end bytes=$totalBytes reason=$endReason")
        }
    }

    /** 建轨（USAGE_MEDIA + CONTENT_TYPE_MUSIC，48000Hz mono s16le，MODE_STREAM，≥200ms 缓冲）。 */
    private fun createSpeakerTrack(): Pair<AudioTrack, Int> {
        val minBuffer = AudioTrack.getMinBufferSize(
            SPEAKER_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuffer <= 0) {
            throw IllegalStateException("AudioTrack.getMinBufferSize=$minBuffer")
        }
        val bufferSize = maxOf(minBuffer * 2, SPEAKER_SAMPLE_RATE * 2 / 5)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SPEAKER_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            val state = track.state
            runCatching { track.release() }
            throw IllegalStateException("AudioTrack state=$state")
        }
        return track to bufferSize
    }

    /** 只由当前扬声器会话复位互斥，避免 stop() 后紧接新会话被旧线程的 finally 误清。 */
    private fun releaseSpeakerSession(session: Long) {
        synchronized(speakerLock) {
            if (activeSpeakerSession == session) {
                speakerActive.set(false)
            }
        }
    }

    // ---------------- /attach/camera.jpg ----------------

    private fun serveCameraJpg(output: OutputStream) {
        if (!isActive()) {
            writeJsonError(output, 503, "USB 外接已关闭")
            return
        }
        val host = app?.attachHost
        if (host == null) {
            writeJsonError(output, 503, "手机界面已关闭")
            return
        }
        val ensured = runBlocking { host.ensureAttachCamera() }
        if (ensured.isFailure) {
            writeJsonError(output, 503, ensured.exceptionOrNull()?.message ?: "相机不可用")
            return
        }
        val frame = waitForFrame(host, FRAME_WAIT_TIMEOUT_MS)
        if (frame == null) {
            writeJsonError(output, 503, "无画面")
            return
        }
        writeBytes(output, 200, "image/jpeg", frame)
    }

    // ---------------- /attach/camera.mjpg ----------------

    private fun serveCameraMjpg(output: OutputStream) {
        if (!isActive()) {
            writeJsonError(output, 503, "USB 外接已关闭")
            return
        }
        val host = app?.attachHost
        if (host == null) {
            writeJsonError(output, 503, "手机界面已关闭")
            return
        }
        val ensured = runBlocking { host.ensureAttachCamera() }
        if (ensured.isFailure) {
            writeJsonError(output, 503, ensured.exceptionOrNull()?.message ?: "相机不可用")
            return
        }
        val first = waitForFrame(host, FRAME_WAIT_TIMEOUT_MS)
        if (first == null) {
            writeJsonError(output, 503, "无画面")
            return
        }
        val headers = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: multipart/x-mixed-replace; boundary=").append(MJPEG_BOUNDARY).append("\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(headers.toByteArray(StandardCharsets.ISO_8859_1))
            output.flush()
            var lastEnsureAt = System.currentTimeMillis()
            while (isActive()) {
                var frame = host.latestAttachFrame()
                if (frame == null) {
                    // 相机被 stop()/onHostStopped() 停掉后按需恢复（每秒最多重试一次）
                    if (System.currentTimeMillis() - lastEnsureAt >= 1000L) {
                        lastEnsureAt = System.currentTimeMillis()
                        runCatching { runBlocking { host.ensureAttachCamera() } }
                    }
                    runCatching { Thread.sleep(60) }
                    continue
                }
                val partHeader = buildString {
                    append("--").append(MJPEG_BOUNDARY).append("\r\n")
                    append("Content-Type: image/jpeg\r\n")
                    append("Content-Length: ").append(frame.size).append("\r\n\r\n")
                }
                output.write(partHeader.toByteArray(StandardCharsets.ISO_8859_1))
                output.write(frame)
                output.write("\r\n".toByteArray(StandardCharsets.ISO_8859_1))
                output.flush()
                runCatching { Thread.sleep(MJPEG_FRAME_INTERVAL_MS) }
            }
        } catch (_: Throwable) {
            // 客户端断开 / 服务关闭：结束 MJPEG
        }
    }

    private fun waitForFrame(host: MuApplication.UsbAttachHost, timeoutMs: Long): ByteArray? {
        val deadline = System.currentTimeMillis() + timeoutMs
        var frame = host.latestAttachFrame()
        while (frame == null && System.currentTimeMillis() < deadline && isActive()) {
            runCatching { Thread.sleep(40) }
            frame = host.latestAttachFrame()
        }
        return frame
    }

    // ---------------- 响应与工具 ----------------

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
        400 -> "Bad Request"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        414 -> "URI Too Long"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    private fun jsonEscape(text: String): String = buildString(text.length + 8) {
        for (ch in text) {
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

    /** 16-bit 小端 PCM 字节。 */
    private fun pcm16LeBytes(chunk: ShortArray): ByteArray {
        val bytes = ByteArray(chunk.size * 2)
        for (i in chunk.indices) {
            val v = chunk[i].toInt()
            bytes[i * 2] = (v and 0xFF).toByte()
            bytes[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
        }
        return bytes
    }

    /**
     * 从 JPEG 的 SOF 段实测宽高（SOF0/1/2/3/5/6/7/9/10/11/13/14/15）；
     * 不是 JPEG 或还没出帧返回 0×0。
     */
    private fun jpegSize(bytes: ByteArray?): Pair<Int, Int> {
        if (bytes == null || bytes.size < 4) return 0 to 0
        if ((bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) {
            return 0 to 0
        }
        var i = 2
        while (i + 3 < bytes.size) {
            if ((bytes[i].toInt() and 0xFF) != 0xFF) {
                i++
                continue
            }
            var marker = bytes[i + 1].toInt() and 0xFF
            while (marker == 0xFF && i + 2 < bytes.size) {
                i++
                marker = bytes[i + 1].toInt() and 0xFF
            }
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                i += 2
                continue
            }
            if (marker == 0xD9 || marker == 0xDA) break
            if (i + 3 >= bytes.size) break
            val length = ((bytes[i + 2].toInt() and 0xFF) shl 8) or (bytes[i + 3].toInt() and 0xFF)
            val isSof = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isSof) {
                if (i + 8 >= bytes.size) break
                val height = ((bytes[i + 5].toInt() and 0xFF) shl 8) or (bytes[i + 6].toInt() and 0xFF)
                val width = ((bytes[i + 7].toInt() and 0xFF) shl 8) or (bytes[i + 8].toInt() and 0xFF)
                return width to height
            }
            if (length < 2) break
            i += 2 + length
        }
        return 0 to 0
    }

    @Suppress("DEPRECATION")
    private fun appVersionName(): String = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
    }.getOrNull() ?: FALLBACK_APP_VERSION

    companion object {
        private const val TAG = "AttachServer"
        const val PORT = 8935
        const val LOOPBACK = "127.0.0.1"
        const val MJPEG_BOUNDARY = "frameboundary"
        private const val MJPEG_FRAME_INTERVAL_MS = 120L
        private const val FIRST_FRAME_WAIT_MS = 1500L
        private const val FRAME_WAIT_TIMEOUT_MS = 2000L
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val MAX_HEADERS = 64
        private const val MAX_TARGET_LENGTH = 2048
        private const val SOCKET_READ_TIMEOUT_MS = 10_000
        private const val SPEAKER_SAMPLE_RATE = 48_000
        private const val SPEAKER_READ_CHARS = 4096
        private const val FALLBACK_APP_VERSION = "2.12"
    }
}
