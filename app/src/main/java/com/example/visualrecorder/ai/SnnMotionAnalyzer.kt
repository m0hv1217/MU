package com.example.visualrecorder.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.sqrt

/**
 * 小型"脉冲式"在线学习识别器（第二级识别）。
 *
 * 参考 `see_snn_v2.py` / `SNNPED128_v2` 的思路：把画面变成"脉冲"（0/1），
 * 用一组可塑神经元记住见过的画面；膜电位 = 输入与权重的内积，越过阈值就"放电"，
 * 放电时按 Hebbian/STDP 的方式把权重往当前输入拉一点（竞争学习：谁最像谁学）。
 *
 * 与完整 AdEx/STDP 模型的差别（如实说明）：
 *  - 这里是**离散时间、单步膜电位**，没有做真正的膜时间常数积分与不应期；
 *  - 学习规则是简化的"向输入靠拢 + 归一化"，不是双指数 STDP 窗口；
 *  - 目的是"**在手机上学出'这个画面我见过没有'**"，不是复刻论文。
 *
 * 输出示例：`熟悉 91%（第 2 号，会 3 种）` / `新画面（已学 3 种）` / `学时 12 帧`。
 */
class SnnMotionAnalyzer(
    private val prototypeFile: File? = null,
    private val maxNeurons: Int = 8
) : FrameAnalyzer {

    override val id: String = "snn-online"
    override val displayName: String = "在线学习识别"

    private val side = 32                 // 画面缩到 32×32 = 1024 个"输入"
    private val inputs = side * side
    var repeatThreshold: Float = 0.80f   // 可在分析中心调   // 符号模式余弦：同一场景通常 >0.9，不同场景 <0.7
    private val learnRate = 0.06f         // 每次放电把权重往输入拉多少

    private data class Neuron(var weights: FloatArray)

    private val neurons = ArrayList<Neuron>()
    private var learnedFrames = 0
    private var lastGray: FloatArray? = null

    init {
        load()
        Log.i(TAG, "在线学习识别器就绪：已学 ${neurons.size} 种画面（${prototypeFile?.name ?: "仅内存"}）")
    }

    override suspend fun analyze(frame: FrameData): AnalyzeResult {
        val bitmap = runCatching { BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size) }
            .getOrNull() ?: return AnalyzeResult("在线学习：读不出画面", 0f, null)

        val gray = toGray(bitmap)
        bitmap.recycle()

        // 0) 先看画面有没有"结构"：几乎纯黑/纯白时，符号模式全是噪声，学了也没意义
        val mean = gray.average().toFloat()
        var variance = 0f
        for (value in gray) { val d = value - mean; variance += d * d }
        val deviation = sqrt((variance / gray.size).toDouble()).toFloat()
        if (deviation < MIN_TEXTURE) {
            return AnalyzeResult("无纹理（太暗或对着白墙）· 不学", 0f, "结构强度 ${"%.3f".format(deviation)}")
        }

        // 1) 与上一帧比，先看画面动没动（复用简单帧差的思路）
        val previous = lastGray
        lastGray = gray
        val changeRatio = if (previous == null) 1f else meanAbsDiff(previous, gray)

        // 2) 变成"脉冲"：比本帧均值亮的地方点火（自适应，避免整屏偏暗/偏亮就失效）
        val spikes = toSpikes(gray)

        // 3) 找最像的那个神经元（膜电位）
        var bestIndex = -1
        var bestScore = 0f
        for (index in neurons.indices) {
            val score = dot(normalized(spikes), neurons[index].weights)
            if (score > bestScore) {
                bestScore = score
                bestIndex = index
            }
        }

        val recognized = bestIndex >= 0 && bestScore >= repeatThreshold
        if (recognized) {
            learn(neurons[bestIndex], spikes)   // 认出来了就再巩固一点（STDP 的"强化"）
        } else if (neurons.size < maxNeurons) {
            neurons.add(Neuron(normalized(spikes).copyOf()))
            bestIndex = neurons.size - 1
            bestScore = 1f
            persist()
        } else if (neurons.isNotEmpty()) {
            // 学满了：把最不像的那个神经元改写（"遗忘最不常用的"）
            var worstIndex = 0
            var worstScore = 2f
            for (index in neurons.indices) {
                val score = dot(normalized(spikes), neurons[index].weights)
                if (score < worstScore) {
                    worstScore = score
                    worstIndex = index
                }
            }
            neurons[worstIndex] = Neuron(normalized(spikes).copyOf())
            bestIndex = worstIndex
            bestScore = 1f
            persist()
        }

        learnedFrames += 1
        val percent = (bestScore * 100).toInt().coerceIn(0, 100)
        val motionText = when {
            changeRatio >= 0.35f -> "有变化"
            changeRatio >= 0.12f -> "轻微变化"
            else -> "静止"
        }
        val label = if (recognized) {
            "熟悉 $percent%（第 ${bestIndex + 1} 号 · 会 ${neurons.size} 种 · $motionText）"
        } else {
            "新画面（已学 ${neurons.size} 种 · $motionText）"
        }
        return AnalyzeResult(label, bestScore, "学时 $learnedFrames 帧")
    }

    // ---------- 内部 ----------

    private fun toGray(bitmap: Bitmap): FloatArray {
        val scaled = Bitmap.createScaledBitmap(bitmap, side, side, true)
        val pixels = IntArray(inputs)
        scaled.getPixels(pixels, 0, side, 0, 0, side, side)
        scaled.recycle()
        return FloatArray(inputs) { index ->
            val color = pixels[index]
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val b = color and 0xFF
            (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        }
    }

    private fun toSpikes(gray: FloatArray): FloatArray {
        // 用"比本帧均值亮/暗"的符号当脉冲：约一半点火，对整体明暗不敏感，抗噪且保留结构
        val mean = gray.average().toFloat()
        return FloatArray(gray.size) { if (gray[it] > mean) 1f else 0f }
    }

    private fun normalized(vector: FloatArray): FloatArray {
        var sum = 0f
        for (value in vector) sum += value
        if (sum <= 0f) return vector.copyOf()
        return FloatArray(vector.size) { vector[it] / sum }
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (index in a.indices) sum += a[index] * b[index]
        // 点积除以长度，避免"亮的部分多"就分数高
        val normA = sqrt(a.sumOf { (it * it).toDouble() }).toFloat()
        val normB = sqrt(b.sumOf { (it * it).toDouble() }).toFloat()
        if (normA <= 0f || normB <= 0f) return 0f
        return (sum / (normA * normB)) * PATTERN_GAIN
    }

    /** 认出来时把权重往当前输入拉一点，并重新归一化（竞争学习的"巩固"）。 */
    private fun learn(neuron: Neuron, spikes: FloatArray) {
        val target = normalized(spikes)
        for (index in neuron.weights.indices) {
            neuron.weights[index] = neuron.weights[index] * (1 - learnRate) + target[index] * learnRate
        }
        neuron.weights = normalized(neuron.weights)
    }

    private fun meanAbsDiff(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (index in a.indices) sum += kotlin.math.abs(a[index] - b[index])
        return sum / a.size
    }

    private fun persist() {
        val target = prototypeFile ?: return
        runCatching {
            val array = JSONArray()
            for (neuron in neurons) {
                val weights = JSONArray()
                for (value in neuron.weights) weights.put((value * 10000).toInt() / 10000.0)
                array.put(weights)
            }
            target.writeText(array.toString())
        }.onFailure { Log.w(TAG, "保存原型失败", it) }
    }

    private fun load() {
        val target = prototypeFile ?: return
        if (!target.exists()) return
        runCatching {
            val array = JSONArray(target.readText())
            for (index in 0 until array.length()) {
                val weights = array.optJSONArray(index) ?: continue
                val values = FloatArray(weights.length())
                for (i in 0 until weights.length()) values[i] = weights.optDouble(i, 0.0).toFloat()
                if (values.size == inputs) neurons.add(Neuron(normalized(values)))
            }
        }.onFailure { Log.w(TAG, "读取原型失败", it) }
    }

    companion object {
        private const val TAG = "SnnMotion"
        /** 点积放大系数：让"很像"能超过 0.55 的阈值，而"不像"落在 0.3 以下。 */
        private const val PATTERN_GAIN = 1.0f

        /** 灰度标准差低于它，就认为画面没有可学结构（纯黑/纯白/对着墙）。 */
        private const val MIN_TEXTURE = 0.02f
    }
}
