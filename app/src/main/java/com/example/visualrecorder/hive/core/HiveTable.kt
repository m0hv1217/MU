package com.example.visualrecorder.hive.core

import java.io.File
import java.security.PrivateKey

/** 签名声明的生成与校验（11 个签名字段 + 3 个外层字段 + 非签名 key_fingerprint）。 */
object HiveStatements {
    val SIGNED_FIELDS = listOf(
        "origin_node_id", "boot_id", "counter", "name", "node_status",
        "key_version", "caps_schema_version", "caps_revision", "caps_digest",
        "issued_at", "expires_at"
    )
    val OUTER_FIELDS = listOf("identity_public_key", "signature_alg", "signature")
    const val MAX_TTL_MS = 300_000L
    private val DIGEST_RE = Regex("^sha256:[0-9a-f]{64}$")
    private val MAX_SAFE = 9_007_199_254_740_991L

    data class StatementValidation(
        val ok: Boolean,
        val reason: String,
        val signatureValid: Boolean = false,
        val identityVerified: Boolean = false,
        val trustStatus: String = "unknown",
        val fingerprint: String? = null,
        val ttlMs: Long = 0L,
        val fields: LinkedHashMap<String, Any?>? = null
    )

    fun signedFieldsFrom(statement: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        val missing = ArrayList<String>()
        for (k in SIGNED_FIELDS) {
            if (!statement.containsKey(k)) missing.add(k) else out[k] = statement[k]
        }
        if (missing.isNotEmpty()) throw IllegalArgumentException("statement 缺少签名字段: ${missing.joinToString(",")}")
        return out
    }

    /** 声明边界校验，返回 null 表示通过，否则返回错误原因字符串。 */
    fun validateSignedFields(fields: Map<String, Any?>): String? {
        if (!HiveCrypto.validateUuid4(fields["origin_node_id"])) return "bad_origin_node_id"
        if (!HiveCrypto.isHex32(fields["boot_id"])) return "bad_boot_id"
        val counter = HiveJson.asLong(fields["counter"])
        if (counter == null || counter < 0 || counter > MAX_SAFE) return "bad_counter"
        val name = fields["name"]
        if (name !is String || name.isEmpty() || name.length > 64) return "bad_name"
        val ns = fields["node_status"]
        if (ns !is String || ns !in HiveStatus.NODE_STATUSES) return "bad_node_status"
        val kv = HiveJson.asLong(fields["key_version"])
        if (kv == null || kv < 1) return "bad_key_version"
        val csv = HiveJson.asLong(fields["caps_schema_version"])
        if (csv == null || csv < 1) return "bad_caps_schema_version"
        val cr = HiveJson.asLong(fields["caps_revision"])
        if (cr == null || cr < 1) return "bad_caps_revision"
        val digest = fields["caps_digest"]
        if (digest !is String || !DIGEST_RE.matches(digest)) return "bad_caps_digest"
        val issued = HiveJson.asLong(fields["issued_at"])
        val expires = HiveJson.asLong(fields["expires_at"])
        if (issued == null || expires == null || issued <= 0 || expires <= issued) return "bad_timestamps"
        return null
    }

    fun signStatement(
        privateKey: PrivateKey,
        identityPublicKeyB64: String,
        keyFingerprint: String,
        originNodeId: String,
        bootId: String,
        counter: Long,
        name: String,
        nodeStatus: String,
        keyVersion: Int,
        caps: Map<String, Any?>,
        issuedAt: Long,
        expiresAt: Long = issuedAt + MAX_TTL_MS
    ): LinkedHashMap<String, Any?> {
        val fields = LinkedHashMap<String, Any?>()
        fields["origin_node_id"] = originNodeId
        fields["boot_id"] = bootId
        fields["counter"] = counter
        fields["name"] = name.take(64)
        fields["node_status"] = nodeStatus
        fields["key_version"] = keyVersion
        fields["caps_schema_version"] = HiveJson.asInt(caps["caps_schema_version"]) ?: HiveCaps.CAPS_SCHEMA_VERSION
        fields["caps_revision"] = HiveJson.asInt(caps["caps_revision"]) ?: 1
        fields["caps_digest"] = caps["caps_digest"] as String
        fields["issued_at"] = issuedAt
        fields["expires_at"] = expiresAt
        val reason = validateSignedFields(fields)
        if (reason != null) throw IllegalArgumentException("声明字段不合法: $reason")
        val sig = HiveCrypto.signStatementFields(privateKey, fields)
        val out = LinkedHashMap<String, Any?>()
        out.putAll(fields)
        out["identity_public_key"] = identityPublicKeyB64
        out["key_fingerprint"] = keyFingerprint
        out["signature_alg"] = HiveCrypto.SIGNATURE_ALG
        out["signature"] = sig
        return out
    }

    fun validate(
        statement: Map<String, Any?>,
        trustRecord: Map<String, Any?>?,
        now: Long,
        verifyExpired: Boolean = true
    ): StatementValidation {
        if (statement["signature_alg"] != HiveCrypto.SIGNATURE_ALG) {
            return StatementValidation(false, "unsupported_signature_alg")
        }
        val fields = try {
            signedFieldsFrom(statement)
        } catch (_: Exception) {
            return StatementValidation(false, "missing_fields")
        }
        val reason = validateSignedFields(fields)
        if (reason != null) return StatementValidation(false, reason)

        val pubB64 = statement["identity_public_key"]
        val signature = statement["signature"]
        if (pubB64 !is String || signature !is String) {
            return StatementValidation(false, "missing_outer_fields")
        }
        val embedded = try {
            HiveCrypto.parsePublicKeyB64(pubB64)
        } catch (_: Exception) {
            return StatementValidation(false, "bad_identity_public_key")
        }
        val stmtFp = statement["key_fingerprint"]
        if (stmtFp != null && (stmtFp !is String || stmtFp != embedded.fingerprint)) {
            return StatementValidation(false, "fingerprint_mismatch")
        }

        var trustStatus = "unknown"
        var identityVerified = false
        var verifyKey = embedded.key
        if (trustRecord != null) {
            trustStatus = (trustRecord["trust_status"] as? String) ?: "unknown"
            val recPubB64 = trustRecord["peer_identity_public_key"] as? String
            val recFp = trustRecord["key_fingerprint"] as? String
            var recParsed: HiveCrypto.ParsedPublicKey? = null
            if (!recPubB64.isNullOrBlank()) {
                recParsed = try {
                    HiveCrypto.parsePublicKeyB64(recPubB64)
                } catch (_: Exception) {
                    return StatementValidation(false, "bad_trust_record", trustStatus = trustStatus)
                }
                if (recFp != null && recParsed.fingerprint != recFp) {
                    return StatementValidation(false, "bad_trust_record", trustStatus = trustStatus)
                }
            }
            if (recParsed != null) {
                if (recParsed.fingerprint != embedded.fingerprint) {
                    return StatementValidation(false, "identity_mismatch", trustStatus = trustStatus)
                }
                verifyKey = recParsed.key
            } else if (recFp != null && recFp != embedded.fingerprint) {
                return StatementValidation(false, "identity_mismatch", trustStatus = trustStatus)
            }
            if (trustStatus == "trusted") identityVerified = true
        }

        if (!HiveCrypto.verifyStatementFieldsB64(verifyKey, fields, signature)) {
            return StatementValidation(false, "invalid_signature", trustStatus = trustStatus)
        }
        val expires = HiveJson.asLong(fields["expires_at"]) ?: 0L
        val issued = HiveJson.asLong(fields["issued_at"]) ?: 0L
        if (verifyExpired && expires <= now) {
            return StatementValidation(false, "expired", trustStatus = trustStatus, fingerprint = embedded.fingerprint, fields = fields)
        }
        val ttl = minOf(expires - issued, MAX_TTL_MS)
        if (ttl <= 0) {
            return StatementValidation(false, "expired", trustStatus = trustStatus, fingerprint = embedded.fingerprint, fields = fields)
        }
        return StatementValidation(
            ok = true,
            reason = "",
            signatureValid = true,
            identityVerified = identityVerified,
            trustStatus = trustStatus,
            fingerprint = embedded.fingerprint,
            ttlMs = ttl,
            fields = fields
        )
    }
}
private val CAPS_DIGEST_RE = Regex("^sha256:[0-9a-f]{64}$")

/** 从已验签声明字段/节点行中提取对端能力表摘要；不合法返回 null。 */
fun capsSummaryFromFields(fields: Map<String, Any?>): HiveCapsSummary? {
    val rev = HiveJson.asInt(fields["caps_revision"]) ?: return null
    val digest = fields["caps_digest"] as? String ?: return null
    val schema = HiveJson.asInt(fields["caps_schema_version"]) ?: return null
    if (rev < 1 || schema < 1 || !CAPS_DIGEST_RE.matches(digest)) return null
    return HiveCapsSummary(rev, digest, schema)
}

fun capsSummaryFromRow(row: Map<String, Any?>?): HiveCapsSummary? {
    if (row == null) return null
    val direct = capsSummaryFromFields(row)
    if (direct != null) return direct
    val stmt = HiveJson.asMap(row["statement"]) ?: return null
    return capsSummaryFromFields(stmt)
}

fun verifiedCapsSummaryFromRow(row: Map<String, Any?>?): HiveCapsSummary? {
    if (row == null) return null
    val rev = HiveJson.asInt(row["caps_verified_revision"]) ?: return null
    val digest = row["caps_verified_digest"] as? String ?: return null
    val schema = HiveJson.asInt(row["caps_verified_schema_version"]) ?: return null
    if (rev < 1 || schema < 1 || !CAPS_DIGEST_RE.matches(digest)) return null
    return HiveCapsSummary(rev, digest, schema)
}

/**
 * 节点表（v0.3 §9.4）：落盘 files/hive/nodes.json；重启恢复行但链路/会话状态重置。
 * 行字段名对齐 PC：trust/trust_status/signature_valid/identity_verified/node_status/
 * link_status/session_status/source/observed_at/local_expiry/accepted_counter/conflict/
 * caps_revision/caps_digest/caps_schema_version/caps_conflict/caps_verified_*。
 */
class HiveNodeTable(
    val selfNodeId: String,
    private val trustStore: TrustStore,
    private val nowFn: () -> Long = { System.currentTimeMillis() },
    private val dataDir: File? = null,
    private val log: (String) -> Unit = {}
) {
    private val lock = Any()
    private val rows = LinkedHashMap<String, LinkedHashMap<String, Any?>>()
    /** 最近一次 recordPeerTraffic 落盘时间（用于 PATH_OPS 5s 落盘节流；0 = 尚未落盘）。 */
    private var lastPersistAtMs: Long = 0L
    private val capsDeclared = HashMap<String, HiveCapsSummary>()
    private val peerCaps = HashMap<String, HiveCapsSummary>()
    private val capsPending = HashMap<String, HiveCapsSummary>()

    data class MergeResult(val status: String, val row: LinkedHashMap<String, Any?>?)

    data class CapsApplyResult(
        val status: String,
        val checks: LinkedHashMap<String, Boolean>,
        val accepted: HiveCapsSummary?,
        val row: LinkedHashMap<String, Any?>?
    )

    init {
        if (dataDir != null) loadPersistedRows()
        loadCapsState()
    }

    private fun persistLocked() {
        val dir = dataDir ?: return
        try {
            val list = rows.values.mapNotNull { copyRow(it) }
            HiveStore.saveNodes(dir, list, nowFn())
        } catch (e: Exception) {
            log("节点表写盘失败：${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun loadPersistedRows() {
        val dir = dataDir ?: return
        val saved = HiveStore.loadNodes(dir)
        synchronized(lock) {
            var needsNormalize = false
            for (raw in saved) {
                val nid = raw["node_id"] as? String ?: continue
                if (nid == selfNodeId || !HiveCrypto.validateUuid4(nid)) continue
                // 落盘归一化：仅当原文件确有非归一字段时，在构造期写回一次（读路径不写盘）
                if (raw["link_status"] != "unknown" ||
                    raw["session_status"] != "none" ||
                    raw["link_down"] == true ||
                    (HiveJson.asLong(raw["last_auth_ms"]) ?: 0L) != 0L ||
                    (HiveJson.asLong(raw["last_seen_at"]) ?: 0L) != 0L ||
                    (HiveJson.asLong(raw["received_at"]) ?: 0L) != 0L
                ) {
                    needsNormalize = true
                }
                val sourceMap = HiveJson.asMap(raw["source"])
                val source = if (sourceMap != null) {
                    HiveJson.deepCopyMap(sourceMap)
                } else {
                    linkedMapOf<String, Any?>("kind" to "direct", "hops" to 0L)
                }
                val addrs = ArrayList<Any?>()
                (raw["addrs"] as? List<*>)?.forEach { addrs.add(HiveJson.deepCopy(it)) }
                val row = LinkedHashMap<String, Any?>()
                row["node_id"] = nid
                row["name"] = (raw["name"] as? String)?.ifBlank { nid.take(8) } ?: nid.take(8)
                row["addrs"] = addrs
                row["trust"] = (raw["trust_status"] as? String) ?: "unknown"
                row["trust_status"] = (raw["trust_status"] as? String) ?: "unknown"
                row["signature_valid"] = raw["signature_valid"] as? Boolean
                row["identity_verified"] = raw["identity_verified"] == true
                row["node_status"] = (raw["node_status"] as? String) ?: "unknown"
                row["link_status"] = "unknown"
                row["session_status"] = "none"
                row["source"] = source
                row["statement"] = HiveJson.deepCopy(raw["statement"])
                row["observed_at"] = HiveJson.asLong(raw["observed_at"]) ?: 0L
                row["received_at"] = 0L
                row["last_seen_at"] = 0L
                row["last_auth_ms"] = 0L
                row["local_ttl"] = HiveJson.asLong(raw["local_ttl"])
                row["local_expiry"] = HiveJson.asLong(raw["local_expiry"])
                row["accepted_counter"] = HiveJson.asLong(raw["accepted_counter"])
                row["conflict"] = raw["conflict"] == true
                row["conflict_counter"] = HiveJson.asLong(raw["conflict_counter"])
                row["conflict_at"] = HiveJson.asLong(raw["conflict_at"])
                row["last_statement_received_from"] = raw["last_statement_received_from"] as? String
                row["last_statement_hops"] = HiveJson.asLong(raw["last_statement_hops"]) ?: 0L
                row["link_down"] = false
                row["caps_revision"] = HiveJson.asInt(raw["caps_revision"])
                row["caps_digest"] = raw["caps_digest"] as? String
                row["caps_schema_version"] = HiveJson.asInt(raw["caps_schema_version"])
                row["caps_conflict"] = raw["caps_conflict"] == true
                row["caps_verified_revision"] = HiveJson.asInt(raw["caps_verified_revision"])
                row["caps_verified_digest"] = raw["caps_verified_digest"] as? String
                row["caps_verified_schema_version"] = HiveJson.asInt(raw["caps_verified_schema_version"])
                rows[nid] = row
            }
            if (needsNormalize) persistLocked()
        }
    }

    private fun loadCapsState() {
        synchronized(lock) {
            capsDeclared.clear()
            peerCaps.clear()
            capsPending.clear()
            for ((nid, row) in rows) {
                val decl = capsSummaryFromRow(row)
                if (decl != null) capsDeclared[nid] = decl
                val verified = verifiedCapsSummaryFromRow(row)
                if (verified != null) peerCaps[nid] = verified
                if (decl != null && row["caps_conflict"] != true) {
                    val v = peerCaps[nid]
                    if (v == null || v != decl) capsPending[nid] = decl
                }
            }
        }
    }

    private fun copyRow(row: Map<String, Any?>?): LinkedHashMap<String, Any?>? {
        if (row == null) return null
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in row) out[k] = HiveJson.deepCopy(v)
        return out
    }

    private fun asLongInt(value: Any?): Long? = HiveJson.asLong(value)

    @Suppress("UNCHECKED_CAST")
    private fun signedCanon(statement: Map<String, Any?>?): ByteArray? {
        if (statement == null) return null
        return try {
            HiveJcs.dumps(HiveStatements.signedFieldsFrom(statement))
        } catch (_: Exception) {
            null
        }
    }

    fun mergeEnvelope(
        envelope: Map<String, Any?>,
        directPeerId: String?,
        now: Long = nowFn()
    ): MergeResult {
        val hopsLong = asLongInt(envelope["hops"] ?: 0L)
            ?: return MergeResult("invalid", null)
        if (hopsLong < 0 || hopsLong > 2) return MergeResult("hops_exceeded", null)
        val hops = hopsLong.toInt()

        val rawStmt = HiveJson.asMap(envelope["statement"]) ?: return MergeResult("invalid", null)
        val statement = LinkedHashMap<String, Any?>()
        statement.putAll(rawStmt)
        val origin = statement["origin_node_id"] as? String
        if (!HiveCrypto.validateUuid4(origin)) return MergeResult("invalid", null)
        if (origin == selfNodeId) return MergeResult("self_statement", null)

        val trustRec = trustStore.get(origin!!)
        val proof = HiveStatements.validate(statement, trustRec, now, verifyExpired = true)
        if (!proof.ok) return MergeResult(proof.reason.ifBlank { "invalid" }, null)
        val fields = proof.fields ?: return MergeResult("invalid", null)
        val counter = HiveJson.asLong(fields["counter"]) ?: return MergeResult("invalid", null)

        synchronized(lock) {
            val existing = rows[origin]
            val existingCounter = existing?.let { asLongInt(it["accepted_counter"]) }
            if (existingCounter != null) {
                if (counter < existingCounter) {
                    return MergeResult("old_counter", copyRow(existing))
                }
                if (counter == existingCounter) {
                    val oldStmt = HiveJson.asMap(existing["statement"])
                    val oldCanon = signedCanon(oldStmt)
                    val newCanon = signedCanon(statement)
                    val same = oldCanon != null && newCanon != null && oldCanon.contentEquals(newCanon)
                    if (same) return MergeResult("duplicate", copyRow(existing))
                    if (existing["conflict"] != true) {
                        existing["conflict"] = true
                        existing["conflict_counter"] = counter
                        existing["conflict_at"] = now
                        persistLocked()
                    }
                    return MergeResult("conflict", copyRow(existing))
                }
            }

            val isFromOrigin = directPeerId != null && directPeerId == origin
            val source: LinkedHashMap<String, Any?>
            val linkStatus: String
            val sessionStatus: String
            if (isFromOrigin && hops == 0) {
                source = linkedMapOf("kind" to "direct", "hops" to 0L)
                linkStatus = "up"
                sessionStatus = "active"
            } else {
                val viaHops = maxOf(1, minOf(2, if (hops > 0) hops else 1))
                val via = ArrayList<Any?>()
                if (directPeerId != null) via.add(directPeerId)
                source = linkedMapOf("kind" to "relayed", "via" to via, "hops" to viaHops.toLong())
                linkStatus = "unknown"
                sessionStatus = "none"
            }

            // ---------- 能力表版本合并（v0.3 §5.1） ----------
            var priorCaps = capsDeclared[origin]
            if (priorCaps == null && existing != null) {
                priorCaps = capsSummaryFromRow(existing)
                if (priorCaps != null) capsDeclared[origin] = priorCaps
            }
            val declaredCaps = capsSummaryFromFields(fields)
            var capsConflictFlag = existing?.get("caps_conflict") == true
            var acceptedCaps: HiveCapsSummary? = priorCaps
            if (declaredCaps != null) {
                when {
                    priorCaps == null -> {
                        acceptedCaps = declaredCaps
                        capsDeclared[origin] = declaredCaps
                        capsPending[origin] = declaredCaps
                        log("[hive] 能力表待取回：${origin.take(8)} rev=${declaredCaps.revision}")
                    }
                    declaredCaps.revision > priorCaps.revision -> {
                        acceptedCaps = declaredCaps
                        capsDeclared[origin] = declaredCaps
                        capsPending[origin] = declaredCaps
                        log("[hive] 能力表新版本声明：${origin.take(8)} rev=${priorCaps.revision}->${declaredCaps.revision}")
                    }
                    declaredCaps.revision < priorCaps.revision -> {
                        acceptedCaps = priorCaps
                        log("[hive] 能力表旧 revision 丢弃：${origin.take(8)} 声明=${declaredCaps.revision} 已接受=${priorCaps.revision}")
                    }
                    else -> {
                        acceptedCaps = priorCaps
                        if (declaredCaps.digest != priorCaps.digest || declaredCaps.schemaVersion != priorCaps.schemaVersion) {
                            capsConflictFlag = true
                            log("[hive] 能力表冲突：${origin.take(8)} rev=${declaredCaps.revision} 同 revision 异 digest，不选边")
                        }
                    }
                }
            }
            val verifiedCaps = peerCaps[origin]

            val observedAt = asLongInt(envelope["observed_at"])?.takeIf { it > 0 } ?: now
            val addrs = ArrayList<Any?>()
            val oldAddrs = existing?.get("addrs") as? List<*>
            if (oldAddrs != null) addrs.addAll(oldAddrs)
            val ttlMs = proof.ttlMs
            val row = LinkedHashMap<String, Any?>()
            row["node_id"] = origin
            row["name"] = fields["name"]
            row["addrs"] = addrs
            row["trust"] = proof.trustStatus
            row["trust_status"] = proof.trustStatus
            row["signature_valid"] = true
            row["identity_verified"] = proof.identityVerified
            row["node_status"] = fields["node_status"]
            row["link_status"] = linkStatus
            row["session_status"] = sessionStatus
            row["source"] = source
            row["statement"] = HiveJson.deepCopy(statement)
            row["observed_at"] = observedAt
            row["received_at"] = now
            row["last_seen_at"] = now
            row["last_auth_ms"] = if (isFromOrigin) now else null
            row["local_ttl"] = ttlMs
            row["local_expiry"] = now + ttlMs
            row["accepted_counter"] = counter
            row["conflict"] = false
            row["last_statement_received_from"] = directPeerId
            row["last_statement_hops"] = hops.toLong()
            row["link_down"] = false
            row["caps_revision"] = acceptedCaps?.revision
            row["caps_digest"] = acceptedCaps?.digest
            row["caps_schema_version"] = acceptedCaps?.schemaVersion
            row["caps_conflict"] = capsConflictFlag
            row["caps_verified_revision"] = verifiedCaps?.revision
            row["caps_verified_digest"] = verifiedCaps?.digest
            row["caps_verified_schema_version"] = verifiedCaps?.schemaVersion
            rows[origin] = row
            persistLocked()
            return MergeResult("accepted", copyRow(row))
        }
    }

    fun ensurePeerPlaceholder(
        peerId: String,
        now: Long = nowFn(),
        remoteAddr: String? = null,
        remotePort: Int? = null
    ): LinkedHashMap<String, Any?>? {
        synchronized(lock) {
            rows[peerId]?.let { return copyRow(it) }
            val rec = trustStore.get(peerId) ?: return null
            val addrs = ArrayList<Any?>()
            val recAddr = rec["peer_address"] as? String
            val recPort = HiveJson.asInt(rec["peer_port"])
            if (!recAddr.isNullOrBlank() && recPort != null) addrs.add("$recAddr:$recPort")
            else if (!remoteAddr.isNullOrBlank() && remotePort != null) addrs.add("$remoteAddr:$remotePort")
            val row = LinkedHashMap<String, Any?>()
            row["node_id"] = peerId
            row["name"] = (rec["peer_name"] as? String)?.ifBlank { peerId.take(8) } ?: peerId.take(8)
            row["addrs"] = addrs
            row["trust"] = rec["trust_status"] ?: "unknown"
            row["trust_status"] = rec["trust_status"] ?: "unknown"
            row["signature_valid"] = null
            row["identity_verified"] = rec["trust_status"] == "trusted"
            row["node_status"] = "unknown"
            row["link_status"] = "up"
            row["session_status"] = "active"
            row["source"] = linkedMapOf("kind" to "direct", "hops" to 0L)
            row["statement"] = null
            row["observed_at"] = now
            row["received_at"] = now
            row["last_seen_at"] = now
            row["last_auth_ms"] = now
            row["local_ttl"] = null
            row["local_expiry"] = null
            row["accepted_counter"] = null
            row["conflict"] = false
            row["last_statement_received_from"] = peerId
            row["last_statement_hops"] = 0L
            row["link_down"] = false
            row["caps_revision"] = null
            row["caps_digest"] = null
            row["caps_schema_version"] = null
            row["caps_conflict"] = false
            row["caps_verified_revision"] = null
            row["caps_verified_digest"] = null
            row["caps_verified_schema_version"] = null
            rows[peerId] = row
            persistLocked()
            lastPersistAtMs = now
            return copyRow(row)
        }
    }

    /**
     * 记录对端流量（内存行每次更新：last_auth_ms/link_status=up 等）。
     * [persistIntervalMs] > 0 时对落盘做节流：距上次落盘不足该间隔就只更新内存、不写 nodes.json；
     * 0（默认）= 每次落盘（其它路径保持原行为）。首次（lastPersistAtMs=0）必写。
     */
    fun recordPeerTraffic(
        peerId: String,
        now: Long = nowFn(),
        remoteAddr: String? = null,
        remotePort: Int? = null,
        persistIntervalMs: Long = 0L
    ) {
        ensurePeerPlaceholder(peerId, now, remoteAddr, remotePort)
        synchronized(lock) {
            val row = rows[peerId] ?: return
            // 记录前的有效链路状态：存储的 up 可能已随时间变成 suspect/down（effectiveRows 只读不改内存）
            val prevAuth = asLongInt(row["last_auth_ms"])?.takeIf { it > 0L }
                ?: asLongInt(row["last_seen_at"])?.takeIf { it > 0L }
            val wasUp = row["link_down"] != true &&
                row["link_status"] == "up" &&
                prevAuth != null && now - prevAuth < HiveProtocol.LINK_SUSPECT_MS
            row["last_seen_at"] = now
            row["last_auth_ms"] = now
            row["link_status"] = "up"
            row["session_status"] = "active"
            row["link_down"] = false
            if (!remoteAddr.isNullOrBlank()) row["last_remote_addr"] = remoteAddr
            if (!remoteAddr.isNullOrBlank() && remotePort != null) {
                val addr = "$remoteAddr:$remotePort"
                val addrs = ArrayList<Any?>()
                val old = row["addrs"] as? List<*>
                if (old != null) addrs.addAll(old)
                if (addr !in addrs) addrs.add(addr)
                row["addrs"] = addrs
            }
            // 非 up → up：经该邻居看的 relayed 行按仍未过期的已接受声明重算 node_status
            if (!wasUp) restoreRelaysForLocked(peerId, now)
            val shouldPersist = persistIntervalMs <= 0L ||
                lastPersistAtMs == 0L ||
                now - lastPersistAtMs >= persistIntervalMs
            if (shouldPersist) {
                persistLocked()
                lastPersistAtMs = now
            }
        }
    }

    fun recordLinkDown(peerId: String, now: Long = nowFn()) {
        synchronized(lock) {
            var changed = false
            val row = rows[peerId]
            if (row != null) {
                row["link_status"] = "down"
                row["session_status"] = "closed"
                row["link_down"] = true
                row["link_down_at"] = now
                changed = true
            }
            if (markRelaysDownLocked(peerId, now) > 0) changed = true
            if (changed) persistLocked()
        }
    }

    private fun markRelaysDownLocked(peerId: String, now: Long): Int {
        var changed = 0
        for (row in rows.values) {
            val src = HiveJson.asMap(row["source"]) ?: continue
            if (src["kind"] != "relayed") continue
            val via = src["via"] as? List<*> ?: continue
            if (via.none { it == peerId }) continue
            if (row["node_status"] != "unknown" || row["link_status"] != "unknown" || row["session_status"] != "none") {
                row["node_status"] = "unknown"
                row["link_status"] = "unknown"
                row["session_status"] = "none"
                row["relay_down_at"] = now
                changed++
            }
        }
        return changed
    }

    /** 中继恢复重算：只救 statement 存在且 local_expiry 未过的 relayed 行；不动 counter/conflict/seen。 */
    private fun restoreRelaysForLocked(peerId: String, now: Long): Int {
        var changed = 0
        for (row in rows.values) {
            val src = HiveJson.asMap(row["source"]) ?: continue
            if (src["kind"] != "relayed") continue
            val via = src["via"] as? List<*> ?: continue
            if (via.none { it == peerId }) continue
            val stmt = HiveJson.asMap(row["statement"]) ?: continue
            val expiry = asLongInt(row["local_expiry"]) ?: continue
            if (now >= expiry) continue
            val restored = stmt["node_status"] as? String ?: continue
            if (restored !in HiveStatus.NODE_STATUSES) continue
            if (row["node_status"] != restored) {
                row["node_status"] = restored
                changed++
            }
            // relayed 行的 link/session 始终 unknown/none
            if (row["link_status"] != "unknown") {
                row["link_status"] = "unknown"
                changed++
            }
            if (row["session_status"] != "none") {
                row["session_status"] = "none"
                changed++
            }
        }
        return changed
    }

    /** 中继掉线：把经 peerId 转发的 relayed 行立刻置 unknown（读路径不调用）。 */
    fun markRelayDown(peerId: String, now: Long = nowFn()): Int {
        synchronized(lock) {
            val changed = markRelaysDownLocked(peerId, now)
            if (changed > 0) persistLocked()
            return changed
        }
    }

    /** 定时器调用：直连邻居链路变 suspect/down 时，经它看的 relayed 行置 unknown。 */
    fun markRelaysForStaleLinks(now: Long = nowFn()): Int {
        synchronized(lock) {
            val stale = HashSet<String>()
            for ((nid, row) in rows) {
                val src = HiveJson.asMap(row["source"]) ?: continue
                if (src["kind"] != "direct") continue
                val status = if (row["link_down"] == true) {
                    "down"
                } else {
                    val authRaw = asLongInt(row["last_auth_ms"])
                    val auth = if (authRaw != null && authRaw > 0L) authRaw else asLongInt(row["last_seen_at"])?.takeIf { it > 0L }
                    if (auth == null) {
                        "unknown"
                    } else {
                        val age = now - auth
                        when {
                            age >= HiveProtocol.LINK_DOWN_MS -> "down"
                            age >= HiveProtocol.LINK_SUSPECT_MS -> "suspect"
                            else -> "up"
                        }
                    }
                }
                if (status == "suspect" || status == "down") stale.add(nid)
            }
            if (stale.isEmpty()) return 0
            var changed = 0
            for (staleId in stale) changed += markRelaysDownLocked(staleId, now)
            if (changed > 0) persistLocked()
            return changed
        }
    }

    fun effectiveRows(now: Long = nowFn()): List<LinkedHashMap<String, Any?>> {
        val snapshot: List<LinkedHashMap<String, Any?>>
        synchronized(lock) {
            snapshot = rows.values.mapNotNull { copyRow(it) }
        }
        val out = ArrayList<LinkedHashMap<String, Any?>>()
        for (r in snapshot) {
            val nid = r["node_id"] as? String ?: continue
            val rec = trustStore.get(nid)
            if (rec != null) {
                val ts = (rec["trust_status"] as? String) ?: "unknown"
                r["trust_status"] = ts
                r["trust"] = ts
                val stmt = HiveJson.asMap(r["statement"])
                var stmtFp = stmt?.get("key_fingerprint") as? String
                if (stmtFp == null && stmt != null) {
                    val pub = stmt["identity_public_key"] as? String
                    if (pub != null) {
                        stmtFp = runCatching { HiveCrypto.parsePublicKeyB64(pub).fingerprint }.getOrNull()
                    }
                }
                r["identity_verified"] = ts == "trusted" && stmtFp != null && stmtFp == rec["key_fingerprint"]
            } else {
                val ts = (r["trust_status"] as? String) ?: "unknown"
                r["trust_status"] = ts
                r["trust"] = ts
                r["identity_verified"] = false
            }

            val localExpiry = asLongInt(r["local_expiry"])
            if (localExpiry != null && now >= localExpiry) {
                r["node_status"] = "unknown"
                r["statement_fresh"] = false
            } else {
                r["statement_fresh"] = localExpiry != null
            }

            val source = HiveJson.asMap(r["source"])
            val kind = source?.get("kind") as? String
            if (kind != "direct") {
                r["link_status"] = "unknown"
                r["session_status"] = "none"
            } else if (r["link_down"] == true) {
                r["link_status"] = "down"
                r["session_status"] = "closed"
            } else {
                val authRaw = asLongInt(r["last_auth_ms"])
                val auth = if (authRaw != null && authRaw > 0L) authRaw else asLongInt(r["last_seen_at"])?.takeIf { it > 0L }
                if (auth != null) {
                    val age = now - auth
                    when {
                        age >= HiveProtocol.LINK_DOWN_MS -> {
                            r["link_status"] = "down"
                            r["session_status"] = "closed"
                        }
                        age >= HiveProtocol.LINK_SUSPECT_MS -> r["link_status"] = "suspect"
                        else -> r["link_status"] = "up"
                    }
                } else {
                    // 恢复行/无链路计时：不假装 up
                    r["link_status"] = "unknown"
                    r["session_status"] = "none"
                }
            }
            out.add(r)
        }
        out.sortBy { (it["node_id"] as? String) ?: "" }
        // relayed 行：若直连中继当前 suspect/down，则本次视图里 node_status 立刻 unknown
        val directLink = HashMap<String, String>()
        for (r in out) {
            val src = HiveJson.asMap(r["source"])
            if (src?.get("kind") == "direct") {
                val nid = r["node_id"] as? String ?: continue
                directLink[nid] = (r["link_status"] as? String) ?: "unknown"
            }
        }
        for (r in out) {
            val src = HiveJson.asMap(r["source"]) ?: continue
            if (src["kind"] != "relayed") continue
            val via = src["via"] as? List<*> ?: continue
            var viaStale = false
            for (v in via) {
                val vid = v as? String ?: continue
                val ls = directLink[vid]
                if (ls == "suspect" || ls == "down") viaStale = true
            }
            if (viaStale) {
                r["node_status"] = "unknown"
                r["statement_fresh"] = false
            }
        }
        return out
    }

    fun seenMap(ownCounter: Long? = null): LinkedHashMap<String, Any?> {
        val result = LinkedHashMap<String, Any?>()
        if (ownCounter != null) result[selfNodeId] = ownCounter
        synchronized(lock) {
            for (row in rows.values) {
                val nid = row["node_id"] as? String ?: continue
                val c = asLongInt(row["accepted_counter"]) ?: continue
                val old = asLongInt(result[nid]) ?: -1L
                if (c > old) result[nid] = c
            }
        }
        return result
    }

    fun outgoingForPeer(
        peerId: String,
        since: Map<String, Any?>,
        ownStatement: Map<String, Any?>?,
        now: Long = nowFn()
    ): ArrayList<LinkedHashMap<String, Any?>> {
        val sinceMap = HashMap<String, Long>()
        for ((k, v) in since) {
            val l = asLongInt(v)
            if (l != null) sinceMap[k] = l
        }
        val out = ArrayList<LinkedHashMap<String, Any?>>()
        if (ownStatement != null) {
            val ownCounter = asLongInt(ownStatement["counter"]) ?: 0L
            if (ownCounter > sinceMap[selfNodeId] ?: -1L) {
                out.add(
                    linkedMapOf(
                        "statement" to HiveJson.deepCopy(ownStatement),
                        "relayed_by" to selfNodeId,
                        "hops" to 0L,
                        "observed_at" to now,
                        "source_node_id" to selfNodeId
                    )
                )
            }
        }
        val snapshot: List<LinkedHashMap<String, Any?>>
        synchronized(lock) {
            snapshot = rows.values.mapNotNull { copyRow(it) }
        }
        for (row in snapshot) {
            val origin = row["node_id"] as? String ?: continue
            if (origin == selfNodeId || origin == peerId) continue
            if (row["last_statement_received_from"] == peerId) continue
            val counter = asLongInt(row["accepted_counter"]) ?: continue
            if (counter <= (sinceMap[origin] ?: -1L)) continue
            val expiry = asLongInt(row["local_expiry"])
            if (expiry != null && now >= expiry) continue
            val oldHops = (asLongInt(row["last_statement_hops"]) ?: 0L).toInt()
            if (oldHops >= 2) continue
            val stmt = HiveJson.asMap(row["statement"]) ?: continue
            out.add(
                linkedMapOf(
                    "statement" to HiveJson.deepCopy(stmt),
                    "relayed_by" to selfNodeId,
                    "hops" to maxOf(1, minOf(2, oldHops + 1)).toLong(),
                    "observed_at" to now,
                    "source_node_id" to (row["last_statement_received_from"] ?: selfNodeId)
                )
            )
        }
        return out
    }

    fun updateAddrsFromDiscovery(discovered: List<Map<String, Any?>>) {
        val byId = HashMap<String, String>()
        for (d in discovered) {
            val nid = d["node_id"] as? String ?: continue
            val addr = d["address"] as? String ?: continue
            val port = HiveJson.asInt(d["port"]) ?: continue
            byId[nid] = "$addr:$port"
        }
        synchronized(lock) {
            var changed = false
            for (row in rows.values) {
                val nid = row["node_id"] as? String ?: continue
                val addr = byId[nid] ?: continue
                val addrs = ArrayList<Any?>()
                val old = row["addrs"] as? List<*>
                if (old != null) addrs.addAll(old)
                if (addr !in addrs) {
                    addrs.add(addr)
                    row["addrs"] = addrs
                    changed = true
                }
            }
            if (changed) persistLocked()
        }
    }

    fun addPeerAddress(peerId: String, address: String, port: Int) {
        synchronized(lock) {
            val row = rows[peerId] ?: return
            val addr = "$address:$port"
            val addrs = ArrayList<Any?>()
            val old = row["addrs"] as? List<*>
            if (old != null) addrs.addAll(old)
            if (addr !in addrs) {
                addrs.add(addr)
                row["addrs"] = addrs
                persistLocked()
            }
        }
    }

    // ---------------- 能力表合并（§5.1） ----------------

    fun pendingCaps(origin: String): HiveCapsSummary? = synchronized(lock) { capsPending[origin] }
    fun peerCapsOf(origin: String): HiveCapsSummary? = synchronized(lock) { peerCaps[origin] }
    fun declaredCapsOf(origin: String): HiveCapsSummary? = synchronized(lock) { capsDeclared[origin] }

    /** 四项校验通过才更新对端 caps 视图；任一项不符 → 保留旧值并标 caps_conflict。 */
    fun applyCaps(origin: String, fetched: Map<String, Any?>, expected: HiveCapsSummary? = null): CapsApplyResult {
        synchronized(lock) {
            val declared = capsDeclared[origin] ?: capsSummaryFromRow(rows[origin])
                ?: return CapsApplyResult("no_declaration", LinkedHashMap(), null, copyRow(rows[origin]))
            capsDeclared[origin] = declared
            if (expected != null && expected != declared) {
                return CapsApplyResult("stale", LinkedHashMap(), declared, copyRow(rows[origin]))
            }
            val (ok, checks) = HiveCaps.validateRemoteCaps(
                fetched, declared.revision, declared.digest, declared.schemaVersion
            )
            val row = rows[origin]
            if (ok) {
                peerCaps[origin] = declared
                capsPending.remove(origin)
                log("[hive] caps 更新 ${origin.take(8)} rev=${declared.revision}")
                if (row != null) {
                    row["caps_revision"] = declared.revision
                    row["caps_digest"] = declared.digest
                    row["caps_schema_version"] = declared.schemaVersion
                    row["caps_conflict"] = false
                    row["caps_verified_revision"] = declared.revision
                    row["caps_verified_digest"] = declared.digest
                    row["caps_verified_schema_version"] = declared.schemaVersion
                    persistLocked()
                }
                return CapsApplyResult("updated", checks, declared, copyRow(row))
            }
            capsPending.remove(origin)
            if (row != null) {
                row["caps_conflict"] = true
                row["caps_conflict_at"] = nowFn()
                persistLocked()
            }
            return CapsApplyResult("conflict", checks, declared, copyRow(row))
        }
    }

    fun allRows(): List<LinkedHashMap<String, Any?>> = synchronized(lock) {
        rows.values.mapNotNull { copyRow(it) }
    }

    fun clear() = synchronized(lock) {
        rows.clear()
        capsDeclared.clear()
        peerCaps.clear()
        capsPending.clear()
        persistLocked()
    }

    fun size(): Int = synchronized(lock) { rows.size }
}