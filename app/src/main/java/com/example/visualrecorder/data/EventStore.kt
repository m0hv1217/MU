package com.example.visualrecorder.data

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class EventRecord(
    val id: String,
    val fileName: String,
    val uri: String,
    val createdAtMs: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val trigger: String,
    val hadPreroll: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    /** 成品是否已经过录制后压缩。 */
    val compressed: Boolean = false,
    /** 压缩是否失败；失败时原片仍保留。 */
    val compressFailed: Boolean = false,
    /** 用户选择的压缩目标尺寸（仅需压缩档记录，旧索引为 null）。 */
    val targetWidth: Int? = null,
    val targetHeight: Int? = null,
    /** 录制时的 AI 分析结论（例如「有活动 62%」）；没有分析器时为 null。 */
    val aiLabel: String? = null,
    /** 录制这一刻检测到的人数；null=当时没有检测能力（没装模型或没跑）。 */
    val personCount: Int? = null,
    /** 录制这一刻检测到的人脸数量；null=当时没有检测能力。 */
    val faceCount: Int? = null,
    /** 认出来是谁（白名单里的名字）；没白名单时为 null；"陌生人"表示有脸但不在白名单。 */
    val faceName: String? = null,
    /** 人脸识别相似度（0~1）；没人脸或没匹配上时为 null。 */
    val faceScore: Double? = null,
    /** 声纹认出来是谁；null=没算声纹；"陌生人"=算了但不在白名单。 */
    val speakerName: String? = null
)

/** events.json 持久化。解析失败时把坏文件改名成 .bad 并从空列表开始，绝不静默丢数据。 */
class EventStore(private val context: Context) {

    private val mutex = Mutex()
    private val file = File(context.filesDir, "events.json")

    suspend fun load(): List<EventRecord> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (!file.exists()) return@withLock emptyList()
            try {
                val text = file.readText()
                if (text.isBlank()) return@withLock emptyList()
                parse(text).sortedByDescending { it.createdAtMs }
            } catch (t: Throwable) {
                Log.w(TAG, "events.json 解析失败，备份为 .bad", t)
                val bad = File(file.parentFile, "events.json.bad")
                runCatching { if (bad.exists()) bad.delete(); file.renameTo(bad) }
                emptyList()
            }
        }
    }

    suspend fun add(record: EventRecord): List<EventRecord> = mutate { list ->
        val next = ArrayList(list)
        next.add(0, record)
        next
    }

    /** 手机 B 接收视频后写入的事件，触发原因统一标记为「来自其它设备」。 */
    suspend fun addFromRemote(record: EventRecord): List<EventRecord> =
        add(record.copy(trigger = TRIGGER_REMOTE))

    suspend fun remove(id: String): List<EventRecord> = mutate { list ->
        list.filterNot { it.id == id }
    }

    /** 按 id 替换一条事件；记录已不存在时返回 false，避免压缩任务把已删事件写回来。 */
    suspend fun update(record: EventRecord): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = readInternal()
            if (current.none { it.id == record.id }) return@withLock false
            val next = current.map { if (it.id == record.id) record else it }
                .sortedByDescending { it.createdAtMs }
            writeInternal(next)
            true
        }
    }

    /** 批量删除索引项，供存储上限清理一次落盘，避免逐条重写 events.json。 */
    suspend fun removeMany(ids: Set<String>): List<EventRecord> {
        if (ids.isEmpty()) return load()
        return mutate { list -> list.filterNot { it.id in ids } }
    }

    private suspend fun mutate(block: (List<EventRecord>) -> List<EventRecord>): List<EventRecord> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val current = readInternal()
                val next = block(current)
                writeInternal(next)
                next
            }
        }

    private fun readInternal(): List<EventRecord> {
        if (!file.exists()) return emptyList()
        return try {
            parse(file.readText()).sortedByDescending { it.createdAtMs }
        } catch (t: Throwable) {
            Log.w(TAG, "events.json 读取失败", t)
            emptyList()
        }
    }

    private fun parse(text: String): List<EventRecord> {
        if (text.isBlank()) return emptyList()
        val array = JSONArray(text)
        return (0 until array.length()).map { i ->
            val o = array.getJSONObject(i)
            EventRecord(
                id = o.optString("id"),
                fileName = o.optString("fileName"),
                uri = o.optString("uri"),
                createdAtMs = o.optLong("createdAtMs"),
                durationMs = o.optLong("durationMs"),
                sizeBytes = o.optLong("sizeBytes"),
                trigger = o.optString("trigger", "unknown"),
                hadPreroll = o.optBoolean("hadPreroll", false),
                videoWidth = o.optInt("videoWidth", 0),
                videoHeight = o.optInt("videoHeight", 0),
                compressed = o.optBoolean("compressed", false),
                compressFailed = o.optBoolean("compressFailed", false),
                targetWidth = if (o.has("targetWidth") && !o.isNull("targetWidth")) {
                    o.optInt("targetWidth")
                } else {
                    null
                },
                targetHeight = if (o.has("targetHeight") && !o.isNull("targetHeight")) {
                    o.optInt("targetHeight")
                } else {
                    null
                },
                aiLabel = if (o.has("aiLabel") && !o.isNull("aiLabel")) o.optString("aiLabel") else null,
                personCount = if (o.has("personCount") && !o.isNull("personCount")) o.optInt("personCount") else null,
                faceCount = if (o.has("faceCount") && !o.isNull("faceCount")) o.optInt("faceCount") else null,
                faceName = if (o.has("faceName") && !o.isNull("faceName")) o.optString("faceName") else null,
                faceScore = if (o.has("faceScore") && !o.isNull("faceScore")) o.optDouble("faceScore") else null,
                speakerName = if (o.has("speakerName") && !o.isNull("speakerName")) o.optString("speakerName") else null
            )
        }
    }

    private fun writeInternal(list: List<EventRecord>) {
        val array = JSONArray()
        list.forEach { r ->
            array.put(
                JSONObject().apply {
                    put("id", r.id)
                    put("fileName", r.fileName)
                    put("uri", r.uri)
                    put("createdAtMs", r.createdAtMs)
                    put("durationMs", r.durationMs)
                    put("sizeBytes", r.sizeBytes)
                    put("trigger", r.trigger)
                    put("hadPreroll", r.hadPreroll)
                    put("videoWidth", r.videoWidth)
                    put("videoHeight", r.videoHeight)
                    put("compressed", r.compressed)
                    put("compressFailed", r.compressFailed)
                    r.targetWidth?.let { put("targetWidth", it) }
                    r.targetHeight?.let { put("targetHeight", it) }
                    r.aiLabel?.let { put("aiLabel", it) }
                    r.personCount?.let { put("personCount", it) }
                    r.faceCount?.let { put("faceCount", it) }
                    r.faceName?.let { put("faceName", it) }
                    r.faceScore?.let { put("faceScore", it) }
                    r.speakerName?.let { put("speakerName", it) }
                }
            )
        }
        val tmp = File(file.parentFile, "events.json.tmp")
        tmp.writeText(array.toString())
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "无法删除旧的 events.json")
        }
        if (!tmp.renameTo(file)) {
            file.writeText(array.toString())
            tmp.delete()
        }
    }

    companion object {
        private const val TAG = "EventStore"
        const val TRIGGER_REMOTE = "来自其它设备"
    }
}
