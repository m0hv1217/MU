package com.example.visualrecorder.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 人脸检测（SCRFD 系列，例如 insightface 的 det_500m.onnx，2.4 MB）。
 *
 * 输入固定 640×640、按 (x-127.5)/128 归一化、RGB；
 * 输出是 3 个步长（8/16/32）× 3 组张量：分数(1 列)/框(4 列)/关键点(10 列)。
 * 解码方式与 insightface 一致：把"到中心点的距离"换算成像素框，再做 NMS。
 *
 * 只做"画面里有几张脸"，不做身份识别（白名单留在电脑上）。
 */
class FaceOnnxAnalyzer(
    private val modelFile: File,
    private val recognizer: FaceRecognizer? = null
) : FrameAnalyzer {

    override val id: String = "face-scrfd"
    override val displayName: String = "人脸检测"

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String = "input.1"

    private fun ensureSession() {
        if (session != null) return
        val environment = OrtEnvironment.getEnvironment()
        val options = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(2)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val created = environment.createSession(modelFile.absolutePath, options)
        env = environment
        session = created
        inputName = created.inputNames.firstOrNull() ?: "input.1"
        Log.i(TAG, "人脸会话就绪：${modelFile.name}，输入=$inputName，输出=${created.outputNames}")
    }

    private data class Box(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float)

    override suspend fun analyze(frame: FrameData): AnalyzeResult {
        val startMs = System.currentTimeMillis()
        return try {
            ensureSession()
            // 每帧检查白名单文件是否被替换：即使画面里没人，也要触发热加载
            recognizer?.refreshIfChanged()
            val session = session ?: return AnalyzeResult("模型未就绪", 0f)
            val bitmap = decode(frame.jpeg) ?: return AnalyzeResult("画面解码失败", 0f)
            val (input, canvas) = preprocess(bitmap)
            bitmap.recycle()

            val shape = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
            OnnxTensor.createTensor(env, input, shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    val faces = decode(result)
                    val ms = System.currentTimeMillis() - startMs
                    val topScore = faces.maxOfOrNull { it.score } ?: 0f
                    val largestRatio = faces.maxOfOrNull { ((it.x2 - it.x1) * (it.y2 - it.y1)) / (SIZE * SIZE) } ?: 0f
                    // 有脸、装了识别器且认人开关打开时，取最大的一张脸做"是不是认识的人"
                    var identity: String? = null
                    var faceName: String? = null
                    var faceScore: Double? = null
                    val largest = faces.maxByOrNull { (it.x2 - it.x1) * (it.y2 - it.y1) }
                    if (recognizer != null && FaceRecognizer.enabled && largest != null) {
                        val box = FaceRecognizer.FaceBox(largest.x1, largest.y1, largest.x2, largest.y2, largest.score)
                        val embedding = recognizer.embed(canvas, box)
                        if (embedding != null) {
                            val matched = recognizer.identify(embedding)
                            when {
                                matched != null -> {
                                    identity = "认识：${matched.first}（${"%.2f".format(matched.second)}）"
                                    faceName = matched.first
                                    faceScore = matched.second.toDouble()
                                }
                                recognizer.loadedNames.isEmpty() -> {
                                    // 没白名单就不下结论
                                    identity = null
                                    faceName = null
                                    faceScore = null
                                }
                                else -> {
                                    identity = "不认识"
                                    faceName = "陌生人"
                                    faceScore = null
                                }
                            }
                        }
                    }
                    canvas.recycle()
                    val baseLabel = if (faces.isEmpty()) "画面无人脸" else "脸 ${faces.size} 张"
                    val label = if (identity != null) "$baseLabel · $identity" else baseLabel
                    val data = buildMap<String, Any> {
                        put("faceCount", faces.size)
                        faceName?.let { put("faceName", it) }
                        faceScore?.let { put("faceScore", it) }
                    }
                    Log.i(
                        TAG,
                        "人脸推理 ${ms}ms，检出 ${faces.size} 张，最高分 ${"%.2f".format(topScore)}，最大脸占比 ${"%.3f".format(largestRatio)}"
                    )
                    AnalyzeResult(
                        label = label,
                        confidence = topScore.coerceIn(0f, 1f),
                        note = "${ms}ms",
                        data = data
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "人脸推理失败", t)
            AnalyzeResult("人脸推理失败", 0f, t.message)
        }
    }

    /** 把 9 个输出按"列数"归类成 分数 / 框 / 关键点，并按行数推回步长。 */
    private fun decode(result: OrtSession.Result): List<Box> {
        val scoreByStride = HashMap<Int, FloatArray>()
        val boxByStride = HashMap<Int, FloatArray>()
        val rowsByStride = HashMap<Int, Int>()

        for (i in 0 until result.size()) {
            val tensor = result.get(i) as? OnnxTensor ?: continue
            val dims = tensor.info.shape
            if (dims.size != 2) continue
            val rows = dims[0].toInt()
            val cols = dims[1].toInt()
            val buffer = tensor.floatBuffer
            val values = FloatArray(buffer.remaining())
            buffer.get(values)
            // 行数 = 网格点数 × 2（每个位置 2 个 anchor），据此反推步长
            val anchors = rows / 2
            val grid = sqrt(anchors.toDouble()).roundToInt()
            if (grid <= 0) continue
            val stride = (SIZE / grid).coerceAtLeast(1)
            when (cols) {
                1 -> scoreByStride[stride] = values
                4 -> boxByStride[stride] = values
            }
            rowsByStride[stride] = rows
        }

        val candidates = ArrayList<Box>()
        for ((stride, scores) in scoreByStride) {
            val boxes = boxByStride[stride] ?: continue
            val anchors = rowsByStride[stride]?.div(2) ?: continue
            val grid = (SIZE / stride)
            for (i in 0 until anchors) {
                val score = scores[i]
                if (score < SCORE_THRESHOLD) continue
                val gx = i % grid
                val gy = i / grid
                val cx = (gx * stride).toFloat()
                val cy = (gy * stride).toFloat()
                val d0 = boxes[i * 4] * stride
                val d1 = boxes[i * 4 + 1] * stride
                val d2 = boxes[i * 4 + 2] * stride
                val d3 = boxes[i * 4 + 3] * stride
                candidates.add(Box(cx - d0, cy - d1, cx + d2, cy + d3, score))
            }
        }
        if (candidates.isEmpty()) return emptyList()

        candidates.sortByDescending { it.score }
        val kept = ArrayList<Box>()
        for (cand in candidates) {
            if (kept.none { iou(it, cand) > NMS_THRESHOLD }) {
                kept.add(cand)
                if (kept.size >= MAX_FACES) break
            }
        }
        return kept
    }

    private fun iou(a: Box, b: Box): Float {
        val x1 = max(a.x1, b.x1)
        val y1 = max(a.y1, b.y1)
        val x2 = min(a.x2, b.x2)
        val y2 = min(a.y2, b.y2)
        val inter = max(0f, x2 - x1) * max(0f, y2 - y1)
        if (inter <= 0f) return 0f
        val areaA = max(0f, a.x2 - a.x1) * max(0f, a.y2 - a.y1)
        val areaB = max(0f, b.x2 - b.x1) * max(0f, b.y2 - b.y1)
        return inter / (areaA + areaB - inter)
    }

    /** 等比缩放居中贴到 640×640 黑底上，转 RGB 并做 (x-127.5)/128 归一化。 */
    private fun preprocess(source: Bitmap): Pair<FloatBuffer, Bitmap> {
        val scaledBitmap = Bitmap.createScaledBitmap(source, SIZE, SIZE, true)
        val pixels = IntArray(SIZE * SIZE)
        scaledBitmap.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)

        val plane = SIZE * SIZE
        val data = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF
            data[i] = (r - 127.5f) / 128f
            data[plane + i] = (g - 127.5f) / 128f
            data[2 * plane + i] = (b - 127.5f) / 128f
        }
        return FloatBuffer.wrap(data) to scaledBitmap
    }

    private fun decode(jpeg: ByteArray): Bitmap? = runCatching {
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
    }.getOrNull()

    companion object {
        private const val TAG = "FaceOnnx"
        private const val SIZE = 640
        private const val SCORE_THRESHOLD = 0.5f
        private const val NMS_THRESHOLD = 0.4f
        private const val MAX_FACES = 20
    }
}
