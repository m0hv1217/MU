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

/**
 * 用 ONNX Runtime 在手机上跑 YOLO 检测（默认 yolov8n，COCO 80 类）。
 *
 * 只做一件事：数一数画面里有几个人、最大置信度多少。
 * 输入按 YOLO 的规矩做 letterbox 到 640×640，输出按 [1,84,8400] 解析，
 * 再做一个简单的非极大值抑制（同一目标不要数两遍）。
 */
class YoloOnnxAnalyzer(private val modelFile: File) : FrameAnalyzer {

    override val id: String = "yolo-onnx"
    override val displayName: String = "人数检测"

    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName: String = "images"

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
        inputName = created.inputNames.firstOrNull() ?: "images"
        Log.i(TAG, "YOLO 会话就绪：${modelFile.name}，输入=$inputName，输出=${created.outputNames}")
    }

    override suspend fun analyze(frame: FrameData): AnalyzeResult {
        val startMs = System.currentTimeMillis()
        return try {
            ensureSession()
            val session = session ?: return AnalyzeResult("模型未就绪", 0f)
            val bitmap = decode(frame.jpeg) ?: return AnalyzeResult("画面解码失败", 0f)
            val input = preprocess(bitmap)
            bitmap.recycle()

            val shape = longArrayOf(1, 3, SIZE.toLong(), SIZE.toLong())
            OnnxTensor.createTensor(env, input, shape).use { tensor ->
                session.run(mapOf(inputName to tensor)).use { result ->
                    val output = result.get(0) as? OnnxTensor
                        ?: return AnalyzeResult("输出格式不认识", 0f)
                    val parsed = parse(output)
                    val ms = System.currentTimeMillis() - startMs
                    val label = if (parsed.count == 0) "画面无人" else "人 ${parsed.count} 个"
                    Log.i(TAG, "推理 ${ms}ms，检出 ${parsed.count} 人，最高分 ${"%.2f".format(parsed.topScore)}")
                    AnalyzeResult(
                        label = label,
                        confidence = parsed.topScore.coerceIn(0f, 1f),
                        note = "${ms}ms",
                        data = mapOf("personCount" to parsed.count)
                    )
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "YOLO 推理失败", t)
            AnalyzeResult("推理失败", 0f, t.message)
        }
    }

    private data class Detection(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float)
    private data class Parsed(val count: Int, val topScore: Float)

    /**
     * YOLOv8 输出形状 [1, 84, N]：前 4 个是 cx,cy,w,h（像素，640 坐标系），
     * 后面 80 个是各类别分数。这里只关心第 0 类（人）。
     */
    private fun parse(output: OnnxTensor): Parsed {
        val buffer = output.floatBuffer
        val array = FloatArray(buffer.remaining())
        buffer.get(array)
        val dims = output.info.shape      // [1, 84, N]
        val channels = dims[1].toInt()
        val anchors = dims[2].toInt()
        if (channels < 5) return Parsed(0, 0f)

        val candidates = ArrayList<Detection>()
        var topScore = 0f
        for (i in 0 until anchors) {
            val score = array[4 * anchors + i]          // 第 0 类分数
            if (score < confThreshold) continue
            if (score > topScore) topScore = score
            val cx = array[i]
            val cy = array[anchors + i]
            val w = array[2 * anchors + i]
            val h = array[3 * anchors + i]
            candidates.add(
                Detection(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f, score)
            )
        }
        if (candidates.isEmpty()) return Parsed(0, topScore)

        // 简单 NMS：按分数从高到低，压掉重叠框
        candidates.sortByDescending { it.score }
        val kept = ArrayList<Detection>()
        for (cand in candidates) {
            if (kept.none { iou(it, cand) > IOU_THRESHOLD }) {
                kept.add(cand)
                if (kept.size >= MAX_PEOPLE) break
            }
        }
        return Parsed(kept.size, topScore)
    }

    private fun iou(a: Detection, b: Detection): Float {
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

    /** letterbox 到 640×640，转成 CHW 的 0~1 浮点。 */
    private fun preprocess(source: Bitmap): FloatBuffer {
        val scale = min(SIZE.toFloat() / source.width, SIZE.toFloat() / source.height)
        val newW = (source.width * scale).toInt().coerceAtLeast(1)
        val newH = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, newW, newH, true)
        val canvas = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        canvas.eraseColor(android.graphics.Color.rgb(114, 114, 114))
        val offsetX = (SIZE - newW) / 2
        val offsetY = (SIZE - newH) / 2
        android.graphics.Canvas(canvas).drawBitmap(scaled, offsetX.toFloat(), offsetY.toFloat(), null)
        if (scaled !== source) scaled.recycle()

        val pixels = IntArray(SIZE * SIZE)
        canvas.getPixels(pixels, 0, SIZE, 0, 0, SIZE, SIZE)
        canvas.recycle()

        val plane = SIZE * SIZE
        val data = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            data[i] = ((p shr 16) and 0xFF) / 255f
            data[plane + i] = ((p shr 8) and 0xFF) / 255f
            data[2 * plane + i] = (p and 0xFF) / 255f
        }
        return FloatBuffer.wrap(data)
    }

    private fun decode(jpeg: ByteArray): Bitmap? = runCatching {
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
    }.getOrNull()

    fun close() {
        runCatching { session?.close() }
        session = null
    }

    companion object {
        private const val TAG = "YoloOnnx"
        private const val SIZE = 640
        var confThreshold: Float = 0.35f   // 可在分析中心调
        private const val IOU_THRESHOLD = 0.45f
        private const val MAX_PEOPLE = 20
    }
}
