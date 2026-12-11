package com.example.visualrecorder.data

/**
 * 一条「画面有变化」的轻量标记：只有时间与结论，不带视频文件。
 *
 * 用途：AI 判断画面在动、但相似度还没到触发阈值（所以没有自动录像）时，
 * 记一条这样的标记，事后能翻到"那会儿有动静但没录"。
 */
data class ActivityMarker(
    val timeMs: Long,
    val label: String,
    val score: Float
)

/**
 * 活动标记的环形缓冲（最多 [MAX_SIZE] 条）。
 *
 * 通过 [attach] 绑定 [ActivityStore] 后会落盘，跨重启保留；
 * 没绑定（例如单元测试）时退化为纯内存。
 */
object ActivityLog {
    const val MAX_SIZE = 50

    private val items = ArrayDeque<ActivityMarker>()
    private var store: ActivityStore? = null

    /** 启动时调用：绑定存储并把已有标记读进来。 */
    @Synchronized
    fun attach(activityStore: ActivityStore) {
        store = activityStore
        items.clear()
        activityStore.load().take(MAX_SIZE).forEach { items.addLast(it) }
    }

    @Synchronized
    fun add(marker: ActivityMarker) {
        items.addFirst(marker)
        while (items.size > MAX_SIZE) items.removeLast()
        persist()
    }

    @Synchronized
    fun recent(limit: Int = 5): List<ActivityMarker> = items.take(limit)

    @Synchronized
    fun latest(): ActivityMarker? = items.firstOrNull()

    @Synchronized
    fun count(): Int = items.size

    @Synchronized
    fun clear() {
        items.clear()
        persist()
    }

    private fun persist() {
        store?.save(items.toList())
    }
}
