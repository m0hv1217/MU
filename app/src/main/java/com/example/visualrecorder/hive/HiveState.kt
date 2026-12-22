package com.example.visualrecorder.hive

import com.example.visualrecorder.hive.core.HiveCrypto

data class HiveIdentityUi(
    val nodeId: String,
    val bootId: String,
    val name: String,
    val keyVersion: Int,
    val keyFingerprint: String,
    val identityPublicKey: String,
    val keyStorage: String,
    val createdAt: Long,
    val legacyId: String?
) {
    val shortNodeId: String get() = nodeId.takeLast(4)
    val displayName: String get() = "$name#$shortNodeId"
    val shortFingerprint: String get() = HiveCrypto.displayFingerprint(keyFingerprint)
}

data class HiveBatteryUi(
    val level: Int = 100,
    val charging: Boolean = true,
    val pauseReason: String? = null
)

data class HiveStatusUi(
    val nodeStatus: String = "restarting",
    val since: Long = 0L,
    val battery: HiveBatteryUi = HiveBatteryUi(),
    val temperatureC: Double? = null,
    val storageFreeBytes: Long = 0L,
    val busy: Boolean = false,
    val pauseReason: String? = null
)

data class HiveDiscoveredUi(
    val nodeId: String,
    val name: String,
    val address: String,
    val port: Int,
    val pairing: Boolean,
    val pairPort: Int?,
    val lastHeardMs: Long,
    val capsRevision: Int,
    val capsDigest: String
)

data class HivePendingUi(
    val pairId: String,
    val peerNodeId: String,
    val peerName: String,
    val keyFingerprint: String,
    val shortFingerprint: String,
    val sas: String,
    val expiresAt: Long,
    val remainingSec: Int,
    val confirmed: Boolean
)

data class HiveOutgoingUi(
    val pairId: String,
    val peerNodeId: String,
    val peerName: String,
    val keyFingerprint: String,
    val shortFingerprint: String,
    val sas: String,
    val state: String,
    val host: String,
    val pairPort: Int,
    val expiresAt: Long,
    val remainingSec: Int,
    val lastError: String?
)

data class HiveTrustUi(
    val nodeId: String,
    val name: String,
    val keyFingerprint: String,
    val shortFingerprint: String,
    val trustStatus: String,
    val pairedAt: Long,
    val revokedAt: Long?,
    val address: String?,
    val port: Int?,
    /** 已授权给该设备的 ops（默认空；仅 events.list / events.thumb）。 */
    val allowedOps: List<String> = emptyList()
)

data class HiveNodeRowUi(
    val nodeId: String,
    val name: String,
    val trustStatus: String,
    val signatureValid: Boolean?,
    val identityVerified: Boolean,
    val nodeStatus: String,
    val linkStatus: String,
    val sessionStatus: String,
    val sourceText: String,
    val observedAt: Long,
    val localExpiry: Long?,
    val acceptedCounter: Long?,
    val conflict: Boolean,
    val isSelf: Boolean,
    val capsRevision: Int? = null,
    val capsConflict: Boolean = false,
    /** 行来源类型：local / direct / relayed / unknown（决定节点行能否点开能力详情）。 */
    val sourceKind: String = "unknown"
)

data class HiveCapsServiceUi(
    val name: String,
    val state: String,
    val reason: String? = null,
    val detail: String? = null
)

data class HiveCapsLimitUi(
    val name: String,
    val value: String
)

/** 节点「能力详情」弹层数据：由 HiveEngine.showCapsDetail 实时取 GET /hive/v0/caps 后生成。 */
data class HiveCapsDetailUi(
    val nodeId: String,
    val name: String,
    val shortFingerprint: String,
    val ownStatus: String,
    val linkStatus: String,
    val sessionStatus: String,
    val capsRevision: Int?,
    val capsSchemaVersion: Int? = null,
    val declaredAvailable: Boolean = false,
    val declaredRevision: Int? = null,
    val declaredDigest: String? = null,
    /** pass / mismatch / no_declaration / unverified */
    val checkResult: String = "unverified",
    val checkText: String = "",
    val checks: Map<String, Boolean> = emptyMap(),
    val services: List<HiveCapsServiceUi> = emptyList(),
    val limits: List<HiveCapsLimitUi> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val note: String? = null,
    val fetchedAt: Long = 0L
)

data class HiveOpsAccessUi(
    val ts: Long,
    val peerNodeId: String,
    val peerName: String,
    val op: String,
    val ok: Boolean,
    val error: String? = null
)

data class HiveUiState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val starting: Boolean = false,
    val tlsSupported: Boolean = true,
    val tlsMessage: String? = null,
    val busy: Boolean = false,
    val error: String? = null,
    val message: String? = null,
    val messageExpiresAt: Long = 0L,
    val identity: HiveIdentityUi? = null,
    val status: HiveStatusUi = HiveStatusUi(),
    val capsRevision: Int = 0,
    val capsDigest: String = "",
    val mainPort: Int = 0,
    val pairingWindowOpen: Boolean = false,
    val pairCode: String? = null,
    val pairPort: Int? = null,
    val pairExpiresAt: Long = 0L,
    val pairRemainingSec: Int = 0,
    val pending: List<HivePendingUi> = emptyList(),
    val outgoing: List<HiveOutgoingUi> = emptyList(),
    val discovered: List<HiveDiscoveredUi> = emptyList(),
    val trust: List<HiveTrustUi> = emptyList(),
    val nodes: List<HiveNodeRowUi> = emptyList(),
    val guardPaused: Boolean = false,
    val guardNotice: String? = null,
    val capsDetail: HiveCapsDetailUi? = null,
    val accessLog: List<HiveOpsAccessUi> = emptyList()
) {
    val nodeStatus: String get() = status.nodeStatus
}