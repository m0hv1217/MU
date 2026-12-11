package com.example.visualrecorder.event

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 进程级的监控录制状态。
 *
 * 为什么需要它：页面（Activity）被系统重建时，EventController 会重新创建，
 * 但正在录制的那一轮循环跑在旧实例自己的协程里，仍然活着。如果状态只存在
 * 控制器实例里，就会出现「界面看不到、也停不掉」的孤儿录制。
 *
 * 把状态放在进程级单例后：新控制器创建时会接管这些字段，界面能重新显示
 * 「停止监控并合并」，点击也能真正让旧循环停下并完成拼接。
 */
object MonitorState {
    /** 是否有一轮监控正在进行（含跨页面重建）。 */
    @Volatile
    var active: Boolean = false

    /** 停止请求：由任意控制器设置，录制循环看到后收尾。 */
    @Volatile
    var stopRequested: Boolean = false

    /** 本批次开始录制的时刻（墙钟毫秒），用于事后统计"这段时间里发生了什么"。 */
    @Volatile
    var startedAtMs: Long = 0L

    /** 当前批次已保存的事件 id（按录制顺序）。 */
    val ids: MutableList<String> = CopyOnWriteArrayList()

    /** 本批次合并后要压缩到的目标尺寸；null 表示不压缩。 */
    @Volatile
    var compressTarget: Pair<Int, Int>? = null

    fun begin(target: Pair<Int, Int>?) {
        ids.clear()
        compressTarget = target
        stopRequested = false
        startedAtMs = System.currentTimeMillis()
        active = true
    }

    fun requestStop() {
        stopRequested = true
        active = false
    }

    fun finish() {
        active = false
        stopRequested = false
        compressTarget = null
        ids.clear()
    }
}
