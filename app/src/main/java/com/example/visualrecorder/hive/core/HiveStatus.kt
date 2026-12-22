package com.example.visualrecorder.hive.core

data class HiveStatusInput(
    val counterRollbackHalted: Boolean = false,
    val powerGuardPaused: Boolean = false,
    val powerGuardPauseReason: String? = null,
    val engineStartedAtMs: Long,
    val nowMs: Long,
    val cameraState: String? = null,
    val micState: String? = null,
    val batteryLevel: Int = 100,
    val batteryCharging: Boolean = true,
    val temperatureC: Double? = null,
    val storageFreeBytes: Long = 0L,
    val busy: Boolean = false,
    val statusSince: Long = 0L
)

data class HiveNodeStatusDecision(
    val nodeStatus: String,
    val pauseReason: String?,
    val batteryPauseReason: String?
)

/** node_status 纯计算：固定优先级，不依赖 Android。 */
object HiveStatus {
    const val READY = "ready"
    const val DEGRADED = "degraded"
    const val RESTARTING = "restarting"
    const val MAINTENANCE = "maintenance"
    const val COUNTER_ROLLBACK_REASON = "counter_rollback"
    const val RESTARTING_WINDOW_MS = 10_000L
    val NODE_STATUSES = listOf(READY, DEGRADED, RESTARTING, MAINTENANCE)

    fun compute(input: HiveStatusInput): HiveNodeStatusDecision {
        val powerReason = input.powerGuardPauseReason?.takeIf { it.isNotBlank() } ?: "电量守护暂停"
        return when {
            input.counterRollbackHalted -> HiveNodeStatusDecision(
                nodeStatus = MAINTENANCE,
                pauseReason = COUNTER_ROLLBACK_REASON,
                batteryPauseReason = if (input.powerGuardPaused) powerReason else null
            )
            input.powerGuardPaused -> HiveNodeStatusDecision(
                nodeStatus = MAINTENANCE,
                pauseReason = powerReason,
                batteryPauseReason = powerReason
            )
            input.nowMs - input.engineStartedAtMs <= RESTARTING_WINDOW_MS -> HiveNodeStatusDecision(
                nodeStatus = RESTARTING,
                pauseReason = null,
                batteryPauseReason = null
            )
            input.cameraState != "available" || input.micState != "available" -> HiveNodeStatusDecision(
                nodeStatus = DEGRADED,
                pauseReason = null,
                batteryPauseReason = null
            )
            else -> HiveNodeStatusDecision(
                nodeStatus = READY,
                pauseReason = null,
                batteryPauseReason = null
            )
        }
    }

    fun buildStatusObject(
        decision: HiveNodeStatusDecision,
        input: HiveStatusInput,
        since: Long
    ): LinkedHashMap<String, Any?> {
        val temp = input.temperatureC?.takeIf { it.isFinite() }
        return linkedMapOf(
            "node_status" to decision.nodeStatus,
            "since" to since,
            "battery" to linkedMapOf<String, Any?>(
                "level" to input.batteryLevel.coerceIn(0, 100),
                "charging" to input.batteryCharging,
                "pause_reason" to decision.batteryPauseReason
            ),
            "temperature_c" to temp,
            "storage_free_bytes" to input.storageFreeBytes,
            "busy" to input.busy,
            "pause_reason" to decision.pauseReason
        )
    }
}