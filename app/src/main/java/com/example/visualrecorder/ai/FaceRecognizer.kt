package com.example.visualrecorder.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import org.json.JSONArray
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 人脸特征与白名单比对（InsightFace 的 w600k_mbf.onnx，13 MB，输出 512 维）。
 *
 * 分工严格按用户要求：**白名单留在电脑**——电脑把"名字 + 512 个数字"导成
 * `files/face_whitelist.json` 放进来，手机只做"算特征 + 本地比对"，不上传任何数据。
 * 白名单为空时不认人，只报"脸 N 张"。
 */
class FaceRecognizer(
    private val modelFile: File,
    private val whitelistFile: File?
) {
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName = "input.1"
    @Volatile private var whitelist: List<Pair<String, FloatArray>> = emptyList()
    @Volatile var loadedNames: List<String> = emptyList()
        private set

    /** 白名单文件的 (mtime, length) 指纹；变化时热加载。 */
    @Volatile private var whitelistStamp: Long = -1L

    init {
        // 先把白名单读进来（很小），这样启动日志就能确认"白名单到了没"
        loadWhitelistFromDisk(initial = true)
        Log.i(
            TAG,
            "白名单 ${whitelist.size} 人" +
                if (whitelist.isEmpty()) "（没有白名单文件，只数脸不认人）" else "：${loadedNames.joinToString("、")}"
        )
    }

    private fun ensureLoaded() {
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
        loadWhitelistFromDisk(initial = false)
        Log.i(
            TAG,
            "识别器就绪：${modelFile.name}，输出=${created.outputNames}，白名单 ${whitelist.size} 人" +
                if (whitelist.isEmpty()) "（没放白名单，只数脸不认人）" else "：${loadedNames.joinToString("、")}"
        )
    }

    /**
     * 白名单热加载：文件存在时按 (mtime, length) 判断是否变化，变化就重读；
     * 解析失败保留旧名单（避免 adb 覆盖瞬间读到半截把名单清空）；文件被删则置空。
     */
    @Synchronized
    private fun loadWhitelistFromDisk(initial: Boolean): Boolean {
        val file = whitelistFile
        if (file == null || !file.exists()) {
            val had = whitelist.isNotEmpty()
            whitelist = emptyList()
            loadedNames = emptyList()
            whitelistStamp = -1L
            if (!initial && had) {
                Log.i(TAG, "人脸白名单已重新加载：0 人（文件已删除）")
            }
            return had
        }
        val stamp = file.lastModified() * 1000L + file.length()
        if (!initial && stamp == whitelistStamp) return false
        val parsed = readWhitelist(file)
        if (parsed == null) {
            if (!initial) Log.w(TAG, "人脸白名单解析失败，保留旧名单 ${loadedNames.size} 人")
            return false
        }
        whitelist = parsed
        loadedNames = parsed.map { it.first }
        whitelistStamp = stamp
        if (!initial) {
            Log.i(
                TAG,
                "人脸白名单已重新加载：${loadedNames.size} 人" +
                    if (loadedNames.isEmpty()) "" else "：${loadedNames.joinToString("、")}"
            )
        }
        return true
    }

    /** 每帧/每次识别前调用：文件变化才重读，开销只有一次 stat。 */
    @Synchronized
    fun refreshIfChanged() {
        loadWhitelistFromDisk(initial = false)
    }

    /** 从 640×640 的画布上裁出人脸，缩放成 112×112，算 512 维特征（已归一化）。 */
    fun embed(canvas: Bitmap, box: FaceBox): FloatArray? = runCatching {
        ensureLoaded()
        val session = session ?: return null
        val x1 = box.x1.coerceIn(0f, 639f).toInt()
        val y1 = box.y1.coerceIn(0f, 639f).toInt()
        val x2 = box.x2.coerceIn(x1 + 8f, 640f).toInt()
        val y2 = box.y2.coerceIn(y1 + 8f, 640f).toInt()
        val cropW = x2 - x1
        val cropH = y2 - y1
        if (cropW < 8 || cropH < 8) return null

        val small = Bitmap.createBitmap(FACE_SIZE, FACE_SIZE, Bitmap.Config.ARGB_8888)
        val canvas112 = Canvas(small)
        canvas112.drawBitmap(
            canvas,
            android.graphics.Rect(x1, y1, x2, y2),
            android.graphics.Rect(0, 0, FACE_SIZE, FACE_SIZE),
            null
        )
        val pixels = IntArray(FACE_SIZE * FACE_SIZE)
        small.getPixels(pixels, 0, FACE_SIZE, 0, 0, FACE_SIZE, FACE_SIZE)
        small.recycle()

        val plane = FACE_SIZE * FACE_SIZE
        val data = FloatArray(3 * plane)
        for (i in pixels.indices) {
            val p = pixels[i]
            data[i] = (((p shr 16) and 0xFF) - 127.5f) / 128f
            data[plane + i] = (((p shr 8) and 0xFF) - 127.5f) / 128f
            data[2 * plane + i] = ((p and 0xFF) - 127.5f) / 128f
        }
        val buffer: FloatBuffer = FloatBuffer.wrap(data)
        val shape = longArrayOf(1, 3, FACE_SIZE.toLong(), FACE_SIZE.toLong())
        OnnxTensor.createTensor(env, buffer, shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val out = result.get(0) as? OnnxTensor ?: return null
                val values = FloatArray(out.floatBuffer.remaining())
                out.floatBuffer.get(values)
                var norm = 0.0
                for (v in values) norm += v.toDouble() * v
                norm = sqrt(norm)
                if (norm <= 0.0) return null
                FloatArray(values.size) { (values[it] / norm).toFloat() }
            }
        }
    }.getOrNull()

    /** 与白名单比对，返回（名字, 余弦相似度）；白名单为空或都不够像时返回 null。 */
    fun identify(embedding: FloatArray): Pair<String, Float>? {
        refreshIfChanged()
        if (!enabled) return null            // 认人开关已关：只数脸，不猜是谁
        val current = whitelist
        if (current.isEmpty()) return null
        var bestName: String? = null
        var bestScore = -1f
        for ((name, known) in current) {
            if (known.size != embedding.size) continue
            var dot = 0f
            for (i in embedding.indices) dot += embedding[i] * known[i]
            if (dot > bestScore) {
                bestScore = dot
                bestName = name
            }
        }
        val name = bestName ?: return null
        return if (bestScore >= THRESHOLD) name to bestScore else null
    }

    /** 解析失败返回 null（调用方保留旧名单）；文件不存在由调用方清空。 */
    private fun readWhitelist(file: File?): List<Pair<String, FloatArray>>? {
        if (file == null || !file.exists()) return null
        return runCatching {
            val text = file.readText()
            val array = JSONArray(text)
            val result = ArrayList<Pair<String, FloatArray>>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name").ifBlank { "某人" }
                val values = obj.optJSONArray("embedding") ?: continue
                val floats = FloatArray(values.length())
                for (j in 0 until values.length()) floats[j] = values.optDouble(j, 0.0).toFloat()
                if (floats.size == 512) result.add(name to floats)
            }
            result
        }.getOrElse {
            Log.w(TAG, "白名单读取失败", it)
            null
        }
    }

    fun close() {
        runCatching { session?.close() }
        session = null
    }

    /** 人脸框（640 画布坐标系）。 */
    data class FaceBox(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val score: Float)

    companion object {
        private const val TAG = "FaceRecognizer"
        private const val FACE_SIZE = 112
        /** 余弦相似度阈值：≥ 0.5 认为同一个人（insightface 常用 0.4~0.6）。 */
        @Volatile var THRESHOLD = 0.5f   // 可在分析中心调

        /** 认人开关（分析中心可关）。关掉后 identify() 一律返回 null：只数脸，不认是谁。 */
        @Volatile var enabled = true

        /** 白名单文件放在应用私有目录，由电脑生成后导入。 */
        fun whitelistFile(context: Context): File = File(context.filesDir, "face_whitelist.json")
    }
}
