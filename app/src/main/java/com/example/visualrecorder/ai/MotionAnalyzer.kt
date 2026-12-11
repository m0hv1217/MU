package com.example.visualrecorder.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlin.math.abs
import kotlin.math.min

/**
 * 内置的「画面活动」分析器：不需要任何模型文件，用来把 AI 链路真正跑起来。
 *
 * 做法：把每帧 JPEG 缩成 32×32 灰度，与前一次比对，算平均绝对差；
 * 差值大 → 画面里有东西在动；差值小 → 静止。
 *
 * 以后换成 YOLO / 大模型时，只要写一个新的 [FrameAnalyzer] 并在
 * [AiRegistry.register] 里注册，界面与采集流程都不用改。
 */
class MotionAnalyzer(
    private val grid: Int = 32
) : FrameAnalyzer {

    override val id: String = "builtin-motion"
    override val displayName: String = "画面活动"

    private var previous: IntArray? = null

    override suspend fun analyze(frame: FrameData): AnalyzeResult {
        val current = grayGrid(frame.jpeg)
            ?: return AnalyzeResult(label = "无法解析画面", confidence = 0f)

        val prev = previous
        previous = current
        if (prev == null || prev.size != current.size) {
            return AnalyzeResult(label = "首次观察", confidence = 0f, note = "已记录基准画面")
        }

        var sum = 0
        for (i in current.indices) sum += abs(current[i] - prev[i])
        val meanDiff = sum.toFloat() / current.size          // 0..255
        // 经验映射：差距 0 分、40 以上基本就是明显活动，封顶 100 分
        val score = (meanDiff / 40f).coerceIn(0f, 1f)
        val label = when {
            score >= 0.35f -> "有活动"
            score >= 0.12f -> "轻微变化"
            else -> "画面静止"
        }
        return AnalyzeResult(
            label = label,
            confidence = score,
            note = "平均差异 ${"%.1f".format(meanDiff)}"
        )
    }

    /** 解码 JPEG 并缩成 [grid]×[grid] 的灰度数组；失败返回 null。 */
    private fun grayGrid(jpeg: ByteArray): IntArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight)
        }
        val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: return null
        val scaled = Bitmap.createScaledBitmap(decoded, grid, grid, true)
        if (scaled !== decoded) decoded.recycle()

        val pixels = IntArray(grid * grid)
        scaled.getPixels(pixels, 0, grid, 0, 0, grid, grid)
        scaled.recycle()

        val gray = IntArray(pixels.size)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            gray[i] = (r * 299 + g * 587 + b * 114) / 1000
        }
        return gray
    }

    private fun sampleSizeFor(width: Int, height: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (min(w, h) / (sample * 2) >= grid) {
            sample *= 2
            w = width / sample
            h = height / sample
        }
        return sample
    }
}
