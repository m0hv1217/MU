package com.example.visualrecorder.hive.core

import java.security.PrivateKey
import java.util.ArrayDeque
import java.util.Locale
import java.util.UUID

/** 配对尝试限速：每 IP 10 次/分 + 全局 60 次/分；连续错 5 次锁 60 秒。 */
class PairRateLimiter(
    private val perIpLimit: Int = 10,
    private val globalLimit: Int = 60,
    private val wrongLimit: Int = 5,
    private val lockMs: Long = 60_000L,
    private val windowMs: Long = 60_000L
) {
    private val lock = Any()
    private val attemptsIp = HashMap<String, ArrayDeque<Long>>()
    private val attemptsGlobal = ArrayDeque<Long>()
    private val wrong = HashMap<String, Int>()
    private val lockedUntil = HashMap<String, Long>()

    private fun prune(now: Long) {
        val cutoff = now - windowMs
        for (q in attemptsIp.values) {
            while (q.isNotEmpty() && (q.peekFirst() ?: Long.MAX_VALUE) < cutoff) q.pollFirst()
        }
        while (attemptsGlobal.isNotEmpty() && (attemptsGlobal.peekFirst() ?: Long.MAX_VALUE) < cutoff) {
            attemptsGlobal.pollFirst()
        }
        for ((ip, until) in lockedUntil.entries.toList()) {
            if (until <= now) {
                lockedUntil.remove(ip)
                wrong.remove(ip)
            }
        }
    }

    fun checkAndRecord(ip: String, now: Long) {
        synchronized(lock) {
            prune(now)
            val until = lockedUntil[ip]
            if (until != null && now < until) {
                val retry = ((until - now + 999) / 1000).coerceAtLeast(1)
                throw HiveException("rate_limited", "错误次数过多，请 $retry 秒后重试", retryable = true)
            }
            val q = attemptsIp.getOrPut(ip) { ArrayDeque() }
            if (q.size >= perIpLimit || attemptsGlobal.size >= globalLimit) {
                throw HiveException("rate_limited", "配对尝试过于频繁，请稍后重试", retryable = true)
            }
            q.addLast(now)
            attemptsGlobal.addLast(now)
        }
    }

    fun recordWrong(ip: String, now: Long) {
        synchronized(lock) {
            prune(now)
            val n = (wrong[ip] ?: 0) + 1
            wrong[ip] = n
            if (n >= wrongLimit) lockedUntil[ip] = now + lockMs
        }
    }

    fun recordSuccess(ip: String) {
        synchronized(lock) {
            wrong.remove(ip)
        }
    }

    fun remainingLockMs(ip: String, now: Long): Long {
        synchronized(lock) {
            prune(now)
            val until = lockedUntil[ip] ?: return 0L
            return (until - now).coerceAtLeast(0L)
        }
    }
}

object HivePairContext {
    fun build(
        proto: String,
        pairId: String,
        aNodeId: String,
        bNodeId: String,
        aKeyFingerprint: String,
        bKeyFingerprint: String,
        nonceA: String,
        nonceB: String
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "proto" to proto,
        "pair_id" to pairId,
        "a_node_id" to aNodeId,
        "b_node_id" to bNodeId,
        "a_key_fingerprint" to aKeyFingerprint,
        "b_key_fingerprint" to bKeyFingerprint,
        "nonce_a" to nonceA,
        "nonce_b" to nonceB
    )
}

/**
 * 配对状态机（MU 既可作被配端 B，也可作发起端 A）。
 *
 * 所有状态码与一次语义对齐 Assistant：
 * - 窗口过期 410；码错/非 6 位 400（计错次）；锁定/限速 429；码已用 410；
 * - sig_a 验不过 403；本机未点确认 409(conflict, retryable) 且不消耗 pair_id；
 * - pair_id 不存在/已用/过期 410；成功 200 `{accepted:true, sig_b}`。
 */
class HivePairingManager(
    val selfNodeId: String,
    private val nameProvider: () -> String,
    private val selfKeyVersion: Int,
    private val selfPublicKeyB64: String,
    private val selfFingerprint: String,
    private val selfCertPem: String,
    private val mainPortProvider: () -> Int,
    private val privateKey: PrivateKey,
    private val trustWriter: (Map<String, Any?>) -> Unit,
    private val onChange: () -> Unit = {},
    private val nowFn: () -> Long = { System.currentTimeMillis() },
    val rateLimiter: PairRateLimiter = PairRateLimiter()
) {
    private val lock = Any()
    private var window: PairWindow? = null
    private val pending = LinkedHashMap<String, PendingPair>()
    private val outgoing = LinkedHashMap<String, OutgoingPair>()
    private val used = ArrayDeque<String>()
    private val usedSet = HashSet<String>()

    private data class PairWindow(
        val code: String,
        val createdAt: Long,
        val expiresAt: Long,
        var codeConsumed: Boolean = false,
        var pairPort: Int? = null
    )

    private data class PendingPair(
        val pairId: String,
        val remoteIp: String,
        val aNodeId: String,
        val aName: String,
        val aPublicKeyB64: String,
        val aFingerprint: String,
        val aKeyVersion: Int,
        val aNonce: String,
        val aCertificatePem: String,
        val aMainPort: Int?,
        val ctx: LinkedHashMap<String, Any?>,
        val sas: String,
        val createdAt: Long,
        val expiresAt: Long,
        var bConfirmed: Boolean = false,
        var accepted: Boolean = false
    )

    private data class OutgoingPair(
        val pairId: String,
        val host: String,
        val pairPort: Int,
        val peerNodeId: String,
        val peerName: String,
        val peerPublicKeyB64: String,
        val peerFingerprint: String,
        val peerKeyVersion: Int,
        val peerMainPort: Int?,
        val peerCertPem: String,
        val ctx: LinkedHashMap<String, Any?>,
        val sas: String,
        val createdAt: Long,
        val expiresAt: Long,
        var sigA: String? = null,
        var state: String = "awaiting_confirm",
        var lastError: String? = null
    )

    private fun markUsed(pairId: String) {
        if (usedSet.add(pairId)) {
            used.addLast(pairId)
            while (used.size > 256) {
                val old = used.pollFirst()
                if (old != null) usedSet.remove(old)
            }
        }
    }

    private fun selfIdentityMap(): LinkedHashMap<String, Any?> = linkedMapOf(
        "node_id" to selfNodeId,
        "name" to nameProvider(),
        "identity_public_key" to selfPublicKeyB64,
        "identity_certificate" to selfCertPem,
        "key_fingerprint" to selfFingerprint,
        "key_version" to selfKeyVersion,
        "main_port" to mainPortProvider()
    )

    private fun peerPublicMap(nodeId: String, name: String, pub: String, fp: String, kv: Int): LinkedHashMap<String, Any?> =
        linkedMapOf(
            "node_id" to nodeId,
            "name" to name,
            "identity_public_key" to pub,
            "key_fingerprint" to fp,
            "key_version" to kv
        )

    private fun addPendingUsedAll() {
        for (pid in pending.keys.toList()) markUsed(pid)
        pending.clear()
    }

    // ---------------- 窗口 ----------------

    fun openWindow(ttlSec: Int = 120): LinkedHashMap<String, Any?> {
        val now = nowFn()
        synchronized(lock) {
            closeWindowLocked(notify = false)
            val ttl = ttlSec.coerceIn(1, 120)
            val w = PairWindow(
                code = HiveCrypto.randomPairCode6(),
                createdAt = now,
                expiresAt = now + ttl * 1000L
            )
            window = w
            onChange()
            return linkedMapOf(
                "code" to w.code,
                "expires_at" to w.expiresAt,
                "ttl_s" to ttl
            )
        }
    }

    fun setPairPort(port: Int?) {
        synchronized(lock) {
            window?.pairPort = port
        }
        onChange()
    }

    fun closeWindow(): LinkedHashMap<String, Any?> = synchronized(lock) {
        closeWindowLocked(notify = true)
        linkedMapOf("closed" to true)
    }

    private fun closeWindowLocked(notify: Boolean) {
        window = null
        addPendingUsedAll()
        if (notify) onChange()
    }

    fun windowOpen(now: Long = nowFn()): Boolean = synchronized(lock) {
        val w = window
        w != null && now < w.expiresAt
    }

    fun currentPairPort(): Int? = synchronized(lock) { window?.pairPort }

    fun remainingWindowSeconds(now: Long = nowFn()): Int = synchronized(lock) {
        val w = window ?: return 0
        if (now >= w.expiresAt) return 0
        ((w.expiresAt - now + 999) / 1000).toInt()
    }

    /** 定时清理；返回是否有变化（窗口刚过期/待确认超时）。 */
    fun tick(now: Long = nowFn()): Boolean {
        var changed = false
        synchronized(lock) {
            val w = window
            if (w != null && now >= w.expiresAt) {
                closeWindowLocked(notify = false)
                changed = true
            }
            for (o in outgoing.values) {
                if (o.state == "awaiting_confirm" || o.state == "waiting_peer_confirm") {
                    if (now >= o.expiresAt) {
                        o.state = "expired"
                        changed = true
                    }
                }
            }
        }
        if (changed) onChange()
        return changed
    }

    // ---------------- B 侧：pair/begin ----------------

    private fun validatePeerIdentity(body: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val proto = body["proto"]
        if (proto != null && proto != HiveCrypto.PROTO) {
            throw HiveException("bad_request", "配对请求协议版本不匹配")
        }
        val nodeId = body["node_id"] as? String
        if (!HiveCrypto.validateUuid4(nodeId) || nodeId == selfNodeId) {
            throw HiveException("bad_request", "对端 node_id 不合法")
        }
        val rawName = body["name"]
        if (rawName !is String || rawName.trim().isEmpty()) {
            throw HiveException("bad_request", "对端 name 不合法")
        }
        val name = rawName.trim().take(32)
        val nonceA = body["nonce_a"]
        if (!HiveCrypto.isNonce(nonceA)) {
            throw HiveException("bad_request", "nonce_a 必须是 32 位十六进制")
        }
        val pubB64 = body["identity_public_key"] as? String
            ?: throw HiveException("bad_request", "缺少 identity_public_key")
        val parsed = try {
            HiveCrypto.verifyKeyFingerprintConsistency(pubB64, body["key_fingerprint"])
        } catch (e: Exception) {
            throw HiveException("bad_request", "identity_public_key/key_fingerprint 不自洽", cause = e)
        }
        val keyVersionRaw = body["key_version"]
        val keyVersion = when {
            keyVersionRaw == null -> 1
            else -> HiveJson.asInt(keyVersionRaw) ?: -1
        }
        if (keyVersion < 1) throw HiveException("bad_request", "key_version 不合法")

        val certRaw = body["identity_certificate"]
        var certPem = ""
        if (certRaw != null && certRaw != "") {
            if (certRaw !is String) throw HiveException("bad_request", "identity_certificate 不合法")
            try {
                val cert = HiveCrypto.certFromPem(certRaw)
                val certFp = HiveCrypto.fingerprintFromCertDer(cert.encoded)
                if (certFp != parsed.fingerprint) throw IllegalArgumentException("cert mismatch")
                certPem = HiveCrypto.certPemFromDer(cert.encoded)
            } catch (e: Exception) {
                throw HiveException("bad_request", "identity_certificate 与公钥不匹配", cause = e)
            }
        }

        val mainPortRaw = body["main_port"]
        val mainPort = if (mainPortRaw == null) null else {
            val p = HiveJson.asInt(mainPortRaw) ?: -1
            if (p !in 1..65535) throw HiveException("bad_request", "main_port 不合法")
            p
        }
        return linkedMapOf(
            "node_id" to nodeId!!,
            "name" to name,
            "identity_public_key" to pubB64,
            "key_fingerprint" to parsed.fingerprint,
            "key_version" to keyVersion,
            "nonce_a" to (nonceA as String),
            "identity_certificate" to certPem,
            "main_port" to mainPort
        )
    }

    fun pairBegin(remoteIp: String, body: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val now = nowFn()
        synchronized(lock) {
            val w = window
            if (w == null || now >= w.expiresAt) {
                if (w != null) closeWindowLocked(notify = false)
                onChange()
                throw HiveException("expired", "配对窗口已关闭或过期")
            }
            rateLimiter.checkAndRecord(remoteIp, now)

            val rawCode = body["code"]
            val supplied: String? = when (rawCode) {
                is String -> rawCode
                is Long -> if (rawCode in 0..999999) String.format(Locale.ROOT, "%06d", rawCode) else null
                is Int -> if (rawCode in 0..999999) String.format(Locale.ROOT, "%06d", rawCode) else null
                else -> null
            }
            if (supplied == null || !HiveCrypto.isPairCode6(supplied)) {
                rateLimiter.recordWrong(remoteIp, now)
                throw HiveException("bad_request", "配对码错误")
            }
            if (!HiveCrypto.constantTimeEquals(supplied, w.code)) {
                rateLimiter.recordWrong(remoteIp, now)
                throw HiveException("bad_request", "配对码错误")
            }
            if (w.codeConsumed) {
                throw HiveException("expired", "配对码已使用，请重新打开配对窗口")
            }

            val peer = validatePeerIdentity(body)
            rateLimiter.recordSuccess(remoteIp)

            val pairId = HiveCrypto.generateUuid4Lower()
            val nonceB = HiveCrypto.randomNonceHex32()
            val bIdentity = selfIdentityMap()
            val ctx = HivePairContext.build(
                proto = HiveCrypto.PROTO,
                pairId = pairId,
                aNodeId = peer["node_id"] as String,
                bNodeId = selfNodeId,
                aKeyFingerprint = peer["key_fingerprint"] as String,
                bKeyFingerprint = selfFingerprint,
                nonceA = peer["nonce_a"] as String,
                nonceB = nonceB
            )
            val sas = HiveCrypto.computeSas(ctx)
            val pp = PendingPair(
                pairId = pairId,
                remoteIp = remoteIp,
                aNodeId = peer["node_id"] as String,
                aName = peer["name"] as String,
                aPublicKeyB64 = peer["identity_public_key"] as String,
                aFingerprint = peer["key_fingerprint"] as String,
                aKeyVersion = peer["key_version"] as Int,
                aNonce = peer["nonce_a"] as String,
                aCertificatePem = peer["identity_certificate"] as String,
                aMainPort = peer["main_port"] as Int?,
                ctx = ctx,
                sas = sas,
                createdAt = now,
                expiresAt = w.expiresAt
            )
            pending[pairId] = pp
            w.codeConsumed = true
            val expiresIn = ((w.expiresAt - now + 999) / 1000).coerceAtLeast(1L)
            val aEcho = peerPublicMap(
                pp.aNodeId, pp.aName, pp.aPublicKeyB64, pp.aFingerprint, pp.aKeyVersion
            )
            val result = linkedMapOf<String, Any?>(
                "pair_id" to pairId,
                "expires_in" to expiresIn,
                "expires_at" to w.expiresAt,
                "nonce_b" to nonceB,
                "peer" to LinkedHashMap(bIdentity),
                "a" to aEcho,
                "b" to LinkedHashMap(bIdentity)
            )
            onChange()
            return result
        }
    }
    // ---------------- B 侧：pair/accept, pair/cancel ----------------

    fun pairAccept(remoteIp: String, body: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val pairId = body["pair_id"]
        val sigA = body["sig_a"]
        if (pairId !is String || pairId.isEmpty()) throw HiveException("bad_request", "缺少 pair_id")
        if (sigA !is String || sigA.isEmpty()) throw HiveException("bad_request", "缺少 sig_a")
        val now = nowFn()

        var pendingSnapshot: PendingPair?
        synchronized(lock) {
            val pp = pending[pairId]
            if (pp == null) {
                if (usedSet.contains(pairId)) throw HiveException("expired", "pair_id 已使用或已失效")
                throw HiveException("expired", "pair_id 不存在或已过期")
            }
            if (pp.accepted) throw HiveException("expired", "pair_id 已使用")
            if (now >= pp.expiresAt) {
                pending.remove(pairId)
                markUsed(pairId)
                onChange()
                throw HiveException("expired", "配对已过期")
            }

            val aKey = try {
                HiveCrypto.parsePublicKeyB64(pp.aPublicKeyB64).key
            } catch (e: Exception) {
                throw HiveException("bad_request", "对端公钥不合法", cause = e)
            }
            if (!HiveCrypto.verifyPairContextSignature(aKey, pp.ctx, sigA)) {
                throw HiveException("forbidden", "sig_a 验签失败")
            }
            // 只认本机 UI 的确认，绝不把请求里的 confirmed:true 当成本机确认。
            if (!pp.bConfirmed) {
                throw HiveException("conflict", "等待本机用户确认配对", retryable = true)
            }
            pendingSnapshot = pp
        }

        val pp = pendingSnapshot ?: throw HiveException("internal", "配对状态异常")
        val trustRecord = linkedMapOf<String, Any?>(
            "peer_node_id" to pp.aNodeId,
            "peer_identity_public_key" to pp.aPublicKeyB64,
            "key_fingerprint" to pp.aFingerprint,
            "key_version" to pp.aKeyVersion,
            "paired_at" to now,
            "peer_name" to pp.aName,
            "peer_certificate_pem" to pp.aCertificatePem,
            "peer_address" to (remoteIp.ifBlank { pp.remoteIp }),
            "peer_port" to pp.aMainPort
        )
        val sigB = HiveCrypto.signPairContext(privateKey, pp.ctx)
        // 先原子写本地信任，再返回 sig_b。
        try {
            trustWriter(trustRecord)
        } catch (e: Exception) {
            throw HiveException("internal", "写入信任记录失败", cause = e)
        }

        synchronized(lock) {
            val cur = pending[pairId]
            if (cur == null || cur.accepted) throw HiveException("expired", "pair_id 已使用或已失效")
            cur.accepted = true
            pending.remove(pairId)
            markUsed(pairId)
            onChange()
        }
        return linkedMapOf(
            "accepted" to true,
            "sig_b" to sigB
        )
    }

    fun pairCancel(remoteIp: String, body: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val pairId = body["pair_id"]
        if (pairId !is String || pairId.isEmpty()) throw HiveException("bad_request", "缺少 pair_id")
        synchronized(lock) {
            val pp = pending.remove(pairId)
            if (pp == null) throw HiveException("expired", "pair_id 不存在或已失效")
            markUsed(pairId)
            onChange()
        }
        return linkedMapOf("cancelled" to true)
    }

    /** 本机 UI 对 B 侧待确认请求点「确认」。 */
    fun confirmPending(pairId: String): LinkedHashMap<String, Any?> {
        val now = nowFn()
        synchronized(lock) {
            val pp = pending[pairId] ?: throw HiveException("expired", "待确认配对不存在或已失效")
            if (now >= pp.expiresAt) {
                pending.remove(pairId)
                markUsed(pairId)
                onChange()
                throw HiveException("expired", "配对已过期")
            }
            pp.bConfirmed = true
            onChange()
            return pendingView(pp, now)
        }
    }

    /** 本机 UI 对 B 侧待确认请求点「拒绝」。 */
    fun denyPending(pairId: String) {
        synchronized(lock) {
            val pp = pending.remove(pairId)
            if (pp != null) {
                markUsed(pairId)
                onChange()
            }
        }
    }

    // ---------------- A 侧：发起配对 ----------------

    /**
     * 校验 pair/begin 响应并登记 outgoing。必须校验 TLS 证书 SPKI == peer.key_fingerprint。
     * @return outgoing 视图
     */
    fun acceptBeginResponse(
        body: Map<String, Any?>,
        host: String,
        pairPort: Int,
        tlsFingerprint: String,
        tlsCertPem: String,
        nonceA: String,
        fallbackMainPort: Int? = null,
        now: Long = nowFn()
    ): LinkedHashMap<String, Any?> {
        val pairId = body["pair_id"] as? String
        if (!HiveCrypto.validateUuid4(pairId)) throw HiveException("bad_request", "对端返回的 pair_id 不合法")
        val nonceB = body["nonce_b"] as? String
        if (!HiveCrypto.isNonce(nonceB)) throw HiveException("bad_request", "对端返回的 nonce_b 不合法")
        val peer = HiveJson.asMap(body["peer"]) ?: throw HiveException("bad_request", "对端配对响应缺少 peer")
        val bNodeId = peer["node_id"] as? String
        if (!HiveCrypto.validateUuid4(bNodeId) || bNodeId == selfNodeId) {
            throw HiveException("bad_request", "对端 node_id 不合法")
        }
        val bNameRaw = peer["name"] as? String
        if (bNameRaw.isNullOrBlank()) throw HiveException("bad_request", "对端 name 不合法")
        val bName = bNameRaw.take(32)
        val pubB64 = peer["identity_public_key"] as? String
            ?: throw HiveException("bad_request", "对端缺少 identity_public_key")
        val parsed = try {
            HiveCrypto.verifyKeyFingerprintConsistency(pubB64, peer["key_fingerprint"])
        } catch (e: Exception) {
            throw HiveException("bad_request", "对端身份公钥/指纹不自洽", cause = e)
        }
        if (tlsFingerprint != parsed.fingerprint) {
            throw HiveException("forbidden", "配对端口 TLS 证书指纹与对端声明身份不一致")
        }
        var certPem = ""
        val certRaw = peer["identity_certificate"]
        if (certRaw is String && certRaw.isNotBlank()) {
            try {
                val cert = HiveCrypto.certFromPem(certRaw)
                if (HiveCrypto.fingerprintFromCertDer(cert.encoded) != parsed.fingerprint) {
                    throw IllegalArgumentException("cert mismatch")
                }
                certPem = HiveCrypto.certPemFromDer(cert.encoded)
            } catch (e: Exception) {
                throw HiveException("bad_request", "对端 identity_certificate 与公钥不匹配", cause = e)
            }
        }
        if (certPem.isBlank() && tlsCertPem.isNotBlank()) {
            certPem = runCatching {
                val cert = HiveCrypto.certFromPem(tlsCertPem)
                if (HiveCrypto.fingerprintFromCertDer(cert.encoded) != parsed.fingerprint) ""
                else HiveCrypto.certPemFromDer(cert.encoded)
            }.getOrDefault("")
        }

        val keyVersion = HiveJson.asInt(peer["key_version"])?.takeIf { it >= 1 } ?: 1
        var mainPort = HiveJson.asInt(peer["main_port"])?.takeIf { it in 1..65535 }
        if (mainPort == null) mainPort = fallbackMainPort?.takeIf { it in 1..65535 }

        val expiresAt: Long = HiveJson.asLong(body["expires_at"])?.takeIf { it > 0 } ?: run {
            val expIn = HiveJson.asDouble(body["expires_in"])?.takeIf { it > 0 && it <= 3600 } ?: 120.0
            now + (expIn * 1000).toLong()
        }

        val ctx = HivePairContext.build(
            proto = HiveCrypto.PROTO,
            pairId = pairId!!,
            aNodeId = selfNodeId,
            bNodeId = bNodeId!!,
            aKeyFingerprint = selfFingerprint,
            bKeyFingerprint = parsed.fingerprint,
            nonceA = nonceA,
            nonceB = nonceB!!
        )
        val sas = HiveCrypto.computeSas(ctx)
        val out = OutgoingPair(
            pairId = pairId,
            host = host,
            pairPort = pairPort,
            peerNodeId = bNodeId,
            peerName = bName,
            peerPublicKeyB64 = pubB64,
            peerFingerprint = parsed.fingerprint,
            peerKeyVersion = keyVersion,
            peerMainPort = mainPort,
            peerCertPem = certPem,
            ctx = ctx,
            sas = sas,
            createdAt = now,
            expiresAt = expiresAt
        )
        synchronized(lock) {
            outgoing[pairId] = out
            while (outgoing.size > 32) {
                val firstKey = outgoing.keys.firstOrNull() ?: break
                outgoing.remove(firstKey)
            }
            onChange()
            return outgoingView(out, now)
        }
    }

    fun confirmOutgoing(pairId: String): String {
        val now = nowFn()
        val sigA: String
        synchronized(lock) {
            val out = outgoing[pairId] ?: throw HiveException("not_found", "配对请求不存在")
            if (now >= out.expiresAt && out.state != "trusted") {
                out.state = "expired"
                onChange()
                throw HiveException("expired", "配对已过期")
            }
            out.sigA = out.sigA ?: HiveCrypto.signPairContext(privateKey, out.ctx)
            sigA = out.sigA!!
        }
        return sigA
    }

    fun markOutgoingWaitingPeer(pairId: String, now: Long = nowFn()): LinkedHashMap<String, Any?>? {
        synchronized(lock) {
            val out = outgoing[pairId] ?: return null
            if (out.state == "awaiting_confirm" || out.state == "waiting_peer_confirm") {
                if (now >= out.expiresAt) out.state = "expired" else out.state = "waiting_peer_confirm"
                onChange()
            }
            return outgoingView(out, now)
        }
    }

    fun completeOutgoing(pairId: String, sigB: String, now: Long = nowFn()): LinkedHashMap<String, Any?> {
        val out: OutgoingPair
        synchronized(lock) {
            out = outgoing[pairId] ?: throw HiveException("not_found", "配对请求不存在")
            if (out.state == "trusted") return outgoingView(out, now)
            if (out.state == "expired" && now >= out.expiresAt) {
                throw HiveException("expired", "配对已过期")
            }
        }
        val pub = try {
            HiveCrypto.parsePublicKeyB64(out.peerPublicKeyB64).key
        } catch (e: Exception) {
            synchronized(lock) {
                out.state = "failed"
                out.lastError = "对端公钥不合法"
                onChange()
            }
            throw HiveException("forbidden", "sig_b 验签失败，未写入信任", cause = e)
        }
        if (!HiveCrypto.verifyPairContextSignature(pub, out.ctx, sigB)) {
            synchronized(lock) {
                out.state = "failed"
                out.lastError = "sig_b 验签失败"
                onChange()
            }
            throw HiveException("forbidden", "sig_b 验签失败，未写入信任")
        }
        val trustRecord = linkedMapOf<String, Any?>(
            "peer_node_id" to out.peerNodeId,
            "peer_identity_public_key" to out.peerPublicKeyB64,
            "key_fingerprint" to out.peerFingerprint,
            "key_version" to out.peerKeyVersion,
            "paired_at" to now,
            "peer_name" to out.peerName,
            "peer_certificate_pem" to out.peerCertPem,
            "peer_address" to out.host,
            "peer_port" to out.peerMainPort
        )
        try {
            trustWriter(trustRecord)
        } catch (e: Exception) {
            synchronized(lock) {
                out.state = "failed"
                out.lastError = "写入信任记录失败"
                onChange()
            }
            throw HiveException("internal", "写入信任记录失败", cause = e)
        }
        synchronized(lock) {
            out.state = "trusted"
            out.lastError = null
            onChange()
            return outgoingView(out, now)
        }
    }

    fun markOutgoingFailure(pairId: String, status: Int, message: String) {
        synchronized(lock) {
            val out = outgoing[pairId] ?: return
            if (out.state == "trusted") return
            out.state = when (status) {
                410 -> "expired"
                400, 403 -> "failed"
                else -> if (out.state == "awaiting_confirm") "waiting_peer_confirm" else out.state
            }
            out.lastError = message
            onChange()
        }
    }

    fun cancelOutgoing(pairId: String) {
        synchronized(lock) {
            val out = outgoing[pairId] ?: return
            if (out.state == "awaiting_confirm" || out.state == "waiting_peer_confirm") {
                out.state = "cancelled"
                onChange()
            }
        }
    }

    fun getOutgoing(pairId: String): LinkedHashMap<String, Any?>? {
        val now = nowFn()
        synchronized(lock) {
            val out = outgoing[pairId] ?: return null
            return outgoingView(out, now)
        }
    }

    fun outgoingState(pairId: String): String? = synchronized(lock) { outgoing[pairId]?.state }

    fun outgoingInfo(pairId: String): LinkedHashMap<String, Any?>? {
        synchronized(lock) {
            val out = outgoing[pairId] ?: return null
            return linkedMapOf(
                "pair_id" to out.pairId,
                "host" to out.host,
                "pair_port" to out.pairPort,
                "peer_node_id" to out.peerNodeId,
                "peer_name" to out.peerName,
                "key_fingerprint" to out.peerFingerprint,
                "sas" to out.sas,
                "expires_at" to out.expiresAt,
                "state" to out.state,
                "sig_a" to out.sigA,
                "last_error" to out.lastError
            )
        }
    }

    // ---------------- 视图与状态快照 ----------------

    private fun pendingView(pp: PendingPair, now: Long): LinkedHashMap<String, Any?> = linkedMapOf(
        "pair_id" to pp.pairId,
        "role" to "target",
        "peer" to linkedMapOf<String, Any?>(
            "node_id" to pp.aNodeId,
            "name" to pp.aName,
            "key_fingerprint" to pp.aFingerprint
        ),
        "sas" to pp.sas,
        "confirmed" to pp.bConfirmed,
        "expires_at" to pp.expiresAt,
        "expires_in" to ((pp.expiresAt - now + 999) / 1000).coerceAtLeast(0L)
    )

    private fun outgoingView(out: OutgoingPair, now: Long): LinkedHashMap<String, Any?> = linkedMapOf(
        "pair_id" to out.pairId,
        "role" to "initiator",
        "peer" to linkedMapOf<String, Any?>(
            "node_id" to out.peerNodeId,
            "name" to out.peerName,
            "key_fingerprint" to out.peerFingerprint
        ),
        "sas" to out.sas,
        "state" to out.state,
        "host" to out.host,
        "pair_port" to out.pairPort,
        "expires_at" to out.expiresAt,
        "expires_in" to ((out.expiresAt - now + 999) / 1000).coerceAtLeast(0L),
        "last_error" to out.lastError
    )

    fun pendingViews(now: Long = nowFn()): List<LinkedHashMap<String, Any?>> = synchronized(lock) {
        pending.values.map { pendingView(it, now) }
    }

    fun outgoingViews(now: Long = nowFn()): List<LinkedHashMap<String, Any?>> = synchronized(lock) {
        outgoing.values.map { outgoingView(it, now) }
    }

    fun state(now: Long = nowFn()): LinkedHashMap<String, Any?> = synchronized(lock) {
        val w = window
        val open = w != null && now < w.expiresAt
        val pendingRows = if (open) pending.values.map { pendingView(it, now) } else emptyList()
        val outRows = outgoing.values.map { outgoingView(it, now) }
        linkedMapOf(
            "window_open" to open,
            "code" to (if (open) w!!.code else null),
            "pair_port" to (if (open) w!!.pairPort else null),
            "expires_at" to (if (open) w!!.expiresAt else null),
            "expires_in" to (if (open) ((w!!.expiresAt - now + 999) / 1000).coerceAtLeast(0L) else 0L),
            "pending" to pendingRows,
            "outgoing" to outRows
        )
    }

    fun clearOutgoing() {
        synchronized(lock) {
            outgoing.clear()
            onChange()
        }
    }
}