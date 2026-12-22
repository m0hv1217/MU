package com.example.visualrecorder.event

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.LifecycleOwner
import com.example.visualrecorder.audio.AudioOnlyRecorder
import com.example.visualrecorder.audio.LiveAudioSource
import com.example.visualrecorder.ai.AiRegistry
import com.example.visualrecorder.ai.FrameData
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.camera.CameraCatalog
import com.example.visualrecorder.camera.CameraController
import com.example.visualrecorder.camera.CameraResolutionCatalog
import com.example.visualrecorder.camera.LiveSnapshotSource
import com.example.visualrecorder.compare.FrameSignature
import com.example.visualrecorder.compare.ImageComparator
import com.example.visualrecorder.data.ActivityLog
import com.example.visualrecorder.data.ActivityMarker
import com.example.visualrecorder.data.EventRecord
import com.example.visualrecorder.data.EventStore
import com.example.visualrecorder.settings.AppSettings
import com.example.visualrecorder.settings.CaptureMode
import com.example.visualrecorder.settings.RecorderSettings
import com.example.visualrecorder.storage.StorageManager
import com.example.visualrecorder.video.Mp4Concat
import com.example.visualrecorder.video.PrerollRecorder
import com.example.visualrecorder.video.PrerollSettings
import com.example.visualrecorder.video.AudioSettings
import com.example.visualrecorder.video.VideoTranscoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import com.example.visualrecorder.notify.Notifier
import com.example.visualrecorder.service.AttachService
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

enum class RecorderState(val label: String) {
    IDLE("空闲"),
    INITIALIZING("初始化相机"),
    SAMPLING("采样中"),
    COMPARING("比对中"),
    RECORDING("录像中"),
    SAVING("保存中"),
    ERROR("出错")
}

data class RecorderUiState(
    val state: RecorderState = RecorderState.IDLE,
    val statusText: String = "未开始，点「开始」进入定时采样",
    val similarityPercent: Double? = null,
    val countdownMs: Long = 0L,
    val cooldownRemainingMs: Long = 0L,
    val sampleIntervalSec: Int = RecorderSettings.DEFAULT_INTERVAL,
    val recordDurationSec: Int = RecorderSettings.DEFAULT_DURATION,
    val thresholdPercent: Int = RecorderSettings.DEFAULT_THRESHOLD,
    /** 识别数值微调（分析中心可改）。 */
    val tuning: com.example.visualrecorder.settings.AiTuning = com.example.visualrecorder.settings.AiTuning(),
    /** 画面相似度用哪种方法（像素差/在线学习/两者都判）。 */
    val compareMethod: com.example.visualrecorder.settings.CompareMethod =
        com.example.visualrecorder.settings.CompareMethod.PIXEL,
    val keepScreenOn: Boolean = RecorderSettings.DEFAULT_KEEP_SCREEN_ON,
    val videoTargetWidth: Int = 0,
    val videoTargetHeight: Int = 0,
    val storageLimitMb: Int = RecorderSettings.DEFAULT_STORAGE_LIMIT_MB,
    val resolutionFallbackMessage: String? = null,
    val cameraId: String = "",
    val cameraFallbackMessage: String? = null,
    val cameraSwitchMessage: String? = null,
    val cameraRestarting: Boolean = false,
    /** 监控直播占用相机时为 true；此时禁止开始采样/录像。 */
    val liveActive: Boolean = false,
    /** USB 外接（给电脑当麦克风/摄像头）是否开启；不落盘、App 重启不自动开。 */
    val usbAttachActive: Boolean = false,
    /** USB 外接最近一次错误文案（设置页红字 / 服务启动失败提示）。 */
    val usbAttachError: String? = null,
    /** 正在后台压缩的事件数量；>0 时界面显示「正在压缩 N 条…」。 */
    val compressionActive: Int = 0,
    /** 监控模式（分段连续录制）是否进行中。 */
    val monitorActive: Boolean = false,
    val monitorSegments: Int = 0,
    /** 监控每段时长（秒），来自设置。 */
    val monitorSegmentSec: Int = 60,
    /** 录像时是否同时录音（来自设置）。 */
    val recordAudio: Boolean = true,
    /** 智能分析总开关（关掉后不跑分析器）。 */
    val aiEnabled: Boolean = true,
    /** 已导入的模型数量（给设置页显示）。 */
    val modelCount: Int = 0,
    /** 采集模式：只看 / 视听 / 只听。 */
    val captureMode: CaptureMode = CaptureMode.BOTH,
    /** 只听模式正在录音。 */
    val audioOnlyActive: Boolean = false,
    /** 最近一次"有变化但没触发录像"的时刻，例如「07:52:10 轻微变化 13%」。 */
    val activityMarkText: String? = null,
    /** 最近一次 AI 分析结果（没注册分析器时为 null）。 */
    val aiSummary: String? = null,
    /** 最近一次 AI 分析的结构化数值（不再从中文文案里抠）。 */
    val aiPersonCount: Int? = null,
    val aiFaceCount: Int? = null,
    val aiFaceName: String? = null,
    val aiFaceScore: Double? = null,
    /** 最近一次声纹结论（给首页汇总行用）。 */
    val lastSpeaker: String? = null,
    /** 认人开关当前值（分析中心可改）。 */
    val faceRecognition: Boolean = true,
    /** 声纹开关当前值（分析中心可改）。 */
    val speakerRecognition: Boolean = true,
    /** 电量守护设置（设置页显示与持久化用）。 */
    val powerGuardEnabled: Boolean = true,
    val powerGuardMode: String = "auto",
    val tempGuardEnabled: Boolean = true,
    /** 识别结果推送到这台电脑的地址；空=不推。 */
    val pushUrl: String = "",
    val events: List<EventRecord> = emptyList(),
    val errorMessage: String? = null,
    val noticeMessage: String? = null,
    val sampleCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val needsRestart: Boolean = false
)

class EventController(
    private val scope: CoroutineScope,
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val appSettings: AppSettings,
    private val eventStore: EventStore,
    private val storage: StorageManager,
    private val camera: CameraController
) : MuApplication.UsbAttachHost {

    private val _ui = MutableStateFlow(RecorderUiState())
    val ui: StateFlow<RecorderUiState> = _ui.asStateFlow()

    private val cameraMutex = Mutex()
    private val recordingMutex = Mutex()
    private val cameraTargetChangeMutex = Mutex()
    private val prerollRecorder = PrerollRecorder(camera, camera.cacheDirectory)
    private val liveSnapshotSource = LiveSnapshotSource()
    /** 只听模式的录音机（不碰相机）。 */
    private val audioOnlyRecorder = AudioOnlyRecorder(context)
    private var liveToggleJob: Job? = null
    private var sampleJob: Job? = null
    private var manualRecordingJob: Job? = null
    private var tickerJob: Job? = null
    /** 只听模式的分段录音循环。 */
    private var audioSegmentJob: Job? = null
    private var audioSegmentCount = 0
    private var referenceSignature: FrameSignature? = null
    private var cooldownUntilElapsed = 0L
    private var nextSampleElapsed = 0L
    private var running = false

    /** 值守期间允许在后台继续跑（由前台服务保活）；用户点停止时置 false。 */
    private var backgroundWatchAllowed = false

    /** USB 外接（给电脑当麦克风/摄像头）是否开启；与 MuApplication.usbAttachActive 同步。 */
    @Volatile var attachActive: Boolean = false
        private set

    /** RECORD_AUDIO 缺失时由 MainActivity 发起权限请求的回调（不置 active）。 */
    @Volatile var onRequestUsbAttachAudioPermission: (() -> Unit)? = null

    /** 需要给用户看的 USB 外接中文提示（toast）。 */
    @Volatile var onUsbAttachMessage: ((String) -> Unit)? = null

    private var monitorJob: Job? = null
    private var monitorSession: MonitorSession? = null
    private val monitorActive: Boolean get() = MonitorState.active
    private var monitorSegmentSeconds = 60
    /** 监控模式用：临时覆盖单段时长（毫秒）；null 表示用设置里的值。 */
    @Volatile
    private var recordingDurationOverrideMs: Long? = null
    /** 最近一次保存的事件 id，监控模式据此收集本批次。 */
    @Volatile
    private var lastSavedEventId: String? = null
    /** 本次监控批次已保存的事件 id（按录制顺序）。 */
    private val monitorBatchIds: MutableList<String> get() = MonitorState.ids
    /** 监控模式：是否暂时不逐段压缩（留给合并后统一压）。 */
    @Volatile
    private var suppressAutoCompression = false
    /** 监控模式开始时记住的压缩目标，用于合并后统一压缩。 */
    @Volatile
    private var currentSettings = RecorderSettings()
        .also { AudioSettings.set(it.recordAudio && it.captureMode != CaptureMode.VISION_ONLY) }
    private var stopGeneration = 0L
    private var restartNoticeJob: Job? = null

    private val nameFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    // 压缩任务与采样/录像完全分离：压缩期间相机继续采样，互不阻塞。
    private val compressionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    /** 监控录制用自己的作用域：不随 Activity 销毁而中断（拼接常在切页面后进行）。 */
    private val monitorScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val compressionJobs = ConcurrentHashMap<String, Job>()

    init {
        // 进程级 USB 外接宿主注册：Activity 重建/销毁后状态仍由 MuApplication 收口
        (context.applicationContext as? MuApplication)?.let { app ->
            app.attachHost = this
            attachActive = app.usbAttachActive.get()
            if (attachActive) _ui.update { it.copy(usbAttachActive = true) }
        }
        // 首页恢复上次的活动标记（存在 activity.json 里的）
        ActivityLog.latest()?.let { marker ->
            _ui.update { it.copy(activityMarkText = formatActivity(marker)) }
        }
        // 页面重建后接管仍在进行的监控会话（状态在进程级 MonitorState 里）
        if (MonitorState.active) {
            suppressAutoCompression = true
            _ui.update {
                it.copy(
                    monitorActive = true,
                    monitorSegments = MonitorState.ids.size,
                    statusText = "监控录制中（每段 ${MonitorState.ids.size} 段已录）"
                )
            }
        }
        Notifier.ensureChannels(context)
        // 值守状态通知：采样中/录像中/直播中各有常驻提示，空闲时自动撤掉。
        scope.launch {
            _ui
                .map { Triple(it.state, it.sampleIntervalSec, it.liveActive) }
                .distinctUntilChanged()
                .collect { (state, intervalSec, liveActive) ->
                    when {
                        liveActive -> Notifier.notifyOngoing(
                            context, "目-MU 值守中", "监控直播中：电脑可在共享页查看画面"
                        )
                        state == RecorderState.SAMPLING -> Notifier.notifyOngoing(
                            context, "目-MU 值守中", "采样中 · 每 $intervalSec 秒一次"
                        )
                        state == RecorderState.RECORDING -> Notifier.notifyOngoing(
                            context, "目-MU 值守中", "录像中…"
                        )
                        else -> Notifier.cancelOngoing(context)
                    }
                }
        }
        // 上次进程被杀留下的转码临时文件（本轮不做断电续跑，只清理）。
        compressionScope.launch {
            runCatching {
                File(context.cacheDir, "transcode").listFiles()?.forEach { file ->
                    if (file.isFile) file.delete()
                }
            }
        }
        scope.launch {
            appSettings.settings.collect { s ->
                currentSettings = s
                camera.setCameraId(s.cameraId)
                AudioSettings.set(s.recordAudio && s.captureMode != CaptureMode.VISION_ONLY)   // 只看模式强制不录音
                com.example.visualrecorder.ai.ResultPusher.setTarget(s.pushUrl)                 // 设了地址就主动推给电脑
                // 数值微调立刻生效（下一次采样就用新的）
                com.example.visualrecorder.ai.FaceRecognizer.THRESHOLD = s.tuning.faceMatchPercent / 100f
                // 认人 / 声纹 总闸：关掉只停「认出是谁」，数脸与录音录像不受影响
                com.example.visualrecorder.ai.FaceRecognizer.enabled = s.faceRecognition
                com.example.visualrecorder.ai.VoicePrint.enabled = s.speakerRecognition
                if (!s.speakerRecognition && _ui.value.lastSpeaker != null) {
                    _ui.update { it.copy(lastSpeaker = null) }
                }
                com.example.visualrecorder.ai.AiRegistry.analyzers().forEach { analyzer ->
                    when (analyzer) {
                        is com.example.visualrecorder.ai.YoloOnnxAnalyzer -> com.example.visualrecorder.ai.YoloOnnxAnalyzer.confThreshold = s.tuning.yoloConfidencePercent / 100f
                        is com.example.visualrecorder.ai.SnnMotionAnalyzer -> analyzer.repeatThreshold = s.tuning.snnFamiliarPercent / 100f
                        else -> Unit
                    }
                }
                _ui.update {
                    it.copy(
                        sampleIntervalSec = s.sampleIntervalSec,
                        recordDurationSec = s.recordDurationSec,
                        thresholdPercent = s.similarityThreshold,
                        compareMethod = s.compareMethod,
                        faceRecognition = s.faceRecognition,
                        speakerRecognition = s.speakerRecognition,
                        powerGuardEnabled = s.powerGuardEnabled,
                        powerGuardMode = s.powerGuardMode,
                        tempGuardEnabled = s.tempGuardEnabled,
                        tuning = s.tuning,
                        keepScreenOn = s.keepScreenOn,
                        videoTargetWidth = s.videoTargetWidth,
                        videoTargetHeight = s.videoTargetHeight,
                        cameraId = s.cameraId,
                        storageLimitMb = s.storageLimitMb,
                        monitorSegmentSec = s.monitorSegmentSec,
                        recordAudio = s.recordAudio,
                        captureMode = s.captureMode,
                        aiEnabled = s.aiEnabled,
                        pushUrl = s.pushUrl
                    )
                }
            }
        }
        scope.launch { refreshEvents() }
        startTicker()
    }

    private fun startTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            while (isActive) {
                val now = SystemClock.elapsedRealtime()
                val next = nextSampleElapsed
                val cooldown = cooldownUntilElapsed
                _ui.update {
                    it.copy(
                        countdownMs = if (it.state == RecorderState.SAMPLING && next > 0) (next - now).coerceAtLeast(0) else 0L,
                        cooldownRemainingMs = (cooldown - now).coerceAtLeast(0L)
                    )
                }
                delay(TICK_MS)
            }
        }
    }

    fun start() {
        // 电量守护暂停期间拒绝任何手动/间接启动（界面层也会拦截并提示）
        powerGuardPauseReason()?.let { reason ->
            _ui.update { it.copy(noticeMessage = "电量守护已暂停（${reason.text}），暂时不能开始采集") }
            return
        }
        backgroundWatchAllowed = true
        if (_ui.value.cameraRestarting) return
        // 直播中也可以启动值守 / 录制：相机现在会把「实时分析」跟「采样 / 录像」并行绑上，
        // 不再需要先关直播。设备不支持并行时，CameraController 会自动退回不带分析的组合。
        if (_ui.value.liveActive) {
            Log.i(TAG, "直播中启动值守：实时分析与采样用例并行绑定")
        }
        if (currentSettings.captureMode == CaptureMode.AUDIO_ONLY) {
            startAudioOnly()
            return
        }
        startSampling(showRestartingStatus = false)
    }

    /** 只听模式：相机完全不启动，只录一条连续的声音。 */
    /** 只听模式：相机完全不启动，按段录声音（每段时长取"监控每段时长"设置）。 */
    private fun startAudioOnly() {
        if (audioOnlyRecorder.isRecording() || audioSegmentJob?.isActive == true) return
        running = true
        audioSegmentCount = 0
        _ui.update {
            it.copy(
                state = RecorderState.RECORDING,
                audioOnlyActive = true,
                statusText = "正在录声音（相机未启动，已录 0 段）",
                noticeMessage = "只听模式已开始：按段录声音"
            )
        }
        audioSegmentJob = scope.launch {
            val segmentMs = currentSettings.monitorSegmentSec * 1000L
            while (running) {
                val started = runCatching { audioOnlyRecorder.start() }
                if (started.isFailure) {
                    val t = started.exceptionOrNull()
                    _ui.update {
                        it.copy(
                            state = RecorderState.ERROR,
                            audioOnlyActive = false,
                            statusText = "录音启动失败",
                            errorMessage = "麦克风打不开：${t?.message ?: "未知原因"}"
                        )
                    }
                    Log.w(TAG, "只听模式录音启动失败", t)
                    running = false
                    break
                }
                Log.i(TAG, "只听模式开始第 ${audioSegmentCount + 1} 段录音")
                kotlinx.coroutines.delay(segmentMs)
                val finished = audioOnlyRecorder.stop()
                if (finished == null) {
                    Log.w(TAG, "只看模式本段录音没有产出，结束")
                    break
                }
                audioSegmentCount += 1
                _ui.update {
                    it.copy(statusText = "正在录声音（相机未启动，已录 $audioSegmentCount 段）")
                }
                saveAudioSegment(finished.first, finished.second)
            }
            Log.i(TAG, "只听模式循环结束，共 $audioSegmentCount 段")
        }
    }

    /** 停止只听模式：先让循环收尾，再把当前这段也存下来。 */
    private fun stopAudioOnly() {
        running = false
        audioSegmentJob?.cancel()
        audioSegmentJob = null
        val tail = audioOnlyRecorder.stop()
        _ui.update {
            it.copy(
                state = RecorderState.IDLE,
                audioOnlyActive = false,
                statusText = "未开始",
                noticeMessage = if (tail == null && audioSegmentCount == 0) "这次没有录到声音"
                else "录音已保存（共 $audioSegmentCount 段）"
            )
        }
        if (tail != null) {
            audioSegmentCount += 1
            scope.launch { saveAudioSegment(tail.first, tail.second) }
        }
    }

    /** 把一段录音/录像的音轨算成声纹并比对白名单；没有模型、没音轨、太短都返回 null。 */
    private fun recognizeSpeakerFrom(uri: Uri): String? = runCatching {
        if (!currentSettings.speakerRecognition) {
            Log.i(TAG, "声纹开关已关，跳过声纹")
            if (_ui.value.lastSpeaker != null) _ui.update { it.copy(lastSpeaker = null) }
            return null
        }
        val voicePrint = (context.applicationContext as? MuApplication)?.voicePrint ?: return null
        val pcm = com.example.visualrecorder.audio.PcmDecoder.decodeUri(context, uri) ?: return null
        // 音量门限：太安静就不算声纹（否则静音段会被判成"陌生人"）
        val loudness = com.example.visualrecorder.ai.KaldiFbank.loudnessPeakDb(pcm)
        if (loudness < currentSettings.tuning.speakerLoudnessDb) {
            Log.i(TAG, "音量只有 ${"%.1f".format(loudness)} dB，太安静，跳过声纹")
            return null
        }
        Log.i(TAG, "音量为 ${"%.1f".format(loudness)} dB，开始算声纹")
        val embedding = voicePrint.embed(pcm) ?: return null
        val matched = voicePrint.identify(embedding)
        when {
            matched != null -> {
                Log.i(TAG, "声音认出来：${matched.first}（${"%.3f".format(matched.second)}）")
                _ui.update { it.copy(lastSpeaker = "${matched.first}（${"%.2f".format(matched.second)}）") }
                matched.first
            }
            voicePrint.loadedNames.isNotEmpty() -> {
                _ui.update { it.copy(lastSpeaker = "陌生人") }
                "陌生人"
            }
            else -> null
        }
    }.onFailure { Log.w(TAG, "声纹识别失败", it) }.getOrNull()

    /** 把一段录音入媒体库并写一条记录（videoWidth=0 表示仅声音）。 */
    private suspend fun saveAudioSegment(file: File, durationMs: Long) {
        try {
            val name = storage.uniqueVideoName("Voice_" + nameFormat.format(Date(System.currentTimeMillis())))
            val uri = withContext(Dispatchers.IO) {
                file.inputStream().use { input -> storage.importAudio("$name.m4a", input) }
            }
            val size = withContext(Dispatchers.IO) { storage.sizeOf(uri).takeIf { it > 0L } ?: file.length() }
            // 声纹：解码这段录音 → 192 维特征 → 与白名单比对（文件在删之前处理）
            val speaker = withContext(Dispatchers.IO) {
                runCatching {
                    val voicePrint = (context.applicationContext as? MuApplication)?.voicePrint
                        ?: return@runCatching null
                    val pcm = com.example.visualrecorder.audio.PcmDecoder.decodeFile(context, file)
                        ?: return@runCatching null
                    // 与录像路径一致：太短/太安静都不算声纹，避免静音或尾音被误判成"陌生人"
                    val seconds = pcm.size / 16000.0
                    if (seconds < MIN_SPEAKER_SECONDS) {
                        Log.i(TAG, "音频只有 ${"%.1f".format(seconds)} 秒，太短，跳过声纹（门限 ${currentSettings.tuning.speakerMinSeconds} 秒）")
                        return@runCatching null
                    }
                    val peak = com.example.visualrecorder.ai.KaldiFbank.loudnessPeakDb(pcm)
                    if (peak < currentSettings.tuning.speakerLoudnessDb) {
                        Log.i(TAG, "音量只有 ${"%.1f".format(peak)} dB，太安静，跳过声纹")
                        return@runCatching null
                    }
                    val embedding = voicePrint.embed(pcm) ?: return@runCatching null
                    val matched = voicePrint.identify(embedding)
                    when {
                        matched != null -> matched.first
                        voicePrint.loadedNames.isNotEmpty() -> "陌生人"
                        else -> null
                    }
                }.getOrNull()
            }
            if (speaker != null) Log.i(TAG, "这段声音认出来：$speaker")
            val record = EventRecord(
                id = UUID.randomUUID().toString(),
                fileName = "$name.m4a",
                uri = uri.toString(),
                createdAtMs = System.currentTimeMillis(),
                durationMs = durationMs,
                sizeBytes = size,
                trigger = "仅声音值守",
                hadPreroll = false,
                videoWidth = 0,
                videoHeight = 0,
                speakerName = speaker
            )
            eventStore.add(record)
            com.example.visualrecorder.ai.AiOutbox.append(record)
            runCatching { file.delete() }
            refreshEvents()
            _ui.update { it.copy(noticeMessage = "已保存 $name.m4a（仅声音，${durationMs / 1000} 秒）") }
            Log.i(TAG, "只听模式已入库：$name.m4a, ${durationMs}ms, ${size} 字节")
        } catch (t: Throwable) {
            Log.w(TAG, "只听模式入库失败", t)
            _ui.update { it.copy(noticeMessage = "录音保存失败：${t.message ?: "未知原因"}") }
        }
    }


    /**
     * 启动采样循环。切换分辨率时返回初始化信号，让设置流程能准确知道
     * 相机何时重建完成、按钮何时可以恢复。
     */
    private fun startSampling(
        showRestartingStatus: Boolean,
        restartingText: String? = null
    ): CompletableDeferred<Result<Unit>>? {
        if (sampleJob?.isActive == true) return null
        val startedSignal = CompletableDeferred<Result<Unit>>()
        running = true
        referenceSignature = null
        sampleJob = scope.launch {
            try {
                _ui.update {
                    it.copy(
                        state = RecorderState.INITIALIZING,
                        statusText = if (showRestartingStatus) {
                            restartingText ?: "相机正在按新分辨率重启，请稍候\u2026"
                        } else {
                            "正在初始化相机"
                        },
                        cameraRestarting = showRestartingStatus,
                        cameraSwitchMessage = if (restartingText != null) it.cameraSwitchMessage else null,
                        errorMessage = null,
                        noticeMessage = null,
                        needsRestart = false,
                        countdownMs = 0L
                    )
                }
                // DataStore 首次发射可能有毫秒级延迟；启动相机前主动取一次，避免按旧分辨率开录。
                val latestSettings = runCatching { appSettings.settings.first() }.getOrNull()
                if (latestSettings != null) currentSettings = latestSettings
                val (recordingWidth, recordingHeight) = resolveRecordingTarget(
                    currentSettings.videoTargetWidth,
                    currentSettings.videoTargetHeight
                )
                camera.configureVideoTarget(recordingWidth, recordingHeight)

                // 启动时顺手清掉上次异常退出可能留下的分段。
                prerollRecorder.stopAndClear()
                cleanupStaleEventTemps()
                val init = camera.ensureStarted()
                if (init.isFailure) {
                    val reason = init.exceptionOrNull()?.message ?: "未知原因"
                    _ui.update {
                        it.copy(
                            state = RecorderState.ERROR,
                            statusText = "相机初始化失败",
                            errorMessage = "相机打不开：$reason\n请检查是否被其他应用占用，然后点「重试」。",
                            resolutionFallbackMessage = null,
                            cameraFallbackMessage = null,
                            cameraSwitchMessage = null,
                            cameraRestarting = false
                        )
                    }
                    running = false
                    startedSignal.complete(init)
                    return@launch
                }

                _ui.update {
                    it.copy(
                        resolutionFallbackMessage = camera.resolutionFallbackMessage,
                        cameraFallbackMessage = camera.cameraFallbackMessage,
                        cameraRestarting = if (showRestartingStatus) it.cameraRestarting else false
                    )
                }
                if (PrerollSettings.isEnabled() && !monitorActive) {
                    prerollRecorder.start(scope)
                }
                startedSignal.complete(Result.success(Unit))

                var failures = 0
                while (isActive && running) {
                    val intervalMs = currentSettings.sampleIntervalSec * 1000L
                    nextSampleElapsed = SystemClock.elapsedRealtime() + intervalMs
                    _ui.update {
                        it.copy(
                            state = RecorderState.SAMPLING,
                            statusText = "采样中  下次采样在 ${currentSettings.sampleIntervalSec} 秒后"
                        )
                    }
                    delay(intervalMs)
                    nextSampleElapsed = 0L
                    if (!isActive || !running) break

                    val ok = runSampleCycle()
                    if (ok) {
                        failures = 0
                    } else {
                        failures++
                        if (failures >= MAX_CONSECUTIVE_FAILURES) {
                            _ui.update {
                                it.copy(
                                    state = RecorderState.ERROR,
                                    statusText = "连续拍照失败",
                                    errorMessage = "连续 $failures 次拍照失败，已停止采样。请点「重试」重新开始。",
                                    consecutiveFailures = failures,
                                    cameraRestarting = false
                                )
                            }
                            running = false
                            prerollRecorder.stopAndClear()
                            camera.release()
                            return@launch
                        }
                        _ui.update {
                            it.copy(
                                consecutiveFailures = failures,
                                noticeMessage = "本次拍照失败，已跳过（连续 $failures/$MAX_CONSECUTIVE_FAILURES 次）"
                            )
                        }
                    }
                }
            } finally {
                if (!startedSignal.isCompleted) {
                    startedSignal.complete(Result.failure(CancellationException("相机启动已取消")))
                }
            }
        }
        return startedSignal
    }
    /** 把当前帧压成 JPEG 交给 AI 分析器（异步，不阻塞采样）。 */
    private fun dispatchBitmapToAi(bitmap: android.graphics.Bitmap) {
        val jpeg = runCatching {
            java.io.ByteArrayOutputStream().use { bos ->
                bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 70, bos)
                bos.toByteArray()
            }
        }.getOrNull()
        if (jpeg != null) dispatchAiAnalysis(jpeg, System.currentTimeMillis())
    }

    /**
     * 把一帧画面交给已注册的分析器（目前没有注册任何实现时不会被调用）。
     * 结果只做展示与日志，不阻塞采样，也不影响是否录像。
     */
    private fun dispatchAiAnalysis(jpeg: ByteArray, timestampMs: Long) {
        val analyzers = AiRegistry.analyzers()
        if (analyzers.isEmpty()) return
        scope.launch {
            val frame = FrameData(jpeg, timestampMs)
            val results = analyzers.mapNotNull { analyzer ->
                runCatching { analyzer.analyze(frame) }
                    .onFailure { Log.w(TAG, "AI 分析失败：${analyzer.id}", it) }
                    .getOrNull()
            }
            if (results.isEmpty()) return@launch
            val summary = results.joinToString("；") { "${it.label} ${(it.confidence * 100).toInt()}%" }
            val extras = LinkedHashMap<String, Any>()
            for (result in results) extras.putAll(result.data)
            Log.i(TAG, "AI 分析：$summary")
            _ui.update {
                it.copy(
                    aiSummary = summary,
                    aiPersonCount = extras["personCount"] as? Int,
                    aiFaceCount = extras["faceCount"] as? Int,
                    aiFaceName = extras["faceName"] as? String,
                    aiFaceScore = (extras["faceScore"] as? Number)?.toDouble()
                )
            }
        }
    }

    /**
     * 把"画面有变化但没触发录像"的时刻记一条轻量标记。
     * 判定用最近一次 AI 结论：含「有活动」或「轻微变化」才记，避免把静止画面也写进来。
     */
    private fun recordActivityIfAny() {
        // 调试钩子（仅调试包生效）：cache 下放 force_activity_marker 时伪造一条标记，
        // 用来验证"标记落盘 → 重启后恢复"这条链路，不需要真的让画面动起来。
        if (debugForceActivityMarker()) {
            val fake = ActivityMarker(System.currentTimeMillis(), "测试标记 100%", 1f)
            ActivityLog.add(fake)
            Log.i(TAG, "活动标记（调试钩子）：${fake.label}，累计 ${ActivityLog.count()} 条")
            _ui.update { it.copy(activityMarkText = formatActivity(fake)) }
        }
        val summary = _ui.value.aiSummary ?: return
        val isActive = summary.contains("有活动") || summary.contains("轻微变化")
        if (!isActive) return
        val score = Regex("(\\d+)%").find(summary)?.groupValues?.getOrNull(1)?.toFloatOrNull()?.div(100f) ?: 0f
        val marker = ActivityMarker(System.currentTimeMillis(), summary, score)
        ActivityLog.add(marker)
        Log.i(TAG, "活动标记：$summary（累计 ${ActivityLog.recent(ActivityLog.MAX_SIZE).size} 条）")
        _ui.update { it.copy(activityMarkText = formatActivity(marker)) }
    }

    /** 从"画面静止 0%；人 2 个 0%"这类结论里抠出人数；没有检测能力时返回 null。 */
    private fun extractPersonCount(summary: String?): Int? {
        if (summary.isNullOrBlank()) return null
        Regex("人 (\\d+) 个").find(summary)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        if (summary.contains("画面无人")) return 0
        return null
    }

    /** 从"…；脸 2 张 0.85"这类结论里抠出人脸数；没有检测能力时返回 null。 */
    private fun extractFaceCount(summary: String?): Int? {
        if (summary.isNullOrBlank()) return null
        Regex("脸 (\\d+) 张").find(summary)?.groupValues?.getOrNull(1)?.toIntOrNull()?.let { return it }
        if (summary.contains("画面无人脸")) return 0
        return null
    }

    /** 从"… · 认识：张三（0.62）"里抠出名字；「不认识」记成"陌生人"；没有结论返回 null。 */
    private fun extractFaceName(summary: String?): String? {
        if (summary.isNullOrBlank()) return null
        Regex("认识：([^（(]+)").find(summary)?.groupValues?.getOrNull(1)?.trim()?.let { if (it.isNotBlank()) return it }
        if (summary.contains("不认识")) return "陌生人"
        return null
    }

    private fun formatActivity(marker: ActivityMarker): String {
        // 启动时会从 activity.json 恢复"最后一条活动标记"，可能是好几天前的。
        // 只显示 HH:mm:ss 会让人以为刚刚发生过，所以要跨天必须带上日期。
        val now = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = marker.timeMs }
        val sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR)
        val time = if (sameDay) {
            SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(marker.timeMs))
        } else {
            SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(marker.timeMs))
        }
        return "$time ${marker.label}"
    }

    /** 调试包 + cache 里有 force_activity_marker 时才为 true，正式包永远是 false。 */
    private fun debugForceActivityMarker(): Boolean {
        val debuggable = (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) return false
        return File(context.cacheDir, "force_activity_marker").exists()
    }

    /**
     * 把「这一段录了多久、期间有几次变化、其中几次是"变化但没录"」拼成一句话。
     * 窗口取 [批次开始录制, 批次开始 + 成片时长]；再把每段录像的时长区间拿来比，
     * 标记落在录像区间内算"同一分钟也录了像"，否则算"没录"。
     */
    private suspend fun buildBatchSummary(
        segments: List<EventRecord>,
        mergedName: String?,
        mergedDurationMs: Long
    ): String {
        if (mergedName == null) return ""
        // 起点用"批次开始录制"的时刻：合成入库的时刻比实际录完更晚，不能当起点
        val startMs = if (MonitorState.startedAtMs > 0L) {
            MonitorState.startedAtMs
        } else {
            System.currentTimeMillis() - mergedDurationMs.coerceAtLeast(0L)
        }
        val endMs = startMs + mergedDurationMs.coerceAtLeast(0L)
        val marks = ActivityLog.recent(ActivityLog.MAX_SIZE).filter { it.timeMs in startMs..endMs }
        val recordedWindows = segments.map { it.createdAtMs to (it.createdAtMs + it.durationMs.coerceAtLeast(1L)) }
        val withRecording = marks.count { m -> recordedWindows.any { (from, to) -> m.timeMs in from..to } }
        val withoutRecording = marks.size - withRecording
        val seconds = mergedDurationMs / 1000
        val durationText = if (seconds >= 60) {
            String.format(Locale.US, "%.1f 分钟", seconds / 60.0)
        } else {
            "$seconds 秒"
        }
        val summary = if (marks.isEmpty()) {
            " · 本段 $durationText，期间没有检测到画面变化"
        } else {
            " · 本段 $durationText：有变化 ${marks.size} 次（其中 $withRecording 次同一时段也录了像、$withoutRecording 次没录）"
        }
        Log.i(TAG, "本段总结：$durationText / ${segments.size} 段 / 变化 ${marks.size} 次（录像中 $withRecording、未录 $withoutRecording）")
        return summary
    }

    private suspend fun runSampleCycle(): Boolean {
        _ui.update { it.copy(state = RecorderState.COMPARING, statusText = "比对中") }

        val bitmap = cameraMutex.withLock { camera.captureBitmap() } ?: return false
        val signature = ImageComparator.fromBitmap(bitmap)
        val previous = referenceSignature
        val similarity = if (previous == null) null else ImageComparator.similarity(previous, signature)
        val threshold = currentSettings.similarityThreshold.toDouble()
        // 注册了 AI 分析器、且总开关打开时，把这一帧送出去（异步，不拖慢采样）。
        // 自动档未插电降档时先做画面比较：没变化就跳过本次 AI 分析，有变化照常。
        if (currentSettings.aiEnabled && AiRegistry.isAvailable()) {
            val downgraded = (context.applicationContext as? MuApplication)?.powerGuard?.isDowngraded() == true
            val changed = previous == null || similarity == null || similarity < threshold
            if (downgraded) {
                if (changed) {
                    Log.i(TAG, "降档：有变化，照常分析")
                    dispatchBitmapToAi(bitmap)
                } else {
                    Log.i(TAG, "降档：未变化，跳过 AI 分析")
                }
            } else {
                dispatchBitmapToAi(bitmap)
            }
        }
        bitmap.recycle()
        _ui.update {
            it.copy(
                similarityPercent = similarity,
                sampleCount = it.sampleCount + 1,
                consecutiveFailures = 0
            )
        }
        // 每次采样的时间戳日志：用来验证"切后台/锁屏后仍在采样"（logcat 里看这个时间戳是否连续）
        Log.i(
            TAG,
            "采样 #${_ui.value.sampleCount} 相似度=${similarity?.let { s -> String.format(Locale.US, "%.1f%%", s) } ?: "首次"}"
        )

        val now = SystemClock.elapsedRealtime()
        val pixelSaysChange = previous != null && similarity != null &&
            similarity < threshold && now >= cooldownUntilElapsed

        // 第二判据：在线学习怎么看这张图（"认识"= 画面熟悉，不算变化）
        val method = currentSettings.compareMethod
        val snnVerdict = snnNoveltyVerdict()
        val snnSaysChange = snnVerdict == true
        val snnUsable = snnVerdict != null

        // 出错/不可用就退回像素差：绝不让"选了在线学习但模型没接上"导致永远不录像
        val effectiveMethod = when {
            method == com.example.visualrecorder.settings.CompareMethod.PIXEL -> method
            !snnUsable -> {
                Log.w(TAG, "在线学习不可用（未接入或还没结论），本次退回像素差判定")
                com.example.visualrecorder.settings.CompareMethod.PIXEL
            }
            else -> method
        }
        val shouldTrigger = when (effectiveMethod) {
            com.example.visualrecorder.settings.CompareMethod.PIXEL -> pixelSaysChange
            com.example.visualrecorder.settings.CompareMethod.SNN -> snnSaysChange && now >= cooldownUntilElapsed
            com.example.visualrecorder.settings.CompareMethod.BOTH -> pixelSaysChange && snnSaysChange
        }

        if (shouldTrigger) {
            val reason = when (effectiveMethod) {
                com.example.visualrecorder.settings.CompareMethod.PIXEL ->
                    "相似度触发（${formatPercent(similarity!!)} < ${threshold.toInt()}%）"
                com.example.visualrecorder.settings.CompareMethod.SNN ->
                    "新画面触发（在线学习：没见过这张画面）"
                com.example.visualrecorder.settings.CompareMethod.BOTH ->
                    "相似度+在线学习双判触发（${formatPercent(similarity!!)} < ${threshold.toInt()}%）"
            }
            performRecording(reason)
            referenceSignature = null
        } else {
            // 没到触发阈值，但 AI 看到了变化 → 记一条轻量活动标记（不带视频）
            recordActivityIfAny()
            referenceSignature = signature
            _ui.update { it.copy(state = RecorderState.SAMPLING, statusText = "采样中  下次采样在 ${currentSettings.sampleIntervalSec} 秒后") }
            syncPrerollForSampling()
        }
        return true
    }

    /**
     * 在线学习对"当前这张画面"的看法：true=没见过（算变化）、false=熟悉、null=没法判断。
     * null 的情形：没接入、还没学到第一帧、结论里没有相关字样（例如「无纹理 · 不学」）。
     */
    private fun snnNoveltyVerdict(): Boolean? {
        val summary = _ui.value.aiSummary ?: return null
        val snnPart = summary.split("；")
            .firstOrNull { it.contains("熟悉") || it.contains("新画面") || it.contains("无纹理") }
            ?: return null
        return when {
            snnPart.contains("新画面") -> true
            snnPart.contains("熟悉") -> false
            else -> null
        }
    }

    fun recordNow() {
        powerGuardPauseReason()?.let { reason ->
            _ui.update { it.copy(noticeMessage = "电量守护已暂停（${reason.text}），暂时不能录像") }
            return
        }
        // 直播中也能直接录：相机已支持分析与录像并行绑定（不支持时自动退回）
        if (_ui.value.liveActive) {
            Log.i(TAG, "直播中点即时录像：录像用例与实时分析并行绑定")
        }
        if (_ui.value.cameraRestarting) {
            _ui.update {
                it.copy(noticeMessage = it.cameraSwitchMessage ?: "相机正在按新分辨率重启，请稍候\u2026")
            }
            return
        }
        val state = _ui.value.state
        // 没在守候时也能直接录：先把相机拉起来，就绪后再录这一段
        if (state == RecorderState.IDLE || state == RecorderState.ERROR) {
            if (manualRecordingJob?.isActive == true) return
            start()
            manualRecordingJob = scope.launch {
                var waitedMs = 0L
                while (waitedMs < 5000L) {
                    val s = _ui.value.state
                    if (s == RecorderState.SAMPLING || s == RecorderState.COMPARING) break
                    delay(200L)
                    waitedMs += 200L
                }
                try {
                    val s = _ui.value.state
                    if (s == RecorderState.SAMPLING || s == RecorderState.COMPARING) {
                        performRecording("手动立刻录像")
                    } else {
                        _ui.update { it.copy(noticeMessage = "相机还没准备好，稍后再试一次") }
                    }
                } finally {
                    manualRecordingJob = null
                }
            }
            return
        }
        if (state != RecorderState.SAMPLING && state != RecorderState.COMPARING) {
            _ui.update { it.copy(noticeMessage = "请先点「开始」启动相机，再使用「立刻录一段」") }
            return
        }
        if (manualRecordingJob?.isActive == true) return
        manualRecordingJob = scope.launch {
            try {
                performRecording("手动立刻录像")
            } finally {
                manualRecordingJob = null
            }
        }
    }

    /** 设置页用：更新已导入模型数量。 */
    fun setModelCount(count: Int) {
        _ui.update { it.copy(modelCount = count) }
    }

    /** 持久化分辨率；若正在采样，则完整停顿相机、换档并重新启动采样。 */
    fun setVideoTarget(width: Int, height: Int) {
        scope.launch {
            cameraTargetChangeMutex.withLock {
                val generation = stopGeneration
                val shouldRestart = running
                if (shouldRestart) {
                    _ui.update {
                        it.copy(
                            cameraRestarting = true,
                            state = RecorderState.INITIALIZING,
                            statusText = "相机正在按新分辨率重启，请稍候\u2026",
                            countdownMs = 0L,
                            resolutionFallbackMessage = null,
                            errorMessage = null
                        )
                    }
                }

                val persisted = runCatching {
                    appSettings.setVideoTarget(width, height)
                    appSettings.settings.first()
                }
                val latest = persisted.getOrElse {
                    Log.w(TAG, "保存录制分辨率失败", it)
                    currentSettings.copy(
                        videoTargetWidth = if (width > 0 && height > 0) width else 0,
                        videoTargetHeight = if (width > 0 && height > 0) height else 0
                    )
                }
                currentSettings = latest
                _ui.update {
                    it.copy(
                        videoTargetWidth = latest.videoTargetWidth,
                        videoTargetHeight = latest.videoTargetHeight
                    )
                }

                if (!shouldRestart) {
                    val (recordingWidth, recordingHeight) = resolveRecordingTarget(
                        latest.videoTargetWidth,
                        latest.videoTargetHeight
                    )
                    cameraMutex.withLock {
                        camera.configureVideoTarget(recordingWidth, recordingHeight)
                    }
                    _ui.update {
                        it.copy(cameraRestarting = false, resolutionFallbackMessage = null)
                    }
                    return@withLock
                }

                if (generation != stopGeneration) {
                    _ui.update { it.copy(cameraRestarting = false) }
                    return@withLock
                }
                val changed = restartCameraForTarget(
                    latest.videoTargetWidth,
                    latest.videoTargetHeight,
                    generation
                )
                if (generation != stopGeneration) return@withLock

                if (changed.isSuccess) {
                    val label = formatVideoTargetLabel(
                        latest.videoTargetWidth,
                        latest.videoTargetHeight
                    )
                    val (effectiveWidth, effectiveHeight) = resolveRecordingTarget(
                        latest.videoTargetWidth,
                        latest.videoTargetHeight
                    )
                    val needsCompression =
                        latest.videoTargetWidth > 0 &&
                            (effectiveWidth != latest.videoTargetWidth ||
                                effectiveHeight != latest.videoTargetHeight)
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            resolutionFallbackMessage = camera.resolutionFallbackMessage
                        )
                    }
                    showRestartNotice(
                        if (needsCompression) {
                            "已选 $label（录后压缩，按 ${formatVideoTargetLabel(effectiveWidth, effectiveHeight)} 录制）"
                        } else {
                            "已按 $label 重启"
                        }
                    )
                    return@withLock
                }

                Log.w(TAG, "切换录制分辨率失败，回退自动", changed.exceptionOrNull())
                appSettings.setVideoTarget(0, 0)
                val autoSettings = runCatching { appSettings.settings.first() }
                    .getOrElse { currentSettings.copy(videoTargetWidth = 0, videoTargetHeight = 0) }
                currentSettings = autoSettings
                _ui.update {
                    it.copy(
                        videoTargetWidth = 0,
                        videoTargetHeight = 0,
                        cameraRestarting = true,
                        state = RecorderState.INITIALIZING,
                        statusText = "相机正在按新分辨率重启，请稍候\u2026",
                        resolutionFallbackMessage = null
                    )
                }

                if (generation != stopGeneration) {
                    _ui.update { it.copy(cameraRestarting = false) }
                    return@withLock
                }
                val fallback = restartCameraForTarget(0, 0, generation)
                if (generation != stopGeneration) return@withLock
                if (fallback.isSuccess) {
                    val failureText = "切换分辨率失败，已回退到自动"
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            resolutionFallbackMessage = failureText,
                            noticeMessage = failureText
                        )
                    }
                } else {
                    val reason = fallback.exceptionOrNull()?.message ?: "未知原因"
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            state = RecorderState.ERROR,
                            statusText = "回退自动分辨率失败",
                            resolutionFallbackMessage = "切换分辨率失败，已回退到自动",
                            errorMessage = "相机打不开：$reason\n请检查是否被其他应用占用，然后点「重试」。"
                        )
                    }
                }
            }
        }
    }

    /**
     * 持久化摄像头选择；正在采样/值守时按新镜头完整重启相机。
     * 拒绝条件在拿锁后再判一次，防止「点切换的同时开始录像」竞态。
     */
    fun setCamera(cameraId: String) {
        scope.launch {
            val requested = cameraId.trim()
            cameraTargetChangeMutex.withLock {
                val currentUi = _ui.value
                if (currentUi.cameraRestarting || currentUi.state == RecorderState.RECORDING ||
                    currentUi.monitorActive || currentUi.liveActive
                ) {
                    val message = if (currentUi.liveActive) {
                        "监控直播中不能切换摄像头，请先关闭直播"
                    } else {
                        "录制/监控中不能切换摄像头，请先停止录制"
                    }
                    _ui.update { it.copy(noticeMessage = message, cameraSwitchMessage = null) }
                    return@withLock
                }

                val originalId = currentSettings.cameraId.ifBlank { currentUi.cameraId }.trim()
                var targetId = requested
                var invalidRequested = false
                if (targetId.isNotEmpty()) {
                    val known = withContext(Dispatchers.IO) {
                        runCatching { CameraCatalog.enumerate(context).any { it.id == targetId } }
                            .getOrDefault(false)
                    }
                    if (!known) {
                        targetId = ""
                        invalidRequested = true
                    }
                }

                val generation = stopGeneration
                val shouldRestart = running

                val persisted = runCatching {
                    appSettings.setCameraId(targetId)
                    appSettings.settings.first()
                }
                val latest = persisted.getOrElse {
                    Log.w(TAG, "保存摄像头选择失败", it)
                    currentSettings.copy(cameraId = targetId)
                }
                currentSettings = latest
                _ui.update {
                    it.copy(
                        cameraId = latest.cameraId,
                        cameraFallbackMessage = if (shouldRestart) it.cameraFallbackMessage else null,
                        noticeMessage = if (invalidRequested) {
                            "所选摄像头不可用，已回退到默认后置主摄"
                        } else {
                            it.noticeMessage
                        }
                    )
                }

                if (!shouldRestart) {
                    cameraMutex.withLock {
                        camera.setCameraId(targetId)
                        camera.resetForCameraChange()
                    }
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            cameraSwitchMessage = null,
                            cameraFallbackMessage = null,
                            resolutionFallbackMessage = null
                        )
                    }
                    if (attachActive) {
                        // 换镜头后画面跟着变：丢掉旧分析绑定，按新镜头重新 ensure（已持 cameraTargetChangeMutex）
                        liveSnapshotSource.stop()
                        ensureAttachCameraLocked()
                            .onFailure { Log.w(TAG, "切换摄像头后重启 USB 外接相机失败", it) }
                    }
                    return@withLock
                }

                if (targetId == originalId) {
                    cameraMutex.withLock { camera.setCameraId(targetId) }
                    _ui.update { it.copy(cameraRestarting = false, cameraSwitchMessage = null) }
                    return@withLock
                }

                if (shouldRestart) {
                    _ui.update {
                        it.copy(
                            cameraRestarting = true,
                            cameraSwitchMessage = "相机正在切换摄像头，请稍候\u2026",
                            state = RecorderState.INITIALIZING,
                            statusText = "相机正在切换摄像头，请稍候\u2026",
                            countdownMs = 0L,
                            resolutionFallbackMessage = null,
                            cameraFallbackMessage = null,
                            errorMessage = null
                        )
                    }
                }

                if (generation != stopGeneration) {
                    _ui.update { it.copy(cameraRestarting = false, cameraSwitchMessage = null) }
                    return@withLock
                }

                val switched = rebindCameraAfterSwitch(
                    cameraId = targetId,
                    restartingText = "相机正在切换摄像头，请稍候\u2026",
                    expectedGeneration = generation
                )
                if (generation != stopGeneration) {
                    _ui.update { it.copy(cameraRestarting = false, cameraSwitchMessage = null) }
                    return@withLock
                }

                if (switched.isSuccess) {
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            cameraSwitchMessage = null,
                            cameraId = targetId,
                            cameraFallbackMessage = camera.cameraFallbackMessage,
                            resolutionFallbackMessage = camera.resolutionFallbackMessage
                        )
                    }
                    if (attachActive) {
                        liveSnapshotSource.stop()
                        ensureAttachCameraLocked()
                            .onFailure { Log.w(TAG, "切换摄像头后重启 USB 外接相机失败", it) }
                    }
                    showRestartNotice("已切换摄像头")
                    return@withLock
                }

                val reason = switched.exceptionOrNull()?.message ?: "未知原因"
                Log.w(TAG, "切换摄像头失败，回滚原摄像头", switched.exceptionOrNull())
                val rollbackPersist = runCatching {
                    appSettings.setCameraId(originalId)
                    appSettings.settings.first()
                }
                val rollbackSettings = rollbackPersist.getOrElse {
                    currentSettings.copy(cameraId = originalId)
                }
                currentSettings = rollbackSettings
                _ui.update {
                    it.copy(
                        cameraId = rollbackSettings.cameraId,
                        cameraRestarting = true,
                        cameraSwitchMessage = "正在恢复原摄像头，请稍候\u2026",
                        state = RecorderState.INITIALIZING,
                        statusText = "正在恢复原摄像头，请稍候\u2026",
                        countdownMs = 0L,
                        resolutionFallbackMessage = null,
                        cameraFallbackMessage = null
                    )
                }
                if (generation != stopGeneration) {
                    _ui.update { it.copy(cameraRestarting = false, cameraSwitchMessage = null) }
                    return@withLock
                }
                val fallback = rebindCameraAfterSwitch(
                    cameraId = originalId,
                    restartingText = "正在恢复原摄像头，请稍候\u2026",
                    expectedGeneration = generation
                )
                if (generation != stopGeneration) {
                    _ui.update { it.copy(cameraRestarting = false, cameraSwitchMessage = null) }
                    return@withLock
                }
                if (fallback.isSuccess) {
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            cameraSwitchMessage = null,
                            cameraId = originalId,
                            cameraFallbackMessage = camera.cameraFallbackMessage,
                            resolutionFallbackMessage = camera.resolutionFallbackMessage,
                            noticeMessage = "切换摄像头失败（$reason），已恢复原摄像头"
                        )
                    }
                    if (attachActive) {
                        liveSnapshotSource.stop()
                        ensureAttachCameraLocked()
                            .onFailure { Log.w(TAG, "回滚摄像头后重启 USB 外接相机失败", it) }
                    }
                } else {
                    val fallbackReason = fallback.exceptionOrNull()?.message ?: "未知原因"
                    Log.e(TAG, "回滚原摄像头仍失败", fallback.exceptionOrNull())
                    _ui.update {
                        it.copy(
                            cameraRestarting = false,
                            cameraSwitchMessage = null,
                            state = RecorderState.ERROR,
                            statusText = "切换摄像头失败",
                            errorMessage = "相机打不开：$fallbackReason\n请检查是否被其他应用占用，然后点「重试」。"
                        )
                    }
                }
            }
        }
    }

    /**
     * 切镜头用：停采样/手动录像/预录，释放旧相机，把新 id 交给 CameraController 并清缓存，
     * 再按新镜头重启采样。返回结果由调用方决定是否回滚。
     */
    private suspend fun rebindCameraAfterSwitch(
        cameraId: String,
        restartingText: String,
        expectedGeneration: Long
    ): Result<Unit> {
        val oldSampleJob = sampleJob
        sampleJob = null
        oldSampleJob?.cancel()
        oldSampleJob?.join()

        val oldManualJob = manualRecordingJob
        manualRecordingJob = null
        oldManualJob?.cancel()
        oldManualJob?.join()

        nextSampleElapsed = 0L
        runCatching { prerollRecorder.stopAndClear() }
            .onFailure { Log.w(TAG, "切换摄像头前停止预录失败", it) }
        recordingMutex.withLock {
            cameraMutex.withLock {
                camera.release()
                camera.setCameraId(cameraId)
                camera.resetForCameraChange()
            }
        }
        referenceSignature = null
        _ui.update { it.copy(countdownMs = 0L, cooldownRemainingMs = 0L) }
        if (expectedGeneration != stopGeneration) {
            return Result.failure(CancellationException("用户已停止采样"))
        }
        val started = startSampling(
            showRestartingStatus = true,
            restartingText = restartingText
        ) ?: return Result.failure(IllegalStateException("相机重启状态异常，请重试"))
        return started.await()
    }

    /**
     * 停掉旧采样循环和录像，释放相机后按目标分辨率重建，并等待相机真正就绪。
     * 返回成功前按钮保持禁用，避免用户点击落到旧相机实例上。
     */
    private suspend fun restartCameraForTarget(
        width: Int,
        height: Int,
        expectedGeneration: Long
    ): Result<Unit> {
        val (recordingWidth, recordingHeight) = resolveRecordingTarget(width, height)
        recordingMutex.withLock {
            _ui.update {
                it.copy(
                    cameraRestarting = true,
                    state = RecorderState.INITIALIZING,
                    statusText = "相机正在按新分辨率重启，请稍候\u2026",
                    countdownMs = 0L,
                    resolutionFallbackMessage = null,
                    errorMessage = null
                )
            }

            val oldSampleJob = sampleJob
            sampleJob = null
            oldSampleJob?.cancel()
            oldSampleJob?.join()

            val oldManualJob = manualRecordingJob
            manualRecordingJob = null
            oldManualJob?.cancel()
            oldManualJob?.join()

            nextSampleElapsed = 0L
            runCatching { prerollRecorder.stopAndClear() }
                .onFailure { Log.w(TAG, "切换分辨率前停止预录失败", it) }
            cameraMutex.withLock {
                camera.release()
                camera.configureVideoTarget(recordingWidth, recordingHeight)
            }
            referenceSignature = null
            _ui.update { it.copy(countdownMs = 0L, cooldownRemainingMs = 0L) }
        }

        if (expectedGeneration != stopGeneration) {
            return Result.failure(CancellationException("用户已停止采样"))
        }
        val started = startSampling(showRestartingStatus = true)
            ?: return Result.failure(IllegalStateException("相机重启状态异常，请重试"))
        return started.await()
    }

    private fun showRestartNotice(message: String) {
        restartNoticeJob?.cancel()
        _ui.update { it.copy(noticeMessage = message) }
        restartNoticeJob = scope.launch {
            delay(2_000L)
            _ui.update {
                if (it.noticeMessage == message) it.copy(noticeMessage = null) else it
            }
        }
    }

    private fun formatVideoTargetLabel(width: Int, height: Int): String =
        if (width > 0 && height > 0) "$width\u00D7$height" else "自动"

    /** 存储上限由下一次事件保存后的清理流程读取；这里只负责持久化并同步界面。 */
    fun setStorageLimitMb(limitMb: Int) {
        scope.launch {
            appSettings.setStorageLimitMb(limitMb)
            val latest = runCatching { appSettings.settings.first() }
                .getOrElse { currentSettings.copy(storageLimitMb = limitMb.coerceAtLeast(0)) }
            currentSettings = latest
            _ui.update { it.copy(storageLimitMb = latest.storageLimitMb) }
        }
    }

    /** 把用户选择的目标尺寸映射成相机实际要录的原生尺寸。 */
    private suspend fun resolveRecordingTarget(width: Int, height: Int): Pair<Int, Int> =
        withContext(Dispatchers.IO) {
            runCatching {
                CameraResolutionCatalog.recordingTargetFor(context, width, height, currentSettings.cameraId)
            }.getOrDefault(width to height)
        }

    /** 当前档位不属于本机原生可录档时，返回用户选的目标尺寸（需要录后压缩），否则 null。 */
    private suspend fun resolveCompressionTarget(): Pair<Int, Int>? {
        val width = currentSettings.videoTargetWidth
        val height = currentSettings.videoTargetHeight
        if (width <= 0 || height <= 0) return null
        // 判断依据：目标尺寸是否等于本机"原生可录档"之一。
        // 不能拿 resolveRecordingTarget() 的回显来比——它会把 640×360 当成"能录"并原样回显，
        // 于是被误判成"不需要压缩"（实测就是这个 bug：选了 360p 却只得到 480p 原片）。
        // 相机正忙/已释放时 probe 可能返回空，此时用"原生档白名单"兜底，避免误判成"不需要压缩"
        val knownNative = setOf(3840 to 2160, 1920 to 1080, 1280 to 720, 720 to 480)
        val nativeSizes = runCatching {
            CameraResolutionCatalog.probe(context, currentSettings.cameraId)
                .map { it.width to it.height }
                .toSet()
        }.getOrNull().orEmpty()
        val effectiveNative = if (nativeSizes.isEmpty()) knownNative else nativeSizes
        return if ((width to height) in effectiveNative) null else (width to height)
    }

    /** 事件保存成功后启动独立后台压缩；不占用 sampleJob / recordingMutex。 */
    private fun scheduleCompression(original: EventRecord, targetWidth: Int, targetHeight: Int) {
        if (compressionJobs.containsKey(original.id)) return
        val tempDir = File(context.cacheDir, "transcode")
        val tempFile = File(tempDir, "${original.id}.mp4")

        val job = compressionScope.launch(start = CoroutineStart.LAZY) {
            try {
                tempDir.mkdirs()
                runCatching { tempFile.delete() }
                val success = runCatching {
                    // 调试钩子（仅可调试包生效）：cache 目录下存在 force_transcode_fail 时强制失败，
                    // 用来验证"压缩失败要保留原片并标注"这条安全网。
                    val debuggable =
                        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    val debugFail = debuggable &&
                        File(context.cacheDir, "force_transcode_fail").exists()
                    if (debugFail) {
                        Log.w(TAG, "调试开关：强制压缩失败 ${original.fileName}")
                        false
                    } else {
                        VideoTranscoder.transcode(
                            context = context,
                            sourceUri = Uri.parse(original.uri),
                            targetWidth = targetWidth,
                            targetHeight = targetHeight,
                            outputFile = tempFile
                        )
                    }
                }.onFailure {
                    Log.w(TAG, "压缩 ${original.fileName} 失败", it)
                }.getOrDefault(false)

                if (!success || !tempFile.isFile || tempFile.length() <= 0L) {
                    tempFile.delete()
                    markCompressionFailed(original, targetWidth, targetHeight)
                    return@launch
                }

                val replaced = runCatching {
                    replaceWithCompressed(original, tempFile, targetWidth, targetHeight)
                }.onFailure {
                    Log.w(TAG, "替换压缩成品失败：${original.fileName}", it)
                }.getOrDefault(false)

                if (!replaced) {
                    tempFile.delete()
                    markCompressionFailed(original, targetWidth, targetHeight)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                Log.w(TAG, "后台压缩任务异常：${original.fileName}", t)
                tempFile.delete()
                markCompressionFailed(original, targetWidth, targetHeight)
            } finally {
                tempFile.delete()
                compressionJobs.remove(original.id)
                _ui.update { it.copy(compressionActive = compressionJobs.size) }
            }
        }
        compressionJobs[original.id] = job
        _ui.update { it.copy(compressionActive = compressionJobs.size) }
        job.start()
    }

    /**
     * 两阶段替换，确保失败时原片还在：
     * 先导入成品到临时显示名；索引切换到成品后再删原片；最后把显示名改回原名。
     * 导入失败或成品未变小时，旧 MediaStore 项始终没动。
     */
    private suspend fun replaceWithCompressed(
        original: EventRecord,
        tempFile: File,
        targetWidth: Int,
        targetHeight: Int
    ): Boolean {
        val tempDisplayName = "${original.fileName.removeSuffix(".mp4")}__compressing_${System.currentTimeMillis()}.mp4"
        var newUri: Uri? = null
        var indexUpdated = false
        var oldDeleted = false

        return try {
            val imported = withContext(Dispatchers.IO) {
                tempFile.inputStream().use { input ->
                    storage.importVideo(tempDisplayName, input, "video/mp4")
                }
            }
            newUri = imported
            val newSize = withContext(Dispatchers.IO) {
                storage.sizeOf(imported).takeIf { it > 0L } ?: tempFile.length()
            }
            if (newSize <= 0L) {
                withContext(Dispatchers.IO) { storage.deleteVideo(imported) }
                return false
            }
            if (original.sizeBytes > 0L && newSize >= original.sizeBytes) {
                Log.i(TAG, "压缩成品没有变小（$newSize >= ${original.sizeBytes}），保留原片")
                withContext(Dispatchers.IO) { storage.deleteVideo(imported) }
                return false
            }

            val compressedRecord = original.copy(
                uri = imported.toString(),
                sizeBytes = newSize,
                videoWidth = targetWidth,
                videoHeight = targetHeight,
                compressed = true,
                compressFailed = false,
                targetWidth = targetWidth,
                targetHeight = targetHeight
            )
            if (!eventStore.update(compressedRecord)) {
                // 用户在这期间删除了事件：不把已删记录写回来。
                withContext(Dispatchers.IO) { storage.deleteVideo(imported) }
                return false
            }
            indexUpdated = true

            val oldUri = Uri.parse(original.uri)
            val deleted = withContext(Dispatchers.IO) { storage.deleteVideo(oldUri) }
            if (!deleted) {
                Log.w(TAG, "删除原片失败，回滚为原始记录")
                val rolledBack = eventStore.update(original)
                if (rolledBack) {
                    withContext(Dispatchers.IO) { storage.deleteVideo(imported) }
                } else {
                    Log.e(TAG, "回滚索引失败，保留新文件以避免索引指向已删除文件")
                }
                return false
            }
            oldDeleted = true

            // 原片已经删了，成品必须保留。重命名只是显示名，失败也继续提交。
            runCatching {
                withContext(Dispatchers.IO) {
                    if (!storage.renameVideo(imported, original.fileName)) {
                        Log.w(TAG, "压缩成品重命名回原名失败，保留临时显示名")
                    }
                }
            }.onFailure { Log.w(TAG, "压缩成品重命名异常", it) }

            refreshEvents()
            val savedMb = (original.sizeBytes - newSize).coerceAtLeast(0L) / (1024.0 * 1024.0)
            _ui.update {
                it.copy(
                    noticeMessage = "已压缩为 ${targetWidth}\u00D7$targetHeight（省 ${formatMegabytes(savedMb)} MB）"
                )
            }
            runCatching {
                Notifier.notifyEvent(
                    context,
                    "压缩完成",
                    "${original.fileName} → ${targetWidth}\u00D7$targetHeight，省 ${formatMegabytes(savedMb)} MB"
                )
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "压缩成品入库失败：${original.fileName}", t)
            if (!oldDeleted) {
                if (indexUpdated) {
                    runCatching { eventStore.update(original) }
                }
                newUri?.let { uri ->
                    runCatching { withContext(Dispatchers.IO) { storage.deleteVideo(uri) } }
                }
            }
            false
        }
    }

    private suspend fun markCompressionFailed(
        original: EventRecord,
        targetWidth: Int,
        targetHeight: Int
    ) {
        val current = eventStore.load().firstOrNull { it.id == original.id } ?: return
        val failed = current.copy(
            compressed = false,
            compressFailed = true,
            targetWidth = targetWidth,
            targetHeight = targetHeight
        )
        if (eventStore.update(failed)) {
            refreshEvents()
            _ui.update { it.copy(noticeMessage = "压缩失败，已保留原始视频") }
            runCatching {
                Notifier.notifyEvent(
                    context,
                    "压缩失败",
                    "${failed.fileName} 压缩失败，已保留原始视频"
                )
            }
        }
    }

    private fun formatMegabytes(value: Double): String =
        String.format(Locale.US, "%.1f", value)

    private suspend fun performRecording(reason: String) {
        if (_ui.value.cameraRestarting) return
        if (!recordingMutex.tryLock()) {
            _ui.update { it.copy(noticeMessage = "正在处理上一条事件，请稍候") }
            return
        }
        try {
            performRecordingLocked(reason)
        } finally {
            recordingMutex.unlock()
        }
    }

    private suspend fun performRecordingLocked(reason: String) {
        if (!storage.hasEnoughSpace()) {
            _ui.update {
                it.copy(
                    state = RecorderState.SAMPLING,
                    noticeMessage = "剩余空间不足 500 MB（当前 ${storage.freeSpaceMb()} MB），已跳过录像，请先清理存储。"
                )
            }
            runCatching {
                Notifier.notifyEvent(
                    context,
                    "空间不足，已跳过录像",
                    "剩余 ${storage.freeSpaceMb()} MB，请先清理存储"
                )
            }
            return
        }

        val usePreroll = PrerollSettings.isEnabled()
        // 录制开始前固定本次压缩目标，避免录制期间用户改设置影响已开录的这条。
        val compressionTarget = if (suppressAutoCompression) {
            null
        } else {
            runCatching { resolveCompressionTarget() }
                .onFailure { Log.w(TAG, "resolve compression target failed", it) }
                .getOrNull()
        }
        val triggerAt = System.currentTimeMillis()
        val baseName = "Event_" + nameFormat.format(Date(triggerAt))
        val uniqueName = storage.uniqueVideoName(baseName)
        val durationMs = (recordingDurationOverrideMs ?: (currentSettings.recordDurationSec * 1000L))
        val postFile = File(camera.cacheDirectory, "event_post_${UUID.randomUUID()}.mp4")
        val mergedFile = File(camera.cacheDirectory, "event_merge_${UUID.randomUUID()}.mp4")
        var prerollFiles: List<File> = emptyList()
        var imported: ImportedVideo? = null
        var hadPreroll = false
        var missingPrerollNotice: String? = null
        var postDurationMs = 0L
        var savedOk = false

        _ui.update {
            it.copy(
                state = RecorderState.RECORDING,
                statusText = if (usePreroll) {
                    "录像中  ${uniqueName}.mp4  后置 ${durationMs / 1000} 秒"
                } else {
                    "录像中  ${uniqueName}.mp4  ${durationMs / 1000} 秒"
                },
                noticeMessage = reason
            )
        }

        try {
            if (usePreroll) {
                prerollFiles = prerollRecorder.stopAndTakeSegments()
            } else {
                prerollRecorder.stopAndClear()
            }

            val postResult = cameraMutex.withLock {
                camera.recordSegmentToFile(postFile, durationMs, requireImageCapture = false)
            }
            val postVideo = postResult.getOrElse { throw it }
            postDurationMs = postVideo.durationMs
            _ui.update { it.copy(state = RecorderState.SAVING, statusText = "保存中") }

            if (usePreroll && prerollFiles.isNotEmpty()) {
                _ui.update { it.copy(state = RecorderState.SAVING, statusText = "正在合并事发前与事发后画面") }
                val concat = runCatching {
                    Mp4Concat.concat(prerollFiles + postFile, mergedFile)
                }
                if (concat.isSuccess) {
                    val result = concat.getOrThrow()
                    hadPreroll = result.includedInputIndexes.any { it in prerollFiles.indices }
                    if (!hadPreroll) missingPrerollNotice = "本次未包含前置画面"
                    imported = importCachedVideo(
                        result.file,
                        "$uniqueName.mp4",
                        result.durationMs
                    )
                } else {
                    Log.w(TAG, "预录拼接失败，降级为仅事发后视频", concat.exceptionOrNull())
                    missingPrerollNotice = "拼接前置画面失败，本次未包含前置画面"
                }
            } else if (usePreroll) {
                missingPrerollNotice = "本次未包含前置画面"
            }

            if (imported == null) {
                imported = importCachedVideo(postFile, "$uniqueName.mp4", postDurationMs)
            }
            val savedVideo = imported ?: error("写入媒体库失败")

            val recordingResolution = camera.recordingResolution
            // 这条录像带音轨时顺手算一次声纹，和「只听」那边同一套口径
            val recordingSpeaker = withContext(Dispatchers.IO) {
                recognizeSpeakerFrom(savedVideo.uri)
            }
            val aiUi = _ui.value
            val aiSummary = aiUi.aiSummary
            val record = EventRecord(
                id = UUID.randomUUID().toString(),
                fileName = "$uniqueName.mp4",
                uri = savedVideo.uri.toString(),
                createdAtMs = triggerAt,
                durationMs = savedVideo.durationMs,
                sizeBytes = savedVideo.sizeBytes,
                trigger = reason,
                hadPreroll = hadPreroll,
                videoWidth = recordingResolution?.width ?: 0,
                videoHeight = recordingResolution?.height ?: 0,
                aiLabel = aiSummary,   // 录制这一刻的分析结论（没有分析器时为 null）
                personCount = aiUi.aiPersonCount ?: extractPersonCount(aiSummary),
                faceCount = aiUi.aiFaceCount ?: extractFaceCount(aiSummary),
                faceName = if (currentSettings.faceRecognition) {
                    aiUi.aiFaceName ?: extractFaceName(aiSummary)
                } else {
                    null
                },
                faceScore = if (currentSettings.faceRecognition) aiUi.aiFaceScore else null,
                speakerName = recordingSpeaker
            )
            eventStore.add(record)
            com.example.visualrecorder.ai.AiOutbox.append(record)

            lastSavedEventId = record.id
            savedOk = true
            val cleanedCount = runCatching { enforceStorageLimit(record.id) }
                .onFailure { Log.w(TAG, "保存后自动清理失败", it) }
                .getOrDefault(0)
            refreshEvents()
            cooldownUntilElapsed = SystemClock.elapsedRealtime() + COOLDOWN_MS
            val savedNotice = when {
                hadPreroll -> "已保存 $uniqueName.mp4（${savedVideo.durationMs / 1000} 秒，含事发前约 10 秒）"
                missingPrerollNotice != null -> "已保存 $uniqueName.mp4（${savedVideo.durationMs / 1000} 秒；$missingPrerollNotice）"
                else -> "已保存 $uniqueName.mp4（${savedVideo.durationMs / 1000} 秒）"
            }
            val cleanupNotice = if (cleanedCount > 0) {
                "；已自动清理 $cleanedCount 条最旧事件"
            } else {
                ""
            }
            val compressionNotice = compressionTarget?.let { (width, height) ->
                "；正在后台压缩为 ${width}\u00D7$height\u2026"
            } ?: ""
            _ui.update {
                it.copy(
                    state = RecorderState.SAMPLING,
                    statusText = "已保存，恢复采样",
                    noticeMessage = savedNotice + cleanupNotice + compressionNotice
                )
            }
            // 通知：录制完成 +（如有）自动清理
            runCatching { Notifier.notifyEvent(context, "目-MU 录制完成", savedNotice.removePrefix("已保存 ")) }
            if (cleanedCount > 0) {
                runCatching {
                    Notifier.notifyEvent(
                        context,
                        "存储已满，自动清理",
                        "已删除 $cleanedCount 条最旧事件以腾出空间"
                    )
                }
            }
            if (compressionTarget != null) {
                scheduleCompression(record, compressionTarget.first, compressionTarget.second)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "录像/保存失败", t)
            if (running) {
                _ui.update {
                    it.copy(
                        state = RecorderState.SAMPLING,
                        statusText = "录像失败，继续采样",
                        noticeMessage = "录像或保存失败：${t.message ?: "未知错误"}（事件未写入列表）"
                    )
                }
            }
        } finally {
            prerollFiles.forEach { file -> runCatching { file.delete() } }
            runCatching { postFile.delete() }
            runCatching { mergedFile.delete() }
            prerollRecorder.deleteSegments(prerollFiles)

            if (running && savedOk) {
                val recheck = runCatching {
                    cameraMutex.withLock { camera.captureBitmap() }
                }.getOrNull()
                referenceSignature = recheck?.let {
                    val sig = ImageComparator.fromBitmap(it)
                    it.recycle()
                    sig
                }
                val intervalMs = currentSettings.sampleIntervalSec * 1000L
                nextSampleElapsed = SystemClock.elapsedRealtime() + intervalMs
                _ui.update { it.copy(state = RecorderState.SAMPLING) }
                syncPrerollForSampling()
            }
        }
    }

    /**
     * 保存成功后按总容量清理最旧事件，始终保留刚保存的那条，并至少保留 1 条。
     * MediaStore 文件、事件索引、缩略图缓存都在 Dispatchers.IO 上一起清理。
     */
    private suspend fun enforceStorageLimit(keepId: String): Int = withContext(Dispatchers.IO) {
        val latestSettings = runCatching { appSettings.settings.first() }
            .getOrElse { currentSettings }
        val limitMb = latestSettings.storageLimitMb
        if (limitMb <= 0) return@withContext 0

        val limitBytes = limitMb.toLong() * 1024L * 1024L
        val snapshot = eventStore.load()
        if (snapshot.isEmpty()) return@withContext 0
        var totalBytes = snapshot.sumOf { it.sizeBytes.coerceAtLeast(0L) }
        if (totalBytes <= limitBytes) return@withContext 0

        val remaining = snapshot.toMutableList()
        val toDelete = ArrayList<EventRecord>()
        while (totalBytes > limitBytes && remaining.size > 1) {
            val oldest = remaining.asSequence()
                // 当前监控批次的分段必须保护：它们是待拼接的素材，删了就等于丢录像
                .filter { it.id != keepId && it.id !in monitorBatchIds }
                .minByOrNull { it.createdAtMs }
                ?: break
            remaining.removeAll { it.id == oldest.id }
            totalBytes -= oldest.sizeBytes.coerceAtLeast(0L)
            toDelete.add(oldest)
        }

        val thumbnailDir = File(camera.cacheDirectory, "thumbs")
        toDelete.forEach { event ->
            runCatching {
                val uri = Uri.parse(event.uri)
                storage.deleteVideo(uri)
            }.onFailure { Log.w(TAG, "自动清理视频失败：${event.fileName}", it) }
            runCatching {
                val thumbnail = File(thumbnailDir, "${event.fileName}.jpg")
                if (thumbnail.exists()) thumbnail.delete()
            }.onFailure { Log.w(TAG, "自动清理缩略图失败：${event.fileName}", it) }
        }
        if (toDelete.isNotEmpty()) {
            eventStore.removeMany(toDelete.mapTo(HashSet()) { it.id })
        }
        if (toDelete.isNotEmpty()) {
            Log.i(TAG, "超出 ${limitMb}MB，自动清理 ${toDelete.size} 条最旧事件")
        }
        toDelete.size
    }

    private suspend fun importCachedVideo(file: File, displayName: String, durationMs: Long): ImportedVideo {
        return withContext(Dispatchers.IO) {
            val uri = file.inputStream().use { input ->
                storage.importVideo(displayName, input, "video/mp4")
            }
            val actualSize = storage.sizeOf(uri).takeIf { it > 0L } ?: file.length()
            ImportedVideo(uri, durationMs.coerceAtLeast(0L), actualSize)
        }
    }

    private fun cleanupStaleEventTemps() {
        runCatching {
            camera.cacheDirectory.listFiles()?.forEach { file ->
                if (file.name.startsWith("event_post_") || file.name.startsWith("event_merge_")) {
                    file.delete()
                }
            }
        }
    }

    private suspend fun syncPrerollForSampling() {
        if (!running) return
        // 监控模式下录像通道归监控录制独占，不启动预录
        if (monitorActive) return
        if (PrerollSettings.isEnabled()) {
            if (!prerollRecorder.isRunning()) {
                prerollRecorder.start(scope)
            }
        } else if (prerollRecorder.isRunning()) {
            prerollRecorder.stopAndClear()
        }
    }

    /**
     * 开启/关闭「监控直播」。开启前会取消采样与录像、等待相机用例释放，
     * 然后独占相机绑定 ImageAnalysis；关闭后只释放直播用例，不自动恢复采样。
     */
    fun toggleLive(enabled: Boolean) {
        if (enabled) {
            powerGuardPauseReason()?.let { reason ->
                _ui.update { it.copy(noticeMessage = "电量守护已暂停（${reason.text}），暂时不能开启直播") }
                return
            }
        }
        // 只开「实时查看」而没点守候时，也要允许熄屏继续：否则锁屏就会被当成"切后台"而停掉
        backgroundWatchAllowed = enabled
        liveToggleJob?.cancel()
        liveToggleJob = scope.launch {
            cameraTargetChangeMutex.withLock {
                if (enabled == _ui.value.liveActive) return@withLock
                if (_ui.value.cameraRestarting) {
                    _ui.update { it.copy(noticeMessage = "相机正在切换，请稍候再试") }
                    return@withLock
                }
                if (enabled) {
                    startLiveLocked()
                } else {
                    stopLiveLocked()
                }
            }
        }
    }

    /** 是否处于"熄屏也要继续"的状态（守候 / 直播 / 连续录制都算）。宿主据此决定要不要关掉共享端口。 */
    fun isBackgroundWatchActive(): Boolean =
        backgroundWatchAllowed && (running || _ui.value.liveActive || monitorActive)

    /** 当前是否真的在跑采样 / 变化才录 / 只听（供 PowerGuard 判断要暂停/恢复什么）。 */
    fun isSamplingActive(): Boolean =
        running || sampleJob?.isActive == true ||
            audioOnlyRecorder.isRecording() || audioSegmentJob?.isActive == true

    /** 电量守护当前是否暂停；返回暂停原因（否则 null）。 */
    private fun powerGuardPauseReason(): com.example.visualrecorder.power.PauseReason? {
        val guard = (context.applicationContext as? MuApplication)?.powerGuard ?: return null
        return if (guard.isPaused()) guard.snapshot.value.pauseReason else null
    }

    /** 共享服务通过这个入口取最新 JPEG；未直播或尚未收到帧时返回 null。 */
    fun latestLiveFrame(): ByteArray? = liveSnapshotSource.latestJpeg()

    // ---------------- USB 外接（给电脑当麦克风/摄像头；仅回环 8935） ----------------

    /** AttachServer 取最新外接画面（与监控直播共用唯一 liveSnapshotSource 实例）。 */
    override fun latestAttachFrame(): ByteArray? = liveSnapshotSource.latestJpeg()

    override fun attachActiveFlag(): Boolean = attachActive

    override fun attachCameraId(): String = currentSettings.cameraId

    /** 服务启动失败（缺权限 / 锁屏 / 后台限制）时由 MuApplication 回调：清状态并提示中文错误。 */
    override fun onUsbAttachFailure(message: String) {
        attachActive = false
        (context.applicationContext as? MuApplication)?.let { app ->
            app.usbAttachActive.set(false)
            app.usbAttachError = message
            runCatching { app.attachServer.stop() }
        }
        _ui.update {
            it.copy(
                usbAttachActive = false,
                usbAttachError = message,
                noticeMessage = message
            )
        }
        onUsbAttachMessage?.invoke(message)
    }

    /**
     * 开启/关闭「USB 外接（给电脑当麦克风/摄像头）」；不落盘，App 重启不自动开。
     *
     * 开：检查 RECORD_AUDIO（缺则回调发起权限请求并返回中文错误，不置 active）→ backgroundWatchAllowed=true →
     *     attachActive=true → 起 AttachService（FGS 9202，通知带停止按钮）→ 起 AttachServer（127.0.0.1:8935）
     *     → 尝试按需绑定相机（失败不阻塞开启，hello 会如实报告 camera.available=false + 中文错误）。
     * 关：attachActive=false → ui=false → 条件停 liveSnapshotSource / LiveAudioSource → 停服务与 8935。
     */
    override suspend fun setUsbAttach(on: Boolean): Result<Unit> {
        val app = context.applicationContext as? MuApplication
        if (!on) {
            attachActive = false
            app?.usbAttachActive?.set(false)
            app?.let {
                it.usbAttachStopCount = it.usbAttachStopCount + 1
                it.usbAttachError = null
            }
            _ui.update { it.copy(usbAttachActive = false, usbAttachError = null) }
            val ui = _ui.value
            // 仅在直播没在用、也没采样/监控时才停唯一 liveSnapshotSource
            if (!ui.liveActive && !running && !monitorActive) {
                liveSnapshotSource.stop()
            }
            // 仅当共享服务没在跑且没有其它订阅者时才真正停麦
            if (app != null && !app.shareServer.isRunning && LiveAudioSource.subscriberCount() == 0) {
                LiveAudioSource.stop()
            }
            app?.attachServer?.stop()
            AttachService.stop(context)
            return Result.success(Unit)
        }

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            val message = "未授予麦克风权限"
            _ui.update { it.copy(usbAttachActive = false, usbAttachError = message) }
            app?.usbAttachError = message
            val request = onRequestUsbAttachAudioPermission
            if (request != null) {
                withContext(Dispatchers.Main.immediate) {
                    runCatching { request() }
                }
            }
            return Result.failure(IllegalStateException(message))
        }

        // 开启（幂等）：状态先置进程级，再起服务与 8935
        backgroundWatchAllowed = true
        attachActive = true
        app?.usbAttachActive?.set(true)
        app?.let {
            it.usbAttachError = null
            it.usbAttachStartCount = it.usbAttachStartCount + 1
        }
        _ui.update { it.copy(usbAttachActive = true, usbAttachError = null) }

        val service = AttachService.start(context)
        if (service.isFailure) {
            val message = "USB 外接服务启动失败：${service.exceptionOrNull()?.message ?: "未知原因"}"
            attachActive = false
            app?.usbAttachActive?.set(false)
            app?.usbAttachError = message
            _ui.update {
                it.copy(usbAttachActive = false, usbAttachError = message, noticeMessage = message)
            }
            onUsbAttachMessage?.invoke(message)
            return Result.failure(IllegalStateException(message))
        }

        if (app != null) {
            val started = app.attachServer.start()
            if (started.isFailure) {
                val message = started.exceptionOrNull()?.message ?: "USB 外接端口 8935 启动失败"
                attachActive = false
                app.usbAttachActive.set(false)
                app.usbAttachError = message
                _ui.update {
                    it.copy(usbAttachActive = false, usbAttachError = message, noticeMessage = message)
                }
                AttachService.stop(context)
                onUsbAttachMessage?.invoke(message)
                return Result.failure(IllegalStateException(message))
            }
        }

        // 相机按需绑定：失败不阻塞外接开启（录制占用等由 hello / 相机请求如实返回中文错误）
        runCatching { ensureAttachCamera() }
            .onFailure { Log.w(TAG, "USB 外接开启后首绑相机失败（将由相机请求重试）", it) }
        return Result.success(Unit)
    }

    /**
     * 按需确保外接相机在出帧（幂等）：
     *  - 已 running（含直播在用的同一实例）→ 成功；
     *  - 录制占用 / 正在切镜头 / 监控中 → 失败「手机正在录制/值守，相机被占用」；
     *  - 否则用唯一 liveSnapshotSource 绑定当前选中镜头；不写 liveActive/statusText、不发直播通知。
     */
    override suspend fun ensureAttachCamera(): Result<Unit> =
        cameraTargetChangeMutex.withLock { ensureAttachCameraLocked() }

    /** 调用方必须已持 cameraTargetChangeMutex（setCamera 内部复用它，避免重入死锁）。 */
    private suspend fun ensureAttachCameraLocked(): Result<Unit> {
        if (liveSnapshotSource.isRunning()) return Result.success(Unit)
        if (!attachActive) {
            return Result.failure(IllegalStateException("手机界面已关闭"))
        }
        val ui = _ui.value
        if (ui.cameraRestarting) {
            return Result.failure(IllegalStateException("相机正在切换，请稍候"))
        }
        if (ui.state == RecorderState.RECORDING || monitorActive) {
            return Result.failure(IllegalStateException("手机正在录制/值守，相机被占用"))
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return Result.failure(IllegalStateException("未授予相机权限"))
        }
        if (!recordingMutex.tryLock()) {
            return Result.failure(IllegalStateException("手机正在录制/值守，相机被占用"))
        }
        return try {
            // 拿锁后再判一次，防止「点外接的同时开始录像」竞态
            val latest = _ui.value
            if (latest.cameraRestarting || latest.state == RecorderState.RECORDING || monitorActive) {
                Result.failure(IllegalStateException("手机正在录制/值守，相机被占用"))
            } else {
                runCatching {
                    liveSnapshotSource.start(context, lifecycleOwner, camera, currentSettings.cameraId)
                }.fold(
                    onSuccess = { Result.success(Unit) },
                    onFailure = { t ->
                        Log.w(TAG, "USB 外接相机启动失败", t)
                        Result.failure(IllegalStateException("相机启动失败：${t.message ?: "未知错误"}", t))
                    }
                )
            }
        } finally {
            recordingMutex.unlock()
        }
    }

    private suspend fun startLiveLocked() {
        _ui.update {
            it.copy(
                cameraRestarting = true,
                liveActive = false,
                state = RecorderState.INITIALIZING,
                statusText = "正在关闭采样并启动监控直播",
                similarityPercent = null,
                countdownMs = 0L,
                errorMessage = null,
                noticeMessage = null,
                needsRestart = false
            )
        }
        try {
            stopGeneration++
            running = false
            val oldSampleJob = sampleJob
            sampleJob = null
            oldSampleJob?.cancel()
            oldSampleJob?.join()

            val oldManualJob = manualRecordingJob
            manualRecordingJob = null
            oldManualJob?.cancel()
            oldManualJob?.join()

            nextSampleElapsed = 0L
            runCatching { prerollRecorder.stopAndClear() }
                .onFailure { Log.w(TAG, "启动直播前停止预录失败", it) }
            // 与录像共用同一把锁，确认没有正在写入的分段后才释放相机。
            recordingMutex.withLock {
                cameraMutex.withLock {
                    camera.release()
                }
            }
            referenceSignature = null
            liveSnapshotSource.stop()
            liveSnapshotSource.start(context, lifecycleOwner, camera, currentSettings.cameraId)
            _ui.update {
                it.copy(
                    liveActive = true,
                    cameraRestarting = false,
                    state = RecorderState.IDLE,
                    statusText = "监控直播中：电脑可在共享页查看画面",
                    similarityPercent = null,
                    countdownMs = 0L,
                    cooldownRemainingMs = 0L,
                    errorMessage = null,
                    noticeMessage = null,
                    needsRestart = false
                )
            }
        } catch (cancelled: CancellationException) {
            liveSnapshotSource.stop()
            _ui.update {
                it.copy(
                    liveActive = false,
                    cameraRestarting = false,
                    state = RecorderState.IDLE,
                    statusText = "监控直播启动已取消，相机已释放"
                )
            }
            throw cancelled
        } catch (t: Throwable) {
            Log.w(TAG, "启动监控直播失败", t)
            liveSnapshotSource.stop()
            _ui.update {
                it.copy(
                    liveActive = false,
                    cameraRestarting = false,
                    state = RecorderState.ERROR,
                    statusText = "监控直播启动失败",
                    errorMessage = "无法启动监控直播：${t.message ?: "未知错误"}\n请检查相机权限，或确认相机没有被其他应用占用。",
                    needsRestart = false
                )
            }
        }
    }

    private fun stopLiveLocked() {
        liveSnapshotSource.stop()
        _ui.update {
            it.copy(
                liveActive = false,
                cameraRestarting = false,
                state = RecorderState.IDLE,
                statusText = "监控直播已关闭，相机已释放",
                similarityPercent = null,
                countdownMs = 0L,
                cooldownRemainingMs = 0L,
                errorMessage = null,
                noticeMessage = null,
                needsRestart = false
            )
        }
    }

    fun stop() {
        // 只听模式：把这一条录音收尾入库，然后什么都不用停（相机本来就没起）
        if (audioOnlyRecorder.isRecording()) {
            stopAudioOnly()
            backgroundWatchAllowed = false
            return
        }
        // 用户主动停止：解除后台豁免，之后切后台正常释放相机
        backgroundWatchAllowed = false
        stopGeneration++
        restartNoticeJob?.cancel()
        liveToggleJob?.cancel()
        liveToggleJob = null
        liveSnapshotSource.stop()
        running = false
        sampleJob?.cancel()
        sampleJob = null
        manualRecordingJob?.cancel()
        manualRecordingJob = null
        nextSampleElapsed = 0L
        scope.launch {
            prerollRecorder.stopAndClear()
            cameraMutex.withLock { camera.release() }
            referenceSignature = null
            _ui.update {
                it.copy(
                    state = RecorderState.IDLE,
                    statusText = "已停止，相机已释放",
                    similarityPercent = null,
                    countdownMs = 0L,
                    errorMessage = null,
                    cameraRestarting = false,
                    liveActive = false,
                    needsRestart = false
                )
            }
        }
    }

    fun onHostStopped() {
        // 值守期间（用户点了「开始值守」或「监控直播」）不因为切后台/锁屏就停：
        // 相机绑在 Application 上，进程由前台服务保活，继续采样/录像。
        if (backgroundWatchAllowed && (running || _ui.value.liveActive || monitorActive || attachActive)) {
            Log.i(TAG, "宿主进入后台，但值守/直播/USB 外接中：保持相机与麦克风不中断")
            return
        }
        stopGeneration++
        restartNoticeJob?.cancel()
        liveToggleJob?.cancel()
        liveToggleJob = null
        val wasRunning = sampleJob?.isActive == true || running
        val wasLive = _ui.value.liveActive
        liveSnapshotSource.stop()
        running = false
        sampleJob?.cancel()
        sampleJob = null
        manualRecordingJob?.cancel()
        manualRecordingJob = null
        nextSampleElapsed = 0L
        scope.launch {
            prerollRecorder.stopAndClear()
            cameraMutex.withLock { camera.release() }
            referenceSignature = null
            _ui.update {
                it.copy(
                    state = RecorderState.IDLE,
                    statusText = when {
                        wasLive -> "已切到后台，监控直播已停止"
                        wasRunning -> "已切到后台，采样已停止"
                        else -> it.statusText
                    },
                    similarityPercent = null,
                    countdownMs = 0L,
                    cameraRestarting = false,
                    liveActive = false,
                    needsRestart = wasRunning
                )
            }
        }
    }

    fun deleteEvent(event: EventRecord) {
        compressionJobs.remove(event.id)?.cancel()
        scope.launch {
            val deleted = withContext(Dispatchers.IO) {
                val uri = runCatching { Uri.parse(event.uri) }.getOrNull()
                val mediaDeleted = uri != null && storage.deleteVideo(uri)
                runCatching {
                    val thumbnail = File(File(camera.cacheDirectory, "thumbs"), "${event.fileName}.jpg")
                    if (thumbnail.exists()) thumbnail.delete()
                }
                mediaDeleted
            }
            eventStore.remove(event.id)
            refreshEvents()
            _ui.update {
                it.copy(
                    noticeMessage = if (deleted) "已删除 ${event.fileName}" else "${event.fileName} 已不在媒体库中，已从列表移除"
                )
            }
        }
    }

    /** 监控模式：循环调用已经验证过的录制流程，按段保存；停止后把本批次拼接成一条。 */
    fun startMonitor(segmentSeconds: Int = 60) {
        Log.i(TAG, "startMonitor called, segmentSeconds=$segmentSeconds")
        powerGuardPauseReason()?.let { reason ->
            _ui.update { it.copy(noticeMessage = "电量守护已暂停（${reason.text}），暂时不能开始录制") }
            return
        }
        if (MonitorState.active) return
        MonitorState.begin(null)
        monitorSegmentSeconds = segmentSeconds
        // 0 = 不限时：单段一直录，直到用户点停止或空间不足（停止时由 stopMonitor 收尾）
        val unlimited = segmentSeconds <= com.example.visualrecorder.settings.RecorderSettings.MONITOR_SEGMENT_UNLIMITED
        recordingDurationOverrideMs = if (unlimited) UNLIMITED_RECORD_MS else segmentSeconds * 1000L
        suppressAutoCompression = true   // 监控期间只录不压，避免与录像抢编码器
        _ui.update {
            it.copy(
                monitorActive = true,
                monitorSegments = 0,
                statusText = if (unlimited) "连续录制中（不限时）" else "监控录制中（每段 $segmentSeconds 秒）",
                noticeMessage = if (unlimited) {
                    "连续录制已开始：一直录到点「停止」或空间不足"
                } else {
                    "监控模式已开始：按段录制，停止后自动拼接"
                }
            )
        }
        monitorJob = monitorScope.launch {
            // 先在协程里解析压缩目标（suspend），再决定合并后是否压缩
            MonitorState.compressTarget = runCatching { resolveCompressionTarget() }.getOrNull()
            // 确保相机与采样已就绪（录制流程依赖它们）
            if (!running) start()
            delay(2500)
            var index = 0
            while (monitorActive) {
                // 磁盘空间不足时主动停下并提示，避免录到一半写不进去
                val freeBytes = runCatching { android.os.StatFs(android.os.Environment.getExternalStorageDirectory().absolutePath).availableBytes }.getOrDefault(Long.MAX_VALUE)
                if (freeBytes in 1 until 500L * 1024 * 1024) {
                    val freeMb = freeBytes / (1024 * 1024)
                    Log.w(TAG, "monitor stop: only ${freeMb}MB free")
                    MonitorState.requestStop()
                    _ui.update { it.copy(noticeMessage = "存储空间只剩 ${freeMb} MB，已停止监控并合并") }
                    break
                }
                Log.i(TAG, "monitor loop tick: active=$monitorActive uiActive=${_ui.value.monitorActive} segs=${monitorBatchIds.size} running=$running")
                index++
                _ui.update { it.copy(statusText = "正在录第 $index 段…") }
                runCatching { performRecording("监控模式第 $index 段") }
                    .onFailure { Log.w(TAG, "monitor segment failed", it) }
                lastSavedEventId?.let { id ->
                    if (!monitorBatchIds.contains(id)) monitorBatchIds.add(id)
                }
                _ui.update { it.copy(monitorSegments = monitorBatchIds.size) }
                if (!monitorActive) break
                delay(400)
            }
            recordingDurationOverrideMs = null
            suppressAutoCompression = false
            val ids = monitorBatchIds.toList()
            if (ids.isEmpty()) {
                _ui.update {
                    it.copy(monitorActive = false, statusText = "监控录制结束（没有分段）", noticeMessage = "监控录制没有产生可用文件")
                }
                return@launch
            }
            if (ids.size == 1) {
                // 不限时模式只会有一段：它本身就是一整条，不再拼接
                val only = runCatching { eventStore.load().firstOrNull { it.id == ids.first() } }.getOrNull()
                val savedName = only?.fileName ?: "录像"
                _ui.update {
                    it.copy(
                        monitorActive = false,
                        monitorSegments = 0,
                        statusText = "连续录制已结束",
                        noticeMessage = "已保存 $savedName"
                    )
                }
                runCatching { Notifier.notifyEvent(context, "连续录制结束", "已保存 $savedName") }
                MonitorState.finish()
                Log.i(TAG, "monitor loop ended: single segment, skip concat, file=$savedName")
                return@launch
            }
            _ui.update { it.copy(statusText = "正在拼接 ${ids.size} 段…") }
            val merged = runCatching { concatBatch(ids, MonitorState.compressTarget) }.getOrNull()
            Log.i(TAG, "monitor loop ended, start concat, ids=${ids.size}")
            // 一句话总结：本段多长、几次有变化（把时间轴上的信息说成人话）
            val summary = runCatching {
                val snapshot = eventStore.load()
                val segs = snapshot.filter { it.id in ids }
                val mergedRecord = snapshot.firstOrNull { it.fileName == merged }
                buildBatchSummary(
                    segments = segs,
                    mergedName = merged,
                    mergedDurationMs = mergedRecord?.durationMs ?: 0L
                )
            }.getOrNull().orEmpty()
            _ui.update {
                it.copy(
                    monitorActive = false,
                    monitorSegments = 0,
                    statusText = "监控录制已结束",
                    noticeMessage = if (merged != null) {
                        "已拼接为 $merged（${ids.size} 段）$summary"
                    } else {
                        "拼接失败，分段已保留"
                    }
                )
            }
            runCatching {
                Notifier.notifyEvent(
                    context,
                    "监控录制结束",
                    if (merged != null) "已拼接为 $merged$summary" else "拼接失败，分段已保留"
                )
            }
            MonitorState.finish()


        }
    }


    /**
     * 把同一批次的事件拼成一条：
     * 逐个把媒体库文件复制到缓存 → Mp4Concat 无损拼接 → 导入媒体库为一条新事件 → 删除原分段（文件+索引）。
     * 中途失败则保留分段，不影响用户已有数据。
     */
    private suspend fun concatBatch(ids: List<String>, compressTo: Pair<Int, Int>? = null): String? {
        // 关键：这些分段可能还在后台压缩队列里。分辨率不统一时拼接会失败，
        // 所以先等它们的压缩任务结束（最多 5 分钟），再开始拼接。
        val deadline = System.currentTimeMillis() + 5 * 60 * 1000L
        while (compressionJobs.keys.any { it in ids } && System.currentTimeMillis() < deadline) {
            _ui.update { it.copy(statusText = "等待 ${compressionJobs.keys.count { k -> k in ids }} 段压缩完成…") }
            kotlinx.coroutines.delay(1000)
        }
        val events = eventStore.load().filter { it.id in ids }.sortedBy { it.createdAtMs }
        if (events.isEmpty()) return null
        val tempFiles = mutableListOf<File>()
        try {
            withContext(Dispatchers.IO) {
                events.forEach { event ->
                    val uri = Uri.parse(event.uri)
                    val target = File(camera.cacheDirectory, "batch_${event.id}.mp4")
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    if (target.exists() && target.length() > 0) tempFiles.add(target)
                }
            }
            if (tempFiles.isEmpty()) return null
            val mergedFile = File(camera.cacheDirectory, "batch_merged_${UUID.randomUUID()}.mp4")
            val concat = withContext(Dispatchers.IO) { Mp4Concat.concat(tempFiles, mergedFile) }
            if (!mergedFile.exists() || mergedFile.length() <= 0L) return null

            // 合并后统一压缩一次（监控期间故意不逐段压，避免与录像抢编码器）
            var finalFile = mergedFile
            var finalWidth = events.firstOrNull()?.videoWidth ?: 0
            var finalHeight = events.firstOrNull()?.videoHeight ?: 0
            var wasCompressed = false
            val targetForCompress = compressTo
            val needsCompress = targetForCompress != null &&
                (finalWidth > targetForCompress.first || finalHeight > targetForCompress.second)
            if (needsCompress) {
                val (w, h) = targetForCompress!!
                val outFile = File(camera.cacheDirectory, "batch_compressed_${UUID.randomUUID()}.mp4")
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        VideoTranscoder.transcode(context, Uri.fromFile(mergedFile), w, h, outFile)
                    }
                }.getOrNull()
                if (ok != null && outFile.exists() && outFile.length() > 0L) {
                    mergedFile.delete()
                    finalFile = outFile
                    finalWidth = w
                    finalHeight = h
                    Log.i(TAG, "合并后压缩完成：${finalFile.length()} 字节 -> ${w}x${h}")
                } else {
                    Log.w(TAG, "合并后压缩失败，保留合并原片")
                }
            } else if (compressTo != null) {
                Log.i(TAG, "合并结果已是目标尺寸 ${finalWidth}x${finalHeight}，跳过压缩")
            }

            val name = storage.uniqueVideoName("Monitor_" + nameFormat.format(Date(System.currentTimeMillis())))
            val imported = importCachedVideo(finalFile, name, concat.durationMs)
            val aiUi = _ui.value
            val aiSummary = aiUi.aiSummary
            val record = EventRecord(
                id = UUID.randomUUID().toString(),
                fileName = "$name.mp4",
                uri = imported.uri.toString(),
                createdAtMs = System.currentTimeMillis(),
                durationMs = imported.durationMs,
                sizeBytes = imported.sizeBytes,
                trigger = "监控模式拼接（${events.size} 段）",
                hadPreroll = false,
                videoWidth = finalWidth,
                videoHeight = finalHeight,
                // 合并产出取收尾这一刻的分析结论（多段里最后一段的状态），没有分析器时为 null
                aiLabel = aiSummary,
                personCount = aiUi.aiPersonCount ?: extractPersonCount(aiSummary),
                faceCount = aiUi.aiFaceCount ?: extractFaceCount(aiSummary),
                faceName = if (currentSettings.faceRecognition) {
                    aiUi.aiFaceName ?: extractFaceName(aiSummary)
                } else {
                    null
                },
                faceScore = if (currentSettings.faceRecognition) aiUi.aiFaceScore else null,
                speakerName = withContext(Dispatchers.IO) { recognizeSpeakerFrom(imported.uri) }
            )
            eventStore.add(record)
            com.example.visualrecorder.ai.AiOutbox.append(record)
            Log.i(TAG, "concatBatch 已入库：$name.mp4（${events.size} 段，${imported.sizeBytes} 字节）")

            // 拼接成功后再删分段，避免失败时丢内容
            events.forEach { event ->
                runCatching {
                    val uri = Uri.parse(event.uri)
                    storage.deleteVideo(uri)
                }
            }
            eventStore.removeMany(events.mapTo(HashSet()) { it.id })
            val stillThere = eventStore.load().any { it.fileName == "$name.mp4" }
            if (!stillThere) {
                Log.w(TAG, "concatBatch 入库后校验失败，分段文件不删除")
                return null
            }
            mergedFile.delete()
            refreshEvents()
            return "$name.mp4"
        } catch (t: Throwable) {
            Log.w(TAG, "concatBatch failed", t)
            return null
        } finally {
            tempFiles.forEach { runCatching { it.delete() } }
        }
    }
    /** 把选中的多条事件合并成一条（用于清理监控残留分段、或手动归并）。 */
    fun mergeEvents(events: List<EventRecord>) {
        if (events.size < 2) {
            _ui.update { it.copy(noticeMessage = "至少选 2 条才能合并") }
            return
        }
        scope.launch {
            _ui.update { it.copy(noticeMessage = "正在合并 ${events.size} 条…") }
            // 手动合并也尊重用户选的档位：选了压缩档就合并后统一压一次
            // 分辨率不同的片段硬拼会得到混合流（转码也会失败），先拦下来
            val sizes = events.map { it.videoWidth to it.videoHeight }.filter { it.first > 0 }.toSet()
            if (sizes.size > 1) {
                _ui.update { it.copy(noticeMessage = "这些片段分辨率不同（${sizes.joinToString("、") { "${it.first}×${it.second}" }}），请只勾选相同分辨率的再合并") }
                return@launch
            }
            val target = runCatching { resolveCompressionTarget() }.getOrNull()
            val merged = runCatching { concatBatch(events.map { it.id }, target) }.getOrNull()
            _ui.update {
                it.copy(
                    noticeMessage = if (merged != null) "已合并为 $merged（${events.size} 条${if (target != null) "，已压缩到 ${target.first}×${target.second}" else ""}）"
                    else "合并失败：分段分辨率/编码不一致时会失败，原文件已保留"
                )
            }
        }
    }
    fun stopMonitor() {
        Log.i(TAG, "stopMonitor called, active=${MonitorState.active}, ids=${MonitorState.ids.size}")
        MonitorState.requestStop()
        monitorSession?.requestStop()
        // 不限时模式只有一段长录：必须显式结束当前录制，否则要等它录满（12 小时）才返回
        runCatching { camera.stopActiveRecording() }
            .onFailure { Log.w(TAG, "停止当前录制失败（可能本来就没在录）", it) }
    }

    /** 批量删除：文件、索引、缩略图一起删；删完刷新列表并给一条汇总提示。 */
    fun deleteEvents(events: List<EventRecord>) {
        if (events.isEmpty()) return
        events.forEach { compressionJobs.remove(it.id)?.cancel() }
        scope.launch {
            var deletedCount = 0
            withContext(Dispatchers.IO) {
                events.forEach { event ->
                    val uri = runCatching { Uri.parse(event.uri) }.getOrNull()
                    val mediaDeleted = uri != null && storage.deleteVideo(uri)
                    if (mediaDeleted) deletedCount++
                    runCatching {
                        val thumbnail = File(File(camera.cacheDirectory, "thumbs"), "${event.fileName}.jpg")
                        if (thumbnail.exists()) thumbnail.delete()
                    }
                }
            }
            eventStore.removeMany(events.mapTo(HashSet()) { it.id })



            refreshEvents()
            _ui.update {
                it.copy(
                    noticeMessage = "已批量删除 ${events.size} 条（其中 $deletedCount 条从相册移除，${
                        events.size - deletedCount
                    } 条本来就不在相册）"
                )
            }
        }
    }

    /**
     * 批量压缩到当前所选档位。若当前档位是原生档（不需要压缩），直接提示跳过。
     * 压缩走已有后台队列，逐条串行执行，不打断采样/录像。
     */
    fun compressEvents(events: List<EventRecord>) {
        if (events.isEmpty()) return
        scope.launch {
            val target = resolveCompressionTarget()
            if (target == null) {
                _ui.update { it.copy(noticeMessage = "当前分辨率无需压缩，已跳过 ${events.size} 条") }
                return@launch
            }
            val (width, height) = target
            events.forEach { event ->
                if (event.compressed) return@forEach
                if (!compressionJobs.containsKey(event.id)) {
                    scheduleCompression(event, width, height)
                }
            }
            _ui.update {
                it.copy(
                    noticeMessage = "已加入压缩队列：${events.count { e -> !e.compressed }} 条 → ${width}\u00D7$height"
                )
            }
        }
    }

    /** 接收其它设备的视频也属于一条新事件；导入成功后同样执行容量清理。 */
    fun cleanupAfterExternalImport(keepId: String) {
        scope.launch {
            val cleanedCount = runCatching { enforceStorageLimit(keepId) }
                .onFailure { Log.w(TAG, "外部导入后自动清理失败", it) }
                .getOrDefault(0)
            refreshEvents()
            if (cleanedCount > 0) {
                _ui.update {
                    it.copy(noticeMessage = "已自动清理 $cleanedCount 条最旧事件")
                }
            }
        }
    }

    fun clearNotice() {
        _ui.update { it.copy(noticeMessage = null) }
    }

    fun refreshEventsAsync() {
        scope.launch { refreshEvents() }
    }

    private suspend fun refreshEvents() {
        val list = eventStore.load()
        _ui.update { it.copy(events = list) }
    }

    private fun formatPercent(value: Double): String = String.format(Locale.US, "%.1f%%", value)

    private data class ImportedVideo(val uri: Uri, val durationMs: Long, val sizeBytes: Long)

    private companion object {
        /** 「不限时」连续录制用的单段时长上限：12 小时，实际由用户点停止或空间不足结束。 */
        const val UNLIMITED_RECORD_MS = 12 * 60 * 60 * 1000L
        /** 低于这个响度（dBFS）就认为"没人说话"，跳过声纹。 */
        private const val MIN_SPEAKER_LOUDNESS_DB = -42.0
    /** 短于这么多秒就不算声纹：0.5→1.0 是因为实测 0.7 秒的尾段会被误判成"陌生人"。 */
    private const val MIN_SPEAKER_SECONDS = 1.0
        const val TAG = "EventController"
        const val TICK_MS = 200L
        const val COOLDOWN_MS = 30_000L
        const val MAX_CONSECUTIVE_FAILURES = 3
    }
}








