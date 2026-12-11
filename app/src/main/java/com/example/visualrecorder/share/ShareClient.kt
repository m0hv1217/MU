package com.example.visualrecorder.share

import android.content.Context
import android.net.Uri
import android.os.Build
import com.example.visualrecorder.data.EventRecord
import com.example.visualrecorder.data.EventStore
import com.example.visualrecorder.data.NodeIdentityStore
import com.example.visualrecorder.storage.StorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.UUID

data class RemoteEvent(
    val fileName: String,
    val createdAtMs: Long,
    val durationMs: Long,
    val sizeBytes: Long,
    val trigger: String
)

/** 把用户输入的地址规范成 http://host:port，省略端口时按共享默认端口 8899。 */
internal fun normalizeShareBaseUrl(input: String): Result<String> = runCatching {
    var raw = input.trim()
    if (raw.isEmpty()) throw IllegalArgumentException("请输入对端地址")
    if (!raw.contains("://")) raw = "http://$raw"
    val uri = try {
        URI(raw)
    } catch (t: Throwable) {
        throw IllegalArgumentException("地址格式不正确")
    }
    val scheme = uri.scheme?.lowercase()
    if (scheme != "http") throw IllegalArgumentException("目前只支持 http:// 局域网地址")
    if (!uri.userInfo.isNullOrBlank()) throw IllegalArgumentException("地址不能包含账号信息")
    val host = uri.host?.takeIf { it.isNotBlank() }
        ?: throw IllegalArgumentException("地址缺少主机名或 IP")
    if (uri.rawQuery != null || uri.rawFragment != null) {
        throw IllegalArgumentException("地址不能带查询参数或 # 片段")
    }
    val path = uri.path.orEmpty()
    if (path.isNotEmpty() && path != "/") throw IllegalArgumentException("地址只填写主机和端口即可")
    val port = if (uri.port == -1) DEFAULT_SHARE_PORT else uri.port
    if (port !in 1..65535) throw IllegalArgumentException("端口不正确")
    "http://$host:$port"
}

internal fun requirePairingCode(code: String): String {
    val clean = code.trim()
    require(clean.matches(Regex("^(?:\\d{4}|\\d{6})$"))) { "配对码应为 6 位数字（兼容旧版 4 位）" }
    return clean
}

private const val DEFAULT_SHARE_PORT = 8899
private const val CONNECT_TIMEOUT_MS = 15_000
private const val READ_TIMEOUT_MS = 60_000
private const val MAX_EVENTS_JSON_BYTES = 2 * 1024 * 1024
private const val MAX_PAIR_JSON_BYTES = 64 * 1024
private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
private const val DOWNLOAD_SPACE_RESERVE_BYTES = 64L * 1024 * 1024
private const val FORBIDDEN_MESSAGE =
    "对方未允许本机连接（可能白名单已满或已被移除）"

/**
 * 手机 B 的客户端：先通过 /api/v1/pair 配对拿 token，再读取手机 A 的事件列表，
 * 把视频下载到应用缓存，完整复制进本机 MediaStore，最后写入本机 events.json。
 * 对端若是旧版本、没有 v1 配对接口，则自动回退到 ?code= 的旧路径。
 */
class ShareClient(
    context: Context,
    private val storage: StorageManager,
    private val eventStore: EventStore
) {
    private val appContext = context.applicationContext
    private val identityStore = NodeIdentityStore(appContext)

    /** 显式配对；成功返回 32 位 token。 */
    suspend fun pair(
        address: String,
        pairingCode: String,
        selfId: String,
        selfName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val base = normalizeShareBaseUrl(address).getOrThrow()
            val code = requirePairingCode(pairingCode)
            val cleanId = requireSelfId(selfId)
            val cleanName = normalizeSelfName(selfName)
            when (val result = pairInternal(base, code, cleanId, cleanName)) {
                is PairAttempt.Paired -> result.token
                PairAttempt.LegacyUnsupported ->
                    throw IOException("对端是旧版本，不支持配对接口；可直接使用兼容模式读取列表")
            }
        }
    }

    suspend fun list(address: String, pairingCode: String): Result<List<RemoteEvent>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val identity = identityStore.getOrCreate(defaultSelfName())
                fetchEvents(address, pairingCode, identity.id, identity.name)
            }
        }

    suspend fun downloadAndImport(
        address: String,
        pairingCode: String,
        remote: RemoteEvent
    ): Result<EventRecord> = withContext(Dispatchers.IO) {
        runCatching {
            val identity = identityStore.getOrCreate(defaultSelfName())
            downloadAndImportInternal(
                address = address,
                pairingCode = pairingCode,
                selfId = identity.id,
                selfName = identity.name,
                remote = remote
            )
        }
    }

    private fun fetchEvents(
        address: String,
        pairingCode: String,
        selfId: String,
        selfName: String
    ): List<RemoteEvent> {
        val base = normalizeShareBaseUrl(address).getOrThrow()
        val code = requirePairingCode(pairingCode)
        return when (val pair = pairInternal(base, code, selfId, selfName)) {
            is PairAttempt.Paired -> {
                try {
                    fetchEventsWithToken(base, pair.token)
                } catch (_: LegacyFallbackException) {
                    fetchEventsLegacy(base, code)
                }
            }
            PairAttempt.LegacyUnsupported -> fetchEventsLegacy(base, code)
        }
    }

    private fun pairInternal(
        base: String,
        code: String,
        selfId: String,
        selfName: String
    ): PairAttempt {
        val body = JSONObject()
            .put("code", code)
            .put("deviceId", selfId)
            .put("deviceName", selfName)
            .toString()
            .toByteArray(StandardCharsets.UTF_8)
        val connection = (URL("$base/api/v1/pair").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            doOutput = true
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setFixedLengthStreamingMode(body.size)
        }
        try {
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            return when (status) {
                HttpURLConnection.HTTP_OK -> {
                    val json = connection.inputStream.use { readBoundedUtf8(it, MAX_PAIR_JSON_BYTES) }
                    val token = runCatching { JSONObject(json).optString("token") }.getOrDefault("").trim()
                    if (token.isEmpty()) throw IOException("对端配对响应里没有 token")
                    PairAttempt.Paired(token)
                }
                HttpURLConnection.HTTP_UNAUTHORIZED ->
                    throw IOException("配对码错误或缺失（401）")
                HttpURLConnection.HTTP_FORBIDDEN ->
                    throw IOException(FORBIDDEN_MESSAGE)
                HttpURLConnection.HTTP_NOT_FOUND,
                HttpURLConnection.HTTP_BAD_METHOD -> PairAttempt.LegacyUnsupported
                507 -> throw IOException("对方白名单已满（最多 16 台）")
                else -> throw IOException("配对失败：对端返回 HTTP $status${readSmallError(connection)}")
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchEventsWithToken(base: String, token: String): List<RemoteEvent> {
        val url = URL("$base/api/v1/events?token=${encodeUrl(token)}")
        val connection = openGet(url, "application/json")
        try {
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_UNAUTHORIZED) throw LegacyFallbackException()
            if (status == HttpURLConnection.HTTP_FORBIDDEN) throw IOException(FORBIDDEN_MESSAGE)
            if (status != HttpURLConnection.HTTP_OK) {
                throw IOException("读取失败：对端返回 HTTP $status${readSmallError(connection)}")
            }
            val json = connection.inputStream.use { readBoundedUtf8(it, MAX_EVENTS_JSON_BYTES) }
            return parseRemoteEvents(json)
        } finally {
            connection.disconnect()
        }
    }

    private fun fetchEventsLegacy(base: String, code: String): List<RemoteEvent> {
        val url = URL("$base/api/events?code=${encodeUrl(code)}")
        val connection = openGet(url, "application/json")
        try {
            val status = connection.responseCode
            if (status == HttpURLConnection.HTTP_UNAUTHORIZED) {
                throw IOException("配对码错误或已失效（401）")
            }
            if (status == HttpURLConnection.HTTP_FORBIDDEN) throw IOException(FORBIDDEN_MESSAGE)
            if (status != HttpURLConnection.HTTP_OK) {
                throw IOException("读取失败：对端返回 HTTP $status${readSmallError(connection)}")
            }
            val json = connection.inputStream.use { readBoundedUtf8(it, MAX_EVENTS_JSON_BYTES) }
            return parseRemoteEvents(json)
        } finally {
            connection.disconnect()
        }
    }

    private fun parseRemoteEvents(json: String): List<RemoteEvent> {
        val array = JSONArray(json)
        val result = ArrayList<RemoteEvent>(array.length())
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: continue
            val name = safeRemoteFileName(item.optString("fileName"))
            if (name.isNullOrEmpty()) continue
            result.add(
                RemoteEvent(
                    fileName = name,
                    createdAtMs = item.optLong("createdAtMs", 0L).coerceAtLeast(0L),
                    durationMs = item.optLong("durationMs", 0L).coerceAtLeast(0L),
                    sizeBytes = item.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                    trigger = item.optString("trigger", "unknown")
                )
            )
        }
        return result
    }

    private suspend fun downloadAndImportInternal(
        address: String,
        pairingCode: String,
        selfId: String,
        selfName: String,
        remote: RemoteEvent
    ): EventRecord {
        val base = normalizeShareBaseUrl(address).getOrThrow()
        val code = requirePairingCode(pairingCode)
        val safeRemoteName = safeRemoteFileName(remote.fileName)
            ?: throw IllegalArgumentException("对端文件名无效")
        if (!storage.hasEnoughSpace()) {
            throw IOException("本机剩余空间不足 500 MB，无法接收视频")
        }
        val free = storage.freeBytes()
        if (remote.sizeBytes > 0L && remote.sizeBytes > free - DOWNLOAD_SPACE_RESERVE_BYTES) {
            throw IOException("本机空间不足，无法完整接收 ${formatBytes(remote.sizeBytes)} 的视频")
        }

        return when (val pair = pairInternal(base, code, selfId, selfName)) {
            is PairAttempt.Paired -> {
                try {
                    performDownload(
                        base = base,
                        code = code,
                        token = pair.token,
                        safeRemoteName = safeRemoteName,
                        remote = remote
                    )
                } catch (_: LegacyFallbackException) {
                    performDownload(
                        base = base,
                        code = code,
                        token = null,
                        safeRemoteName = safeRemoteName,
                        remote = remote
                    )
                }
            }
            PairAttempt.LegacyUnsupported -> performDownload(
                base = base,
                code = code,
                token = null,
                safeRemoteName = safeRemoteName,
                remote = remote
            )
        }
    }

    private suspend fun performDownload(
        base: String,
        code: String,
        token: String?,
        safeRemoteName: String,
        remote: RemoteEvent
    ): EventRecord {
        val url = if (token == null) {
            URL("$base/file?code=${encodeUrl(code)}&name=${encodeUrl(safeRemoteName)}")
        } else {
            URL("$base/api/v1/file?token=${encodeUrl(token)}&name=${encodeUrl(safeRemoteName)}")
        }
        val connection = openGet(url, "video/mp4")
        val temp = File(appContext.cacheDir, "share_${UUID.randomUUID()}.mp4")
        var importedUri: Uri? = null
        try {
            val status = connection.responseCode
            if (token != null) {
                if (status == HttpURLConnection.HTTP_UNAUTHORIZED) throw LegacyFallbackException()
                if (status == HttpURLConnection.HTTP_FORBIDDEN) throw IOException(FORBIDDEN_MESSAGE)
            } else if (status == HttpURLConnection.HTTP_UNAUTHORIZED) {
                throw IOException("配对码错误或已失效（401）")
            }
            if (status != HttpURLConnection.HTTP_OK) {
                throw IOException("下载失败：对端返回 HTTP $status${readSmallError(connection)}")
            }

            val responseLength = connection.contentLengthLong
            val expected = remote.sizeBytes.takeIf { it > 0L } ?: responseLength
            val bytes = connection.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    copyDownload(input, output, expected)
                }
            }
            if (expected > 0L && bytes != expected) {
                throw IOException("下载不完整：预期 $expected 字节，实际 $bytes 字节")
            }
            if (bytes <= 0L) throw IOException("对端返回了空文件")
            if (responseLength >= 0L && bytes != responseLength) {
                throw IOException("下载长度与响应头不一致：预期 $responseLength 字节，实际 $bytes 字节")
            }

            val remoteBaseName = safeRemoteName
                .substringBeforeLast('.', missingDelimiterValue = safeRemoteName)
                .ifBlank { "Shared_${System.currentTimeMillis()}" }
            val localBaseName = storage.uniqueVideoName(remoteBaseName)
            val localFileName = "$localBaseName.mp4"
            val uri = temp.inputStream().use { input ->
                storage.importVideo(localFileName, input, "video/mp4")
            }
            importedUri = uri
            val now = System.currentTimeMillis()
            val record = EventRecord(
                id = UUID.randomUUID().toString(),
                fileName = localFileName,
                uri = uri.toString(),
                createdAtMs = now,
                durationMs = remote.durationMs.coerceAtLeast(0L),
                sizeBytes = bytes,
                trigger = EventStore.TRIGGER_REMOTE
            )
            eventStore.addFromRemote(record)
            return record
        } catch (t: Throwable) {
            importedUri?.let { uri -> runCatching { storage.deleteVideo(uri) } }
            throw t
        } finally {
            connection.disconnect()
            runCatching { temp.delete() }
        }
    }

    private fun copyDownload(input: InputStream, output: FileOutputStream, expected: Long): Long {
        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (expected > 0L && total > expected) {
                throw IOException("对端发送的数据超过声明的文件大小")
            }
            output.write(buffer, 0, read)
        }
        output.flush()
        return total
    }

    private fun openGet(url: URL, accept: String): HttpURLConnection =
        (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
            instanceFollowRedirects = false
            setRequestProperty("Accept", accept)
        }

    private fun requireSelfId(value: String): String {
        val clean = value.trim()
        require(clean.isNotEmpty() && clean.length <= 128) { "本机节点 id 无效" }
        return clean
    }

    private fun normalizeSelfName(value: String): String =
        value.trim().take(128).ifBlank { "目-MU 节点" }

    private fun defaultSelfName(): String {
        val model = runCatching { Build.MODEL?.trim().orEmpty() }.getOrDefault("")
        return model.ifBlank { "目-MU 节点" }
    }

    private fun safeRemoteFileName(raw: String): String? {
        val name = raw.trim()
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .substringAfterLast('\u0000')
        if (name.isBlank() || name.length > 180) return null
        if (!name.endsWith(".mp4", ignoreCase = true)) return null
        return name
    }

    private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw IOException("对端响应过大")
            output.write(buffer, 0, read)
        }
        return output.toString(StandardCharsets.UTF_8.name())
    }

    private fun readSmallError(connection: HttpURLConnection): String {
        return runCatching {
            val stream = connection.errorStream ?: return@runCatching ""
            val text = stream.use { readBoundedUtf8(it, 4096) }.trim()
            if (text.isEmpty()) "" else "：$text"
        }.getOrDefault("")
    }

    private fun encodeUrl(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name()).replace("+", "%20")

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(java.util.Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(java.util.Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private sealed class PairAttempt {
        data class Paired(val token: String) : PairAttempt()
        object LegacyUnsupported : PairAttempt()
    }

    private class LegacyFallbackException : IOException("对端旧版本回退")
}

