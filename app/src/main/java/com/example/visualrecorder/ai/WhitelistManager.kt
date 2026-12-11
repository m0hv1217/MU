package com.example.visualrecorder.ai

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 白名单管理：看有哪些人、删掉某一个、导出成 assistant 能用的格式。
 *
 * 文件：`files/face_whitelist.json` / `files/voice_whitelist.json`，
 * 结构都是 `[{"name": "...", "embedding": [...]}]`（人脸 512 维、声纹 192 维，均已 L2 归一化）。
 */
object WhitelistManager {

    private const val TAG = "Whitelist"

    enum class Kind(val file: String, val label: String) {
        FACE("face_whitelist.json", "人脸"),
        VOICE("voice_whitelist.json", "声音")
    }

    fun file(context: Context, kind: Kind) = File(context.filesDir, kind.file)

    fun entries(context: Context, kind: Kind): List<String> = runCatching {
        val target = file(context, kind)
        if (!target.exists()) return emptyList()
        val array = JSONArray(target.readText())
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.optString("name")?.takeIf { it.isNotBlank() }
        }
    }.onFailure { Log.w(TAG, "读取白名单失败", it) }.getOrDefault(emptyList())

    fun delete(context: Context, kind: Kind, name: String): Boolean = runCatching {
        val target = file(context, kind)
        if (!target.exists()) return false
        val array = JSONArray(target.readText())
        val kept = JSONArray()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            if (item.optString("name") != name) kept.put(item)
        }
        target.writeText(kept.toString())
        kept.length() < array.length()
    }.onFailure { Log.w(TAG, "删除白名单条目失败", it) }.getOrDefault(false)

    /**
     * 导出成 assistant 能读的格式：一个 JSON（带 name/gender/age/embedding 与维度说明），
     * 落在应用外部目录 `导出/白名单导出_时间.json`，路径直接显示给用户。
     */
    fun exportForAssistant(context: Context): File? = runCatching {
        val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "导出").apply { mkdirs() }
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date())
        val target = File(dir, "白名单导出_$stamp.json")
        val root = JSONObject().apply {
            put("format", "mu-whitelist-v1")
            put("note", "人脸 512 维 / 声纹 192 维，均已 L2 归一化；assistant 可直接读取，或按其 registry 逐条 register")
            put("exportedAt", System.currentTimeMillis())
            put("faces", dump(context, Kind.FACE))
            put("voices", dump(context, Kind.VOICE))
        }
        target.writeText(root.toString(2))
        target
    }.onFailure { Log.w(TAG, "导出白名单失败", it) }.getOrNull()

    private fun dump(context: Context, kind: Kind): JSONArray {
        val result = JSONArray()
        val target = file(context, kind)
        if (!target.exists()) return result
        val array = JSONArray(target.readText())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            result.put(
                JSONObject().apply {
                    put("name", item.optString("name"))
                    put("gender", "?")
                    put("age", 0)
                    put("dim", item.optJSONArray("embedding")?.length() ?: 0)
                    put("embedding", item.optJSONArray("embedding") ?: JSONArray())
                }
            )
        }
        return result
    }
}
