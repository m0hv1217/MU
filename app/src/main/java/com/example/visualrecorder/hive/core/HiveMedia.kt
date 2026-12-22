package com.example.visualrecorder.hive.core

/**
 * 媒体操作（v2.13 无线蜂群版）的结果：成功字节 / 失败中文原因。
 * 纯 JVM 核心不依赖 Android，由 HiveEngine 注入 [HiveMediaProvider] 实现。
 */
sealed class HiveMediaResult {
    class Bytes(val bytes: ByteArray) : HiveMediaResult()
    class Fail(val message: String, val retryable: Boolean = true) : HiveMediaResult()
}

/**
 * 媒体提供者（v2.13）：
 * - [micChunk]：取 [ms] 毫秒 16 kHz 单声道 s16le PCM（恰好 2×16000×ms/1000 = 32×ms 字节）；
 * - [cameraJpeg]：取一张 JPEG（与 USB 外接同一拍照路径）。
 *
 * 失败返回 [HiveMediaResult.Fail]（中文原因）；HiveOps 会转成 503 `unavailable`（retryable=true）。
 */
interface HiveMediaProvider {
    fun micChunk(ms: Int): HiveMediaResult
    fun cameraJpeg(): HiveMediaResult
}