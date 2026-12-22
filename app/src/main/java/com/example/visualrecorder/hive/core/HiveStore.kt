package com.example.visualrecorder.hive.core

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.LinkedHashMap

/** 原子写盘、读取、端口/计数器/信任/审计存储（纯 JVM）。 */
object HiveStore {
    fun atomicWriteBytes(file: File, data: ByteArray) {
        val abs = file.absoluteFile
        val parent = abs.parentFile ?: throw IllegalArgumentException("目标文件没有父目录: $abs")
        if (!parent.exists() && !parent.mkdirs()) throw IllegalStateException("无法创建目录: $parent")
        val tmp = File.createTempFile(abs.name + ".", ".tmp", parent)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(), abs.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(tmp.toPath(), abs.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
    }

    fun atomicWriteText(file: File, text: String) = atomicWriteBytes(file, text.toByteArray(Charsets.UTF_8))

    fun readTextOrNull(file: File): String? {
        if (!file.isFile) return null
        return runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
    }

    fun readJsonOrNull(file: File): Any? {
        val text = readTextOrNull(file) ?: return null
        return runCatching { HiveJson.parse(text) }.getOrNull()
    }

    fun readJsonObjectOrNull(file: File): LinkedHashMap<String, Any?>? {
        val obj = readJsonOrNull(file) as? Map<*, *> ?: return null
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in obj) if (k is String) out[k] = v
        return out
    }

    fun deleteTree(file: File) {
        if (!file.exists()) return
        if (file.isDirectory) {
            file.listFiles()?.forEach { deleteTree(it) }
        }
        runCatching { file.delete() }
    }

    fun listFilesRecursive(dir: File): List<File> {
        if (!dir.exists()) return emptyList()
        val out = ArrayList<File>()
        fun walk(f: File) {
            if (f.isDirectory) {
                f.listFiles()?.sortedBy { it.name }?.forEach { walk(it) }
            } else if (f.isFile) {
                out.add(f)
            }
        }
        walk(dir)
        return out
    }

    fun now(): Long = System.currentTimeMillis()

    // ---------------- 节点表落盘（files/hive/nodes.json） ----------------

    const val NODES_FILE = "nodes.json"
    const val NODES_SCHEMA_VERSION = 1

    /** 原子写节点表（tmp + fsync + rename）。只保存公开字段，绝不写私钥。 */
    fun saveNodes(dataDir: File, rows: List<Map<String, Any?>>, updatedAt: Long = now()) {
        val list = ArrayList<Any?>()
        for (row in rows) {
            val copy = LinkedHashMap<String, Any?>()
            for ((k, v) in row) {
                val lower = k.lowercase()
                if (lower.contains("private") || lower.contains("secret") || lower.contains("key_pem")) continue
                copy[k] = v
            }
            list.add(copy)
        }
        val payload = linkedMapOf<String, Any?>(
            "schema_version" to NODES_SCHEMA_VERSION,
            "updated_at" to updatedAt,
            "nodes" to list
        )
        atomicWriteBytes(File(dataDir, NODES_FILE), HiveJson.toBytes(payload))
    }

    /** 读 nodes.json；不存在/损坏/结构不符时返回空表（不抛异常、不覆盖原文件）。 */
    fun loadNodes(dataDir: File): ArrayList<LinkedHashMap<String, Any?>> {
        val out = ArrayList<LinkedHashMap<String, Any?>>()
        val obj = readJsonObjectOrNull(File(dataDir, NODES_FILE)) ?: return out
        val raw = obj["nodes"] as? List<*> ?: return out
        for (item in raw) {
            val m = HiveJson.asMap(item) ?: continue
            val nid = m["node_id"] as? String ?: continue
            if (!HiveCrypto.validateUuid4(nid)) continue
            val copy = LinkedHashMap<String, Any?>()
            for ((k, v) in m) copy[k] = HiveJson.deepCopy(v)
            out.add(copy)
        }
        return out
    }
}

object HivePortStore {
    const val FILE_NAME = "port.json"

    fun read(dataDir: File): Int? {
        val obj = HiveStore.readJsonObjectOrNull(File(dataDir, FILE_NAME)) ?: return null
        val port = HiveJson.asInt(obj["port"]) ?: return null
        return port.takeIf { it in 1..65535 }
    }

    fun write(dataDir: File, port: Int) {
        val obj = linkedMapOf<String, Any?>("port" to port, "updated_at" to HiveStore.now())
        HiveStore.atomicWriteBytes(File(dataDir, FILE_NAME), HiveJson.toBytes(obj))
    }
}

/** 本地持久递增计数器：先落盘（fsync）再签名；启动取 main/bak 最大值。 */
class CounterStore(
    private val dataDir: File,
    private val nodeId: String,
    private val log: (String, Throwable?) -> Unit = { _, _ -> }
) {
    private val lock = Any()
    private val mainFile = File(dataDir, "counter.json")
    private val bakFile = File(dataDir, "counter.json.bak")
    private var value: Long = loadInitial()

    val current: Long get() = synchronized(lock) { value }

    private fun readOne(file: File): Long? {
        if (!file.isFile) return null
        val parsed = runCatching { HiveJson.parse(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return null
        return when (parsed) {
            is Long -> parsed.takeIf { it >= 0 }
            is Map<*, *> -> HiveJson.asLong(parsed["counter"])?.takeIf { it >= 0 }
            else -> null
        }
    }

    private fun loadInitial(): Long {
        val main = readOne(mainFile)
        val bak = readOne(bakFile)
        if (main == null && bak == null) {
            if (mainFile.exists() || bakFile.exists()) {
                throw IllegalStateException("counter.json 损坏，拒绝归零复用旧 counter")
            }
            return 0
        }
        return maxOf(main ?: -1L, bak ?: -1L).coerceAtLeast(0L)
    }

    /** 先 fsync 主文件与备份，再返回新 counter；调用方拿到后才能签名。 */
    fun next(): Long = synchronized(lock) {
        val nextValue = value + 1
        val payload = linkedMapOf<String, Any?>(
            "counter" to nextValue,
            "node_id" to nodeId,
            "updated_at" to HiveStore.now()
        )
        val bytes = HiveJson.toBytes(payload)
        HiveStore.atomicWriteBytes(mainFile, bytes)
        runCatching { HiveStore.atomicWriteBytes(bakFile, bytes) }
            .onFailure { log("counter 备份写入失败（主文件已落盘）", it) }
        value = nextValue
        nextValue
    }

    fun reset() = synchronized(lock) {
        runCatching { mainFile.delete() }
        runCatching { bakFile.delete() }
        value = 0
    }
}
/** 本地信任记录（每台设备各存一份，各决定各的）。 */
class TrustStore(
    private val dataDir: File,
    private val log: (String, Throwable?) -> Unit = { _, _ -> }
) {
    private val dir = File(dataDir, "trust")
    private val lock = Any()
    private val records = LinkedHashMap<String, LinkedHashMap<String, Any?>>()

    init {
        runCatching { dir.mkdirs() }
        loadAll()
    }

    private fun validNodeId(nodeId: Any?): Boolean = HiveCrypto.validateUuid4(nodeId)

    private fun pathFor(nodeId: String): File = File(dir, "$nodeId.json")

    private fun loadAll() = synchronized(lock) {
        records.clear()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray()
        for (f in files.sortedBy { it.name }) {
            val obj = HiveStore.readJsonObjectOrNull(f)
            if (obj == null) {
                log("忽略损坏的信任记录: ${f.name}", null)
                continue
            }
            val nid = (obj["peer_node_id"] as? String) ?: (obj["node_id"] as? String) ?: f.name.removeSuffix(".json")
            if (!validNodeId(nid)) continue
            val rec = LinkedHashMap<String, Any?>()
            rec.putAll(obj)
            rec["peer_node_id"] = nid
            if (rec["trust_status"] !is String) rec["trust_status"] = "revoked"
            if (rec["allowed_ops"] !is List<*>) rec["allowed_ops"] = emptyList<Any?>()
            if (!rec.containsKey("revoked_at")) rec["revoked_at"] = null
            if (rec["note"] !is String) rec["note"] = ""
            records[nid] = rec
        }
    }

    fun reload() = loadAll()

    fun get(nodeId: String): LinkedHashMap<String, Any?>? = synchronized(lock) {
        records[nodeId]?.let { rec -> LinkedHashMap<String, Any?>().also { it.putAll(rec) } }
    }

    /** 读取该设备允许的 ops：只保留白名单内的字符串项（防御损坏/被改写的文件），按记录顺序去重。 */
    fun getAllowedOps(nodeId: String): List<String> = synchronized(lock) {
        val rec = records[nodeId] ?: return@synchronized emptyList()
        sanitizeAllowedOps(rec["allowed_ops"])
    }

    /**
     * 设置该设备允许的 ops，原子写 trust/<node_id>.json。
     * - 只允许 HiveOpsProtocol.SUPPORTED_OPS（events.list / events.thumb / events.file）；
     * - 出现未知 op 或非白名单项时整体拒绝并返回 false（不改内存、不写盘）；
     * - 记录不存在或已撤销（trust_status != trusted）返回 false；
     * - 空列表合法（关闭全部授权），返回 true。
     */
    fun setAllowedOps(nodeId: String, ops: List<String>): Boolean = synchronized(lock) {
        val rec = records[nodeId] ?: return@synchronized false
        if (rec["trust_status"] != "trusted") return@synchronized false
        val next = ArrayList<String>()
        for (op in ops) {
            if (op !in HiveOpsProtocol.SUPPORTED_OPS_SET) return@synchronized false
            if (!next.contains(op)) next.add(op)
        }
        val copy = LinkedHashMap<String, Any?>()
        copy.putAll(rec)
        copy["allowed_ops"] = next
        copy["updated_at"] = HiveStore.now()
        try {
            HiveStore.atomicWriteBytes(pathFor(nodeId), HiveJson.toBytes(copy))
        } catch (t: Throwable) {
            log("写入 allowed_ops 失败: $nodeId", t)
            return@synchronized false
        }
        records[nodeId] = copy
        true
    }

    private fun sanitizeAllowedOps(raw: Any?): List<String> {
        val list = raw as? List<*> ?: return emptyList()
        val out = ArrayList<String>()
        for (item in list) {
            val op = item as? String ?: continue
            if (op in HiveOpsProtocol.SUPPORTED_OPS_SET && !out.contains(op)) out.add(op)
        }
        return out
    }

    fun isTrusted(nodeId: String): Boolean = synchronized(lock) {
        (records[nodeId]?.get("trust_status") as? String) == "trusted"
    }

    fun listRecords(): List<LinkedHashMap<String, Any?>> = synchronized(lock) {
        records.keys.sorted().map { nid ->
            LinkedHashMap<String, Any?>().also { it.putAll(records[nid] ?: emptyMap()) }
        }
    }

    fun listTrusted(): List<LinkedHashMap<String, Any?>> = listRecords().filter {
        (it["trust_status"] as? String) == "trusted"
    }

    fun findTrustedByFingerprint(fingerprint: String): LinkedHashMap<String, Any?>? = synchronized(lock) {
        for (rec in records.values) {
            if (rec["trust_status"] == "trusted" && rec["key_fingerprint"] == fingerprint) {
                return@synchronized LinkedHashMap<String, Any?>().also { it.putAll(rec) }
            }
        }
        null
    }

    fun trustedCertPems(): List<String> {
        val out = ArrayList<String>()
        for (rec in listTrusted()) {
            val pem = rec["peer_certificate_pem"] as? String
            if (pem != null && pem.contains("BEGIN CERTIFICATE")) out.add(pem.trim() + "\n")
        }
        return out
    }

    @Synchronized
    fun upsertTrusted(record: Map<String, Any?>): LinkedHashMap<String, Any?> {
        val nid = (record["peer_node_id"] as? String) ?: (record["node_id"] as? String)
            ?: throw IllegalArgumentException("缺少 peer_node_id")
        if (!validNodeId(nid)) throw IllegalArgumentException("invalid node_id")
        val now = HiveStore.now()
        val out = LinkedHashMap<String, Any?>()
        out["peer_node_id"] = nid
        out["peer_identity_public_key"] = record["peer_identity_public_key"] ?: ""
        out["key_fingerprint"] = record["key_fingerprint"] ?: ""
        out["trust_status"] = "trusted"
        out["paired_at"] = HiveJson.asLong(record["paired_at"]) ?: now
        out["key_version"] = HiveJson.asInt(record["key_version"]) ?: 1
        out["allowed_ops"] = emptyList<Any?>()
        out["revoked_at"] = null
        out["note"] = (record["note"] as? String) ?: ""
        out["peer_name"] = (record["peer_name"] as? String) ?: (record["name"] as? String) ?: ""
        out["peer_certificate_pem"] = (record["peer_certificate_pem"] as? String) ?: ""
        out["peer_address"] = (record["peer_address"] as? String) ?: ""
        val port = HiveJson.asInt(record["peer_port"])
        out["peer_port"] = if (port != null && port in 1..65535) port else null
        out["updated_at"] = now
        HiveStore.atomicWriteBytes(pathFor(nid), HiveJson.toBytes(out))
        synchronized(lock) { records[nid] = out }
        return LinkedHashMap<String, Any?>().also { it.putAll(out) }
    }

    fun updateHints(nodeId: String, address: String? = null, port: Int? = null, name: String? = null) {
        synchronized(lock) {
            val rec = records[nodeId] ?: return
            var changed = false
            if (!address.isNullOrBlank() && rec["peer_address"] != address) {
                rec["peer_address"] = address; changed = true
            }
            if (port != null && port in 1..65535 && rec["peer_port"] != port) {
                rec["peer_port"] = port; changed = true
            }
            if (!name.isNullOrBlank() && rec["peer_name"] != name) {
                rec["peer_name"] = name; changed = true
            }
            if (changed) {
                rec["updated_at"] = HiveStore.now()
                runCatching { HiveStore.atomicWriteBytes(pathFor(nodeId), HiveJson.toBytes(rec)) }
                    .onFailure { log("更新信任地址提示失败", it) }
            }
        }
    }

    fun markRevoked(nodeId: String, reason: String = "", revokedAt: Long = HiveStore.now()): LinkedHashMap<String, Any?>? {
        synchronized(lock) {
            val rec = records[nodeId] ?: return null
            val copy = LinkedHashMap<String, Any?>()
            copy.putAll(rec)
            copy["trust_status"] = "revoked"
            copy["revoked_at"] = revokedAt
            if (reason.isNotBlank()) copy["note"] = reason
            copy["updated_at"] = HiveStore.now()
            HiveStore.atomicWriteBytes(pathFor(nodeId), HiveJson.toBytes(copy))
            records[nodeId] = copy
            return LinkedHashMap<String, Any?>().also { it.putAll(copy) }
        }
    }

    fun toApiList(): List<Map<String, Any?>> = listRecords().map { rec ->
        linkedMapOf<String, Any?>(
            "node_id" to rec["peer_node_id"],
            "name" to (rec["peer_name"] ?: ""),
            "key_fingerprint" to (rec["key_fingerprint"] ?: ""),
            "trust_status" to (rec["trust_status"] ?: "revoked"),
            "paired_at" to rec["paired_at"],
            "key_version" to (rec["key_version"] ?: 1),
            "revoked_at" to rec["revoked_at"],
            "allowed_ops" to sanitizeAllowedOps(rec["allowed_ops"])
        )
    }

    fun clearAll() {
        synchronized(lock) {
            dir.listFiles()?.forEach { runCatching { it.delete() } }
            records.clear()
        }
    }
}

/** 审计日志（JSONL）：绝不写入私钥、配对码、签名原文或 token。 */
class AuditLog(private val dataDir: File) {
    private val file = File(dataDir, "audit.jsonl")
    private val lock = Any()

    private fun sensitiveKey(key: String): Boolean {
        val k = key.lowercase()
        return k.contains("private") || k.contains("secret") || k.contains("token") ||
            k == "code" || k == "pair_code" || k == "pairing_code" || k.contains("key_pem") ||
            k == "sig_a" || k == "sig_b"
    }

    private fun sanitize(value: Any?): Any? = when (value) {
        is String -> if (value.contains("PRIVATE KEY")) "[redacted]" else value
        is Map<*, *> -> {
            val out = LinkedHashMap<String, Any?>()
            for ((k, v) in value) {
                if (k is String && !sensitiveKey(k)) out[k] = sanitize(v)
            }
            out
        }
        is List<*> -> value.map { sanitize(it) }
        else -> value
    }

    fun write(event: String, fields: Map<String, Any?> = emptyMap()) {
        synchronized(lock) {
            runCatching {
                file.absoluteFile.parentFile?.mkdirs()
                val payload = LinkedHashMap<String, Any?>()
                payload["ts"] = HiveStore.now()
                payload["event"] = event
                for ((k, v) in fields) {
                    if (!sensitiveKey(k)) payload[k] = sanitize(v)
                }
                val line = HiveJson.stringify(payload) + "\n"
                FileOutputStream(file, true).use { out ->
                    out.write(line.toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
            }
        }
    }

    /**
     * 读取 audit.jsonl 末尾 n 条合法 JSON 对象（按文件顺序旧→新）。
     * 坏行、空行跳过；文件不存在或读取失败返回空列表；n <= 0 返回空列表。
     */
    fun tail(n: Int): List<LinkedHashMap<String, Any?>> {
        if (n <= 0) return emptyList()
        synchronized(lock) {
            if (!file.isFile) return emptyList()
            val lines = try {
                file.readLines(Charsets.UTF_8)
            } catch (_: Throwable) {
                return emptyList()
            }
            val out = ArrayList<LinkedHashMap<String, Any?>>()
            for (i in lines.indices.reversed()) {
                val text = lines[i].trim()
                if (text.isEmpty()) continue
                val parsed = try { HiveJson.parse(text) } catch (_: Throwable) { null }
                val map = HiveJson.asMap(parsed) ?: continue
                out.add(HiveJson.deepCopyMap(map))
                if (out.size >= n) break
            }
            out.reverse()
            return out
        }
    }
}