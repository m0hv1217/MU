package com.example.visualrecorder.hive.android

import com.example.visualrecorder.hive.core.HiveScreenProvider
import com.example.visualrecorder.hive.core.ScreenBoardCore
import com.example.visualrecorder.hive.core.ScreenShowResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 提示屏状态总线（v2.14，Android 薄壳）：纯逻辑在 core 的 [ScreenBoardCore]，
 * 这里把快照暴露成 [StateFlow] 供 Compose 页面收集，并作为 [HiveScreenProvider] 注入 HiveOps。
 */
object ScreenBoardHub : HiveScreenProvider {
    private val core = ScreenBoardCore()
    private val _ui = MutableStateFlow(core.snapshot())
    val ui: StateFlow<ScreenBoardCore.Snapshot> = _ui.asStateFlow()

    @Synchronized
    fun publish() {
        _ui.value = core.snapshot()
    }

    fun onActive() {
        core.setActive(true)
        publish()
    }

    fun onInactive() {
        core.setActive(false)
        core.clear()
        publish()
    }

    fun clear() {
        core.clear()
        publish()
    }

    fun expireIfNeeded() {
        publish()
    }

    override fun show(text: String, durationMs: Long): ScreenShowResult {
        if (!core.show(text, durationMs)) {
            return ScreenShowResult.Fail("unavailable", "手机未打开提示屏页面", retryable = true)
        }
        publish()
        return ScreenShowResult.Shown(durationMs)
    }
}