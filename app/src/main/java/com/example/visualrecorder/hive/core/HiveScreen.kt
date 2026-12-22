package com.example.visualrecorder.hive.core

/**
 * 屏幕提示 op（v2.14 screen.show）的结果：
 * - [Shown]：手机端已在「提示屏」页面显示，durationMs 为实际展示时长；
 * - [Fail]：失败（code 与 HiveProtocol.ERROR_STATUS 对齐，message 为中文原因）。
 */
sealed class ScreenShowResult {
    class Shown(val durationMs: Long) : ScreenShowResult()
    class Fail(val code: String, val message: String, val retryable: Boolean = false) : ScreenShowResult()
}

/**
 * 提示屏提供者（v2.14）：纯 JVM 核心不依赖 Android，由 HiveEngine 注入。
 *
 * 只有手机前台打开「提示屏」页面时才受理；未打开返回
 * `ScreenShowResult.Fail("unavailable", "手机未打开提示屏页面", retryable = true)`。
 */
interface HiveScreenProvider {
    fun show(text: String, durationMs: Long): ScreenShowResult
}

/**
 * 提示屏纯状态机（可注入时钟，供 HiveSelfTest 单测）。
 *
 * - [setActive]：页面活跃状态；变 false 时顺带清空 message/expireAt；
 * - [show]：未激活返回 false 且不改状态；激活时替换 message、expireAt = now + durationMs、seq++；
 * - [clear]：回待机（清 message/expireAt）；
 * - [snapshot]：若 message 非空且 now >= expireAt 则自动清空（seq++）后返回快照。
 * seq 每次状态变化 +1，供 StateFlow/Compose 判新旧与测试断言。
 */
class ScreenBoardCore(private val nowMs: () -> Long = { System.currentTimeMillis() }) {
    data class Snapshot(
        val active: Boolean,
        val message: String,
        val expireAtMs: Long,
        val seq: Long
    )

    private var active = false
    private var message = ""
    private var expireAtMs = 0L
    private var seq = 0L

    @Synchronized
    fun setActive(on: Boolean) {
        if (active == on) return
        active = on
        if (!on) {
            message = ""
            expireAtMs = 0L
        }
        seq++
    }

    @Synchronized
    fun isActive(): Boolean = active

    @Synchronized
    fun show(text: String, durationMs: Long): Boolean {
        if (!active) return false
        message = text
        expireAtMs = nowMs() + durationMs
        seq++
        return true
    }

    @Synchronized
    fun clear() {
        if (message.isEmpty() && expireAtMs == 0L) return
        message = ""
        expireAtMs = 0L
        seq++
    }

    @Synchronized
    fun snapshot(): Snapshot {
        if (message.isNotEmpty() && nowMs() >= expireAtMs) {
            message = ""
            expireAtMs = 0L
            seq++
        }
        return Snapshot(active, message, expireAtMs, seq)
    }
}