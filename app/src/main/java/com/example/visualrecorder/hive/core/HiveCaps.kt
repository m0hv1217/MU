package com.example.visualrecorder.hive.core

import java.io.File

/** 能力表只由稳定项计算：权限、模型在不在、硬件是否存在。动态值不得进入 caps。 */
data class HiveCapsInputs(
    val cameraPermission: Boolean = false,
    val recordAudioPermission: Boolean = false,
    val cameraHardware: Boolean = false,
    val microphoneHardware: Boolean = false,
    val yoloModelPresent: Boolean = false,
    val faceDetectModelPresent: Boolean = false,
    val faceRecognizeModelPresent: Boolean = false,
    val voiceModelPresent: Boolean = false,
    val notificationsEnabled: Boolean = true
)

data class HiveResolvedCaps(
    val caps: LinkedHashMap<String, Any?>,
    val revision: Int,
    val digest: String,
    val changed: Boolean
)

/** 对端已接受的能力表摘要（来自签名声明 / 已校验的 GET /caps）。 */
data class HiveCapsSummary(
    val revision: Int,
    val digest: String,
    val schemaVersion: Int
)

object HiveCaps {
    const val CAPS_SCHEMA_VERSION = 1
    const val CAPS_STATE_FILE = "caps_state.json"

    fun buildBody(inputs: HiveCapsInputs, revision: Int): LinkedHashMap<String, Any?> {
        val services = LinkedHashMap<String, Any?>()

        services["sys.battery"] = linkedMapOf<String, Any?>(
            "state" to "available",
            "source" to "android_battery"
        )
        services["ui.display"] = linkedMapOf<String, Any?>(
            "state" to "available",
            "notifications" to inputs.notificationsEnabled
        )
        services["vision.camera"] = when {
            !inputs.cameraHardware -> linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "未检测到摄像头")
            !inputs.cameraPermission -> linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "缺少相机权限")
            else -> linkedMapOf<String, Any?>("state" to "available", "can_stream" to true, "max_streams" to 1)
        }
        services["vision.person.count"] = if (inputs.yoloModelPresent) {
            linkedMapOf<String, Any?>("state" to "available", "model" to "yolov8n")
        } else {
            linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "YOLO 模型文件缺失")
        }
        services["vision.face.detect"] = if (inputs.faceDetectModelPresent) {
            linkedMapOf<String, Any?>("state" to "available", "model" to "scrfd_500m")
        } else {
            linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "人脸检测模型文件缺失")
        }
        services["vision.face.recognize"] = if (inputs.faceDetectModelPresent && inputs.faceRecognizeModelPresent) {
            linkedMapOf<String, Any?>("state" to "available", "dim" to 512)
        } else {
            linkedMapOf<String, Any?>("state" to "degraded", "reason" to "人脸模型文件缺失", "dim" to 512)
        }
        services["vision.activity"] = linkedMapOf<String, Any?>("state" to "available", "builtin" to true)
        services["audio.mic"] = when {
            !inputs.microphoneHardware -> linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "未检测到麦克风")
            !inputs.recordAudioPermission -> linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "缺少录音权限")
            else -> linkedMapOf<String, Any?>(
                "state" to "available", "rate" to 16000, "channels" to 1, "max_seconds" to 300
            )
        }
        services["audio.speaker.verify"] = if (inputs.voiceModelPresent) {
            linkedMapOf<String, Any?>("state" to "available", "dim" to 192)
        } else {
            linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "声纹模型未安装", "dim" to 192)
        }
        services["audio.play.tts"] = linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "v0 未接入 TTS")
        services["text.asr"] = linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "v0 未接入本机 ASR")
        services["text.llm"] = linkedMapOf<String, Any?>("state" to "unavailable", "reason" to "v0 未接入本机大模型")
        services["storage.blob"] = linkedMapOf<String, Any?>("state" to "available", "read_only" to true)

        return linkedMapOf(
            "caps_schema_version" to CAPS_SCHEMA_VERSION,
            "caps_revision" to revision.coerceAtLeast(1),
            "services" to services,
            "limits" to linkedMapOf<String, Any?>(
                "max_table_hops" to 2,
                "max_statements_per_sync" to 500,
                "statement_ttl_ms" to HiveCrypto.STATEMENT_TTL_MS
            )
        )
    }

    fun build(inputs: HiveCapsInputs, revision: Int): LinkedHashMap<String, Any?> {
        val body = buildBody(inputs, revision)
        val withDigest = LinkedHashMap<String, Any?>()
        withDigest.putAll(body)
        withDigest["caps_digest"] = computeCapsDigest(body)
        return withDigest
    }

    fun computeCapsDigest(caps: Map<String, Any?>): String {
        val copy = LinkedHashMap<String, Any?>()
        for ((k, v) in caps) {
            if (k == "caps_digest") continue
            copy[k] = HiveJson.deepCopy(v)
        }
        return "sha256:" + HiveCrypto.sha256Hex(HiveJcs.dumps(copy))
    }

    fun verifyCapsDigest(caps: Map<String, Any?>): Boolean {
        val digest = caps["caps_digest"] as? String ?: return false
        return digest == computeCapsDigest(caps)
    }

    /** caps 内不得出现浮点数（JCS 拒浮点）。 */
    fun containsFloatingPoint(value: Any?): Boolean {
        return when (value) {
            is Double, is Float -> true
            is Map<*, *> -> value.values.any { containsFloatingPoint(it) }
            is Iterable<*> -> value.any { containsFloatingPoint(it) }
            is Array<*> -> value.any { containsFloatingPoint(it) }
            else -> false
        }
    }

    /**
     * 对 GET /hive/v0/caps 取回体做四项绑定校验（§5.1）：
     * ① 重算 digest == 取回 caps 自带 caps_digest；
     * ② 取回 digest == 已接受签名声明的 caps_digest；
     * ③ 取回 caps_revision == 声明 caps_revision；
     * ④ 取回 caps_schema_version == 声明 caps_schema_version。
     */
    fun validateRemoteCaps(
        caps: Map<String, Any?>,
        declaredRevision: Int,
        declaredDigest: String,
        declaredSchemaVersion: Int
    ): Pair<Boolean, LinkedHashMap<String, Boolean>> {
        val checks = LinkedHashMap<String, Boolean>()
        checks["digest_self_consistent"] = runCatching { verifyCapsDigest(caps) }.getOrDefault(false)
        val fetchedDigest = caps["caps_digest"] as? String
        checks["digest_matches_declaration"] = fetchedDigest == declaredDigest
        checks["revision_matches_declaration"] = HiveJson.asInt(caps["caps_revision"]) == declaredRevision
        checks["schema_matches_declaration"] = HiveJson.asInt(caps["caps_schema_version"]) == declaredSchemaVersion
        return checks.values.all { it } to checks
    }

    /**
     * 启动重算能力表并确定 revision：
     * - 首次：revision = 1；
     * - 用上次 revision 重建，digest 相同 → 沿用旧 revision；
     * - digest 不同 → revision +1，并先原子落盘 caps_state.json 再使用。
     */
    fun resolveAndPersist(dataDir: File, inputs: HiveCapsInputs): HiveResolvedCaps {
        val stateFile = File(dataDir, CAPS_STATE_FILE)
        val prev = runCatching {
            val text = HiveStore.readTextOrNull(stateFile) ?: return@runCatching null
            val obj = HiveJson.parseObjectOrNull(text) ?: return@runCatching null
            val rev = HiveJson.asInt(obj["caps_revision"])
            val digest = obj["caps_digest"] as? String
            if (rev == null || rev < 1 || digest == null) null else Pair(rev, digest)
        }.getOrNull()

        if (prev == null) {
            val caps = build(inputs, 1)
            val digest = caps["caps_digest"] as String
            persistState(stateFile, 1, digest)
            return HiveResolvedCaps(caps, 1, digest, changed = true)
        }

        val (prevRev, prevDigest) = prev
        val candidate = build(inputs, prevRev)
        val candidateDigest = candidate["caps_digest"] as String
        if (candidateDigest == prevDigest && !containsFloatingPoint(candidate)) {
            return HiveResolvedCaps(candidate, prevRev, candidateDigest, changed = false)
        }

        val newRev = prevRev + 1
        val caps = build(inputs, newRev)
        val digest = caps["caps_digest"] as String
        persistState(stateFile, newRev, digest)
        return HiveResolvedCaps(caps, newRev, digest, changed = true)
    }

    private fun persistState(stateFile: File, revision: Int, digest: String) {
        val state = linkedMapOf<String, Any?>(
            "caps_revision" to revision,
            "caps_digest" to digest
        )
        HiveStore.atomicWriteBytes(stateFile, HiveJson.toBytes(state))
    }
}