package com.example.visualrecorder.compare

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 帧签名：64x64 灰度图，已做亮度均值归一化（减去整帧均值）。
 * 这样整体变亮/变暗不影响相似度，但画面结构变化会影响。
 */
data class FrameSignature(
    val size: Int,
    val gray: FloatArray,
    val stdDev: Float
)

/**
 * 相似度算法（v1）：缩放到 64x64 灰度  去均值  平均绝对差(MAD)。
 * similarity = 100 * (1 - MAD / 64)，裁剪到 0..100。
 * 想换成 SSIM 只改这个文件。
 */
object ImageComparator {

    const val GRID = 64
    private const val MAD_FULL_SCALE = 64f
    private const val FLAT_STD_THRESHOLD = 0.8f

    fun fromBitmap(bitmap: Bitmap): FrameSignature {
        val scaled = Bitmap.createScaledBitmap(bitmap, GRID, GRID, true)
        val pixels = IntArray(GRID * GRID)
        scaled.getPixels(pixels, 0, GRID, 0, 0, GRID, GRID)
        if (scaled !== bitmap) {
            scaled.recycle()
        }

        val raw = FloatArray(pixels.size)
        var sum = 0.0
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val y = 0.299f * r + 0.587f * g + 0.114f * b
            raw[i] = y
            sum += y
        }
        val mean = (sum / raw.size).toFloat()

        var variance = 0.0
        for (i in raw.indices) {
            val d = raw[i] - mean
            raw[i] = d
            variance += d * d
        }
        val std = sqrt(variance / raw.size).toFloat()
        return FrameSignature(GRID, raw, std)
    }

    fun similarity(a: FrameSignature, b: FrameSignature): Double {
        if (a.gray.size != b.gray.size) return 0.0
        // 两帧都是纯色（例如镜头被完全遮住且没有纹理）时，结构差异不可分辨，视为相同。
        if (a.stdDev < FLAT_STD_THRESHOLD && b.stdDev < FLAT_STD_THRESHOLD) return 100.0

        var sum = 0.0
        for (i in a.gray.indices) {
            sum += abs(a.gray[i] - b.gray[i])
        }
        val mad = sum / a.gray.size
        val score = 100.0 * (1.0 - mad / MAD_FULL_SCALE)
        return score.coerceIn(0.0, 100.0)
    }
}