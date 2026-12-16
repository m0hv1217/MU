package com.example.visualrecorder

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.visualrecorder.camera.CameraController
import com.example.visualrecorder.data.EventRecord
import com.example.visualrecorder.data.EventStore
import com.example.visualrecorder.event.EventController
import com.example.visualrecorder.settings.AppSettings
import com.example.visualrecorder.share.RemoteEvent
import com.example.visualrecorder.share.ShareClient
import com.example.visualrecorder.share.ShareServer
import com.example.visualrecorder.storage.StorageManager
import com.example.visualrecorder.ui.AppRoot
import com.example.visualrecorder.ui.ShareUiState
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import android.os.Build
import com.example.visualrecorder.service.KeepAliveService
import com.example.visualrecorder.event.RecorderState
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

class MainActivity : ComponentActivity() {

    private lateinit var storage: StorageManager
    private lateinit var eventStore: EventStore
    private lateinit var appSettings: AppSettings
    private lateinit var cameraController: CameraController
    private lateinit var controller: EventController
    private lateinit var shareServer: ShareServer
    private lateinit var shareClient: ShareClient

    private val permissionGranted = MutableStateFlow(false)
    private val shareUi = MutableStateFlow(ShareUiState())
    private var shareRequestSerial = 0
    private var whitelistPollJob: Job? = null

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Toast.makeText(this, "已跳过通知授权：录制完成的提醒不会弹出，其它功能不受影响", Toast.LENGTH_LONG).show()
            }
        }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            permissionGranted.value = granted
            if (granted) {
                ensureAudioPermission()
                controller.start()
            } else {
                Toast.makeText(this, "没有相机权限，无法开始采样", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val app = application as MuApplication
        storage = app.storage
        eventStore = app.eventStore
        appSettings = AppSettings(this)
        // 相机绑到"应用级生命周期主人"而不是 Activity：
        // 这样锁屏/切后台时 Activity 停了，相机与采样仍然活着（配合前台服务保活）。
        val owner = application as? androidx.lifecycle.LifecycleOwner ?: this
        cameraController = CameraController(this, owner) { uri -> storage.sizeOf(uri) }
        controller = EventController(
            scope = lifecycleScope,
            context = this,
            lifecycleOwner = owner,
            appSettings = appSettings,
            eventStore = eventStore,
            storage = storage,
            camera = cameraController
        )
        shareServer = app.shareServer
        // 共享页右侧「模型推理结果」面板读这里：把当前 UI 状态翻成一段 JSON
        shareServer.aiStatusProvider = {
            val ui = controller.ui.value
            val timeText = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(java.util.Date(System.currentTimeMillis()))
            val scoreText = ui.aiFaceScore
                ?.takeIf { it.isFinite() }
                ?.toString()
                ?: "null"
            buildString(240) {
                append('{')
                append("\"summary\":\"").append(jsonEsc(ui.aiSummary)).append("\",")
                append("\"personCount\":").append(ui.aiPersonCount ?: "null").append(',')
                append("\"faceCount\":").append(ui.aiFaceCount ?: "null").append(',')
                append("\"faceName\":\"").append(jsonEsc(ui.aiFaceName ?: "")).append("\",")
                append("\"faceScore\":").append(scoreText).append(",")
                append("\"speakerName\":\"").append(jsonEsc(ui.lastSpeaker ?: "")).append("\",")
                append("\"captureMode\":\"").append(
                    when (ui.captureMode) {
                        com.example.visualrecorder.settings.CaptureMode.VISION_ONLY -> "vision"
                        com.example.visualrecorder.settings.CaptureMode.AUDIO_ONLY -> "audio"
                        else -> "both"
                    }
                ).append("\",")
                append("\"aiEnabled\":").append(ui.aiEnabled).append(',')
                append("\"updatedAt\":\"").append(timeText).append('"')
                append('}')
            }
        }
        shareClient = ShareClient(this, storage, eventStore)

        // 值守/共享时拉起前台服务保活（锁屏/切后台继续采样与共享）；空闲时关掉，省电。
        lifecycleScope.launch {
            combine(controller.ui, shareUi) { stateUi, share -> stateUi to share }
                .map { (stateUi, share) ->
                    listOf(
                        stateUi.state,
                        stateUi.liveActive,
                        stateUi.sampleIntervalSec,
                        stateUi.monitorActive,
                        share.enabled,
                        // 值守中就一直保活：否则采样间隙状态抖动会让服务被停掉、唤醒锁跟着丢
                        controller.isBackgroundWatchActive()
                    )
                }
                .distinctUntilChanged()
                .collect { values ->
                    val state = values[0] as RecorderState
                    val liveActive = values[1] as Boolean
                    val intervalSec = values[2] as Int
                    val monitorActive = values[3] as Boolean
                    val shareEnabled = values[4] as Boolean
                    val watchActive = values[5] as Boolean
                    val active = liveActive || monitorActive ||
                        state == RecorderState.SAMPLING ||
                        state == RecorderState.COMPARING ||
                        state == RecorderState.RECORDING ||
                        watchActive || shareEnabled
                    if (active && hasCameraPermission()) {
                        KeepAliveService.start(
                            this@MainActivity,
                            when {
                                liveActive -> if (shareEnabled) "监控直播中 · 互联中" else "监控直播中"
                                monitorActive -> "监控录制中"
                                state == RecorderState.SAMPLING -> "采样中 · 每 $intervalSec 秒"
                                shareEnabled -> "互联中 · 电脑可访问"
                                else -> "值守中"
                            }
                        )
                    } else {
                        // 没有相机权限时只共享不拉起前台服务（共享仍可用，只是不保活）
                        KeepAliveService.stop(this@MainActivity)
                    }
                }
        }

        permissionGranted.value = hasCameraPermission()
        if (!permissionGranted.value) {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
        // 安卓 13+ 通知要单独授权；拒绝也不影响任何功能，只是收不到提醒
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        // 启动时把"已导入几个模型"告诉界面
        runCatching { refreshModelCount() }

        setContent {
            MaterialTheme {
                val ui by controller.ui.collectAsState()
                val granted by permissionGranted.collectAsState()
                val shareState by shareUi.collectAsState()

                AppRoot(
                    ui = ui,
                    hasCameraPermission = granted,
                    onRequestPermission = { requestPermissionLauncher.launch(Manifest.permission.CAMERA) },
                    onOpenSystemSettings = { openAppSettings() },
                    onPreviewViewReady = { view -> cameraController.attachPreviewView(view) },
                    onStart = {
                        if (hasCameraPermission()) {
                            controller.start()
                        } else {
                            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
                        }
                    },
                    onStop = {
                        shareServer.liveFrameProvider = null
                        controller.stop()
                    },
                    onRecordNow = { controller.recordNow() },
                    onToggleLive = { enabled ->
                        if (enabled && !hasCameraPermission()) {
                            Toast.makeText(this, "请先授予相机权限，再开启监控直播", Toast.LENGTH_LONG).show()
                        } else {
                            shareServer.liveFrameProvider = if (enabled) {
                                { controller.latestLiveFrame() }
                            } else {
                                null
                            }
                            controller.toggleLive(enabled)
                        }
                    },
                    onSampleIntervalChange = { value ->
                        lifecycleScope.launch { appSettings.setSampleInterval(value) }
                    },
                    onRecordDurationChange = { value ->
                        lifecycleScope.launch { appSettings.setRecordDuration(value) }
                    },
                    onThresholdChange = { value ->
                        lifecycleScope.launch { appSettings.setSimilarityThreshold(value) }
                    },
                    onKeepScreenOnChange = { enabled ->
                        lifecycleScope.launch { appSettings.setKeepScreenOn(enabled) }
                    },
                    onRequestBatteryExemption = {
                        // 优先弹"允许忽略电池优化"的系统页；若系统不认（部分机型），退回应用详情页
                        val pkg = packageName
                        val direct = android.content.Intent(
                            android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            android.net.Uri.parse("package:$pkg")
                        )
                        val fallback = android.content.Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            android.net.Uri.parse("package:$pkg")
                        )
                        runCatching { startActivity(direct) }
                            .onFailure { runCatching { startActivity(fallback) } }
                    },
                    onVideoTargetChange = { width, height ->
                        controller.setVideoTarget(width, height)
                    },
                    onStorageLimitMbChange = { limitMb ->
                        controller.setStorageLimitMb(limitMb)
                    },
                    onMonitorSegmentChange = { sec -> lifecycleScope.launch { appSettings.setMonitorSegmentSec(sec) } },
                    onRecordAudioChange = { enabled -> lifecycleScope.launch { appSettings.setRecordAudio(enabled) } },
                onCaptureModeChange = { mode -> lifecycleScope.launch { appSettings.setCaptureMode(mode) } },
                onAiEnabledChange = { enabled -> lifecycleScope.launch { appSettings.setAiEnabled(enabled) } },
                onFaceRecognitionChange = { enabled -> lifecycleScope.launch { appSettings.setFaceRecognition(enabled) } },
                onSpeakerRecognitionChange = { enabled -> lifecycleScope.launch { appSettings.setSpeakerRecognition(enabled) } },
                onPickModelFile = { runCatching { modelPickLauncher.launch(arrayOf("*/*")) } },
                onPickModelFolder = { runCatching { modelFolderLauncher.launch(null) } },
                onPushUrlChange = { url -> lifecycleScope.launch { appSettings.setPushUrl(url) } },
                onCompareMethodChange = { method -> lifecycleScope.launch { appSettings.setCompareMethod(method) } },
                onTuningChange = { tuning -> lifecycleScope.launch { appSettings.setTuning(tuning) } },
                    onDeleteEvent = { event -> controller.deleteEvent(event) },
                    onPlayEvent = { event -> playEvent(event) },
                    onShareEvent = { event -> shareEvent(event) },
                    onDeleteEvents = { events -> controller.deleteEvents(events) },
                    onShareEvents = { events -> shareEvents(events) },
                    onCompressEvents = { events -> controller.compressEvents(events) },
                    onMergeEvents = { events -> controller.mergeEvents(events) },
                    onToggleMonitor = { enabled ->
                        if (enabled) {
                            if (controller.ui.value.state == RecorderState.IDLE) {
                                controller.start()
                            }
                            lifecycleScope.launch {
                                val sec = appSettings.settings.first().monitorSegmentSec
                                controller.startMonitor(sec)
                            }
                        } else {
                            controller.stopMonitor()
                        }
                    },
                    onRefreshEvents = { controller.refreshEventsAsync() },
                    shareUi = shareState,
                    onToggleShareServer = { enabled ->
                        if (enabled) startShareServer() else stopShareServer()
                    },
                    onFetchRemoteShare = { address, code -> fetchRemoteEvents(address, code) },
                    onDownloadRemoteShare = { address, code, remote ->
                        downloadRemoteEvent(address, code, remote)
                    },
                    onClearShareWhitelist = { clearShareWhitelist() }
                )
            }
        }

        // Activity 被系统回收/重建后，把进程级共享服务的状态恢复到界面上
        shareServer.currentInfo?.let { info ->
            shareUi.update {
                it.copy(
                    enabled = true,
                    starting = false,
                    address = info.address,
                    pairingCode = info.pairingCode,
                    capabilitySummary = if (info.cameraResolutionCount > 0) {
                        "可录制 ${info.cameraResolutionCount} 档分辨率"
                    } else {
                        null
                    },
                    whitelistCount = shareServer.pairedDeviceCount(),
                    serverError = if (info.address == null) {
                        "已启动共享，但没有读到 Wi-Fi / 热点 IPv4 地址。请连接局域网后关闭再重新开启。"
                    } else {
                        null
                    }
                )
            }
            startWhitelistPolling()
        }
    }

    override fun onStart() {
        super.onStart()
        permissionGranted.value = hasCameraPermission()
        controller.refreshEventsAsync()
    }

    override fun onStop() {
        super.onStop()
        // 共享是进程级常驻服务：切页/回桌面/锁屏都不释放端口，只有用户关掉开关才停。
        val keepWatching = controller.isBackgroundWatchActive()
        controller.onHostStopped()
        if (!keepWatching) {
            shareServer.liveFrameProvider = null
        }
    }

    override fun onDestroy() {
        // 避免常驻共享持有已销毁的 Activity；/api/v1/ai 会退回含 faceScore 键的空状态 JSON
        if (::shareServer.isInitialized) {
            shareServer.aiStatusProvider = null
        }
        super.onDestroy()
    }

    private fun startShareServer() {
        if (shareUi.value.enabled || shareUi.value.starting) return
        val serial = ++shareRequestSerial
        shareUi.update {
            it.copy(
                starting = true,
                serverError = null,
                whitelistCount = 0,
                clearingWhitelist = false,
                whitelistMessage = null,
                whitelistError = null
            )
        }
        lifecycleScope.launch {
            val result = shareServer.start()
            if (serial != shareRequestSerial) {
                shareServer.stop()
                return@launch
            }
            result.onSuccess { info ->
                shareUi.update {
                    it.copy(
                        enabled = true,
                        starting = false,
                        address = info.address,
                        pairingCode = info.pairingCode,
                        serverError = if (info.address == null) {
                            "已启动共享，但没有读到 Wi-Fi / 热点 IPv4 地址。请连接局域网后关闭再重新开启。"
                        } else {
                            null
                        },
                        capabilitySummary = if (info.cameraResolutionCount > 0) {
                            "可录制 ${info.cameraResolutionCount} 档分辨率"
                        } else {
                            null
                        }
                    )
                }
                startWhitelistPolling()
            }.onFailure { error ->
                shareUi.update {
                    it.copy(
                        enabled = false,
                        starting = false,
                        address = null,
                        pairingCode = null,
                        capabilitySummary = null,
                        serverError = "共享启动失败：${error.message ?: "未知错误"}"
                    )
                }
            }
        }
    }

    private fun stopShareServer(serverError: String? = null) {
        shareRequestSerial++
        whitelistPollJob?.cancel()
        whitelistPollJob = null
        shareServer.stop()
        shareUi.update {
            it.copy(
                enabled = false,
                starting = false,
                address = null,
                pairingCode = null,
                capabilitySummary = null,
                serverError = serverError ?: it.serverError,
                whitelistCount = 0,
                clearingWhitelist = false,
                whitelistMessage = null,
                whitelistError = null
            )
        }
    }

    private fun startWhitelistPolling() {
        whitelistPollJob?.cancel()
        whitelistPollJob = lifecycleScope.launch {
            while (isActive) {
                val count = shareServer.pairedDeviceCount()
                shareUi.update { current ->
                    if (current.whitelistCount == count) current else current.copy(whitelistCount = count)
                }
                delay(1_000)
            }
        }
    }

    private fun clearShareWhitelist() {
        val current = shareUi.value
        if (!current.enabled || current.clearingWhitelist) return
        shareUi.update {
            it.copy(
                clearingWhitelist = true,
                whitelistMessage = null,
                whitelistError = null
            )
        }
        lifecycleScope.launch {
            shareServer.clearWhitelistViaApi()
                .onSuccess { revoked ->
                    shareUi.update {
                        it.copy(
                            clearingWhitelist = false,
                            whitelistCount = 0,
                            whitelistMessage = "已清空全部配对，作废 $revoked 个 token。"
                        )
                    }
                }
                .onFailure { error ->
                    shareUi.update {
                        it.copy(
                            clearingWhitelist = false,
                            whitelistError = "清空配对失败：${error.message ?: "未知错误"}"
                        )
                    }
                }
        }
    }

    private fun fetchRemoteEvents(address: String, code: String) {
        if (shareUi.value.remoteLoading || shareUi.value.downloadingFileName != null) return
        shareUi.update {
            it.copy(
                remoteLoading = true,
                remoteEvents = emptyList(),
                remoteError = null,
                fetchedRemote = false,
                importMessage = null
            )
        }
        lifecycleScope.launch {
            shareClient.list(address, code)
                .onSuccess { events ->
                    shareUi.update {
                        it.copy(
                            remoteLoading = false,
                            remoteEvents = events,
                            remoteError = null,
                            fetchedRemote = true
                        )
                    }
                }
                .onFailure { error ->
                    shareUi.update {
                        it.copy(
                            remoteLoading = false,
                            remoteEvents = emptyList(),
                            remoteError = "读取失败：${error.message ?: "未知错误"}",
                            fetchedRemote = false
                        )
                    }
                }
        }
    }

    private fun downloadRemoteEvent(address: String, code: String, remote: RemoteEvent) {
        if (shareUi.value.remoteLoading || shareUi.value.downloadingFileName != null) return
        shareUi.update {
            it.copy(
                downloadingFileName = remote.fileName,
                remoteError = null,
                importMessage = null
            )
        }
        lifecycleScope.launch {
            shareClient.downloadAndImport(address, code, remote)
                .onSuccess { record ->
                    controller.cleanupAfterExternalImport(record.id)
                    shareUi.update {
                        it.copy(
                            downloadingFileName = null,
                            importMessage = "已接收 ${record.fileName}，文件已保存到 Movies/目-MU，并加入本机事件列表（来自其它设备）。"
                        )
                    }
                }
                .onFailure { error ->
                    shareUi.update {
                        it.copy(
                            downloadingFileName = null,
                            remoteError = "接收失败：${error.message ?: "未知错误"}"
                        )
                    }
                }
        }
    }

    /** 录音权限：单独申请，失败只影响声音、不影响录像。 */
    private fun ensureAudioPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return
        requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
    }

    private val modelStore by lazy { com.example.visualrecorder.ai.ModelStore(this) }

    /** 选单个模型文件（.onnx / .tflite）。 */
    private val modelPickLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        modelStore.importFromUri(uri, null)
            .onSuccess { refreshModelCount() }
            .onFailure { Log.w("MainActivity", "导入模型失败", it) }
    }

    /** 选整个文件夹，把里面的 .onnx / .tflite 全部导入。 */
    private val modelFolderLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        modelStore.importFromTree(uri)
            .onSuccess { refreshModelCount() }
            .onFailure { Log.w("MainActivity", "导入模型文件夹失败", it) }
    }

    private fun refreshModelCount() {
        val count = modelStore.list().size
        Log.i("MainActivity", "当前已导入模型 $count 个")
        runOnUiThread { controller.setModelCount(count) }
    }

    private val requestAudioPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) Toast.makeText(this, "没给麦克风权限，录像将没有声音", Toast.LENGTH_SHORT).show()
        }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun playEvent(event: EventRecord) {
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(event.uri), "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "手机上还没有能播放 mp4 的应用", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(this, "播放失败：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 发送到别的设备：交给系统分享面板。
     * 面板里会列出蓝牙、快速分享、微信、QQ 等所有能收视频的应用，由用户自己挑。
     * 这样不需要任何蓝牙权限，也不用做配对流程。
     */
    private fun shareEvent(event: EventRecord) {
        try {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, Uri.parse(event.uri))
                putExtra(Intent.EXTRA_SUBJECT, event.fileName)
                putExtra(Intent.EXTRA_TEXT, "目-MU 事件：${event.fileName}")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(
                Intent.createChooser(send, "发送视频（蓝牙 / 快速分享 / 微信都可以）")
            )
        } catch (t: Throwable) {
            Toast.makeText(this, "打不开发送面板：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** 批量发送：一次把选中的多个视频交给系统分享面板。 */
    private fun shareEvents(events: List<EventRecord>) {
        if (events.isEmpty()) return
        try {
            val uris = ArrayList(events.map { Uri.parse(it.uri) })
            val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "video/mp4"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                putExtra(Intent.EXTRA_SUBJECT, "目-MU ${events.size} 条事件")
                putExtra(Intent.EXTRA_TEXT, "目-MU 事件 ${events.size} 条")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "发送 ${events.size} 个视频"))
        } catch (t: Throwable) {
            Toast.makeText(this, "打不开发送面板：${t.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun openAppSettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } catch (t: Throwable) {
            Toast.makeText(this, "打不开系统设置：${t.message}", Toast.LENGTH_LONG).show()
        }
    }
    /** JSON 字符串转义（只处理会破坏 JSON 的字符）。 */
    private fun jsonEsc(text: String?): String = (text ?: "")
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", " ")

    /** 从「认识：张三（0.62）」这类文案里取出冒号后的名字。 */
    private fun extractTagged(summary: String?, tag: String): String {
        if (summary == null) return ""
        val start = summary.indexOf(tag)
        if (start < 0) return ""
        val rest = summary.substring(start + tag.length)
        return rest.substringBefore('（').substringBefore('；').substringBefore(" ·").trim()
    }
}



