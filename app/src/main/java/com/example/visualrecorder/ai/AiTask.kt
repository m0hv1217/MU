package com.example.visualrecorder.ai

/**
 * 大模型/AI 分析的接入点。
 *
 * 现在只留骨架：没有注册任何实现时，界面显示「智能分析（预留）」；
 * 以后接 YOLO 或其它模型，只要写一个 [FrameAnalyzer] 实现并调用
 * [AiRegistry.register] 注册，采样循环就会把画面喂给它，不需要改 UI 或采集流程。
 */
interface FrameAnalyzer {
    /** 唯一标识，例如 "yolo-v8n"。 */
    val id: String

    /** 界面上显示的名字，例如 "人形检测"。 */
    val displayName: String

    /** 分析一帧。实现方自己决定用 JPEG 还是缩放后的像素。 */
    suspend fun analyze(frame: FrameData): AnalyzeResult
}

/** 送去分析的一帧画面。 */
data class FrameData(
    val jpeg: ByteArray,
    val timestampMs: Long,
    val width: Int = 0,
    val height: Int = 0
)

/** 分析结果：命中标签 + 置信度 + 可选的补充说明 + 结构化数据（供接口/事件直接使用）。 */
data class AnalyzeResult(
    val label: String,
    val confidence: Float,
    val note: String? = null,
    val data: Map<String, Any> = emptyMap()
)

/**
 * 分析器注册表（进程级）。
 * 采集循环每完成一次采样就调用 [analyzers]，有实现就跑分析，没有就跳过。
 */
object AiRegistry {
    private val items = mutableListOf<FrameAnalyzer>()

    @Synchronized
    fun register(analyzer: FrameAnalyzer) {
        items.removeAll { it.id == analyzer.id }
        items.add(analyzer)
    }

    @Synchronized
    fun unregister(id: String) {
        items.removeAll { it.id == id }
    }

    @Synchronized
    fun analyzers(): List<FrameAnalyzer> = items.toList()

    @Synchronized
    fun clear() = items.clear()

    fun isAvailable(): Boolean = analyzers().isNotEmpty()
}
