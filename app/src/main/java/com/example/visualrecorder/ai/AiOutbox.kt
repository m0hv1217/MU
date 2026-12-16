package com.example.visualrecorder.ai

import android.util.Log
import com.example.visualrecorder.data.EventRecord
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 识别结果"发件箱"：手机每录完一条（录像/录音/合并），就把这一条的识别结论
 * 追加到这里，电脑或 assistant 通过 `/api/v1/ai/recent?since=N` 增量取走。
 *
 * 为什么用"发件箱 + 游标"而不是主动 POST：电脑可能没开着，失败重试会把手机搞复杂；
 * 让电脑按自己的节奏来取（带 since 游标就不会重复），断线也不丢——文件里还留着最近 200 条。
 */
object AiOutbox {

    private const val TAG = "AiOutbox"
    private const val MAX_KEEP = 200

    private var file: File? = null
    private val items = ArrayList<Pair<Long, JSONObject>>()
    private var nextSeq = 1L

    /** 应用启动时接上落盘文件，并把历史读回来（重启后序号仍连续）。 */
    fun attach(target: File) {
        synchronized(this) {
            file = target
            items.clear()
            nextSeq = 1L
            if (!target.exists()) return
            runCatching {
                target.forEachLine { line ->
                    if (line.isBlank()) return@forEachLine
                    val obj = JSONObject(line)
                    val seq = obj.optLong("seq", 0L)
                    if (seq >= nextSeq) nextSeq = seq + 1
                    items.add(seq to obj)
                }
            }.onFailure { Log.w(TAG, "读取发件箱失败", it) }
            trimLocked()
        }
    }

    /** 把一条记录里的识别结论写进发件箱。模型都没结果时也记一条（便于电脑统计）。 */
    fun append(record: EventRecord) {
        synchronized(this) {
            val obj = JSONObject().apply {
                put("seq", nextSeq)
                put("time", System.currentTimeMillis())
                put("kind", if (record.videoWidth == 0) "audio" else "video")
                put("fileName", record.fileName)
                put("durationMs", record.durationMs)
                record.aiLabel?.let { put("aiLabel", it) }
                record.personCount?.let { put("personCount", it) }
                record.faceCount?.let { put("faceCount", it) }
                record.faceName?.let { put("faceName", it) }
                record.faceScore?.let { put("faceScore", it) }
                record.speakerName?.let { put("speakerName", it) }
            }
            items.add(nextSeq to obj)
            nextSeq += 1
            trimLocked()
            persistLocked()
            // 顺手推一份给电脑（失败无所谓，电脑可以按游标补拉）
            ResultPusher.push(obj.toString())
        }
    }

    /** 取序号大于 since 的条目，返回 (最新序号, JSON 数组)。 */
    fun recent(since: Long): Pair<Long, JSONArray> = synchronized(this) {
        val array = JSONArray()
        for ((seq, obj) in items) {
            if (seq > since) array.put(obj)
        }
        val latest = items.lastOrNull()?.first ?: since
        latest to array
    }

    fun count(): Int = synchronized(this) { items.size }

    private fun trimLocked() {
        while (items.size > MAX_KEEP) items.removeAt(0)
    }

    private fun persistLocked() {
        val target = file ?: return
        runCatching {
            val tmp = File(target.parentFile, target.name + ".tmp")
            tmp.bufferedWriter().use { writer ->
                for ((_, obj) in items) {
                    writer.write(obj.toString())
                    writer.write("\n")
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }.onFailure { Log.w(TAG, "写入发件箱失败", it) }
    }
}
