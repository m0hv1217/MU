package com.example.visualrecorder.hive.core

class HiveException(
    val code: String,
    message: String,
    val retryable: Boolean = false,
    val status: Int = HiveProtocol.ERROR_STATUS[code] ?: 400,
    cause: Throwable? = null
) : Exception(message, cause)

/** 跨端协议常量、信封、错误码、会话与重连规则（纯 JVM，时钟可注入）。 */
object HiveProtocol {
    const val PROTO = HiveCrypto.PROTO

    const val PATH_WHOAMI = "/hive/v0/whoami"
    const val PATH_PING = "/hive/v0/ping"
    const val PATH_CAPS = "/hive/v0/caps"
    const val PATH_TABLE = "/hive/v0/table"
    const val PATH_TABLE_SYNC = "/hive/v0/table/sync"
    const val PATH_BYE = "/hive/v0/bye"
    const val PATH_REVOKE = "/hive/v0/revoke"
    const val PATH_OPS = "/hive/v0/ops"
    const val PATH_KEY_ROTATE = "/hive/v0/key/rotate"
    const val PATH_PAIR_BEGIN = "/hive/v0/pair/begin"
    const val PATH_PAIR_ACCEPT = "/hive/v0/pair/accept"
    const val PATH_PAIR_CANCEL = "/hive/v0/pair/cancel"

    const val NORMAL_TIMEOUT_MS = 5_000L
    const val TABLE_SYNC_TIMEOUT_MS = 10_000L
    const val PAIR_BEGIN_ACCEPT_TIMEOUT_MS = 10_000L
    const val PAIR_CANCEL_TIMEOUT_MS = 5_000L

    const val IDLE_SESSION_MS = 600_000L
    const val MAX_SESSION_MS = 14_400_000L
    const val HEARTBEAT_INTERVAL_MS = 30_000L
    const val LINK_SUSPECT_MS = 90_000L
    const val LINK_DOWN_MS = 180_000L
    const val BYE_BACKOFF_MS = 2_000L
    const val MAX_BACKOFF_MS = 30_000L

    val ERROR_STATUS = mapOf(
        "bad_request" to 400,
        "unauthorized" to 401,
        "forbidden" to 403,
        "not_found" to 404,
        "conflict" to 409,
        "expired" to 410,
        "rate_limited" to 429,
        "internal" to 500,
        "unavailable" to 503
    )

    fun envelope(
        body: Any?,
        messageId: String = HiveCrypto.generateUuid4Lower(),
        createdAt: Long = System.currentTimeMillis()
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "proto" to PROTO,
        "message_id" to messageId,
        "created_at" to createdAt,
        "body" to body
    )

    fun errorEnvelope(
        code: String,
        message: String,
        retryable: Boolean = false,
        messageId: String? = null
    ): LinkedHashMap<String, Any?> = linkedMapOf(
        "proto" to PROTO,
        "message_id" to (messageId ?: HiveCrypto.generateUuid4Lower()),
        "created_at" to System.currentTimeMillis(),
        "error" to linkedMapOf<String, Any?>(
            "code" to code,
            "message" to message,
            "retryable" to retryable
        )
    )

    data class Unwrapped(val body: LinkedHashMap<String, Any?>, val messageId: String?)

    /** 兼容轻信封与裸 body；响应必须使用信封。 */
    fun unwrapEnvelope(payload: Any?): Unwrapped {
        val map = HiveJson.asMap(payload) ?: throw HiveException("bad_request", "JSON body 必须是对象")
        if (map.containsKey("body") && (map.containsKey("proto") || map.containsKey("message_id"))) {
            val proto = map["proto"]
            if (proto != null && proto != PROTO) throw HiveException("bad_request", "不支持的协议版本")
            val bodyMap = HiveJson.asMap(map["body"])
                ?: throw HiveException("bad_request", "信封 body 必须是对象")
            val out = LinkedHashMap<String, Any?>()
            out.putAll(bodyMap)
            val mid = map["message_id"] as? String
            return Unwrapped(out, mid)
        }
        val out = LinkedHashMap<String, Any?>()
        out.putAll(map)
        return Unwrapped(out, null)
    }

    fun parseBodyBytes(raw: ByteArray): LinkedHashMap<String, Any?> {
        if (raw.isEmpty()) return LinkedHashMap()
        val text = raw.toString(Charsets.UTF_8)
        val parsed = try {
            HiveJson.parse(text)
        } catch (e: Exception) {
            throw HiveException("bad_request", "请求体不是合法 UTF-8 JSON", cause = e)
        }
        return unwrapEnvelope(parsed).body
    }

    fun pathOnly(target: String): String {
        val q = target.indexOf('?')
        return if (q >= 0) target.substring(0, q) else target
    }

    /** 主端口保留路径：先鉴权，再返回 404（/hive/v0/ops 自 v2.7 起由 HiveEngine 实现，不再保留）。 */
    fun isReservedMainPath(path: String): Boolean =
        path == PATH_KEY_ROTATE || path.startsWith("/hive/v0/pair")

    fun isPairPath(path: String): Boolean =
        path == PATH_PAIR_BEGIN || path == PATH_PAIR_ACCEPT || path == PATH_PAIR_CANCEL

    fun statusText(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        409 -> "Conflict"
        410 -> "Gone"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "OK"
    }
}

enum class HiveSessionDecision { OK, IDLE_CLOSE, MAX_AGE_UNAUTHORIZED }

/**
 * 单条 TLS 连接的会话规则（注入时钟，便于纯 JVM 单测）：
 * - 空闲 10 分钟无请求 → 关连接；
 * - 连接最长 4 小时 → 下一请求返回 401 unauthorized 后关连接。
 */
class HiveSessionPolicy(
    val connectedAtMs: Long,
    var lastRequestAtMs: Long = connectedAtMs,
    var requestCount: Int = 0
) {
    fun onIncoming(now: Long): HiveSessionDecision {
        if (now - connectedAtMs > HiveProtocol.MAX_SESSION_MS) return HiveSessionDecision.MAX_AGE_UNAUTHORIZED
        if (now - lastRequestAtMs > HiveProtocol.IDLE_SESSION_MS) return HiveSessionDecision.IDLE_CLOSE
        lastRequestAtMs = now
        requestCount++
        return HiveSessionDecision.OK
    }

    fun idleDeadlineMs(): Long = lastRequestAtMs + HiveProtocol.IDLE_SESSION_MS
    fun maxAgeDeadlineMs(): Long = connectedAtMs + HiveProtocol.MAX_SESSION_MS
    fun shouldCloseIdle(now: Long): Boolean = now - lastRequestAtMs > HiveProtocol.IDLE_SESSION_MS
    fun needsReconnectMaxAge(now: Long): Boolean = now - connectedAtMs > HiveProtocol.MAX_SESSION_MS
}

/** 断线重连退避：1→2→4→8→16→30 秒封顶；bye 后先等 2 秒。 */
class HiveBackoffPolicy(private val maxMs: Long = HiveProtocol.MAX_BACKOFF_MS) {
    var currentDelayMs: Long = 1_000L
        private set

    fun onSuccess() {
        currentDelayMs = 1_000L
    }

    fun onFailure(): Long {
        val delay = currentDelayMs.coerceAtMost(maxMs)
        currentDelayMs = (currentDelayMs * 2).coerceAtMost(maxMs)
        return delay
    }

    fun onBye(): Long {
        currentDelayMs = HiveProtocol.BYE_BACKOFF_MS
        return HiveProtocol.BYE_BACKOFF_MS
    }

    fun reset() {
        currentDelayMs = 1_000L
    }
}

/** 链路状态纯计算：<90s up，>=90s suspect，>=180s down；relayed 一律 unknown。 */
fun computeLinkStatus(isDirect: Boolean, linkDown: Boolean, lastAuthMs: Long?, now: Long): String {
    if (!isDirect) return "unknown"
    if (linkDown) return "down"
    if (lastAuthMs == null) return "unknown"
    val age = now - lastAuthMs
    return when {
        age >= HiveProtocol.LINK_DOWN_MS -> "down"
        age >= HiveProtocol.LINK_SUSPECT_MS -> "suspect"
        else -> "up"
    }
}