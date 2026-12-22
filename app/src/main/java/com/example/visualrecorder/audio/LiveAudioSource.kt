package com.example.visualrecorder.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log

/**
 * 实时声音源：给电脑侧「听声音」用的 16 kHz / 单声道 / 16 bit PCM。
 *
 * 设计要点：
 *  - **按需启动**：只有有人来取（HTTP 请求）才开麦克风；[IDLE_STOP_MS] 内没人取就自己关掉，省电。
 *  - **两种取法**：① [recentPcm] 拿最近 N 秒（做 WAV 一次性下载）；② [takePending] 只拿"上次之后新到的"
 *    （做持续流，不重复不丢帧）。
 *  - **不抢录音**：麦克风被「只听」录音占用时，AudioRecord 初始化会失败，这里如实返回 false，
 *    由调用方回 409，不要偷偷停掉用户的录音。
 */
object LiveAudioSource {

    private const val TAG = "LiveAudio"

    const val SAMPLE_RATE = 16_000
    private const val RING_SECONDS = 10
    private const val IDLE_STOP_MS = 30_000L
    private const val MAX_PENDING_CHUNKS = 40          // 约 2.5 秒，攒多了会变成"先补一段旧声音"，听感很怪

    private val lock = Any()
    private val ring = ShortArray(SAMPLE_RATE * RING_SECONDS)
    private var ringPos = 0
    private var ringFilled = 0
    private val pending = ArrayDeque<ShortArray>()

    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var appContext: Context? = null

    /** 每个订阅者一条独立队列：外接 /attach/mic.pcm 与共享页互不抢数据。 */
    private val subscribers = LinkedHashMap<Long, ArrayDeque<ShortArray>>()
    private var nextSubscriberId = 1L

    @Volatile private var running = false
    @Volatile private var lastTouchMs = 0L
    @Volatile private var lastError: String? = null

    fun isRunning(): Boolean = running

    fun errorText(): String? = lastError

    /** 进程级 Application 上下文（只用来判断 RECORD_AUDIO 权限，便于区分"未授权"和"被占用"）。 */
    fun attach(context: Context) {
        appContext = context.applicationContext
    }

    private fun hasRecordPermission(): Boolean? {
        val ctx = appContext ?: return null
        return ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    /** 一个独立的音频订阅：有自己的队列，互不抢数据；用完必须 close()。 */
    class Subscription internal constructor(private val key: Long) {
        fun take(): ShortArray? = LiveAudioSource.takeSubscription(this)
        fun close() = LiveAudioSource.closeSubscription(this)
        internal fun id(): Long = key
    }

    /** 新建一个从"现在"开始收数据的独立订阅。 */
    fun subscribe(): Subscription = synchronized(lock) {
        val id = nextSubscriberId++
        subscribers[id] = ArrayDeque()
        Subscription(id)
    }

    internal fun takeSubscription(sub: Subscription): ShortArray? = synchronized(lock) {
        val queue = subscribers[sub.id()] ?: return null
        if (queue.isEmpty()) return null
        var total = 0
        queue.forEach { total += it.size }
        val out = ShortArray(total)
        var offset = 0
        while (queue.isNotEmpty()) {
            val chunk = queue.removeFirst()
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        out
    }

    internal fun closeSubscription(sub: Subscription) {
        synchronized(lock) {
            subscribers.remove(sub.id())
        }
    }

    /** 当前还开着的订阅数（外接关麦前用它确认没有别的消费者）。 */
    fun subscriberCount(): Int = synchronized(lock) { subscribers.size }

    /** 确保麦克风在采。返回 false 时 [errorText] 说明原因（未授权 / 被录音占用 / 不支持）。 */
    @SuppressLint("MissingPermission")
    fun ensureRunning(): Boolean {
        synchronized(lock) {
            lastTouchMs = System.currentTimeMillis()
            if (running && record != null) return true
            if (hasRecordPermission() == false) {
                lastError = "未授予麦克风权限"
                Log.w(TAG, lastError!!)
                return false
            }
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) {
                lastError = "这台设备的麦克风不支持 16k 单声道"
                Log.w(TAG, lastError!!)
                return false
            }
            val bufferSize = maxOf(minBuf * 2, SAMPLE_RATE / 2)   // 至少 0.5 秒
            val rec = runCatching {
                AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSize
                )
            }.getOrElse {
                lastError = if (it is SecurityException || hasRecordPermission() == false) {
                    "未授予麦克风权限"
                } else {
                    "打不开麦克风（可能正在录音）"
                }
                Log.w(TAG, lastError!!, it)
                return false
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { rec.release() }
                lastError = if (hasRecordPermission() == false) {
                    "未授予麦克风权限"
                } else {
                    "麦克风被占用（可能正在录音）"
                }
                Log.w(TAG, lastError!!)
                return false
            }
            record = rec
            running = true
            lastError = null
            ringPos = 0
            ringFilled = 0
            pending.clear()
            subscribers.values.forEach { it.clear() }
            worker = Thread({ loop(rec) }, "MU-LiveAudio").apply {
                isDaemon = true
                start()
            }
            Log.i(TAG, "实时声音已启动：${SAMPLE_RATE}Hz 单声道 16bit")
            return true
        }
    }

    /** 最近 [seconds] 秒的 PCM（不足就返回现有的；一点都没有返回 null）。 */
    fun recentPcm(seconds: Int): ShortArray? = synchronized(lock) {
        if (ringFilled <= 0) return null
        val want = (SAMPLE_RATE * seconds.coerceIn(1, RING_SECONDS)).coerceAtMost(ringFilled)
        if (want <= 0) return null
        val out = ShortArray(want)
        var readPos = (ringPos - want + ring.size) % ring.size
        for (i in 0 until want) {
            out[i] = ring[readPos]
            readPos = (readPos + 1) % ring.size
        }
        out
    }

    /** 取走"上次之后新到的"PCM；没有新的返回 null。 */
    fun takePending(): ShortArray? = synchronized(lock) {
        if (pending.isEmpty()) return null
        var total = 0
        pending.forEach { total += it.size }
        val out = ShortArray(total)
        var offset = 0
        while (pending.isNotEmpty()) {
            val chunk = pending.removeFirst()
            System.arraycopy(chunk, 0, out, offset, chunk.size)
            offset += chunk.size
        }
        out
    }

    fun stop() {
        synchronized(lock) {
            running = false
            runCatching { worker?.interrupt() }
            worker = null
            val rec = record
            record = null
            runCatching {
                if (rec != null) {
                    runCatching { rec.stop() }
                    rec.release()
                }
            }
            pending.clear()
            subscribers.values.forEach { it.clear() }
            ringFilled = 0
            ringPos = 0
        }
        Log.i(TAG, "实时声音已停止")
    }

    private fun loop(rec: AudioRecord) {
        val buf = ShortArray(1024)
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            lastError = if (t is SecurityException || hasRecordPermission() == false) {
                "未授予麦克风权限"
            } else {
                "开始录音失败"
            }
            Log.w(TAG, lastError!!, t)
            synchronized(lock) { running = false }
            return
        }
        while (running) {
            val n = runCatching { rec.read(buf, 0, buf.size) }.getOrDefault(-1)
            if (n <= 0) {
                if (n < 0) {
                    lastError = "读取麦克风失败"
                    Log.w(TAG, lastError!!)
                    break
                }
                continue
            }
            appendToRing(buf, n)
            // 空闲看门狗：真正"有没有人来取"由 HTTP 层通过 touch() 刷新
            if (System.currentTimeMillis() - lastTouchMs > IDLE_STOP_MS) {
                Log.i(TAG, "超过 ${IDLE_STOP_MS / 1000} 秒没人取，自动关闭麦克风")
                break
            }
        }
        stop()
    }

    /** 注意：调用方已持锁或在本线程内，这里只做短临界区。 */
    private fun appendToRing(buf: ShortArray, count: Int) {
        synchronized(lock) {
            val copy = ShortArray(count)
            System.arraycopy(buf, 0, copy, 0, count)
            pending.addLast(copy)
            while (pending.size > MAX_PENDING_CHUNKS) pending.removeFirst()
            for (queue in subscribers.values) {
                queue.addLast(copy)
                while (queue.size > MAX_PENDING_CHUNKS) queue.removeFirst()
            }
            for (i in 0 until count) {
                ring[ringPos] = buf[i]
                ringPos = (ringPos + 1) % ring.size
            }
            ringFilled = (ringFilled + count).coerceAtMost(ring.size)
        }
    }

    /** HTTP 层每取一次数据就调一次，用来把"空闲计时"往后推。 */
    fun touch() {
        lastTouchMs = System.currentTimeMillis()
    }

    /**
     * 丢掉"还没被取走"的旧数据。
     * 连续流开始前必须调一次，否则会把开流之前攒下的几秒一次性抛出去，
     * 听到的会是"先快放一段旧声音"（实测收 3 秒却拿到 15.8 秒音频）。
     */
    fun dropPending() {
        synchronized(lock) { pending.clear() }
    }

    /** 空闲看门狗在采集线程里自己跑（见 loop），这里不再单独暴露一个没人调的方法。 */
}
