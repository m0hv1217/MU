package com.example.visualrecorder.power

/**
 * 电量守护的纯策略层：不依赖任何 Android API，可直接在 JVM 上跑自测。
 *
 * 规则（按 v2.3 计划）：
 *  - 总开关关闭：不按电量/温度暂停（原本已暂停的应恢复）。
 *  - 温度保护（开关打开时）：≥43.0℃ 触发暂停，记录 5 分钟后复测；
 *    5 分钟内不复测、保持暂停；到点复测仍 ≥43℃ 继续等 5 分钟；降到 43℃ 以下才恢复。
 *  - 自动档（auto）：插电不暂停；未插电 <20% 暂停，暂停后须回到 ≥25% 或插电才恢复（5% 回差）。
 *  - 只在充电时共享（charge_only）：未插电即暂停，插电恢复。
 *  - 始终共享（always）：不按电量暂停（温度保护仍生效）。
 *  - 未知模式一律按 auto 处理。
 */
enum class PauseReason(val text: String) {
    LOW_BATTERY("电量低于 20%"),
    CHARGE_ONLY("只在充电时共享"),
    HIGH_TEMP("电池温度过高")
}

object PowerGuardModes {
    const val AUTO = "auto"
    const val CHARGE_ONLY = "charge_only"
    const val ALWAYS = "always"

    val ALL: List<String> = listOf(AUTO, CHARGE_ONLY, ALWAYS)

    /** 未知/缺省值按 auto 处理。 */
    fun normalize(mode: String?): String = when (mode) {
        CHARGE_ONLY, ALWAYS -> mode
        else -> AUTO
    }
}

data class PowerGuardDecision(
    /** 当前应处于的暂停原因；null 表示不暂停。 */
    val pauseReason: PauseReason?,
    /** 高温暂停的下次复测时间点（墙钟毫秒）；非高温暂停为 0。 */
    val tempPauseUntilMs: Long,
    /** 上一次处于暂停（wasPausedBy != null）且本次不再暂停：应恢复暂停前的运行状态。 */
    val restoreRequired: Boolean,
    /** 本次首次进入暂停（上一次没有暂停）。 */
    val pauseRequired: Boolean
)

object PowerGuardPolicy {
    const val LOW_BATTERY_PAUSE_PCT = 20
    const val LOW_BATTERY_RESUME_PCT = 25
    const val TEMP_PAUSE_C = 43.0
    const val TEMP_RECHECK_MS = 5 * 60 * 1000L

    fun decide(
        levelPct: Int,
        plugged: Boolean,
        tempC: Double?,
        mode: String,
        guardEnabled: Boolean,
        tempGuardEnabled: Boolean,
        wasPausedBy: PauseReason?,
        tempPauseUntilMs: Long,
        nowMs: Long
    ): PowerGuardDecision {
        if (!guardEnabled) {
            return PowerGuardDecision(
                pauseReason = null,
                tempPauseUntilMs = 0L,
                restoreRequired = wasPausedBy != null,
                pauseRequired = false
            )
        }
        val normalizedMode = PowerGuardModes.normalize(mode)

        // 1) 温度保护优先。已因高温暂停时：5 分钟内不重新评估；到点才复测。
        if (wasPausedBy == PauseReason.HIGH_TEMP) {
            if (!tempGuardEnabled) {
                // 温度保护被关掉：立即解除高温暂停，继续按电量规则判断
            } else if (nowMs < tempPauseUntilMs) {
                return PowerGuardDecision(
                    pauseReason = PauseReason.HIGH_TEMP,
                    tempPauseUntilMs = tempPauseUntilMs,
                    restoreRequired = false,
                    pauseRequired = false
                )
            } else {
                // 5 分钟到点复测：读数仍 ≥43℃ 或读取不到（保守等待）则继续等 5 分钟
                if (tempC != null && tempC < TEMP_PAUSE_C) {
                    // 已降温：解除高温暂停，继续走电量规则
                } else {
                    return PowerGuardDecision(
                        pauseReason = PauseReason.HIGH_TEMP,
                        tempPauseUntilMs = nowMs + TEMP_RECHECK_MS,
                        restoreRequired = false,
                        pauseRequired = false
                    )
                }
            }
        } else if (tempGuardEnabled && tempC != null && tempC >= TEMP_PAUSE_C) {
            return PowerGuardDecision(
                pauseReason = PauseReason.HIGH_TEMP,
                tempPauseUntilMs = nowMs + TEMP_RECHECK_MS,
                restoreRequired = false,
                pauseRequired = wasPausedBy == null
            )
        }

        // 2) 电量规则
        val powerReason: PauseReason? = when (normalizedMode) {
            PowerGuardModes.ALWAYS -> null
            PowerGuardModes.CHARGE_ONLY -> if (!plugged) PauseReason.CHARGE_ONLY else null
            else -> { // AUTO
                if (plugged) {
                    null
                } else {
                    val low = if (wasPausedBy == PauseReason.LOW_BATTERY) {
                        levelPct < LOW_BATTERY_RESUME_PCT
                    } else {
                        levelPct < LOW_BATTERY_PAUSE_PCT
                    }
                    if (low) PauseReason.LOW_BATTERY else null
                }
            }
        }

        return PowerGuardDecision(
            pauseReason = powerReason,
            tempPauseUntilMs = 0L,
            restoreRequired = wasPausedBy != null && powerReason == null,
            pauseRequired = wasPausedBy == null && powerReason != null
        )
    }

    /**
     * 是否处于「自动档降档」：未插电、未暂停。
     * 降档时只做两件事：不保持屏幕常亮 + 画面无变化时跳过 AI 分析。
     */
    fun isDowngraded(
        guardEnabled: Boolean,
        mode: String,
        plugged: Boolean,
        pauseReason: PauseReason?
    ): Boolean = guardEnabled &&
        PowerGuardModes.normalize(mode) == PowerGuardModes.AUTO &&
        !plugged &&
        pauseReason == null

    /**
     * 实际是否保持屏幕常亮：用户设置 && 不是「自动档 + 未插电」。
     * 只要自动档未插电（含 20–24% 回差期）就不保持常亮；不改用户保存的开关值。
     */
    fun effectiveKeepScreenOn(
        userKeepScreenOn: Boolean,
        guardEnabled: Boolean,
        mode: String,
        plugged: Boolean
    ): Boolean = userKeepScreenOn &&
        !(guardEnabled && PowerGuardModes.normalize(mode) == PowerGuardModes.AUTO && !plugged)
}
