package com.example.visualrecorder.hive.core

import java.util.ArrayDeque
import java.util.LinkedHashMap

/**
 * `/hive/v0/ops` 协议常量（纯 JVM，不依赖 android / org.json）。
 *
 * - 支持的操作（6 个）：`events.list`、`events.thumb`、`events.file`（事件原文件分块下载）、
 *   `mic.chunk`（v2.13 听手机麦克风，16 kHz 单声道 s16le PCM）、`camera.snapshot`（v2.13 看手机摄像头 JPEG）、
 *   `screen.show`（v2.14 在手机前台「提示屏」页面大字显示一句话）。
 * - 限速：按 peer、按 op 分开计数，滑动窗口 60 秒；list 30 次、thumb 300 次、file 120 次、mic 600 次、camera 600 次、screen.show 30 次（互不影响）。
 * - 审计：除 v2.13 两个媒体 op 外，每次调用（含 400/403/404/429/500）产出 `event:"ops"` 一条；v2.13 两个媒体 op 成功 60 秒 1 条、
 *   失败按 (peer, op, code) 10 秒 1 条（内存计时，避免每请求 fsync）；events.file 成功时 count=返回字节数；screen.show 逐次一条、不进媒体节流。
 */
object HiveOpsProtocol {
    const val PATH_OPS = HiveProtocol.PATH_OPS

    const val OP_EVENTS_LIST = "events.list"
    const val OP_EVENTS_THUMB = "events.thumb"
    /** 原文件分块下载；需 allowed_ops 含 events.file。 */
    const val OP_EVENTS_FILE = "events.file"
    /** v2.13 无线媒体：取 ms 毫秒 16 kHz 单声道 s16le PCM；需 allowed_ops 含 mic.chunk。 */
    const val OP_MIC_CHUNK = "mic.chunk"
    /** v2.13 无线媒体：取一张 JPEG（与 USB 外接同一拍照路径）；需 allowed_ops 含 camera.snapshot。 */
    const val OP_CAMERA_SNAPSHOT = "camera.snapshot"
    /** v2.14 屏幕提示：仅在手机前台打开「提示屏」页面时显示一句话；需 allowed_ops 含 screen.show。 */
    const val OP_SCREEN_SHOW = "screen.show"

    val SUPPORTED_OPS: List<String> = listOf(
        OP_EVENTS_LIST, OP_EVENTS_THUMB, OP_EVENTS_FILE, OP_MIC_CHUNK, OP_CAMERA_SNAPSHOT, OP_SCREEN_SHOW
    )
    val SUPPORTED_OPS_SET: Set<String> = SUPPORTED_OPS.toSet()

    const val AUDIT_EVENT = "ops"

    const val DEFAULT_LIMIT = 20
    const val MIN_LIMIT = 1
    const val MAX_LIMIT = 50

    const val LIST_RATE_LIMIT = 30
    const val THUMB_RATE_LIMIT = 300
    const val FILE_RATE_LIMIT = 120
    const val MIC_RATE_LIMIT = 600
    const val CAMERA_RATE_LIMIT = 600
    const val SCREEN_RATE_LIMIT = 30
    const val RATE_WINDOW_MS = 60_000L

    const val THUMB_CONTENT_TYPE = "image/jpeg"

    // v2.13 媒体 op（mic.chunk / camera.snapshot）
    const val MIC_MS_DEFAULT = 400
    const val MIC_MS_MIN = 100
    const val MIC_MS_MAX = 1000
    const val MIC_CONTENT_TYPE = "application/octet-stream"
    const val MIC_AUDIO_HEADER_NAME = "X-Audio-Format"
    const val MIC_AUDIO_HEADER_VALUE = "pcm-s16le-16000-mono"
    const val CAMERA_CONTENT_TYPE = "image/jpeg"
    const val MEDIA_AUDIT_OK_INTERVAL_MS = 60_000L
    const val MEDIA_AUDIT_FAIL_INTERVAL_MS = 10_000L

    // v2.14 屏幕提示 op（screen.show）
    const val SCREEN_TEXT_MAX_CHARS = 200
    const val SCREEN_DURATION_DEFAULT_MS = 30_000L
    const val SCREEN_DURATION_MIN_MS = 1_000L
    const val SCREEN_DURATION_MAX_MS = 600_000L

    const val FILE_MAX_BYTES: Long = 209_715_200L
    const val FILE_CHUNK_MAX: Int = 4_194_304
    const val FILE_CHUNK_DEFAULT: Int = 4_194_304
    const val FILE_CONTENT_TYPE_VIDEO = "video/mp4"
    const val FILE_CONTENT_TYPE_AUDIO = "audio/mp4"
}

/**
 * 事件清单视图（R2 由 EventRecord 映射）。
 * kind 规则写死：`videoWidth > 0 && videoHeight > 0` → `"video"`，否则 `"audio"`（photo 预留给未来）。
 * `hasThumb = (kind == "video")`。
 */
data class EventView(
    val id: String,
    val createdAtMs: Long,
    val durationMs: Long = 0L,
    val sizeBytes: Long = 0L,
    val trigger: String = "",
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val faceCount: Int? = null,
    val faceName: String? = null,
    val speakerName: String? = null,
    val personCount: Int? = null,
    val aiLabel: String? = null
) {
    val kind: String get() = if (videoWidth > 0 && videoHeight > 0) "video" else "audio"
    val hasThumb: Boolean get() = kind == "video"
}

/** events.file 元信息：文件大小（字节）与 Content-Type。 */
data class FileInfo(
    val size: Long,
    val contentType: String
)

/**
 * ops 结果。
 * - [Json]：成功 JSON；`envelopeBody()` 即 AC-X4 的轻信封 body `{ok:true, op, result}`；
 * - [Binary]：`events.thumb` / `events.file` 成功，200 + Content-Type + 原始字节（无信封）；
 *   `events.file` 额外带响应头 `X-File-Size / X-Offset / X-Length`（见 [Binary.headers]）；
 * - [Error]：错误码字面量与 [HiveProtocol.ERROR_STATUS] 对齐（bad_request/forbidden/not_found/rate_limited/internal），
 *   R2 用 [toException] 抛给 HiveMainServer，由现有 errorEnvelope 包成 JSON 信封。
 */
sealed class OpsReply {
    data class Json(val op: String, val result: LinkedHashMap<String, Any?>) : OpsReply() {
        fun envelopeBody(): LinkedHashMap<String, Any?> = linkedMapOf(
            "ok" to true,
            "op" to op,
            "result" to result
        )
    }

    class Binary(
        val bytes: ByteArray,
        val contentType: String = HiveOpsProtocol.THUMB_CONTENT_TYPE,
        val headers: Map<String, String> = emptyMap()
    ) : OpsReply()

    data class Error(
        val code: String,
        val message: String,
        val retryable: Boolean = false
    ) : OpsReply() {
        val status: Int get() = HiveProtocol.ERROR_STATUS[code] ?: 400
        fun toException(): HiveException = HiveException(code, message, retryable, status)
    }
}

/**
 * 手机端只读 ops 核心逻辑（纯 JVM，可注入时钟/信任/事件/缩略图/审计）。
 *
 * 调用顺序：未知 op(400) → args 对象校验(400，handleRequest) → 未授权(403) → 限速(429) → 参数校验(400)
 * → 查询/读取(404/400/500/200)。
 * - `mic.chunk`（v2.13）：args.ms 只收整数（缺省 400；bool/浮点/字符串/null/越界均 400），100..1000；
 *   调注入的 media provider，成功 200 二进制 application/octet-stream + `X-Audio-Format: pcm-s16le-16000-mono`，
 *   恰好 32×ms 字节；失败 503 unavailable（中文原因，retryable=true），成功 count=字节数。
 * - `camera.snapshot`（v2.13）：args 忽略；调 media provider，成功 200 image/jpeg 原始 JPEG；
 *   失败 503 unavailable（中文原因，retryable=true），成功 count=字节数。
 * - `screen.show`（v2.14）：args.text 去首尾空白后按 Unicode 码点 1..200；args.duration_ms 整数 1000..600000（缺省 30000）；
 *   调注入的 screen provider，成功 200 轻信封 `{shown:true,duration_ms:N}`；未开页面 503 unavailable（retryable=true）、
 *   未注入 provider 503「手机端不支持（请升级 MU）」（retryable=false）、provider 异常 503「显示提示失败」（retryable=true）；
 *   未授权 403；限速 30 次/60s；参数错 400；审计逐次一条（不进 v2.13 媒体节流）。
 * - `events.list`：args.limit 只收整数且 1..50（缺省 20），args.before_ms 只收整数（strict <），
 *   未知 args 忽略；结果按 createdAtMs 倒序、截断 limit，不含 uri/fileName/路径。
 * - `events.thumb`：args.id 必须非空字符串；thumb(id) 返回 null → 404「无缩略图」；否则二进制 JPEG。
 * - `events.file`：args.id 非空字符串；offset 非负整数（缺省 0）；length 整数 1..4194304（缺省 4194304）；
 *   未知 args 忽略；fileInfo(id) 为 null → 404「无对应事件文件」；size>200MB → 400「文件超过 200 MB 上限」；
 *   offset>=size → 400「offset 超出文件大小」；fileRead 返回 null/空 → 500「读取文件失败」；
 *   成功返回 Binary(bytes, contentType, headers=X-File-Size/X-Offset/X-Length)。
 * - 限速：滑动窗口 60s；list 30 次、thumb 300 次、file 120 次、mic 600 次、camera 600 次、screen.show 30 次，每 peer、每 op 分开计数；429 不计入窗口。
 * - 审计：events.* 与 screen.show 每次调用一条 map（event/peer_node_id/op/ok/error?/count?），events.file 成功时 count=返回字节数；
 *   v2.13 两个媒体 op 成功 60 秒 1 条、失败按 (peer, op, code) 10 秒 1 条（内存 map 计时）；screen.show 逐次一条；回调抛错不影响响应。
 */
class HiveOps(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val trustOps: (peerId: String) -> List<String> = { emptyList() },
    private val events: () -> List<EventView> = { emptyList() },
    private val thumb: (id: String) -> ByteArray? = { null },
    private val audit: (Map<String, Any?>) -> Unit = {},
    private val fileInfo: (id: String) -> FileInfo? = { null },
    private val fileRead: (id: String, offset: Long, length: Int) -> ByteArray? = { _, _, _ -> null },
    private val media: HiveMediaProvider? = null,
    private val screen: HiveScreenProvider? = null
) {
    private val rateLock = Any()
    private val windows = HashMap<String, ArrayDeque<Long>>()
    private val auditLock = Any()
    private val auditThrottle = HashMap<String, Long>()

    /**
     * 从已解包的请求 body map 处理：`{op, args}`。
     * op 必须是非空字符串；args 必须存在且为对象（`{}` 合法；缺 args/类型不对 → 400 bad_request）。
     */
    fun handleRequest(peerNodeId: String, body: Map<String, Any?>): OpsReply {
        val opRaw = body["op"]
        val op = opRaw as? String
        if (op == null || op.isEmpty()) {
            return fail(peerNodeId, if (opRaw is String) opRaw else "", "bad_request", "op 必须是非空字符串")
        }
        if (op !in HiveOpsProtocol.SUPPORTED_OPS_SET) {
            return fail(peerNodeId, op, "bad_request", "未知操作：$op")
        }
        if (!body.containsKey("args")) {
            return fail(peerNodeId, op, "bad_request", "缺少 args 对象")
        }
        val args = HiveJson.asMap(body["args"])
            ?: return fail(peerNodeId, op, "bad_request", "args 必须是对象")
        return handle(peerNodeId, op, args)
    }

    /**
     * 原始请求体入口：用 [HiveProtocol.parseBodyBytes] 解包（兼容轻信封与裸 JSON），
     * 解析失败也会产出一条 bad_request 审计，R2 可直接把 req.body 交进来。
     */
    fun handleBytes(peerNodeId: String, raw: ByteArray): OpsReply {
        val body = try {
            HiveProtocol.parseBodyBytes(raw)
        } catch (e: HiveException) {
            return fail(peerNodeId, "", e.code, e.message ?: "请求体不合法")
        }
        return handleRequest(peerNodeId, body)
    }

    /** AC-X4 核心入口：按 op 校验授权、限速、参数与数据。 */
    fun handle(peerNodeId: String, reqOp: String, args: Map<String, Any?>): OpsReply {
        if (reqOp !in HiveOpsProtocol.SUPPORTED_OPS_SET) {
            return fail(peerNodeId, reqOp, "bad_request", "未知操作：$reqOp")
        }
        val allowed = try {
            trustOps(peerNodeId)
        } catch (_: Throwable) {
            emptyList()
        }
        if (reqOp !in allowed) {
            return fail(peerNodeId, reqOp, "forbidden", "缺少授权：$reqOp")
        }
        val limit = when (reqOp) {
            HiveOpsProtocol.OP_EVENTS_LIST -> HiveOpsProtocol.LIST_RATE_LIMIT
            HiveOpsProtocol.OP_EVENTS_THUMB -> HiveOpsProtocol.THUMB_RATE_LIMIT
            HiveOpsProtocol.OP_EVENTS_FILE -> HiveOpsProtocol.FILE_RATE_LIMIT
            HiveOpsProtocol.OP_MIC_CHUNK -> HiveOpsProtocol.MIC_RATE_LIMIT
            HiveOpsProtocol.OP_CAMERA_SNAPSHOT -> HiveOpsProtocol.CAMERA_RATE_LIMIT
            HiveOpsProtocol.OP_SCREEN_SHOW -> HiveOpsProtocol.SCREEN_RATE_LIMIT
            else -> 0
        }
        if (!allowRate(peerNodeId, reqOp, limit)) {
            return fail(peerNodeId, reqOp, "rate_limited", "请求过于频繁，请稍后再试")
        }
        return when (reqOp) {
            HiveOpsProtocol.OP_EVENTS_LIST -> handleList(peerNodeId, args)
            HiveOpsProtocol.OP_EVENTS_THUMB -> handleThumb(peerNodeId, args)
            HiveOpsProtocol.OP_EVENTS_FILE -> handleFile(peerNodeId, args)
            HiveOpsProtocol.OP_MIC_CHUNK -> handleMicChunk(peerNodeId, args)
            HiveOpsProtocol.OP_CAMERA_SNAPSHOT -> handleCameraSnapshot(peerNodeId)
            HiveOpsProtocol.OP_SCREEN_SHOW -> handleScreenShow(peerNodeId, args)
            else -> fail(peerNodeId, reqOp, "bad_request", "未知操作：$reqOp")
        }
    }

    private fun handleList(peerNodeId: String, args: Map<String, Any?>): OpsReply {
        val limit = if (args.containsKey("limit")) {
            val v = HiveJson.asInt(args["limit"])
            if (v == null || v < HiveOpsProtocol.MIN_LIMIT || v > HiveOpsProtocol.MAX_LIMIT) {
                return fail(
                    peerNodeId,
                    HiveOpsProtocol.OP_EVENTS_LIST,
                    "bad_request",
                    "limit 必须是 1..50 的整数"
                )
            }
            v
        } else {
            HiveOpsProtocol.DEFAULT_LIMIT
        }
        val beforeMs = if (args.containsKey("before_ms")) {
            HiveJson.asLong(args["before_ms"])
                ?: return fail(
                    peerNodeId,
                    HiveOpsProtocol.OP_EVENTS_LIST,
                    "bad_request",
                    "before_ms 必须是整数"
                )
        } else {
            null
        }

        val raw = try {
            events()
        } catch (_: Throwable) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_LIST, "internal", "读取事件失败")
        }
        val filtered = raw.asSequence()
            .filter { beforeMs == null || it.createdAtMs < beforeMs }
            .sortedByDescending { it.createdAtMs }
            .take(limit)
            .map { toItem(it) }
            .toList()
        val items = ArrayList<Any?>(filtered.size)
        items.addAll(filtered)
        val result = LinkedHashMap<String, Any?>()
        result["items"] = items
        result["count"] = filtered.size

        logAudit(peerNodeId, HiveOpsProtocol.OP_EVENTS_LIST, ok = true, count = filtered.size)
        return OpsReply.Json(HiveOpsProtocol.OP_EVENTS_LIST, result)
    }

    private fun handleThumb(peerNodeId: String, args: Map<String, Any?>): OpsReply {
        val id = args["id"] as? String
        if (id == null || id.isEmpty()) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_THUMB, "bad_request", "id 必须是非空字符串")
        }
        val bytes = try {
            thumb(id)
        } catch (_: Throwable) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_THUMB, "internal", "读取缩略图失败")
        }
        if (bytes == null) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_THUMB, "not_found", "无缩略图")
        }
        logAudit(peerNodeId, HiveOpsProtocol.OP_EVENTS_THUMB, ok = true)
        return OpsReply.Binary(bytes, HiveOpsProtocol.THUMB_CONTENT_TYPE)
    }

    /**
     * events.file：参数校验 → fileInfo → 大小/offset 校验 → 分块读取 → 200 二进制 + X-* 响应头。
     * 每次调用（含 400/404/500）写一条审计；成功 count=返回字节数。
     */
    private fun handleFile(peerNodeId: String, args: Map<String, Any?>): OpsReply {
        val id = args["id"] as? String
        if (id == null || id.isEmpty()) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, "bad_request", "id 必须是非空字符串")
        }
        val offset = if (args.containsKey("offset")) {
            val v = HiveJson.asLong(args["offset"])
            if (v == null || v < 0L) {
                return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, "bad_request", "offset 必须是非负整数")
            }
            v
        } else {
            0L
        }
        val length = if (args.containsKey("length")) {
            val v = HiveJson.asInt(args["length"])
            if (v == null || v < 1 || v > HiveOpsProtocol.FILE_CHUNK_MAX) {
                return fail(
                    peerNodeId,
                    HiveOpsProtocol.OP_EVENTS_FILE,
                    "bad_request",
                    "length 必须是 1..4194304 的整数"
                )
            }
            v
        } else {
            HiveOpsProtocol.FILE_CHUNK_DEFAULT
        }
        val info = try {
            fileInfo(id)
        } catch (_: Throwable) {
            null
        } ?: return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, "not_found", "无对应事件文件")
        if (info.size > HiveOpsProtocol.FILE_MAX_BYTES) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, "bad_request", "文件超过 200 MB 上限")
        }
        if (offset >= info.size) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, "bad_request", "offset 超出文件大小")
        }
        val want = minOf(length.toLong(), info.size - offset).toInt()
        val bytes = try {
            fileRead(id, offset, want)
        } catch (_: Throwable) {
            null
        }
        if (bytes == null || bytes.isEmpty()) {
            return fail(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, "internal", "读取文件失败")
        }
        logAudit(peerNodeId, HiveOpsProtocol.OP_EVENTS_FILE, ok = true, count = bytes.size)
        val headers = linkedMapOf(
            "X-File-Size" to info.size.toString(),
            "X-Offset" to offset.toString(),
            "X-Length" to bytes.size.toString()
        )
        return OpsReply.Binary(bytes, info.contentType, headers)
    }

    /**
     * mic.chunk（v2.13）：args.ms 整数 100..1000（缺省 400）；成功返回恰好 32×ms 字节 PCM。
     * 失败（provider 缺省 / 返回 Fail / 抛异常 / 长度不符）→ 503 unavailable（中文原因）。
     */
    private fun handleMicChunk(peerNodeId: String, args: Map<String, Any?>): OpsReply {
        val ms = if (args.containsKey("ms")) {
            val v = HiveJson.asInt(args["ms"])
            if (v == null || v < HiveOpsProtocol.MIC_MS_MIN || v > HiveOpsProtocol.MIC_MS_MAX) {
                return fail(
                    peerNodeId,
                    HiveOpsProtocol.OP_MIC_CHUNK,
                    "bad_request",
                    "ms 必须是 100..1000 的整数"
                )
            }
            v
        } else {
            HiveOpsProtocol.MIC_MS_DEFAULT
        }
        val provider = media
            ?: return fail(
                peerNodeId,
                HiveOpsProtocol.OP_MIC_CHUNK,
                "unavailable",
                "手机端不支持（请升级 MU）"
            )
        val result = try {
            provider.micChunk(ms)
        } catch (_: Throwable) {
            HiveMediaResult.Fail("读取麦克风失败", retryable = true)
        }
        val bytes = when (result) {
            is HiveMediaResult.Bytes -> result.bytes
            is HiveMediaResult.Fail -> return fail(
                peerNodeId,
                HiveOpsProtocol.OP_MIC_CHUNK,
                "unavailable",
                result.message,
                retryable = result.retryable
            )
        }
        val expected = 2 * 16_000 * ms / 1000
        if (bytes.size != expected) {
            return fail(
                peerNodeId,
                HiveOpsProtocol.OP_MIC_CHUNK,
                "unavailable",
                "麦克风数据长度不对（应为 $expected 字节）",
                retryable = true
            )
        }
        logAudit(peerNodeId, HiveOpsProtocol.OP_MIC_CHUNK, ok = true, count = bytes.size)
        return OpsReply.Binary(
            bytes,
            HiveOpsProtocol.MIC_CONTENT_TYPE,
            linkedMapOf(HiveOpsProtocol.MIC_AUDIO_HEADER_NAME to HiveOpsProtocol.MIC_AUDIO_HEADER_VALUE)
        )
    }

    /** camera.snapshot（v2.13）：args 忽略；成功返回原始 JPEG。失败 → 503 unavailable（中文原因）。 */
    private fun handleCameraSnapshot(peerNodeId: String): OpsReply {
        val provider = media
            ?: return fail(
                peerNodeId,
                HiveOpsProtocol.OP_CAMERA_SNAPSHOT,
                "unavailable",
                "手机端不支持（请升级 MU）"
            )
        val result = try {
            provider.cameraJpeg()
        } catch (_: Throwable) {
            HiveMediaResult.Fail("相机打开失败", retryable = true)
        }
        val bytes = when (result) {
            is HiveMediaResult.Bytes -> result.bytes
            is HiveMediaResult.Fail -> return fail(
                peerNodeId,
                HiveOpsProtocol.OP_CAMERA_SNAPSHOT,
                "unavailable",
                result.message,
                retryable = result.retryable
            )
        }
        if (bytes.isEmpty()) {
            return fail(
                peerNodeId,
                HiveOpsProtocol.OP_CAMERA_SNAPSHOT,
                "unavailable",
                "无画面",
                retryable = true
            )
        }
        logAudit(peerNodeId, HiveOpsProtocol.OP_CAMERA_SNAPSHOT, ok = true, count = bytes.size)
        return OpsReply.Binary(bytes, HiveOpsProtocol.CAMERA_CONTENT_TYPE)
    }

    /**
     * screen.show（v2.14）：args.text 去首尾空白按 Unicode 码点 1..200；args.duration_ms 整数 1000..600000（缺省 30000）
     * （bool/浮点/字符串/null/越界均 400，未知 args 忽略）。调注入的 screen provider：
     * 未注入 → 503「手机端不支持（请升级 MU）」（retryable=false）；Shown → 200 轻信封 {shown:true,duration_ms:N}；
     * Fail → fail(code, message, retryable)。成功/失败均逐次审计（不进 v2.13 媒体节流）。
     */
    private fun handleScreenShow(peerNodeId: String, args: Map<String, Any?>): OpsReply {
        val text = (args["text"] as? String)?.trim()
        if (text == null || text.isEmpty() ||
            text.codePointCount(0, text.length) > HiveOpsProtocol.SCREEN_TEXT_MAX_CHARS) {
            return fail(
                peerNodeId,
                HiveOpsProtocol.OP_SCREEN_SHOW,
                "bad_request",
                "text 必须是 1..200 个字符的字符串（去掉首尾空白）"
            )
        }
        val durationMs = if (args.containsKey("duration_ms")) {
            val v = HiveJson.asLong(args["duration_ms"])
            if (v == null ||
                v < HiveOpsProtocol.SCREEN_DURATION_MIN_MS ||
                v > HiveOpsProtocol.SCREEN_DURATION_MAX_MS) {
                return fail(
                    peerNodeId,
                    HiveOpsProtocol.OP_SCREEN_SHOW,
                    "bad_request",
                    "duration_ms 必须是 1000..600000 的整数"
                )
            }
            v
        } else {
            HiveOpsProtocol.SCREEN_DURATION_DEFAULT_MS
        }
        val provider = screen
            ?: return fail(
                peerNodeId,
                HiveOpsProtocol.OP_SCREEN_SHOW,
                "unavailable",
                "手机端不支持（请升级 MU）"
            )
        val result = try {
            provider.show(text, durationMs)
        } catch (_: Throwable) {
            ScreenShowResult.Fail("unavailable", "显示提示失败", retryable = true)
        }
        return when (result) {
            is ScreenShowResult.Shown -> {
                logAudit(peerNodeId, HiveOpsProtocol.OP_SCREEN_SHOW, ok = true)
                OpsReply.Json(
                    HiveOpsProtocol.OP_SCREEN_SHOW,
                    linkedMapOf("shown" to true, "duration_ms" to result.durationMs)
                )
            }
            is ScreenShowResult.Fail -> fail(
                peerNodeId,
                HiveOpsProtocol.OP_SCREEN_SHOW,
                result.code,
                result.message,
                retryable = result.retryable
            )
        }
    }
    /** 清单条目字段：id, createdAtMs, kind, durationMs, sizeBytes, trigger, faceCount?, faceName?, speakerName?, personCount?, aiLabel?, hasThumb。不含路径。 */
    private fun toItem(ev: EventView): LinkedHashMap<String, Any?> = linkedMapOf(
        "id" to ev.id,
        "createdAtMs" to ev.createdAtMs,
        "kind" to ev.kind,
        "durationMs" to ev.durationMs,
        "sizeBytes" to ev.sizeBytes,
        "trigger" to ev.trigger,
        "faceCount" to ev.faceCount,
        "faceName" to ev.faceName,
        "speakerName" to ev.speakerName,
        "personCount" to ev.personCount,
        "aiLabel" to ev.aiLabel,
        "hasThumb" to ev.hasThumb
    )

    /** 滑动窗口限速：每个 (peer, op) 一个时间戳队列；[now-window, now) 之外的旧记录先清理。 */
    private fun allowRate(peerNodeId: String, op: String, limit: Int): Boolean {
        val now = clock()
        val key = peerNodeId + "\u0000" + op
        synchronized(rateLock) {
            val q = windows.getOrPut(key) { ArrayDeque() }
            while (q.isNotEmpty()) {
                val oldest = q.peekFirst() ?: break
                if (now - oldest < HiveOpsProtocol.RATE_WINDOW_MS) break
                q.removeFirst()
            }
            if (q.size >= limit) return false
            q.addLast(now)
            return true
        }
    }

    private fun logAudit(
        peerNodeId: String,
        op: String,
        ok: Boolean,
        error: String? = null,
        count: Int? = null
    ) {
        // v2.13 媒体 op 审计节流：成功每 (peer, op) 60s 1 条；失败每 (peer, op, code) 10s 1 条。
        // 其它 op 保持每次调用一条。
        if (op == HiveOpsProtocol.OP_MIC_CHUNK || op == HiveOpsProtocol.OP_CAMERA_SNAPSHOT) {
            val now = clock()
            val key = if (ok) {
                "$peerNodeId\u0000$op\u0000ok"
            } else {
                "$peerNodeId\u0000$op\u0000fail\u0000${error ?: ""}"
            }
            val interval = if (ok) {
                HiveOpsProtocol.MEDIA_AUDIT_OK_INTERVAL_MS
            } else {
                HiveOpsProtocol.MEDIA_AUDIT_FAIL_INTERVAL_MS
            }
            synchronized(auditLock) {
                val last = auditThrottle[key]
                if (last != null && now - last < interval) return
                auditThrottle[key] = now
            }
        }
        val fields = LinkedHashMap<String, Any?>()
        fields["event"] = HiveOpsProtocol.AUDIT_EVENT
        fields["peer_node_id"] = peerNodeId
        fields["op"] = op
        fields["ok"] = ok
        if (error != null) fields["error"] = error
        if (count != null) fields["count"] = count
        try {
            audit(fields)
        } catch (_: Throwable) {
            // 审计失败不影响 ops 响应
        }
    }

    private fun fail(
        peerNodeId: String,
        op: String,
        code: String,
        message: String,
        retryable: Boolean = false
    ): OpsReply.Error {
        logAudit(peerNodeId, op, ok = false, error = code)
        return OpsReply.Error(code, message, retryable)
    }
}