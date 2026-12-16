package com.example.visualrecorder.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.util.Log
import org.json.JSONArray
import java.io.File
import kotlin.math.sqrt

/**
 * 声纹：3D-Speaker CAM++（192 维）。
 *
 * 与人脸同一个思路——**手机只算特征、白名单以文件形式由电脑生成、本地余弦比对**，
 * 不上传任何音频。白名单文件：`files/voice_whitelist.json`。
 */
class VoicePrint(
    private val modelFile: File,
    private val whitelistFile: File?
) {
    private var env: OrtEnvironment? = null
    private var session: OrtSession? = null
    private var inputName = "x"
    @Volatile private var whitelist: List<Pair<String, FloatArray>> = emptyList()
    @Volatile var loadedNames: List<String> = emptyList()
        private set

    /** 白名单文件的 (mtime, length) 指纹；变化时热加载。 */
    @Volatile private var whitelistStamp: Long = -1L

    init {
        loadWhitelistFromDisk(initial = true)
        Log.i(
            TAG,
            "声纹白名单 ${whitelist.size} 人" +
                if (whitelist.isEmpty()) "（没有白名单文件，只算特征不认人）" else "：${loadedNames.joinToString("、")}"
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
                Log.i(TAG, "声纹白名单已重新加载：0 人（文件已删除）")
            }
            return had
        }
        val stamp = file.lastModified() * 1000L + file.length()
        if (!initial && stamp == whitelistStamp) return false
        val parsed = readWhitelist(file)
        if (parsed == null) {
            if (!initial) Log.w(TAG, "声纹白名单解析失败，保留旧名单 ${loadedNames.size} 人")
            return false
        }
        whitelist = parsed
        loadedNames = parsed.map { it.first }
        whitelistStamp = stamp
        if (!initial) {
            Log.i(
                TAG,
                "声纹白名单已重新加载：${loadedNames.size} 人" +
                    if (loadedNames.isEmpty()) "" else "：${loadedNames.joinToString("、")}"
            )
        }
        return true
    }

    /** 每次识别前调用：文件变化才重读，开销只有一次 stat。 */
    @Synchronized
    fun refreshIfChanged() {
        loadWhitelistFromDisk(initial = false)
    }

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
        inputName = created.inputNames.firstOrNull() ?: "x"
        Log.i(TAG, "声纹会话就绪：${modelFile.name}，输入=$inputName，输出=${created.outputNames}")
    }

    /** 算 192 维特征（已 L2 归一化）；音频太短或失败返回 null。 */
    fun embed(pcm16k: ShortArray): FloatArray? = runCatching {
        if (pcm16k.size < KaldiFbank.SAMPLE_RATE / 2) {
            Log.i(TAG, "音频太短（${pcm16k.size} 点），跳过声纹")
            return null
        }
        ensureSession()
        val session = session ?: return null
        val features = KaldiFbank.compute(pcm16k)
        if (features.isEmpty()) return null

        val frames = features.size
        val flat = FloatArray(frames * 80)
        for (f in 0 until frames) {
            System.arraycopy(features[f], 0, flat, f * 80, 80)
        }
        val shape = longArrayOf(1, frames.toLong(), 80L)
        OnnxTensor.createTensor(env, java.nio.FloatBuffer.wrap(flat), shape).use { tensor ->
            session.run(mapOf(inputName to tensor)).use { result ->
                val out = result.get(0) as? OnnxTensor ?: return null
                val values = FloatArray(out.floatBuffer.remaining())
                out.floatBuffer.get(values)
                var norm = 0.0
                for (v in values) norm += v.toDouble() * v
                norm = sqrt(norm)
                if (norm <= 0.0) return null
                val normalized = FloatArray(values.size) { (values[it] / norm).toFloat() }
                val preview = normalized.take(3).joinToString(", ") { "%.4f".format(it) }
                Log.i(
                    TAG,
                    "声纹特征：${frames} 帧 × 80 维 → ${normalized.size} 维，L2=${"%.3f".format(norm)}，前3 [$preview]"
                )
                normalized
            }
        }
    }.onFailure { Log.w(TAG, "声纹提取失败", it) }.getOrNull()

    /** 与白名单比对；白名单为空或都不够像返回 null。 */
    fun identify(embedding: FloatArray): Pair<String, Float>? {
        refreshIfChanged()
        if (!enabled) return null            // 声纹开关已关：不判谁在说话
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
            val array = JSONArray(file.readText())
            val result = ArrayList<Pair<String, FloatArray>>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val name = obj.optString("name").ifBlank { "某人" }
                val values = obj.optJSONArray("embedding") ?: continue
                val floats = FloatArray(values.length())
                for (j in 0 until values.length()) floats[j] = values.optDouble(j, 0.0).toFloat()
                if (floats.size == EMBEDDING_DIM) result.add(name to floats)
            }
            result
        }.getOrElse {
            Log.w(TAG, "声纹白名单读取失败", it)
            null
        }
    }

    fun close() {
        runCatching { session?.close() }
        session = null
    }

    companion object {
        private const val TAG = "VoicePrint"
        const val EMBEDDING_DIM = 192
        /** 余弦阈值：人脸 0.5；声纹同人本来接近 0.95，取 0.65 更稳（电脑实测同人 0.948 / 异人 0.333）。 */
        @Volatile var THRESHOLD = 0.65f   // 可在分析中心调

        /** 声纹开关（分析中心可关）。关掉后 identify() 一律返回 null：不判谁在说话。 */
        @Volatile var enabled = true

        fun whitelistFile(context: android.content.Context): File =
            File(context.filesDir, "voice_whitelist.json")
    }
}
