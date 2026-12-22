package com.example.visualrecorder.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.visualrecorder.camera.CameraCatalog
import com.example.visualrecorder.camera.CameraOption
import com.example.visualrecorder.camera.CameraResolutionCatalog
import com.example.visualrecorder.camera.CameraResolutionOption
import com.example.visualrecorder.data.EventRecord
import com.example.visualrecorder.event.RecorderState
import com.example.visualrecorder.event.RecorderUiState
import com.example.visualrecorder.power.PowerGuardModes
import com.example.visualrecorder.power.PowerGuardSnapshot
import com.example.visualrecorder.settings.RecorderSettings
import com.example.visualrecorder.video.PrerollSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.layout.heightIn

private val STORAGE_LIMIT_OPTIONS_MB = listOf(64, 128, 256, 512, 1024, 2048, 4096, 0)
private val MONITOR_SEGMENT_OPTIONS_SEC = listOf(0, 15, 30, 60, 120, 300)   // 0 = 不限时

@Composable
fun SettingsScreen(
    ui: RecorderUiState,
    onSampleIntervalChange: (Int) -> Unit,
    onRecordDurationChange: (Int) -> Unit,
    onThresholdChange: (Int) -> Unit,
    onKeepScreenOnChange: (Boolean) -> Unit,
    onUsbAttachChange: (Boolean) -> Unit = {},
    onRequestBatteryExemption: () -> Unit = {},
    onRecordAudioChange: (Boolean) -> Unit = {},
    onCaptureModeChange: (com.example.visualrecorder.settings.CaptureMode) -> Unit = {},
    onAiEnabledChange: (Boolean) -> Unit = {},
    onPickModelFile: () -> Unit = {},
    onPickModelFolder: () -> Unit = {},
    onVideoTargetChange: (Int, Int) -> Unit,
    onCameraChange: (String) -> Unit = {},
    onStorageLimitMbChange: (Int) -> Unit,
    onMonitorSegmentChange: (Int) -> Unit = {},
    onPushUrlChange: (String) -> Unit = {},
    onOpenAiFromSettings: () -> Unit = {},
    onPowerGuardEnabledChange: (Boolean) -> Unit = {},
    onPowerGuardModeChange: (String) -> Unit = {},
    onTempGuardEnabledChange: (Boolean) -> Unit = {},
    powerGuard: PowerGuardSnapshot = PowerGuardSnapshot()
) {
    val context = LocalContext.current
    val prerollEnabled by PrerollSettings.enabled.collectAsState()
    var resolutions by remember { mutableStateOf(emptyList<CameraResolutionOption>()) }
    var cameras by remember { mutableStateOf(emptyList<CameraOption>()) }
    var camerasLoaded by remember { mutableStateOf(false) }
    var cameraRejectMessage by remember { mutableStateOf<String?>(null) }
    var resolutionExpanded by remember { mutableStateOf(false) }
    var storageExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(ui.cameraId) {
        resolutions = withContext(Dispatchers.IO) {
            CameraResolutionCatalog.probe(context, ui.cameraId)
        }
    }
    LaunchedEffect(Unit) {
        cameras = withContext(Dispatchers.IO) {
            runCatching { CameraCatalog.enumerate(context) }.getOrDefault(emptyList())
        }
        camerasLoaded = true
    }

    val targetText = if (ui.videoTargetWidth > 0 && ui.videoTargetHeight > 0) {
        "${ui.videoTargetWidth}\u00D7${ui.videoTargetHeight}"
    } else {
        "自动"
    }
    val usedBytes = ui.events.sumOf { it.sizeBytes.coerceAtLeast(0L) }
    val minNative = resolutions.minByOrNull { it.width.toLong() * it.height }
    // 低于本机最小原生档的目标才显示；相机仍按 minNative 录制，随后后台压缩。
    val compressionTiers = listOf(640 to 360, 426 to 240).filter { (width, height) ->
        minNative != null &&
            width <= minNative.width &&
            height <= minNative.height &&
            width.toLong() * height < minNative.width.toLong() * minNative.height
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingsCard(
            title = "采样间隔",
            valueText = "${ui.sampleIntervalSec} 秒",
            description = "每隔这么久拍一张照片并与上一张比较。范围 ${RecorderSettings.MIN_INTERVAL}${RecorderSettings.MAX_INTERVAL} 秒，默认 ${RecorderSettings.DEFAULT_INTERVAL} 秒。"
        ) {
            Slider(
                value = ui.sampleIntervalSec.toFloat(),
                onValueChange = { onSampleIntervalChange(it.toInt()) },
                valueRange = RecorderSettings.MIN_INTERVAL.toFloat()..RecorderSettings.MAX_INTERVAL.toFloat(),
                steps = 0
            )
        }

        SettingsCard(
            title = "录像时长",
            valueText = "${ui.recordDurationSec} 秒",
            description = "触发后录制多久。范围 ${RecorderSettings.MIN_DURATION}${RecorderSettings.MAX_DURATION} 秒，默认 ${RecorderSettings.DEFAULT_DURATION} 秒。"
        ) {
            Slider(
                value = ui.recordDurationSec.toFloat(),
                onValueChange = { onRecordDurationChange(it.toInt()) },
                valueRange = RecorderSettings.MIN_DURATION.toFloat()..RecorderSettings.MAX_DURATION.toFloat(),
                steps = 0
            )
        }

        SettingsCard(
            title = "相似度阈值",
            valueText = "${ui.thresholdPercent}% · 方法：${ui.compareMethod.label}",
            description = "阈值和「用哪种方法比」都搬到「首页 → 分析中心」里了，这里只做显示，方便你一眼看到当前值。"
        ) {
            TextButton(onClick = onOpenAiFromSettings) { Text("去分析中心调整") }
        }

        SettingsCard(
            title = "摄像头",
            valueText = cameras.firstOrNull { it.id == ui.cameraId }?.label
                ?: if (ui.cameraId.isBlank()) "默认" else "ID ${ui.cameraId}",
            description = "预览、拍照、录像、监控、预录和共享实时画面都用选中的摄像头；录制/监控/直播进行中不能切换；切镜头会按新镜头重新匹配分辨率。"
        ) {
            val selectCamera: (String) -> Unit = { id ->
                val blocked = ui.cameraRestarting || ui.state == RecorderState.RECORDING ||
                    ui.monitorActive || ui.liveActive
                if (blocked) {
                    cameraRejectMessage = if (ui.liveActive) {
                        "监控直播中不能切换摄像头，请先关闭直播"
                    } else {
                        "录制/监控中不能切换摄像头，请先停止录制"
                    }
                } else {
                    cameraRejectMessage = null
                    onCameraChange(id)
                }
            }
            CameraOptionRow(
                selected = ui.cameraId.isEmpty(),
                text = "默认（后置主摄）",
                onClick = { selectCamera("") }
            )
            if (!camerasLoaded) {
                Text("正在读取摄像头\u2026", fontSize = 12.sp, color = Color(0xFF607D8B))
            } else if (cameras.isEmpty()) {
                Text("没读到摄像头", fontSize = 12.sp, color = Color(0xFFB71C1C))
            } else {
                cameras.forEach { cam ->
                    val focalText = cam.equivFocalMm?.let { "≈${it}mm" }
                        ?: cam.focalMm?.let { String.format(Locale.US, "%.1fmm", it) }
                    val text = buildString {
                        append(cam.label)
                        append(" \u00B7 ID ").append(cam.id)
                        if (focalText != null && !cam.label.contains("≈")) {
                            append(" \u00B7 ").append(focalText)
                        }
                    }
                    CameraOptionRow(
                        selected = ui.cameraId == cam.id,
                        text = text,
                        onClick = { selectCamera(cam.id) }
                    )
                }
            }
            cameraRejectMessage?.let { message ->
                Text(message, fontSize = 12.sp, color = Color(0xFFB71C1C))
            }
            ui.cameraSwitchMessage?.let { message ->
                Text(message, fontSize = 12.sp, color = Color(0xFF1565C0))
            }
            ui.cameraFallbackMessage?.let { message ->
                Text(message, fontSize = 12.sp, color = Color(0xFFB71C1C))
            }
        }

        SettingsCard(
            title = "录制分辨率",
            valueText = targetText,
            description = "分辨率越低越省空间；估算按当前录像时长 ${ui.recordDurationSec} 秒折算。640\u00D7360/426\u00D7240 这两档会先按本机最小原生档录制，再自动压缩；压缩期间可以继续录，但会更耗电。"
        ) {
            TextButton(onClick = { resolutionExpanded = !resolutionExpanded }) {
                Text(
                    if (resolutionExpanded) "收起分辨率列表"
                    else "选择分辨率（${resolutions.size + compressionTiers.size} 档）"
                )
            }
            if (ui.cameraRestarting && ui.cameraSwitchMessage == null) {
                Text(
                    "相机正在按新分辨率重启，请稍候\u2026",
                    fontSize = 12.sp,
                    color = Color(0xFF1565C0)
                )
            }
            if (resolutionExpanded) {
                ResolutionOptionRow(
                    selected = ui.videoTargetWidth <= 0 || ui.videoTargetHeight <= 0,
                    text = "自动（由系统挑）",
                    onClick = { onVideoTargetChange(0, 0) }
                )
                if (resolutions.isEmpty()) {
                    Text(
                        "未读取到本机可录分辨率；请确认相机可用后再进入本页。",
                        fontSize = 12.sp,
                        color = Color(0xFFB71C1C)
                    )
                } else {
                    resolutions.forEach { option ->
                        val estimate = estimateSegment(option, ui.recordDurationSec, ui.events)
                        val text = buildString {
                            // 有档位名就写成 "4K · 3840×2160"，比纯像素更一眼可读
                            if (option.tierLabel.isNotBlank()) {
                                append(option.tierLabel).append(" \u00B7 ")
                            }
                            append(option.width).append('\u00D7').append(option.height)
                            append(" \u00B7 约 ")
                            append(estimate.megabytesText)
                            append(" MB/段（")
                            append(estimate.sourceLabel)
                            append("）")
                        }
                        ResolutionOptionRow(
                            selected = option.width == ui.videoTargetWidth &&
                                option.height == ui.videoTargetHeight,
                            text = text,
                            onClick = { onVideoTargetChange(option.width, option.height) }
                        )
                    }
                    compressionTiers.forEach { (width, height) ->
                        val estimate = estimateSegment(
                            CameraResolutionOption(
                                width = width,
                                height = height,
                                fps = minNative?.fps ?: 30,
                                tierLabel = "压缩"
                            ),
                            ui.recordDurationSec,
                            ui.events
                        )
                        val text = buildString {
                            append(
                                when {
                                    height <= 240 -> "240p"
                                    height <= 360 -> "360p"
                                    else -> "压缩"
                                }
                            ).append(" \u00B7 ")
                            append(width).append('\u00D7').append(height)
                            append(" \u00B7 需录制后压缩 \u00B7 约 ")
                            append(estimate.megabytesText)
                            append(" MB/段（")
                            append(estimate.sourceLabel)
                            append("）")
                        }
                        ResolutionOptionRow(
                            selected = width == ui.videoTargetWidth &&
                                height == ui.videoTargetHeight,
                            text = text,
                            onClick = { onVideoTargetChange(width, height) }
                        )
                    }
                }
            }
            ui.resolutionFallbackMessage?.let { message ->
                Text(message, fontSize = 12.sp, color = Color(0xFFB71C1C))
            }
            // 设备原生尺寸（不在四档里的）：选中就按最接近的原生档录制，录完压到这个尺寸
            val nativeExtra = remember(ui.cameraId, resolutions.size) {
                com.example.visualrecorder.device.DeviceCapabilitiesProbe
                    .primaryNativeSizes(context, ui.cameraId)
                    .filter { it.width > 0 && it.height > 0 }
                    .filter { size ->
                        val area = size.width.toLong() * size.height
                        val maxTierArea = resolutions.maxOfOrNull { it.width.toLong() * it.height } ?: Long.MAX_VALUE
                        area >= 426L * 240L && area < maxTierArea   // 只能"压下去"，压不上去
                    }
                    .filterNot { size -> resolutions.any { it.width == size.width && it.height == size.height } }
                    .take(8)
            }
            if (nativeExtra.isNotEmpty()) {
                Text(
                    "设备原生尺寸（选它 = 按最接近的原生档录制，录完压到这个尺寸）",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF00897B)
                )
                nativeExtra.forEach { size ->
                    ResolutionOptionRow(
                        selected = size.width == ui.videoTargetWidth && size.height == ui.videoTargetHeight,
                        text = "原生 ${size.width}\u00D7${size.height} \u00B7 录后压缩",
                        onClick = { onVideoTargetChange(size.width, size.height) }
                    )
                }
            }
        }

        SettingsCard(
            title = "监控每段时长",
            valueText = if (ui.monitorSegmentSec <= 0) "不限时（一直录）" else "${ui.monitorSegmentSec} 秒/段",
            description = "按这个长度切段，段越多合并越慢。选「不限」就只录一个文件：一直录到点「停止」或空间不足为止（建议先允许后台运行）。"
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                MONITOR_SEGMENT_OPTIONS_SEC.forEach { sec ->
                    val selected = ui.monitorSegmentSec == sec
                    TextButton(
                        onClick = { onMonitorSegmentChange(sec) },
                        modifier = Modifier
                            .weight(1f)
                            .background(
                                if (selected) Color(0xFFB2DFDB) else Color.Transparent,
                                RoundedCornerShape(8.dp)
                            )
                    ) { Text(if (sec <= 0) "不限" else "$sec", fontSize = 12.sp) }
                }
            }
        }

        SettingsCard(
            title = "存储上限",
            valueText = storageLimitLabel(ui.storageLimitMb),
            description = "超出上限会自动删除最早的事件（视频文件一起删）。"
        ) {
            TextButton(onClick = { storageExpanded = !storageExpanded }) {
                Text(if (storageExpanded) "收起容量选项" else "选择存储上限")
            }
            if (storageExpanded) {
                STORAGE_LIMIT_OPTIONS_MB.forEach { limitMb ->
                    ResolutionOptionRow(
                        selected = ui.storageLimitMb == limitMb,
                        text = storageLimitLabel(limitMb),
                        onClick = { onStorageLimitMbChange(limitMb) }
                    )
                }
            }
            Text(
                "已用 ${formatStorageSize(usedBytes)} / 上限 ${storageLimitLabel(ui.storageLimitMb)}",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF1565C0)
            )
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("保留事发前画面（约 10 秒）", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(
                        "开启后循环缓存最近约 10 秒，触发的视频会包含事发前画面；代价是持续录像，耗电和发热会增加。关闭后只录触发后的设定时长。",
                        fontSize = 12.sp,
                        color = Color(0xFF607D8B)
                    )
                }
                Switch(
                    checked = prerollEnabled,
                    onCheckedChange = { enabled -> PrerollSettings.setEnabled(context, enabled) }
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("屏幕常亮", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                    Text(
                        "开启后应用在前台时不熄屏；关闭则跟随系统熄屏（更省电）。",
                        fontSize = 12.sp,
                        color = Color(0xFF607D8B)
                    )
                }
                Switch(checked = ui.keepScreenOn, onCheckedChange = onKeepScreenOnChange)
            }
        }

        // ---- USB 外接（v2.10）：给电脑当麦克风/摄像头；默认关、不落盘、只回环 8935 ----
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            "USB 外接（给电脑当麦克风/摄像头）",
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 15.sp
                        )
                        Text(
                            "只走 USB 线；打开后通知栏会显示『USB 外接中』；App 重启后需重新开。",
                            fontSize = 12.sp,
                            color = Color(0xFF607D8B)
                        )
                    }
                    Switch(checked = ui.usbAttachActive, onCheckedChange = onUsbAttachChange)
                }
                ui.usbAttachError?.takeIf { it.isNotBlank() }?.let { message ->
                    Text(
                        message,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFC62828)
                    )
                }
            }
        }

        // ---- 电量守护（v2.3）：总开关 / 三档模式 / 温度保护 / 当前实读 ----
        SettingsCard(
            title = "电量守护",
            valueText = if (ui.powerGuardEnabled) "开" else "关",
            description = "常驻时的省电策略：按电量和电池温度自动暂停/恢复共享与采集；改动立刻生效并保存。"
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = ui.powerGuardEnabled, onCheckedChange = onPowerGuardEnabledChange)
                Text("  总开关（关闭后不再自动暂停或降档）", fontSize = 12.sp, color = Color(0xFF37474F))
            }
            val currentMode = RecorderSettings.normalizePowerGuardMode(ui.powerGuardMode)
            val modeOptions = listOf(
                Triple(PowerGuardModes.AUTO, "自动（默认）", "插电全速；未插电时熄屏并只在画面变化时分析，电量 <20% 暂停、≥25% 或插电恢复"),
                Triple(PowerGuardModes.CHARGE_ONLY, "只在充电时共享", "不插电就暂停共享与采集，插上电自动恢复"),
                Triple(PowerGuardModes.ALWAYS, "始终共享", "不按电量暂停（温度保护仍然生效）")
            )
            modeOptions.forEach { (mode, title, desc) ->
                val selected = currentMode == mode
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            if (selected) Color(0xFFE3F2FD) else Color(0xFFF5F5F5),
                            RoundedCornerShape(8.dp)
                        )
                        .clickable { onPowerGuardModeChange(mode) }
                        .padding(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(
                        text = (if (selected) "● " else "○ ") + title,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) Color(0xFF1565C0) else Color(0xFF37474F)
                    )
                    Text(desc, fontSize = 11.sp, color = Color(0xFF607D8B))
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = ui.tempGuardEnabled, onCheckedChange = onTempGuardEnabledChange)
                Text("  温度保护（≥43℃ 暂停，5 分钟后复测；降下来恢复）", fontSize = 12.sp, color = Color(0xFF37474F))
            }
            Text(
                text = "当前实读：" + powerGuard.readingLine(),
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (powerGuard.paused) Color(0xFFC62828) else Color(0xFF00695C)
            )
        }

        // ---- 后台保活：熄屏后要能继续值守，必须让系统别把本应用当"省电对象"杀掉 ----
        val batteryCtx = androidx.compose.ui.platform.LocalContext.current
        val checkExempt: () -> Boolean = {
            runCatching {
                (batteryCtx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager)
                    .isIgnoringBatteryOptimizations(batteryCtx.packageName)
            }.getOrDefault(false)
        }
        val exemptState = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(checkExempt()) }
        androidx.compose.runtime.LaunchedEffect(Unit) {
            while (true) {
                exemptState.value = checkExempt()
                kotlinx.coroutines.delay(2000)
            }
        }
        val batteryExempt = exemptState.value
        SettingsCard(
            title = "后台保活",
            valueText = if (batteryExempt) "已允许" else "未允许 · 熄屏可能被停",
            description = "熄屏后要继续值守，就得让系统别拿省电规则停掉本应用。未允许时常见表现：一熄屏就不采样、通知消失、回来发现什么都没录。"
        ) {
            Text(
                if (batteryExempt) "✓ 已不受电池限制" else "点这里去允许",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (batteryExempt) Color(0xFF2E7D32) else Color(0xFFEF6C00),
                modifier = Modifier
                    .background(
                        if (batteryExempt) Color(0xFFE8F5E9) else Color(0xFFFFF3E0),
                        RoundedCornerShape(8.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clickable(enabled = !batteryExempt) { onRequestBatteryExemption() }
            )
        }

        SettingsCard(
            title = "采集模式",
            valueText = ui.captureMode.label,
            description = "决定用画面还是用声音：只看=只采画面、录像不带声音；视听=画面和声音都采；只听=相机不启动，只录一条声音。"
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                com.example.visualrecorder.settings.CaptureMode.entries.forEach { mode ->
                    val selected = ui.captureMode == mode
                    Text(
                        mode.label,
                        fontSize = 13.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (selected) Color(0xFF1565C0) else Color(0xFF607D8B),
                        modifier = Modifier
                            .background(
                                if (selected) Color(0xFFE3F2FD) else Color(0xFFF5F5F5),
                                RoundedCornerShape(8.dp)
                            )
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .clickable { onCaptureModeChange(mode) }
                    )
                }
            }
        }

        SettingsCard(
            title = "录制声音",
            valueText = if (ui.recordAudio) "开" else "关",
            description = "开启后录像会同时录下现场声音（需要麦克风权限）。关掉只录画面。",
            ) {
                Switch(checked = ui.recordAudio, onCheckedChange = onRecordAudioChange)
            }

        SettingsCard(
            title = "智能分析与模型",
            valueText = if (ui.aiEnabled) "开（${ui.modelCount} 个模型）" else "关",
            description = "总开关关掉后完全不跑分析（只保留内置的 32×32 灰度画面活动判断）。导入的模型会复制到应用私有目录，换机不会自动带走。"
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = ui.aiEnabled, onCheckedChange = onAiEnabledChange)
                Text("  总开关", fontSize = 13.sp, color = Color(0xFF37474F))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "＋ 选一个模型文件",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF1565C0),
                    modifier = Modifier
                        .background(Color(0xFFE3F2FD), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .clickable { onPickModelFile() }
                )
                Text(
                    "＋ 选整个文件夹",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF1565C0),
                    modifier = Modifier
                        .background(Color(0xFFE3F2FD), RoundedCornerShape(8.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .clickable { onPickModelFolder() }
                )
            }
            if (ui.modelCount == 0) {
                Text(
                    "还没有模型。选 .onnx 或 .tflite 文件即可（.pt 需先在电脑上转换）。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B)
                )
            } else {
                Text(
                    "已导入 ${ui.modelCount} 个模型（.onnx / .tflite 可直接跑）",
                    fontSize = 12.sp,
                    color = Color(0xFF00897B)
                )
            }
        }

        SettingsCard(
            title = "推送到电脑（可选）",
            valueText = if (ui.pushUrl.isBlank()) "不推送" else "已设地址",
            description = "填了地址，每录完一条就把识别结果（人数/人脸/认人/声纹）主动送到这台电脑；送不出去也不影响录制，电脑下次能自己来拉。留空=不推。"
        ) {
            var pushUrlText by remember { mutableStateOf(ui.pushUrl) }
            LaunchedEffect(ui.pushUrl) { pushUrlText = ui.pushUrl }
            OutlinedTextField(
                value = pushUrlText,
                onValueChange = { pushUrlText = it },
                singleLine = true,
                label = { Text("例如 http://192.168.x.x:8930") },
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = { onPushUrlChange(pushUrlText) }) { Text("保存地址") }
                Spacer(Modifier.width(10.dp))
                Text(
                    if (ui.pushUrl.isBlank()) "当前：不推送" else "当前：${ui.pushUrl}",
                    fontSize = 12.sp,
                    color = Color(0xFF37474F)
                )
            }
        }

        SettingsCard(
            title = "设备能力",
            valueText = "扫描",
            description = "看看这台手机到底有哪些本事：几个摄像头、各自能录哪些原生尺寸、有哪些传感器、有没有麦克风。换机排查、以后分工都靠它。"
        ) {
            var capabilitiesText by remember { mutableStateOf<String?>(null) }
            Text(
                "点这里扫描本机能力",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFF1565C0),
                modifier = Modifier
                    .background(Color(0xFFE3F2FD), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
                    .clickable {
                        capabilitiesText = com.example.visualrecorder.device.DeviceCapabilitiesProbe
                            .collect(context, ui.cameraId)
                            .asSummaryText()
                    }
            )
            capabilitiesText?.let { text ->
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = { capabilitiesText = null },
                    confirmButton = {
                        androidx.compose.material3.TextButton(onClick = { capabilitiesText = null }) {
                            Text("知道了")
                        }
                    },
                    title = { Text("本机能力", fontWeight = FontWeight.SemiBold) },
                    text = {
                        // 能力清单很长（摄像头四路 × 每路几十档 + 传感器几十个），必须能上下滚动
                        androidx.compose.foundation.layout.Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 480.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(text, fontSize = 12.sp, lineHeight = 18.sp)
                        }
                    }
                )
            }
        }

        Text(
            text = "改动立即生效：采样间隔与阈值从下一轮采样开始使用，录像时长从下一次录像开始使用；切换录制分辨率或摄像头会重启相机；前置画面开关最迟在下一次采样时生效。",
            fontSize = 12.sp,
            color = Color(0xFF607D8B)
        )
    }
}

@Composable
private fun CameraOptionRow(
    selected: Boolean,
    text: String,
    onClick: () -> Unit
) {
    ResolutionOptionRow(selected = selected, text = text, onClick = onClick)
}

@Composable
private fun ResolutionOptionRow(
    selected: Boolean,
    text: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (selected) "\u2713" else "",
            modifier = Modifier.width(24.dp),
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFF1565C0)
        )
        Text(
            text = text,
            modifier = Modifier.weight(1f),
            fontSize = 12.sp,
            color = if (selected) Color(0xFF0D47A1) else Color(0xFF37474F),
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    valueText: String,
    description: String,
    content: @Composable () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, modifier = Modifier.weight(1f))
                Text(valueText, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color(0xFF1565C0))
            }
            Text(description, fontSize = 12.sp, color = Color(0xFF607D8B))
            content()
        }
    }
}

private data class SegmentEstimate(
    val megabytesText: String,
    val sourceLabel: String
)

/**
 * 优先取最近 3 条带分辨率的实测事件，先换算每条事件的字节/秒/像素，
 * 再按目标档位像素量缩放并乘当前录像时长。没有可用实测时退回经验公式。
 */
private fun estimateSegment(
    option: CameraResolutionOption,
    durationSec: Int,
    events: List<EventRecord>
): SegmentEstimate {
    val recentMeasured = events.asSequence()
        .filter {
            it.sizeBytes > 0L &&
                it.durationMs >= 1_000L &&
                it.videoWidth > 0 &&
                it.videoHeight > 0
        }
        .sortedByDescending { it.createdAtMs }
        .take(3)
        .toList()

    val bytesPerSecond = if (recentMeasured.isNotEmpty()) {
        val averageBytesPerSecondPerPixel = recentMeasured.map { event ->
            val durationSecActual = event.durationMs / 1000.0
            val pixels = event.videoWidth.toDouble() * event.videoHeight.toDouble()
            (event.sizeBytes / durationSecActual) / pixels
        }.average()
        averageBytesPerSecondPerPixel *
            option.width.toDouble() * option.height.toDouble()
    } else {
        option.width.toDouble() * option.height.toDouble() *
            option.fps.toDouble() * 0.45 / 8.0
    }

    val estimatedMb = bytesPerSecond * durationSec / (1024.0 * 1024.0)
    return SegmentEstimate(
        megabytesText = String.format(Locale.US, "%.1f", estimatedMb),
        sourceLabel = if (recentMeasured.isNotEmpty()) "按最近实测推算" else "按经验值估算"
    )
}

private fun storageLimitLabel(limitMb: Int): String = when (limitMb) {
    0 -> "不限制"
    512 -> "512 MB"
    1024 -> "1 GB"
    2048 -> "2 GB"
    4096 -> "4 GB"
    else -> "$limitMb MB"
}

private fun formatStorageSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = bytes / (1024.0 * 1024.0)
    val value = when {
        mb >= 1024.0 -> mb / 1024.0
        mb >= 1.0 -> mb
        else -> bytes / 1024.0
    }
    val unit = when {
        mb >= 1024.0 -> "GB"
        mb >= 1.0 -> "MB"
        else -> "KB"
    }
    val formatted = if (value >= 10.0 || value % 1.0 < 0.05) {
        String.format(Locale.US, "%.0f", value)
    } else {
        String.format(Locale.US, "%.1f", value)
    }
    return "$formatted $unit"
}

