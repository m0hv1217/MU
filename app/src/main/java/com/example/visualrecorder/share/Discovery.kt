package com.example.visualrecorder.share

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

/**
 * 多机自动发现（局域网 UDP 广播）。
 *
 * 只在「设备互联」开启期间工作：
 *  - 每 [INTERVAL_MS] 毫秒向 255.255.255.255:[DISCOVERY_PORT] 广播一条 JSON（自己的 id/名字/真实监听端口/能力摘要）；
 *  - 同时监听同一个端口，收到别的手机的广播就记进 [peers]（按 id 去重，[STALE_MS] 内没再听到就当离线清掉）；
 *  - 端口一定用**实际监听端口**（ShareServer 会从 8899 往上试到 8909），不能写死。
 *
 * 隐私：广播里只有 id、机型名、端口、能力摘要，不含任何文件名、人脸/声纹特征值。
 */
object Discovery {

    private const val TAG = "Discovery"

    /** 发现用的端口（与 HTTP 服务端口无关，固定一个即可）。 */
    const val DISCOVERY_PORT = 8931

    private const val INTERVAL_MS = 4_000L
    private const val STALE_MS = 15_000L
    private const val RECV_TIMEOUT_MS = 400

    data class Peer(
        val id: String,
        val name: String,
        val address: String,
        val port: Int,
        val lastSeenMs: Long
    )

    private val peers = ConcurrentHashMap<String, Peer>()

    @Volatile private var running = false
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    @Volatile private var myId: String = ""
    @Volatile private var myName: String = ""
    @Volatile private var myPort: Int = 0
    @Volatile private var extraJsonProvider: () -> String = { "{}" }

    /** 共享开启后调用。重复调用会先停掉旧的。 */
    fun start(nodeId: String, nodeName: String, actualPort: Int, extraJson: () -> String) {
        stop()
        if (nodeId.isBlank() || actualPort <= 0) {
            Log.w(TAG, "缺少设备 id 或端口，不启动发现")
            return
        }
        myId = nodeId
        myName = nodeName
        myPort = actualPort
        extraJsonProvider = extraJson
        running = true
        thread = Thread({ loop() }, "MU-Discovery").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "发现已启动：$nodeName($nodeId) 端口 $actualPort，广播口 $DISCOVERY_PORT")
    }

    fun stop() {
        running = false
        runCatching { thread?.interrupt() }
        thread = null
        runCatching { socket?.close() }
        socket = null
        peers.clear()
    }

    fun isRunning(): Boolean = running

    /** 最近 15 秒内听到的其它设备（自己不算）。 */
    fun nearby(): List<Peer> {
        pruneStale()
        return peers.values.sortedBy { it.name }
    }

    private fun loop() {
        var sock: DatagramSocket? = null
        try {
            // 与蜂群 HiveDiscovery 共存于 8931：必须先 reuseAddress=true 再 bind
            sock = DatagramSocket(null as java.net.SocketAddress?).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = RECV_TIMEOUT_MS
                bind(java.net.InetSocketAddress(DISCOVERY_PORT))
            }
            socket = sock
        } catch (t: Throwable) {
            Log.w(TAG, "发现端口 $DISCOVERY_PORT 打不开，本次不广播（不影响互联）", t)
            running = false
            return
        }

        val buf = ByteArray(2048)
        var lastAnnounce = 0L
        while (running) {
            val now = System.currentTimeMillis()
            if (now - lastAnnounce >= INTERVAL_MS) {
                announce(sock)
                lastAnnounce = now
            }
            try {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)          // 超时是正常的，用来定期回到循环顶部
                handlePacket(packet, buf)
            } catch (_: SocketTimeoutException) {
                // 正常：这段时间没有别的设备在广播
            } catch (t: Throwable) {
                if (running) Log.w(TAG, "接收广播出错（继续）", t)
            }
            pruneStale()
        }
        runCatching { sock.close() }
    }

    private fun announce(sock: DatagramSocket) {
        val payload = buildString {
            append("{\"t\":\"mu-announce\",\"id\":\"").append(esc(myId)).append("\"")
            append(",\"name\":\"").append(esc(myName)).append("\"")
            append(",\"port\":").append(myPort)
            append(",\"ai\":").append(runCatching { extraJsonProvider() }.getOrDefault("{}"))
            append(",\"ts\":").append(System.currentTimeMillis())
            append("}")
        }
        runCatching {
            val bytes = payload.toByteArray(Charsets.UTF_8)
            val addr = InetAddress.getByName("255.255.255.255")
            sock.send(DatagramPacket(bytes, bytes.size, addr, DISCOVERY_PORT))
        }.onFailure { Log.w(TAG, "广播失败（继续）", it) }
    }

    private fun handlePacket(packet: DatagramPacket, buf: ByteArray) {
        val text = String(buf, 0, packet.length, Charsets.UTF_8).trim()
        if (!text.startsWith("{") || !text.contains("mu-announce")) return
        val id = jsonStr(text, "id") ?: return
        if (id == myId) return                     // 自己发的广播会被自己收到，忽略
        val name = jsonStr(text, "name") ?: "未知设备"
        val port = jsonNum(text, "port")
        if (port <= 0) return
        val address = packet.address?.hostAddress ?: return
        val peer = Peer(id = id, name = name, address = address, port = port, lastSeenMs = System.currentTimeMillis())
        val isNew = peers.put(id, peer) == null
        if (isNew) Log.i(TAG, "发现设备：$name @ $address:$port")
    }

    private fun pruneStale() {
        val deadline = System.currentTimeMillis() - STALE_MS
        peers.entries.removeAll { it.value.lastSeenMs < deadline }
    }

    // ---- 极简 JSON 读取（只认本协议自己写的扁平字段，不引第三方库） ----

    private fun jsonStr(json: String, key: String): String? {
        val token = "\"$key\":\""
        val start = json.indexOf(token)
        if (start < 0) return null
        val from = start + token.length
        val end = json.indexOf('"', from)
        if (end < 0) return null
        return json.substring(from, end)
    }

    private fun jsonNum(json: String, key: String): Int {
        val token = "\"$key\":"
        val start = json.indexOf(token)
        if (start < 0) return 0
        var i = start + token.length
        val sb = StringBuilder()
        while (i < json.length && (json[i].isDigit() || json[i] == '-')) {
            sb.append(json[i])
            i++
        }
        return sb.toString().toIntOrNull() ?: 0
    }

    private fun esc(s: String): String = s.replace("\\", "\\\\").replace("\"", "\\\"")
}
