package com.example.visualrecorder.hive.android

import com.example.visualrecorder.hive.core.HiveCrypto
import com.example.visualrecorder.hive.core.HiveJson
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.LinkedHashSet

data class HiveDiscoveryCandidate(
    val nodeId: String,
    val bootId: String?,
    val name: String,
    val address: String,
    val port: Int,
    val pairing: Boolean,
    val pairPort: Int?,
    val capsSchemaVersion: Int,
    val capsRevision: Int,
    val capsDigest: String,
    val lastHeardMs: Long,
    val ts: Long?
)

/**
 * 蜂群 UDP 发现（与旧 Discovery 的 mu-announce 共存在 8931）：
 * - 绑定顺序严格为 DatagramSocket(null) → reuseAddress=true → broadcast=true → bind(8931)；
 * - 每 4 秒广播 hive-announce；白名单字段；pairing=false 时删掉 pair_port；
 * - 只处理 hive-announce、忽略自己、忽略 mu-announce；严格校验畸形包；
 * - 15 秒没再听到候选消失；255.255.255.255 为主 + 各 IPv4 接口广播地址（失败不致命）。
 */
class HiveDiscovery(
    private val selfNodeIdProvider: () -> String,
    private val fieldsProvider: () -> Map<String, Any?>,
    private val discoveryPort: Int = 8931,
    private val nowFn: () -> Long = { System.currentTimeMillis() },
    private val log: (String, Throwable?) -> Unit = { _, _ -> }
) {
    @Volatile private var running = false
    @Volatile private var announceEnabled = true
    @Volatile private var lastBroadcastMs = 0L
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    private val lock = Any()
    private val candidates = LinkedHashMap<String, HiveDiscoveryCandidate>()
    @Volatile private var targetsCache: List<String> = emptyList()
    @Volatile private var targetsCachedAtMs = 0L

    fun start() {
        if (thread?.isAlive == true) return
        running = true
        warnIfBaseInstanceUnavailable()
        thread = Thread({ loop() }, "hive-discovery").apply {
            isDaemon = true
            start()
        }
    }

    // 仅用于真机共存提示：旧 Discovery 若先占用了 8931，本 socket 仍会尝试 reuseAddress 绑定。
    private fun warnIfBaseInstanceUnavailable() = Unit

    fun stop() {
        running = false
        val s = socket
        socket = null
        runCatching { s?.close() }
        thread?.interrupt()
        runCatching { thread?.join(600) }
        thread = null
        synchronized(lock) { candidates.clear() }
    }

    fun isRunning(): Boolean = running

    fun setAnnounceEnabled(enabled: Boolean) {
        announceEnabled = enabled
        if (enabled) lastBroadcastMs = 0L
    }

    fun isAnnounceEnabled(): Boolean = announceEnabled

    /** 立即广播一包（窗口开关/关窗后调用）。 */
    fun announceNow() {
        lastBroadcastMs = 0L
    }

    fun getDiscovered(now: Long = nowFn()): List<HiveDiscoveryCandidate> {
        synchronized(lock) {
            pruneLocked(now)
            return candidates.values.sortedBy { it.nodeId }
        }
    }

    private fun openSocket(): DatagramSocket {
        val s = DatagramSocket(null as SocketAddress?)
        try {
            s.reuseAddress = true
            s.broadcast = true
            s.soTimeout = 250
            s.bind(InetSocketAddress("0.0.0.0", discoveryPort))
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    private fun loop() {
        var sock: DatagramSocket? = null
        var nextBindAt = 0L
        var lastBindLogAt = 0L
        val buf = ByteArray(65535)
        while (running) {
            if (sock == null) {
                val now = nowFn()
                if (now < nextBindAt) {
                    runCatching { Thread.sleep(200) }
                    continue
                }
                try {
                    sock = openSocket()
                    socket = sock
                    lastBroadcastMs = 0L
                } catch (e: Exception) {
                    nextBindAt = now + 2_000L
                    if (now - lastBindLogAt >= 30_000L) {
                        lastBindLogAt = now
                        log("发现端口 UDP $discoveryPort 绑定失败，稍后重试（不影响本地功能）", e)
                    }
                    runCatching { Thread.sleep(250) }
                    continue
                }
            }
            val s = sock ?: continue
            val now = nowFn()
            if (announceEnabled && (lastBroadcastMs == 0L || now - lastBroadcastMs >= 4_000L)) {
                lastBroadcastMs = now
                runCatching { broadcastOnce(s) }.onFailure { log("hive-announce 广播失败（继续）", it) }
            }
            try {
                val packet = DatagramPacket(buf, buf.size)
                s.receive(packet)
                ingest(packet.data, packet.length, packet.address?.hostAddress ?: "")
                prune(nowFn())
            } catch (_: SocketTimeoutException) {
                prune(nowFn())
            } catch (e: Exception) {
                if (!running) break
                runCatching { s.close() }
                socket = null
                sock = null
                nextBindAt = nowFn() + 1_000L
            }
        }
        runCatching { sock?.close() }
    }

    private fun broadcastOnce(sock: DatagramSocket) {
        val fields = fieldsProvider()
        val packet = makeAnnounce(fields)
        val bytes = HiveJson.toBytes(packet)
        for (target in broadcastTargets()) {
            runCatching {
                val addr = InetAddress.getByName(target)
                sock.send(DatagramPacket(bytes, bytes.size, addr, discoveryPort))
            }
        }
    }

    private fun makeAnnounce(fields: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val allowed = listOf(
            "node_id", "boot_id", "name", "port", "pairing", "pair_port",
            "caps_schema_version", "caps_revision", "caps_digest", "ts"
        )
        val out = LinkedHashMap<String, Any?>()
        out["t"] = "hive-announce"
        out["v"] = 0L
        out["proto"] = HiveCrypto.PROTO
        for (k in allowed) {
            if (fields.containsKey(k) && fields[k] != null) out[k] = fields[k]
        }
        val pairing = out["pairing"] == true
        out["pairing"] = pairing
        if (!pairing) out.remove("pair_port")
        if (out["ts"] == null) out["ts"] = nowFn()
        return out
    }

    private fun broadcastTargets(): List<String> {
        val now = nowFn()
        if (targetsCache.isNotEmpty() && now - targetsCachedAtMs < 30_000L) return targetsCache
        val targets = LinkedHashSet<String>()
        targets.add("255.255.255.255")
        runCatching {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                val addrs = runCatching { nif.interfaceAddresses }.getOrNull() ?: continue
                for (ia in addrs) {
                    val b = ia.broadcast
                    if (b != null) {
                        val host = runCatching { b.hostAddress }.getOrNull()
                        if (!host.isNullOrBlank()) targets.add(host)
                    }
                }
            }
        }
        val list = targets.toList()
        targetsCache = list
        targetsCachedAtMs = now
        return list
    }

    private fun ingest(data: ByteArray, length: Int, srcIp: String) {
        if (length <= 0 || length > 32_768) return
        val text = runCatching { String(data, 0, length, Charsets.UTF_8) }.getOrNull() ?: return
        val obj = runCatching { HiveJson.asMap(HiveJson.parse(text)) }.getOrNull() ?: return
        if (obj["t"] != "hive-announce") return
        if (HiveJson.asLong(obj["v"]) != 0L || obj["proto"] != HiveCrypto.PROTO) return
        val nodeId = obj["node_id"] as? String ?: return
        if (!HiveCrypto.validateUuid4(nodeId) || nodeId == selfNodeIdProvider()) return
        val rawName = obj["name"] as? String
        val name = if (rawName.isNullOrBlank()) nodeId.take(8) else rawName.take(64)
        val port = HiveJson.asInt(obj["port"])?.takeIf { it in 1..65535 } ?: return
        val pairingRaw = obj["pairing"]
        if (pairingRaw != null && pairingRaw !is Boolean) return
        val pairing = pairingRaw == true
        val pairPort: Int? = if (pairing) {
            HiveJson.asInt(obj["pair_port"])?.takeIf { it in 1..65535 } ?: return
        } else null
        val capsSchema = HiveJson.asInt(obj["caps_schema_version"]) ?: return
        val capsRevision = HiveJson.asInt(obj["caps_revision"]) ?: return
        val capsDigest = obj["caps_digest"] as? String ?: return
        if (!capsDigest.startsWith("sha256:")) return
        val bootIdRaw = obj["boot_id"]
        if (bootIdRaw != null && !(bootIdRaw is String && HiveCrypto.isHex32(bootIdRaw))) return
        val tsRaw = obj["ts"]
        val ts = if (tsRaw == null) null else (HiveJson.asLong(tsRaw) ?: return)

        val candidate = HiveDiscoveryCandidate(
            nodeId = nodeId,
            bootId = bootIdRaw as? String,
            name = name,
            address = srcIp,
            port = port,
            pairing = pairing,
            pairPort = pairPort,
            capsSchemaVersion = capsSchema,
            capsRevision = capsRevision,
            capsDigest = capsDigest,
            lastHeardMs = nowFn(),
            ts = ts
        )
        synchronized(lock) {
            candidates[nodeId] = candidate
        }
    }

    private fun prune(now: Long) {
        synchronized(lock) { pruneLocked(now) }
    }

    private fun pruneLocked(now: Long) {
        val deadline = now - 15_000L
        val it = candidates.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.lastHeardMs < deadline) it.remove()
        }
    }
}