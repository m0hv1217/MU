package com.example.visualrecorder.data

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 把活动标记存到 filesDir/activity.json，跨重启保留（最多 50 条）。 */
class ActivityStore(context: Context) {

    private val file = File(context.filesDir, "activity.json")

    fun load(): List<ActivityMarker> {
        if (!file.exists()) return emptyList()
        return try {
            val text = file.readText()
            if (text.isBlank()) return emptyList()
            val array = JSONArray(text)
            (0 until array.length()).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                ActivityMarker(
                    timeMs = o.optLong("timeMs"),
                    label = o.optString("label"),
                    score = o.optDouble("score", 0.0).toFloat()
                )
            }.filter { it.timeMs > 0L }
        } catch (t: Throwable) {
            Log.w(TAG, "activity.json 读取失败，按空处理", t)
            emptyList()
        }
    }

    fun save(items: List<ActivityMarker>) {
        runCatching {
            val array = JSONArray()
            items.forEach { m ->
                array.put(
                    JSONObject().apply {
                        put("timeMs", m.timeMs)
                        put("label", m.label)
                        put("score", m.score.toDouble())
                    }
                )
            }
            val tmp = File(file.parentFile, "activity.json.tmp")
            tmp.writeText(array.toString())
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) {
                file.writeText(array.toString())
                tmp.delete()
            }
        }.onFailure { Log.w(TAG, "activity.json 写入失败", it) }
    }

    companion object {
        private const val TAG = "ActivityStore"
    }
}
