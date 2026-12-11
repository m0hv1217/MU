package com.example.visualrecorder.settings

/**
 * 识别相关的"数值微调"——用户想改哪一个就改哪一个，不用重新打包。
 * 全部存 DataStore，改了立刻对之后的采样生效（采集中途改也行，下一次采样就用新值）。
 */
data class AiTuning(
    /** 声纹：短于这么多秒的片段不参与（太小容易误判"陌生人"）。 */
    val speakerMinSeconds: Float = DEFAULT_SPEAKER_MIN_SECONDS,
    /** 声纹：峰值响度低于这个 dBFS 就不算（避免把环境噪声当人声）。 */
    val speakerLoudnessDb: Float = DEFAULT_SPEAKER_LOUDNESS_DB,
    /** 人脸识别：余弦相似度阈值（百分比）。 */
    val faceMatchPercent: Int = DEFAULT_FACE_MATCH_PERCENT,
    /** 人数检测（YOLO）：置信度阈值（百分比）。 */
    val yoloConfidencePercent: Int = DEFAULT_YOLO_CONFIDENCE_PERCENT,
    /** 在线学习：高于这个相似度就算"熟悉"（百分比）。 */
    val snnFamiliarPercent: Int = DEFAULT_SNN_FAMILIAR_PERCENT
) {
    companion object {
        const val DEFAULT_SPEAKER_MIN_SECONDS = 1.0f
        const val DEFAULT_SPEAKER_LOUDNESS_DB = -42.0f
        const val DEFAULT_FACE_MATCH_PERCENT = 50
        const val DEFAULT_YOLO_CONFIDENCE_PERCENT = 35
        const val DEFAULT_SNN_FAMILIAR_PERCENT = 80

        const val MIN_SPEAKER_SECONDS = 0.5f
        const val MAX_SPEAKER_SECONDS = 5.0f
        const val MIN_SPEAKER_DB = -60.0f
        const val MAX_SPEAKER_DB = -20.0f
        const val MIN_FACE_PERCENT = 30
        const val MAX_FACE_PERCENT = 80
        const val MIN_YOLO_PERCENT = 10
        const val MAX_YOLO_PERCENT = 90
        const val MIN_SNN_PERCENT = 50
        const val MAX_SNN_PERCENT = 95
    }
}
