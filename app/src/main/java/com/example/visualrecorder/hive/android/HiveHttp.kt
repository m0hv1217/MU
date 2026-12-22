package com.example.visualrecorder.hive.android

import com.example.visualrecorder.hive.core.HiveCrypto
import com.example.visualrecorder.hive.core.HiveException
import com.example.visualrecorder.hive.core.HiveJson
import com.example.visualrecorder.hive.core.HiveProtocol
import com.example.visualrecorder.hive.core.HiveSessionDecision
import com.example.visualrecorder.hive.core.HiveSessionPolicy
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

data class HiveHttpRequest(
    val method: String,
    val target: String,
    val path: String,
    val headers: Map<String, String>,
    val body: ByteArray,
    val httpVersion: String,
    val keepAlive: Boolean
)

data class HiveHttpResponse(
    val status: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
    val httpVersion: String,
    val keepAlive: Boolean
)

object HiveHttpCodec {
    private const val MAX_HEADER_LINE = 16 * 1024
    private const val MAX_HEADER_TOTAL = 64 * 1024
    private const val MAX_RESPONSE_BODY = 16 * 1024 * 1024

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else buf.toString(Charsets.ISO_8859_1.name())
            }
            if (b == '\n'.code) break
            if (buf.size() >= MAX_HEADER_LINE) throw HiveException("bad_request", "HTTP 行过长")
            buf.write(b)
        }
        val bytes = buf.toByteArray()
        var len = bytes.size
        if (len > 0 && bytes[len - 1] == '\r'.code.toByte()) len--
        return String(bytes, 0, len, Charsets.ISO_8859_1)
    }

    fun readExact(input: InputStream, length: Int): ByteArray {
        val out = ByteArray(length)
        var off = 0
        while (off < length) {
            val n = input.read(out, off, length - off)
            if (n < 0) throw IOException("连接提前结束")
            if (n == 0) continue
            off += n
        }
        return out
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            var line = readLine(input) ?: throw IOException("chunked 响应提前结束")
            while (line.isEmpty()) line = readLine(input) ?: throw IOException("chunked 响应提前结束")
            val semi = line.indexOf(';')
            if (semi >= 0) line = line.substring(0, semi)
            val size = line.trim().toIntOrNull(16) ?: throw HiveException("bad_request", "非法 chunked 响应")
            if (size < 0 || size > MAX_RESPONSE_BODY || out.size() + size > MAX_RESPONSE_BODY) {
                throw HiveException("bad_request", "chunked 响应过大")
            }
            if (size == 0) {
                while (true) {
                    val trailer = readLine(input) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            out.write(readExact(input, size))
            val crlf = readExact(input, 2)
            if (crlf[0] != '\r'.code.toByte() || crlf[1] != '\n'.code.toByte()) {
                throw IOException("chunk 结尾不合法")
            }
        }
        return out.toByteArray()
    }

    fun readRequest(input: InputStream): HiveHttpRequest? {
        var lines = 0
        var requestLine = readLine(input) ?: return null
        while (requestLine.isEmpty()) {
            requestLine = readLine(input) ?: return null
            if (++lines > 8) throw HiveException("bad_request", "空行过多")
        }
        val parts = requestLine.split(' ', limit = 3)
        if (parts.size < 3 || !parts[2].startsWith("HTTP/")) {
            throw HiveException("bad_request", "非法请求行")
        }
        val method = parts[0].uppercase()
        val target = parts[1]
        val version = parts[2]
        val headers = LinkedHashMap<String, String>()
        var total = requestLine.length
        while (true) {
            val headerLine = readLine(input) ?: throw HiveException("bad_request", "请求头不完整")
            if (headerLine.isEmpty()) break
            total += headerLine.length
            if (total > MAX_HEADER_TOTAL) throw HiveException("bad_request", "请求头过大")
            val idx = headerLine.indexOf(':')
            if (idx > 0) {
                headers[headerLine.substring(0, idx).trim().lowercase()] = headerLine.substring(idx + 1).trim()
            }
        }
        val contentLengthHeader = headers["content-length"]
        val contentLength = if (contentLengthHeader == null) 0 else {
            contentLengthHeader.toIntOrNull() ?: throw HiveException("bad_request", "非法 Content-Length")
        }
        if (contentLength < 0 || contentLength > HiveCrypto.MAX_HTTP_BODY) {
            throw HiveException("bad_request", "请求体过大")
        }
        val body = if (contentLength > 0) readExact(input, contentLength) else ByteArray(0)
        val conn = headers["connection"]?.lowercase()
        val keepAlive = when {
            conn?.contains("close") == true -> false
            conn?.contains("keep-alive") == true -> true
            version.equals("HTTP/1.0", ignoreCase = true) -> false
            else -> true
        }
        return HiveHttpRequest(
            method = method,
            target = target,
            path = HiveProtocol.pathOnly(target),
            headers = headers,
            body = body,
            httpVersion = version,
            keepAlive = keepAlive
        )
    }

    /** 按 Content-Length 读满正文，绝不等到 EOF；Content-Length 是 UTF-8 字节数。 */
    fun readResponse(input: InputStream, method: String = "GET"): HiveHttpResponse {
        var statusLine = readLine(input) ?: throw IOException("连接已关闭")
        var blankGuard = 0
        while (statusLine.isEmpty()) {
            statusLine = readLine(input) ?: throw IOException("连接已关闭")
            if (++blankGuard > 8) throw HiveException("bad_request", "响应空行过多")
        }
        val parts = statusLine.split(' ', limit = 3)
        if (parts.size < 2 || !parts[0].startsWith("HTTP/")) {
            throw HiveException("bad_request", "无法解析 HTTP 响应状态行")
        }
        val status = parts[1].toIntOrNull() ?: throw HiveException("bad_request", "非法 HTTP 状态码")
        val headers = LinkedHashMap<String, String>()
        var total = statusLine.length
        while (true) {
            val line = readLine(input) ?: throw IOException("响应头不完整")
            if (line.isEmpty()) break
            total += line.length
            if (total > MAX_HEADER_TOTAL) throw HiveException("bad_request", "响应头过大")
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val body: ByteArray = when {
            method.equals("HEAD", ignoreCase = true) -> ByteArray(0)
            headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true -> readChunked(input)
            headers.containsKey("content-length") -> {
                val length = headers["content-length"]!!.toIntOrNull()
                    ?: throw HiveException("bad_request", "非法 Content-Length")
                if (length < 0 || length > MAX_RESPONSE_BODY) throw HiveException("bad_request", "Content-Length 超限")
                if (length == 0) ByteArray(0) else readExact(input, length)
            }
            else -> input.readBytes()
        }
        val conn = headers["connection"]?.lowercase()
        val keepAlive = when {
            conn?.contains("close") == true -> false
            conn?.contains("keep-alive") == true -> true
            parts[0].equals("HTTP/1.0", ignoreCase = true) -> false
            else -> true
        }
        return HiveHttpResponse(status, headers, body, parts[0], keepAlive)
    }

    /**
     * 写 HTTP 响应。
     * contentType 默认 JSON；二进制回复（如 image/jpeg）传入对应类型即可，不改变正文语义：
     * 调用方传什么字节就原样发送什么字节（不包 JSON 信封），Content-Length 为字节数。
     * extraHeaders 供二进制分支附加响应头：保留名（Content-Length/Content-Type/Connection/
     * Cache-Control/Transfer-Encoding）跳过，值去 CR/LF 且限长 128。
     */
    fun writeResponse(
        output: OutputStream,
        status: Int,
        body: ByteArray,
        close: Boolean,
        contentType: String = "application/json; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val safeContentType = contentType.replace("\r", "").replace("\n", "")
        val reserved = setOf("content-length", "content-type", "connection", "cache-control", "transfer-encoding")
        val extraLines = buildString {
            for ((rawName, rawValue) in extraHeaders) {
                val name = rawName.replace("\r", "").replace("\n", "").trim()
                if (name.isEmpty() || name.any { it == ':' || it == ' ' || it == '\t' }) continue
                if (name.lowercase() in reserved) continue
                val value = rawValue.replace("\r", "").replace("\n", "").take(128)
                append(name).append(": ").append(value).append("\r\n")
            }
        }
        val head = buildString(256) {
            append("HTTP/1.1 ").append(status).append(' ').append(HiveProtocol.statusText(status)).append("\r\n")
            append("Content-Type: ").append(safeContentType).append("\r\n")
            append("Content-Length: ").append(body.size).append("\r\n")
            append("Connection: ").append(if (close) "close" else "keep-alive").append("\r\n")
            append("Cache-Control: no-store\r\n")
            append(extraLines)
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.US_ASCII))
        if (body.isNotEmpty()) output.write(body)
        output.flush()
    }
}

/** 活动连接表：撤销时可按 peer node_id 立即关闭该节点所有连接。 */
class HiveConnectionRegistry {
    private class Entry(val nodeId: String, val socket: Socket, val direction: String, val owner: Any?)

    private val lock = Any()
    private val items = LinkedHashMap<Int, Entry>()

    fun register(nodeId: String, socket: Socket, direction: String = "inbound", owner: Any? = null) {
        synchronized(lock) {
            items[System.identityHashCode(socket)] = Entry(nodeId, socket, direction, owner)
        }
    }

    fun touch(socket: Socket) {
        // 活跃时间由会话策略维护；这里只保证条目仍在
        synchronized(lock) {
            items[System.identityHashCode(socket)]
        }
    }

    fun unregisterSocket(socket: Socket) {
        synchronized(lock) {
            items.remove(System.identityHashCode(socket))
        }
    }

    fun countFor(nodeId: String): Int = synchronized(lock) {
        items.values.count { it.nodeId == nodeId }
    }

    fun closePeer(nodeId: String, exclude: Socket? = null): Int {
        val targets: List<Socket>
        synchronized(lock) {
            val keys = items.entries.filter { it.value.nodeId == nodeId && it.value.socket !== exclude }.map { it.key }
            targets = keys.mapNotNull { items.remove(it)?.socket }
        }
        for (s in targets) {
            runCatching { s.shutdownInput() }
            runCatching { s.shutdownOutput() }
            runCatching { s.close() }
        }
        return targets.size
    }

    fun closeAll() {
        val targets: List<Socket>
        synchronized(lock) {
            targets = items.values.map { it.socket }
            items.clear()
        }
        for (s in targets) {
            runCatching { s.shutdownInput() }
            runCatching { s.shutdownOutput() }
            runCatching { s.close() }
        }
    }
}

/** 保持 HTTP/1.1 keep-alive 的 mTLS 客户端（TLS 1.3 + SPKI 固定）。 */
class HiveTlsClient(
    private val identity: HiveIdentityData,
    trustRecord: Map<String, Any?>,
    private val host: String,
    private val port: Int,
    private val registry: HiveConnectionRegistry? = null,
    private val log: (String, Throwable?) -> Unit = { _, _ -> },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val trustValidator: (() -> Boolean)? = null
) {
    private val peerId: String = (trustRecord["peer_node_id"] as? String) ?: ""
    private val expectedFingerprint: String = (trustRecord["key_fingerprint"] as? String) ?: ""
    private val expectedPublicKeyB64: String = (trustRecord["peer_identity_public_key"] as? String) ?: ""

    private var socket: SSLSocket? = null
    private var input: BufferedInputStream? = null
    private var output: BufferedOutputStream? = null
    private var connectedAtMs: Long = 0L
    private var lastRequestAtMs: Long = 0L

    val isConnected: Boolean get() = socket?.let { !it.isClosed } == true
    val connectedAt: Long get() = connectedAtMs
    val lastRequestAt: Long get() = lastRequestAtMs
    val remoteHost: String get() = host
    val remotePort: Int get() = port

    @Synchronized
    fun ensureConnected(timeoutMs: Long) {
        val cur = socket
        if (cur != null && !cur.isClosed && input != null && output != null) return
        close()
        if (expectedFingerprint.isBlank() || peerId.isBlank()) {
            throw HiveException("forbidden", "对端信任记录不完整")
        }
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.soTimeout = timeoutMs.coerceIn(1000L, 60_000L).toInt()
            raw.connect(InetSocketAddress(host, port), timeoutMs.coerceIn(1000L, 60_000L).toInt())
            val ctx = HiveTls.mainClientContext(identity, expectedFingerprint)
            val ssl = HiveTls.wrapClient(raw, ctx, timeoutMs.coerceIn(1000L, 60_000L).toInt())
            val peerCert = HiveTls.peerCertificate(ssl)
                ?: throw HiveException("unauthorized", "对端未提交 TLS 证书")
            val fp = HiveCrypto.spkiFingerprint(peerCert.publicKey.encoded)
            if (fp != expectedFingerprint) {
                runCatching { ssl.close() }
                throw HiveException("forbidden", "对端证书 SPKI 指纹与信任记录不符")
            }
            if (expectedPublicKeyB64.isNotBlank()) {
                val actualPub = HiveCrypto.b64e(peerCert.publicKey.encoded)
                if (actualPub != expectedPublicKeyB64) {
                    runCatching { ssl.close() }
                    throw HiveException("forbidden", "对端证书公钥与信任记录不符")
                }
            }
            socket = ssl
            input = BufferedInputStream(ssl.inputStream)
            output = BufferedOutputStream(ssl.outputStream)
            connectedAtMs = clock()
            lastRequestAtMs = connectedAtMs
            registry?.register(peerId, ssl, "outbound", this)
        } catch (e: HiveException) {
            runCatching { raw.close() }
            throw e
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw HiveException("unavailable", "连接对端失败：${e.javaClass.simpleName}", retryable = true, cause = e)
        }
    }

    @Synchronized
    fun request(
        method: String,
        path: String,
        body: Map<String, Any?>? = null,
        timeoutMs: Long = HiveProtocol.NORMAL_TIMEOUT_MS,
        wrapEnvelope: Boolean = true
    ): LinkedHashMap<String, Any?> {
        if (trustValidator != null && !trustValidator()) {
            close()
            throw HiveException("forbidden", "本地信任已撤销或不存在")
        }
        val now = clock()
        if (isConnected && (now - connectedAtMs > HiveProtocol.MAX_SESSION_MS || now - lastRequestAtMs > HiveProtocol.IDLE_SESSION_MS)) {
            close()
        }
        ensureConnected(timeoutMs)
        val ssl = socket ?: throw HiveException("unavailable", "连接未就绪", retryable = true)
        val out = output ?: throw HiveException("unavailable", "连接未就绪", retryable = true)
        val inp = input ?: throw HiveException("unavailable", "连接未就绪", retryable = true)
        try {
            val payload: ByteArray? = if (body == null) null else {
                val encoded: Any = if (wrapEnvelope) HiveProtocol.envelope(body) else body
                HiveJson.toBytes(encoded)
            }
            val head = buildString(256) {
                append(method.uppercase()).append(' ').append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append(':').append(port).append("\r\n")
                append("Accept: application/json\r\n")
                append("Connection: keep-alive\r\n")
                if (payload != null) {
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: ").append(payload.size).append("\r\n")
                }
                append("\r\n")
            }
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (payload != null) out.write(payload)
            out.flush()
            ssl.soTimeout = timeoutMs.coerceIn(1000L, 60_000L).toInt()
            val resp = HiveHttpCodec.readResponse(inp, method)
            lastRequestAtMs = clock()
            registry?.touch(ssl)
            val text = resp.body.toString(Charsets.UTF_8)
            val obj: Any? = if (text.isBlank()) null else {
                try {
                    HiveJson.parse(text)
                } catch (e: Exception) {
                    close()
                    throw HiveException("bad_request", "对端响应不是 UTF-8 JSON", status = resp.status, cause = e)
                }
            }
            val map = HiveJson.asMap(obj)
            val errObj = map?.let { HiveJson.asMap(it["error"]) }
            if (resp.status >= 400 || errObj != null) {
                val code = (errObj?.get("code") as? String) ?: "bad_request"
                val msg = (errObj?.get("message") as? String) ?: "对端返回 HTTP ${resp.status}"
                val retryable = (errObj?.get("retryable") as? Boolean) ?: false
                if (resp.status == 401 || resp.status == 403) close()
                throw HiveException(code, msg, retryable, resp.status)
            }
            if (!resp.keepAlive) close()
            if (map == null) throw HiveException("bad_request", "对端响应不是 JSON 对象", status = resp.status)
            if (map.containsKey("body") && (map.containsKey("proto") || map.containsKey("message_id"))) {
                val proto = map["proto"]
                if (proto != null && proto != HiveProtocol.PROTO) {
                    close()
                    throw HiveException("bad_request", "对端协议版本不匹配")
                }
                val bodyMap = HiveJson.asMap(map["body"])
                    ?: throw HiveException("bad_request", "响应信封 body 不是对象")
                return LinkedHashMap(bodyMap)
            }
            return LinkedHashMap(map)
        } catch (e: HiveException) {
            throw e
        } catch (e: Exception) {
            close()
            throw HiveException("unavailable", "请求对端失败：${e.javaClass.simpleName}", retryable = true, cause = e)
        }
    }

    fun get(path: String, timeoutMs: Long = HiveProtocol.NORMAL_TIMEOUT_MS): LinkedHashMap<String, Any?> =
        request("GET", path, null, timeoutMs)

    fun post(path: String, body: Map<String, Any?>, timeoutMs: Long = HiveProtocol.NORMAL_TIMEOUT_MS): LinkedHashMap<String, Any?> =
        request("POST", path, body, timeoutMs, wrapEnvelope = true)

    @Synchronized
    fun close() {
        val s = socket
        socket = null
        input = null
        output = null
        if (s != null) {
            registry?.unregisterSocket(s)
            runCatching { s.close() }
        }
    }
}

data class HivePairHttpResult(
    val body: LinkedHashMap<String, Any?>,
    val tlsFingerprint: String,
    val tlsCertPem: String,
    val peerIp: String?
)

/** 配对端口一次性 TLS 1.3 单向客户端（握手后由上层固定 SPKI 指纹）。 */
object HivePairClient {
    fun request(
        host: String,
        port: Int,
        path: String,
        payload: Map<String, Any?>,
        expectedFingerprint: String? = null,
        timeoutMs: Long = HiveProtocol.PAIR_BEGIN_ACCEPT_TIMEOUT_MS
    ): HivePairHttpResult {
        val raw = Socket()
        var ssl: SSLSocket? = null
        try {
            raw.tcpNoDelay = true
            val timeout = timeoutMs.coerceIn(1000L, 60_000L).toInt()
            raw.soTimeout = timeout
            raw.connect(InetSocketAddress(host, port), timeout)
            val ctx = HiveTls.pairClientContext()
            val wrapped = HiveTls.wrapClient(raw, ctx, timeout)
            ssl = wrapped
            val cert = HiveTls.peerCertificate(wrapped)
                ?: throw HiveException("unauthorized", "对端未提交 TLS 证书")
            val tlsFp = HiveCrypto.spkiFingerprint(cert.publicKey.encoded)
            if (expectedFingerprint != null && tlsFp != expectedFingerprint) {
                throw HiveException("forbidden", "配对端口对端证书指纹与预期不符")
            }
            val certPem = HiveCrypto.certPemFromDer(cert.encoded)
            val payloadBytes = HiveJson.toBytes(HiveProtocol.envelope(payload))
            val head = buildString(256) {
                append("POST ").append(path).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append(':').append(port).append("\r\n")
                append("Accept: application/json\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ").append(payloadBytes.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = BufferedOutputStream(wrapped.outputStream)
            out.write(head.toByteArray(Charsets.US_ASCII))
            out.write(payloadBytes)
            out.flush()
            wrapped.soTimeout = timeout
            val inp = BufferedInputStream(wrapped.inputStream)
            val resp = HiveHttpCodec.readResponse(inp, "POST")
            val text = resp.body.toString(Charsets.UTF_8)
            val parsed = if (text.isBlank()) null else runCatching { HiveJson.parse(text) }.getOrNull()
            val map = HiveJson.asMap(parsed) ?: throw HiveException("bad_request", "配对端口响应格式错误", status = resp.status)
            val errObj = HiveJson.asMap(map["error"])
            if (resp.status >= 400 || errObj != null) {
                val code = (errObj?.get("code") as? String) ?: "bad_request"
                val msg = (errObj?.get("message") as? String) ?: "配对端口返回 HTTP ${resp.status}"
                val retryable = (errObj?.get("retryable") as? Boolean) ?: false
                throw HiveException(code, msg, retryable, resp.status)
            }
            val body = HiveProtocol.unwrapEnvelope(map).body
            val peerIp = runCatching { wrapped.inetAddress?.hostAddress }.getOrNull()
            return HivePairHttpResult(body, tlsFp, certPem, peerIp)
        } catch (e: HiveException) {
            throw e
        } catch (e: Exception) {
            throw HiveException("unavailable", "连接配对端口失败：${e.javaClass.simpleName}", retryable = true, cause = e)
        } finally {
            if (ssl != null) runCatching { ssl.close() }
            runCatching { raw.close() }
        }
    }
}
data class HiveMainReply(
    val status: Int,
    val body: Any? = null,
    val close: Boolean = false,
    /** 非空时原样发送这些字节（无 JSON 信封，Content-Type 取 contentType）；错误仍走 body/errorEnvelope。 */
    val rawBytes: ByteArray? = null,
    /** rawBytes 对应的 Content-Type；为 null 时回落 application/octet-stream。 */
    val contentType: String? = null,
    /** rawBytes 额外响应头（仅二进制分支使用；保留名跳过，值去 CR/LF 且限长 128）。 */
    val extraHeaders: Map<String, String> = emptyMap()
)

/**
 * 主端口（mTLS，TLS 1.3 双向）：
 * - 每次 accept 用当前 SSLContext（信任表变化后重建 context 立即生效）；
 * - 握手前/后取客户端证书 SPKI → 信任表；
 * - 每请求复核信任表；10 分钟空闲关连接；4 小时后的下一请求 401 后关连接。
 */
class HiveMainServer private constructor(
    private val serverSocket: ServerSocket,
    private val contextProvider: () -> javax.net.ssl.SSLContext,
    private val trustStore: com.example.visualrecorder.hive.core.TrustStore,
    private val registry: HiveConnectionRegistry,
    private val handler: (peerId: String, req: HiveHttpRequest, remoteIp: String, peerSocket: SSLSocket) -> HiveMainReply,
    private val log: (String, Throwable?) -> Unit
) {
    @Volatile private var running = true
    private var acceptThread: Thread? = null

    val port: Int get() = serverSocket.localPort

    fun startAccept() {
        running = true
        acceptThread = Thread({ acceptLoop() }, "hive-main-accept").apply {
            isDaemon = true
            start()
        }
    }

    private fun acceptLoop() {
        while (running) {
            val raw = try {
                serverSocket.accept()
            } catch (e: Exception) {
                if (!running) break
                continue
            }
            Thread({ handleConnection(raw) }, "hive-main-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleConnection(raw: Socket) {
        var ssl: SSLSocket? = null
        var peerId = ""
        try {
            raw.tcpNoDelay = true
            raw.soTimeout = 5000
            val ctx = contextProvider()
            val wrapped = HiveTls.wrapServer(raw, ctx, needClientAuth = true, handshakeTimeoutMs = 5000)
            ssl = wrapped
            val cert = HiveTls.peerCertificate(wrapped)
                ?: throw SSLException("缺少客户端证书")
            val fp = HiveCrypto.spkiFingerprint(cert.publicKey.encoded)
            val rec = trustStore.findTrustedByFingerprint(fp)
                ?: throw SSLException("客户端证书未受信任")
            peerId = (rec["peer_node_id"] as? String) ?: throw SSLException("信任记录缺少 node_id")
            registry.register(peerId, wrapped, "inbound")
            val input = BufferedInputStream(wrapped.inputStream)
            val output = BufferedOutputStream(wrapped.outputStream)
            val session = HiveSessionPolicy(System.currentTimeMillis())
            val remoteIp = raw.inetAddress?.hostAddress ?: ""

            while (true) {
                val nowBefore = System.currentTimeMillis()
                val idleLeft = session.idleDeadlineMs() - nowBefore
                if (idleLeft <= 0) break
                wrapped.soTimeout = idleLeft.coerceIn(1L, HiveProtocol.IDLE_SESSION_MS).toInt()
                val req = try {
                    HiveHttpCodec.readRequest(input)
                } catch (e: HiveException) {
                    val body = HiveJson.toBytes(HiveProtocol.errorEnvelope(e.code, e.message ?: e.code, e.retryable))
                    runCatching { HiveHttpCodec.writeResponse(output, e.status, body, true) }
                    break
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: IOException) {
                    break
                }
                if (req == null) break
                val now = System.currentTimeMillis()
                when (session.onIncoming(now)) {
                    HiveSessionDecision.MAX_AGE_UNAUTHORIZED -> {
                        val err = HiveProtocol.errorEnvelope("unauthorized", "会话超过 4 小时，需要重新握手", false)
                        HiveHttpCodec.writeResponse(output, 401, HiveJson.toBytes(err), true)
                        runCatching { Thread.sleep(15) }
                        break
                    }
                    HiveSessionDecision.IDLE_CLOSE -> break
                    HiveSessionDecision.OK -> {}
                }

                // 每个请求先复核信任表（撤销后下一请求 403 并断连）
                val cur = trustStore.get(peerId)
                if (cur == null || cur["trust_status"] != "trusted" || cur["key_fingerprint"] != fp) {
                    val err = HiveProtocol.errorEnvelope("forbidden", "对端信任已撤销或不存在", false)
                    HiveHttpCodec.writeResponse(output, 403, HiveJson.toBytes(err), true)
                    runCatching { Thread.sleep(15) }
                    break
                }
                registry.touch(wrapped)

                val reply: HiveMainReply = try {
                    handler(peerId, req, remoteIp, wrapped)
                } catch (e: HiveException) {
                    HiveMainReply(
                        status = e.status,
                        body = HiveProtocol.errorEnvelope(e.code, e.message ?: e.code, e.retryable),
                        close = req.method != "GET" || e.status == 401 || e.status == 403
                    )
                } catch (e: Exception) {
                    log("主端口处理异常", e)
                    HiveMainReply(500, HiveProtocol.errorEnvelope("internal", "服务内部错误"), true)
                }
                val close = reply.close || !req.keepAlive || reply.status == 401 || reply.status == 403
                if (reply.rawBytes != null) {
                    HiveHttpCodec.writeResponse(
                        output,
                        reply.status,
                        reply.rawBytes,
                        close,
                        contentType = reply.contentType ?: "application/octet-stream",
                        extraHeaders = reply.extraHeaders
                    )
                } else {
                    val bodyBytes = if (reply.body == null) ByteArray(0) else HiveJson.toBytes(reply.body)
                    HiveHttpCodec.writeResponse(output, reply.status, bodyBytes, close)
                }
                if (close) {
                    runCatching { Thread.sleep(15) }
                    break
                }
            }
        } catch (e: Exception) {
            // 未受信证书/TLS 1.2/明文/断连均属预期拒绝
            log("主端口连接结束（${e.javaClass.simpleName}）", null)
        } finally {
            if (ssl != null) {
                registry.unregisterSocket(ssl)
                runCatching { ssl.close() }
            }
            runCatching { raw.close() }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket.close() }
        acceptThread?.interrupt()
        acceptThread = null
    }

    companion object {
        fun tryStart(
            port: Int,
            contextProvider: () -> javax.net.ssl.SSLContext,
            trustStore: com.example.visualrecorder.hive.core.TrustStore,
            registry: HiveConnectionRegistry,
            handler: (peerId: String, req: HiveHttpRequest, remoteIp: String, peerSocket: SSLSocket) -> HiveMainReply,
            log: (String, Throwable?) -> Unit = { _, _ -> }
        ): HiveMainServer? {
            val ss = try {
                ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress("0.0.0.0", port))
                }
            } catch (_: Exception) {
                return null
            }
            return HiveMainServer(ss, contextProvider, trustStore, registry, handler, log).also { it.startAccept() }
        }
    }
}

/**
 * 配对端口（TLS 1.3 单向、系统分配端口、只挂 /hive/v0/pair/begin|accept|cancel）：
 * 其它路径/非 POST → 404；窗口关闭即关闭 listener。
 */
class HivePairServer(
    private val identity: HiveIdentityData,
    private val pairing: com.example.visualrecorder.hive.core.HivePairingManager,
    private val log: (String, Throwable?) -> Unit = { _, _ -> }
) {
    @Volatile private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    val port: Int get() = serverSocket?.localPort ?: 0

    fun start(): Boolean {
        return try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", 0))
            serverSocket = ss
            running = true
            acceptThread = Thread({ acceptLoop(ss) }, "hive-pair-accept").apply {
                isDaemon = true
                start()
            }
            true
        } catch (e: Exception) {
            log("配对端口启动失败", e)
            false
        }
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val raw = try {
                ss.accept()
            } catch (e: Exception) {
                if (!running) break
                continue
            }
            Thread({ handleConnection(raw) }, "hive-pair-conn").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleConnection(raw: Socket) {
        var ssl: SSLSocket? = null
        try {
            raw.tcpNoDelay = true
            raw.soTimeout = 5000
            val ctx = HiveTls.pairServerContext(identity)
            val wrapped = HiveTls.wrapServer(raw, ctx, needClientAuth = false, handshakeTimeoutMs = 5000)
            ssl = wrapped
            val input = BufferedInputStream(wrapped.inputStream)
            val output = BufferedOutputStream(wrapped.outputStream)
            wrapped.soTimeout = HiveProtocol.PAIR_BEGIN_ACCEPT_TIMEOUT_MS.toInt()
            val req = try {
                HiveHttpCodec.readRequest(input)
            } catch (e: HiveException) {
                val body = HiveJson.toBytes(HiveProtocol.errorEnvelope(e.code, e.message ?: e.code, e.retryable))
                HiveHttpCodec.writeResponse(output, e.status, body, true)
                runCatching { Thread.sleep(15) }
                return
            }
            if (req == null) return
            val remoteIp = raw.inetAddress?.hostAddress ?: ""
            var status = 500
            var response: LinkedHashMap<String, Any?> = HiveProtocol.errorEnvelope("internal", "配对服务内部错误")
            try {
                if (!HiveProtocol.isPairPath(req.path) || req.method != "POST") {
                    throw HiveException("not_found", "配对端口仅提供 POST /hive/v0/pair/*")
                }
                val body = HiveProtocol.parseBodyBytes(req.body)
                val result = when (req.path) {
                    HiveProtocol.PATH_PAIR_BEGIN -> pairing.pairBegin(remoteIp, body)
                    HiveProtocol.PATH_PAIR_ACCEPT -> pairing.pairAccept(remoteIp, body)
                    HiveProtocol.PATH_PAIR_CANCEL -> pairing.pairCancel(remoteIp, body)
                    else -> throw HiveException("not_found", "接口不存在")
                }
                status = 200
                response = HiveProtocol.envelope(result)
            } catch (e: HiveException) {
                status = e.status
                response = HiveProtocol.errorEnvelope(e.code, e.message ?: e.code, e.retryable)
            } catch (e: Exception) {
                log("配对请求异常", e)
                status = 500
                response = HiveProtocol.errorEnvelope("internal", "配对服务内部错误")
            }
            HiveHttpCodec.writeResponse(output, status, HiveJson.toBytes(response), close = true)
            runCatching { output.flush() }
            runCatching { Thread.sleep(20) }
        } catch (e: Exception) {
            log("配对连接结束（${e.javaClass.simpleName}）", null)
        } finally {
            if (ssl != null) runCatching { ssl.close() }
            runCatching { raw.close() }
        }
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
    }
}