package com.example.visualrecorder.ui

import com.example.visualrecorder.hive.HiveUiState

import android.app.Activity
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.visualrecorder.data.EventRecord
import com.example.visualrecorder.event.RecorderState
import com.example.visualrecorder.event.RecorderUiState
import com.example.visualrecorder.power.PowerGuardSnapshot
import com.example.visualrecorder.settings.RecorderSettings
import com.example.visualrecorder.share.RemoteEvent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults

enum class AppScreen { MAIN, SETTINGS, EVENTS, SHARE, AI, HIVE, STREAM_TEST, SCREEN_BOARD }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoot(
    ui: RecorderUiState,
    effectiveKeepScreenOn: Boolean = ui.keepScreenOn,
    hasCameraPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    onPreviewViewReady: (PreviewView) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRecordNow: () -> Unit,
    onToggleLive: (Boolean) -> Unit,
    onSampleIntervalChange: (Int) -> Unit,
    onRecordDurationChange: (Int) -> Unit,
    onThresholdChange: (Int) -> Unit,
    onKeepScreenOnChange: (Boolean) -> Unit,
    onUsbAttachChange: (Boolean) -> Unit = {},
    onPowerGuardEnabledChange: (Boolean) -> Unit = {},
    onPowerGuardModeChange: (String) -> Unit = {},
    onTempGuardEnabledChange: (Boolean) -> Unit = {},
    powerGuard: PowerGuardSnapshot = PowerGuardSnapshot(),
    onRequestBatteryExemption: () -> Unit = {},
    onVideoTargetChange: (Int, Int) -> Unit,
    onCameraChange: (String) -> Unit = {},
    onStorageLimitMbChange: (Int) -> Unit,
    onMonitorSegmentChange: (Int) -> Unit = {},
    onCompareMethodChange: (com.example.visualrecorder.settings.CompareMethod) -> Unit = {},
    onTuningChange: (com.example.visualrecorder.settings.AiTuning) -> Unit = {},
    onPushUrlChange: (String) -> Unit = {},
    onRecordAudioChange: (Boolean) -> Unit = {},
onCaptureModeChange: (com.example.visualrecorder.settings.CaptureMode) -> Unit = {},
onAiEnabledChange: (Boolean) -> Unit = {},
onFaceRecognitionChange: (Boolean) -> Unit = {},
onSpeakerRecognitionChange: (Boolean) -> Unit = {},
onPickModelFile: () -> Unit = {},
onPickModelFolder: () -> Unit = {},
    onDeleteEvent: (EventRecord) -> Unit,
    onPlayEvent: (EventRecord) -> Unit,
    onShareEvent: (EventRecord) -> Unit = {},
    onDeleteEvents: (List<EventRecord>) -> Unit = {},
    onShareEvents: (List<EventRecord>) -> Unit = {},
    onCompressEvents: (List<EventRecord>) -> Unit = {},
    onMergeEvents: (List<EventRecord>) -> Unit = {},
    onToggleMonitor: (Boolean) -> Unit = {},
    onRefreshEvents: () -> Unit,
    shareUi: ShareUiState,
    onToggleShareServer: (Boolean) -> Unit,
    onFetchRemoteShare: (String, String) -> Unit,
    onDownloadRemoteShare: (String, String, RemoteEvent) -> Unit,
    onClearShareWhitelist: () -> Unit,
    hiveState: HiveUiState = HiveUiState(),
    onToggleHive: (Boolean) -> Unit = {},
    onHiveNameChange: (String) -> Unit = {},
    onOpenHivePairWindow: () -> Unit = {},
    onCloseHivePairWindow: () -> Unit = {},
    onConfirmHivePending: (String) -> Unit = {},
    onDenyHivePending: (String) -> Unit = {},
    onStartHivePair: (String?, String, String) -> Unit = { _, _, _ -> },
    onConfirmHiveOutgoing: (String) -> Unit = {},
    onDenyHiveOutgoing: (String) -> Unit = {},
    onRevokeHiveTrust: (String) -> Unit = {},
    onResetHiveIdentity: () -> Unit = {},
    onHiveScreenOpen: () -> Unit = {},
    onSetHiveAllowedOps: (String, List<String>) -> Unit = { _, _ -> },
    onShowHiveCapsDetail: (String) -> Unit = {},
    onClearHiveCapsDetail: () -> Unit = {},
    onOpenHiveAccessLog: () -> Unit = {}
) {
    var screen by remember { mutableStateOf(AppScreen.MAIN) }

    fun navigateTo(target: AppScreen) {
        screen = target
        if (target == AppScreen.EVENTS || target == AppScreen.SETTINGS) onRefreshEvents()
    }

    BackHandler(enabled = screen != AppScreen.MAIN) { navigateTo(AppScreen.MAIN) }

    val view = LocalView.current
    // 用 PowerGuard 的可观察有效值：自动档未插电（含 20–24% 回差期）不保持常亮，但不改用户保存的开关值；
    // 提示屏页面期间强制常亮（退出后恢复原规则），旗标统一在这里管理。
    val wantKeepScreenOn = effectiveKeepScreenOn || screen == AppScreen.SCREEN_BOARD
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, wantKeepScreenOn) {
        val window = (view.context as? Activity)?.window
        val lifecycle = lifecycleOwner.lifecycle
        fun applyKeepScreenOnFlag() {
            if (wantKeepScreenOn && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    if (wantKeepScreenOn) {
                        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    } else {
                        window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
                Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> {
                    window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        // 同一 Activity 内切到提示屏页不会触发 ON_START：注册后按当前生命周期状态立即落旗。
        applyKeepScreenOnFlag()
        onDispose {
            lifecycle.removeObserver(observer)
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    Scaffold(
        topBar = {
            if (screen != AppScreen.SCREEN_BOARD) {
            TopAppBar(
                title = {
                    Text(
                        text = when (screen) {
                            AppScreen.MAIN -> "目-MU"
                            AppScreen.SETTINGS -> "参数设置"
                            AppScreen.EVENTS -> "录像库（${ui.events.size}）"
                            AppScreen.SHARE -> "局域网共享"
            AppScreen.AI -> "分析中心"
                            AppScreen.HIVE -> "蜂群网络"
                            AppScreen.STREAM_TEST -> "推流测试"
                            AppScreen.SCREEN_BOARD -> "提示屏"
                        },
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                },
                navigationIcon = {
                    if (screen != AppScreen.MAIN) {
                        TextButton(onClick = { navigateTo(AppScreen.MAIN) }) { Text("返回") }
                    }
                },
                actions = {
                    if (screen == AppScreen.MAIN) {
                        TextButton(onClick = { navigateTo(AppScreen.SETTINGS) }) { Text("设置") }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = Color(0xFF101418),
                    titleContentColor = Color.White,
                    navigationIconContentColor = Color.White,
                    actionIconContentColor = Color.White
                )
            )
            }
        },
        bottomBar = {
            if (screen == AppScreen.MAIN) {
                Column(Modifier.fillMaxWidth().background(Color(0xFF101418)).navigationBarsPadding()) {
                NavigationBar(
                    containerColor = Color(0xFF101418),
                    contentColor = Color.White
                ) {
                    val items = listOf(
                        Triple(AppScreen.MAIN, "首页", Icons.Filled.Home),
                        Triple(AppScreen.EVENTS, "录像", Icons.Filled.List),
                        Triple(AppScreen.SHARE, "互联", Icons.Filled.Share),
                        Triple(AppScreen.SETTINGS, "设置", Icons.Filled.Settings)
                    )
                    items.forEach { (target, label, icon) ->
                        NavigationBarItem(
                            selected = screen == target,
                            onClick = { navigateTo(target) },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(label, fontSize = 11.sp, maxLines = 1) },
                            alwaysShowLabel = true
                        )
                    }
                }
                }
            }
        },
        containerColor = if (screen == AppScreen.SCREEN_BOARD) Color.Black else MaterialTheme.colorScheme.background
    ) { padding ->
        Box(
            Modifier.then(
                if (screen == AppScreen.SCREEN_BOARD) {
                    Modifier.fillMaxSize()
                } else {
                    Modifier.padding(padding).fillMaxSize()
                }
            )
        ) {
            when (screen) {
                AppScreen.MAIN -> HomeScreen(
                    ui = ui,
                    hasCameraPermission = hasCameraPermission,
                    onRequestPermission = onRequestPermission,
                    onOpenSystemSettings = onOpenSystemSettings,
                    onPreviewViewReady = onPreviewViewReady,
                    onStart = onStart,
                    onStop = onStop,
                    onRecordNow = onRecordNow,
                    onToggleLive = onToggleLive,
                    onOpenEvents = { navigateTo(AppScreen.EVENTS) },
                    onOpenShare = { navigateTo(AppScreen.SHARE) },
                    onOpenSettings = { navigateTo(AppScreen.SETTINGS) },
                    onOpenHive = { navigateTo(AppScreen.HIVE) },
                    onOpenAi = { navigateTo(AppScreen.AI) },
                    onOpenStreamTest = { navigateTo(AppScreen.STREAM_TEST) },
                    onOpenScreenBoard = { navigateTo(AppScreen.SCREEN_BOARD) },
                    onToggleMonitor = onToggleMonitor
                )
                AppScreen.AI -> AiScreen(
                    ui = ui,
                    onAiEnabledChange = onAiEnabledChange,
                    onFaceRecognitionChange = onFaceRecognitionChange,
                    onSpeakerRecognitionChange = onSpeakerRecognitionChange,
                    onPickModelFile = onPickModelFile,
                    onPickModelFolder = onPickModelFolder,
                    onOpenSettings = { navigateTo(AppScreen.SETTINGS) },
                    onCompareMethodChange = onCompareMethodChange,
                    onThresholdChange = onThresholdChange,
                    onTuningChange = onTuningChange
                )
                AppScreen.SETTINGS -> SettingsScreen(
                    ui = ui,
                    onSampleIntervalChange = onSampleIntervalChange,
                    onRecordDurationChange = onRecordDurationChange,
                    onThresholdChange = onThresholdChange,
                    onKeepScreenOnChange = onKeepScreenOnChange,
                    onUsbAttachChange = onUsbAttachChange,
                    onPowerGuardEnabledChange = onPowerGuardEnabledChange,
                    onPowerGuardModeChange = onPowerGuardModeChange,
                    onTempGuardEnabledChange = onTempGuardEnabledChange,
                    powerGuard = powerGuard,
                    onRequestBatteryExemption = onRequestBatteryExemption,
                    onVideoTargetChange = onVideoTargetChange,
                    onCameraChange = onCameraChange,
                    onStorageLimitMbChange = onStorageLimitMbChange,
                    onMonitorSegmentChange = onMonitorSegmentChange,
                    onPushUrlChange = onPushUrlChange,
                    onOpenAiFromSettings = { navigateTo(AppScreen.AI) },
                    onRecordAudioChange = onRecordAudioChange,
onCaptureModeChange = onCaptureModeChange,
onAiEnabledChange = onAiEnabledChange,
onPickModelFile = onPickModelFile,
onPickModelFolder = onPickModelFolder
                )
                AppScreen.EVENTS -> EventListScreen(
                    events = ui.events,
                    onPlay = onPlayEvent,
                    onDelete = onDeleteEvent,
                    onShare = onShareEvent,
                    onRefresh = onRefreshEvents,
                    onDeleteMany = onDeleteEvents,
                    onShareMany = onShareEvents,
                    onCompressMany = onCompressEvents,
                    onMergeMany = onMergeEvents
                )
                AppScreen.SHARE -> ShareScreen(
                    state = shareUi,
                    onToggleServer = onToggleShareServer,
                    onFetchRemote = onFetchRemoteShare,
                    onDownloadRemote = onDownloadRemoteShare,
                    onClearWhitelist = onClearShareWhitelist
                )
                AppScreen.HIVE -> HiveScreen(
                    state = hiveState,
                    onToggleEnabled = onToggleHive,
                    onSetName = onHiveNameChange,
                    onOpenPairWindow = onOpenHivePairWindow,
                    onClosePairWindow = onCloseHivePairWindow,
                    onConfirmPending = onConfirmHivePending,
                    onDenyPending = onDenyHivePending,
                    onPairStart = onStartHivePair,
                    onConfirmOutgoing = onConfirmHiveOutgoing,
                    onDenyOutgoing = onDenyHiveOutgoing,
                    onRevokeTrust = onRevokeHiveTrust,
                    onResetIdentity = onResetHiveIdentity,
                    onScreenOpen = onHiveScreenOpen,
                    onSetAllowedOps = onSetHiveAllowedOps,
                    onShowCapsDetail = onShowHiveCapsDetail,
                    onClearCapsDetail = onClearHiveCapsDetail,
                    onOpenAccessLog = onOpenHiveAccessLog
                )
                AppScreen.STREAM_TEST -> StreamTestScreen(
                    ui = ui,
                    hiveState = hiveState,
                    hasCameraPermission = hasCameraPermission,
                    onRequestPermission = onRequestPermission
                )
                AppScreen.SCREEN_BOARD -> ScreenBoardScreen(
                    onExit = { navigateTo(AppScreen.MAIN) }
                )
            }
        }
    }
}

@Composable
private fun MainScreen(
    ui: RecorderUiState,
    hasCameraPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    onPreviewViewReady: (PreviewView) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRecordNow: () -> Unit,
    onToggleLive: (Boolean) -> Unit,
    onOpenEvents: () -> Unit = {}
) {
    val totalBytes = ui.events.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    val running = (ui.state != RecorderState.IDLE && ui.state != RecorderState.ERROR) || ui.liveActive
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(230.dp)
                .background(Color.Black)
        ) {
            if (hasCameraPermission) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        PreviewView(ctx).also { view ->
                            view.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            onPreviewViewReady(view)
                        }
                    }
                )
            } else {
                Text(
                    text = "未获得相机权限\n无法预览画面",
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .background(Color(0xAA000000), RoundedCornerShape(20.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .background(
                            when {
                                ui.liveActive -> Color(0xFF42A5F5)
                                ui.state == RecorderState.RECORDING -> Color(0xFFE53935)
                                ui.state == RecorderState.SAMPLING -> Color(0xFF43A047)
                                else -> Color(0xFF9E9E9E)
                            },
                            RoundedCornerShape(50)
                        )
                )
                Spacer(Modifier.width(6.dp))
                Text(ui.state.label, color = Color.White, fontSize = 12.sp)
            }
            Text(
                text = "间隔 ${ui.sampleIntervalSec}s · 时长 ${ui.recordDurationSec}s · 阈值 ${ui.thresholdPercent}%",
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(12.dp)
                    .background(Color(0xAA000000), RoundedCornerShape(10.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            )
        }

        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!hasCameraPermission) {
                PermissionCard(onRequestPermission = onRequestPermission, onOpenSystemSettings = onOpenSystemSettings)
            }
            if (ui.errorMessage != null) {
                ErrorCard(message = ui.errorMessage, onRetry = onStart)
            }

            Button(
                onClick = { if (running) onStop() else onStart() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(56.dp),
                enabled = running || (!ui.cameraRestarting && ui.state != RecorderState.RECORDING),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (running) Color(0xFF455A64) else Color(0xFF00897B)
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    text = when {
                        ui.liveActive -> "停止监控直播"
                        running -> "停止值守"
                        ui.state == RecorderState.ERROR -> "重新开始值守"
                        else -> "开始值守"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = onRecordNow,
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    enabled = (ui.state == RecorderState.SAMPLING || ui.state == RecorderState.COMPARING) &&
                        !ui.cameraRestarting && !ui.liveActive,
                    shape = RoundedCornerShape(12.dp)
                ) { Text("立刻录一段", fontSize = 14.sp) }

                OutlinedButton(
                    onClick = { onToggleLive(!ui.liveActive) },
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp),
                    enabled = !ui.cameraRestarting,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = if (ui.liveActive) Color(0xFF1565C0) else Color(0xFF37474F)
                    )
                ) { Text(if (ui.liveActive) "关闭直播" else "监控直播", fontSize = 14.sp) }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 14.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly
                ) {
                    OverviewItem("事件", "${ui.events.size} 条")
                    OverviewItem("占用", formatMb(totalBytes))
                    OverviewItem("上限", if (ui.storageLimitMb <= 0) "不限" else "${ui.storageLimitMb} MB")
                }
            }

            if (ui.cameraRestarting) {
                InfoLine("相机就绪中…（正在应用新分辨率，按钮暂时不能点）", Color(0xFF1565C0))
            }
            if (ui.compressionActive > 0) {
                InfoLine("正在后台压缩 ${ui.compressionActive} 条…（不影响继续录制）", Color(0xFF00897B))
            }
            if (ui.needsRestart) {
                InfoLine("已从后台返回：为保证稳定，采样已停止，请重新点「开始值守」。", Color(0xFF8A5A00))
            }
            if (ui.liveActive) {
                InfoLine("监控直播中，先关闭直播再采样/录像。", Color(0xFF1565C0))
            } else if (!running) {
                InfoLine("点「开始值守」启动相机；之后可用「立刻录一段」手动录。", Color(0xFF607D8B))
            }
            ui.noticeMessage?.let { InfoLine(it, Color(0xFF2E7D32)) }

            if (ui.events.isNotEmpty()) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("最近事件", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    TextButton(onClick = onOpenEvents) { Text("查看全部", fontSize = 13.sp) }
                }
                ui.events.take(3).forEach { event ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color.White),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                        onClick = onOpenEvents
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(event.fileName, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                                Text(
                                    "${event.durationMs / 1000} 秒 · ${formatMb(event.sizeBytes)}" + when {
                                        event.compressed -> " · 已压缩"
                                        event.compressFailed -> " · 压缩失败"
                                        else -> ""
                                    },
                                    fontSize = 11.sp,
                                    color = Color(0xFF607D8B)
                                )
                            }
                            Text("查看", fontSize = 12.sp, color = Color(0xFF00897B))
                        }
                    }
                }
            }

            Text(
                "视频保存在 手机/Movies/目-MU；事件索引在应用私有目录。",
                fontSize = 11.sp,
                color = Color(0xFF90A4AE)
            )
        }
    }
}

@Composable
private fun OverviewItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF00695C))
        Text(label, fontSize = 11.sp, color = Color(0xFF78909C))
    }
}

@Composable
private fun InfoLine(text: String, color: Color) {
    Text(text, fontSize = 12.sp, color = color)
}

private fun formatMb(bytes: Long): String {
    if (bytes <= 0) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024) String.format(java.util.Locale.US, "%.1f GB", mb / 1024)
    else String.format(java.util.Locale.US, "%.1f MB", mb)
}

@Composable
private fun LiveControlCard(
    ui: RecorderUiState,
    hasCameraPermission: Boolean,
    onToggleLive: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (ui.liveActive) Color(0xFFE0F2F1) else Color.White
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text("监控直播", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "开启后会持续看画面并把最新画面共享给已配对设备，期间不能定时采样/录像（相机只能被一个功能占用）。",
                        fontSize = 12.sp,
                        color = Color(0xFF546E7A)
                    )
                }
                Spacer(Modifier.width(10.dp))
                Switch(
                    checked = ui.liveActive,
                    onCheckedChange = onToggleLive,
                    enabled = hasCameraPermission && !ui.cameraRestarting
                )
            }
            when {
                ui.liveActive -> Text(
                    "监控直播中：电脑可在共享页查看画面",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF00695C)
                )
                !hasCameraPermission -> Text(
                    "需要相机权限才能开启监控直播。",
                    fontSize = 12.sp,
                    color = Color(0xFFB71C1C)
                )
            }
        }
    }
}

@Composable
private fun StatusCard(ui: RecorderUiState) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("状态：", fontSize = 14.sp, color = Color(0xFF607D8B))
                Text(ui.state.label, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
            Text(ui.statusText, fontSize = 13.sp, color = Color(0xFF37474F))
            if (ui.cameraRestarting) {
                Text(
                    "相机就绪中\u2026（正在应用新分辨率，这期间按钮暂时不能点）",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF1565C0)
                )
            }
            if (ui.compressionActive > 0) {
                Text(
                    "正在后台压缩 ${ui.compressionActive} 条\u2026（不影响继续录制）",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF00897B)
                )
            }

            val similarity = ui.similarityPercent
            Text(
                text = if (similarity == null) "相似度：（还没有对比过）"
                else "相似度：${String.format("%.1f", similarity)}%  (阈值 ${ui.thresholdPercent}%)",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    similarity == null -> Color(0xFF607D8B)
                    similarity < ui.thresholdPercent -> Color(0xFFD32F2F)
                    else -> Color(0xFF2E7D32)
                }
            )

            if (ui.state == RecorderState.SAMPLING && ui.countdownMs > 0) {
                Text(
                    text = "下次采样：${(ui.countdownMs + 999) / 1000} 秒后",
                    fontSize = 13.sp,
                    color = Color(0xFF1565C0)
                )
            }
            if (ui.cooldownRemainingMs > 0) {
                Text(
                    text = "冷却中：${(ui.cooldownRemainingMs + 999) / 1000} 秒内不会因相似度再次触发",
                    fontSize = 12.sp,
                    color = Color(0xFF8D6E63)
                )
            }
            Text("已采样 ${ui.sampleCount} 次  已保存事件 ${ui.events.size} 条", fontSize = 12.sp, color = Color(0xFF607D8B))
            ui.noticeMessage?.let {
                Text(it, fontSize = 12.sp, color = Color(0xFF00695C))
            }
        }
    }
}

@Composable
internal fun PermissionCard(onRequestPermission: () -> Unit, onOpenSystemSettings: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("需要相机权限", fontWeight = FontWeight.Bold, color = Color(0xFFB71C1C))
            Text("本应用只用相机看画面，不联网、不上传。请授权后重试。", fontSize = 13.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onRequestPermission) { Text("去授权") }
                OutlinedButton(onClick = onOpenSystemSettings) { Text("系统设置") }
            }
        }
    }
}

@Composable
internal fun ErrorCard(message: String, onRetry: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("出错了", fontWeight = FontWeight.Bold, color = Color(0xFFB71C1C))
            Text(message, fontSize = 13.sp)
            Button(onClick = onRetry) { Text("重试") }
        }
    }
}
