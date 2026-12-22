package com.example.visualrecorder.power

/**
 * 电量守护纯策略自测入口（不依赖 Android / JUnit Test Worker）。
 * 运行：.\gradlew.bat :app:powerGuardSelfTest --console=plain --no-daemon
 */
object PowerGuardPolicySelfTest {
    @JvmStatic
    fun main(args: Array<String>) {
    var passed = 0
    fun expect(name: String, condition: Boolean) {
        if (!condition) {
            System.err.println("[FAIL] $name")
            throw AssertionError("PowerGuardPolicySelfTest failed: $name")
        }
        passed++
        println("[PASS] $name")
    }

    val t0 = 1_000_000L
    val auto = PowerGuardModes.AUTO
    val chargeOnly = PowerGuardModes.CHARGE_ONLY
    val always = PowerGuardModes.ALWAYS

    fun decide(
        level: Int,
        plugged: Boolean,
        tempC: Double?,
        mode: String = auto,
        guard: Boolean = true,
        tempGuard: Boolean = true,
        wasPausedBy: PauseReason? = null,
        tempUntil: Long = 0L,
        now: Long = t0
    ) = PowerGuardPolicy.decide(
        levelPct = level,
        plugged = plugged,
        tempC = tempC,
        mode = mode,
        guardEnabled = guard,
        tempGuardEnabled = tempGuard,
        wasPausedBy = wasPausedBy,
        tempPauseUntilMs = tempUntil,
        nowMs = now
    )

    // ── AC6 温度保护 ──
    val at42_9 = decide(level = 80, plugged = true, tempC = 42.9)
    expect("温度 42.9℃ 不触发保护", at42_9.pauseReason == null)

    val at43 = decide(level = 80, plugged = true, tempC = 43.0)
    expect("温度 43.0℃ 触发保护（原因=电池温度过高）",
        at43.pauseReason == PauseReason.HIGH_TEMP &&
            at43.pauseReason.text == "电池温度过高" &&
            at43.pauseRequired)
    expect("触发时记录 5 分钟后复测", at43.tempPauseUntilMs == t0 + PowerGuardPolicy.TEMP_RECHECK_MS)

    val within5min = decide(
        level = 80, plugged = true, tempC = 44.0,
        wasPausedBy = PauseReason.HIGH_TEMP, tempUntil = at43.tempPauseUntilMs, now = t0 + 299_999L
    )
    expect("5 分钟内不复测：仍保持高温暂停且截止时间不变",
        within5min.pauseReason == PauseReason.HIGH_TEMP &&
            within5min.tempPauseUntilMs == at43.tempPauseUntilMs &&
            !within5min.restoreRequired)

    val within5minCooled = decide(
        level = 80, plugged = true, tempC = 30.0,
        wasPausedBy = PauseReason.HIGH_TEMP, tempUntil = at43.tempPauseUntilMs, now = t0 + 60_000L
    )
    expect("5 分钟内读数降低也不提前复测",
        within5minCooled.pauseReason == PauseReason.HIGH_TEMP &&
            within5minCooled.tempPauseUntilMs == at43.tempPauseUntilMs)

    val recheckStillHigh = decide(
        level = 80, plugged = true, tempC = 43.5,
        wasPausedBy = PauseReason.HIGH_TEMP, tempUntil = at43.tempPauseUntilMs, now = t0 + 300_000L
    )
    expect("到点复测仍 ≥43℃：继续等并顺延 5 分钟",
        recheckStillHigh.pauseReason == PauseReason.HIGH_TEMP &&
            recheckStillHigh.tempPauseUntilMs == t0 + 600_000L)

    val recheckCooled = decide(
        level = 80, plugged = true, tempC = 42.9,
        wasPausedBy = PauseReason.HIGH_TEMP, tempUntil = at43.tempPauseUntilMs, now = t0 + 300_000L
    )
    expect("到点复测降到 42.9℃：恢复",
        recheckCooled.pauseReason == null && recheckCooled.restoreRequired)

    val tempSwitchOff = decide(level = 80, plugged = true, tempC = 50.0, tempGuard = false)
    expect("温度保护开关关闭：50℃ 也不触发", tempSwitchOff.pauseReason == null)

    val tempSwitchOffWhilePaused = decide(
        level = 80, plugged = true, tempC = 50.0, tempGuard = false,
        wasPausedBy = PauseReason.HIGH_TEMP, tempUntil = t0 + 300_000L, now = t0 + 1000L
    )
    expect("温度暂停中关闭保护：立即解除",
        tempSwitchOffWhilePaused.pauseReason == null && tempSwitchOffWhilePaused.restoreRequired)

    // ── AC2 / AC3 自动档低电暂停与 5% 回差 ──
    val low19 = decide(level = 19, plugged = false, tempC = 30.0)
    expect("自动档未插电 19%：暂停（电量低于 20%）",
        low19.pauseReason == PauseReason.LOW_BATTERY &&
            low19.pauseReason.text == "电量低于 20%" &&
            low19.pauseRequired)

    val fresh20 = decide(level = 20, plugged = false, tempC = 30.0)
    expect("自动档未插电 20%（未暂停过）：不触发 <20 暂停", fresh20.pauseReason == null)

    val paused22 = decide(
        level = 22, plugged = false, tempC = 30.0, wasPausedBy = PauseReason.LOW_BATTERY
    )
    expect("暂停后在 22%：不回差恢复", paused22.pauseReason == PauseReason.LOW_BATTERY && !paused22.restoreRequired)

    val paused24 = decide(
        level = 24, plugged = false, tempC = 30.0, wasPausedBy = PauseReason.LOW_BATTERY
    )
    expect("暂停后在 24%：不回差恢复", paused24.pauseReason == PauseReason.LOW_BATTERY)

    val resume25 = decide(
        level = 25, plugged = false, tempC = 30.0, wasPausedBy = PauseReason.LOW_BATTERY
    )
    expect("回到 ≥25%（25%）：恢复", resume25.pauseReason == null && resume25.restoreRequired)

    val plugged18 = decide(
        level = 18, plugged = true, tempC = 30.0, wasPausedBy = PauseReason.LOW_BATTERY
    )
    expect("低电暂停后插电：即使 18% 也恢复", plugged18.pauseReason == null && plugged18.restoreRequired)

    val pluggedFreshLow = decide(level = 18, plugged = true, tempC = 30.0)
    expect("插电时低电量不暂停", pluggedFreshLow.pauseReason == null)

    // ── AC4 只在充电时共享 ──
    val chargeUnplugged = decide(level = 100, plugged = false, tempC = 30.0, mode = chargeOnly)
    expect("只在充电时共享：未插电暂停（原因=只在充电时共享）",
        chargeUnplugged.pauseReason == PauseReason.CHARGE_ONLY &&
            chargeUnplugged.pauseReason.text == "只在充电时共享")

    val chargePlugged = decide(level = 100, plugged = true, tempC = 30.0, mode = chargeOnly)
    expect("只在充电时共享：插电不暂停", chargePlugged.pauseReason == null)

    val chargeRestore = decide(
        level = 100, plugged = true, tempC = 30.0, mode = chargeOnly, wasPausedBy = PauseReason.CHARGE_ONLY
    )
    expect("只在充电时共享：插电自动恢复", chargeRestore.pauseReason == null && chargeRestore.restoreRequired)

    // ── AC5 始终共享 ──
    val alwaysLow = decide(level = 5, plugged = false, tempC = 30.0, mode = always)
    expect("始终共享：未插电低电量也不暂停", alwaysLow.pauseReason == null)

    val alwaysHot = decide(level = 5, plugged = false, tempC = 43.0, mode = always)
    expect("始终共享：温度保护仍可暂停", alwaysHot.pauseReason == PauseReason.HIGH_TEMP)

    // ── 未知模式 / 总开关 ──
    val unknownMode = decide(level = 19, plugged = false, tempC = 30.0, mode = "not-a-mode")
    expect("未知模式按自动档处理", unknownMode.pauseReason == PauseReason.LOW_BATTERY)

    val guardOff = decide(level = 10, plugged = false, tempC = 50.0, guard = false)
    expect("电量守护总开关关闭：低电+高温都不暂停", guardOff.pauseReason == null)

    val guardOffRestore = decide(
        level = 10, plugged = false, tempC = 50.0, guard = false, wasPausedBy = PauseReason.LOW_BATTERY
    )
    expect("关闭总开关后解除既有暂停并恢复",
        guardOffRestore.pauseReason == null && guardOffRestore.restoreRequired)

    // ── AC7 降档判定 + 常亮公式 ──
    expect("降档：自动档 + 未插电 + 未暂停 = true",
        PowerGuardPolicy.isDowngraded(true, auto, false, null))
    expect("降档：插电 = false",
        !PowerGuardPolicy.isDowngraded(true, auto, true, null))
    expect("降档：已暂停 = false",
        !PowerGuardPolicy.isDowngraded(true, auto, false, PauseReason.LOW_BATTERY))
    expect("降档：始终共享 = false",
        !PowerGuardPolicy.isDowngraded(true, always, false, null))
    expect("降档：总开关关闭 = false",
        !PowerGuardPolicy.isDowngraded(false, auto, false, null))

    expect("常亮：自动档 + 未插电 -> 不保持",
        !PowerGuardPolicy.effectiveKeepScreenOn(true, true, auto, false))
    expect("常亮：自动档 + 插电 -> 保持",
        PowerGuardPolicy.effectiveKeepScreenOn(true, true, auto, true))
    expect("常亮：始终共享 + 未插电 -> 保持",
        PowerGuardPolicy.effectiveKeepScreenOn(true, true, always, false))
    expect("常亮：用户关闭 -> 不保持",
        !PowerGuardPolicy.effectiveKeepScreenOn(false, true, auto, true))
    expect("常亮：20–24% 暂停期（自动档未插电）也不保持",
        !PowerGuardPolicy.effectiveKeepScreenOn(true, true, auto, false))

    println("PowerGuardPolicySelfTest: $passed/$passed passed")
    }
}
