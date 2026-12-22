package com.example.visualrecorder.ui

import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.visualrecorder.ai.AiRegistry
import com.example.visualrecorder.event.RecorderState
import com.example.visualrecorder.event.RecorderUiState
import com.example.visualrecorder.settings.CaptureMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 首页（采集中心）—— 2026-12-13 第二轮重做。
 *
 * 上一版的问题：「连续录制」和「即时录像」两张卡各说各话，用户分不清谁是"一直录"、
 * 谁是"有变化才录"，而且互斥关系完全看不见。
 *
 * 这一版按用户给的定义把摄像头操作收成**三件事**：
 *  1. 全程录（一直录，可选每 X 秒一段，停下后自动压画质 + 拼接；默认一直录）
 *  2. 变化才录（画面有变化才录一段，阈值/检测方法/时长可调，省空间）
 *      —— 1 和 2 **互斥**，界面上做成二选一，只有一张卡能亮
 *  3. 实时直播（别的设备随时看画面）—— **兼容 1 和 2**，单独一个开关
 *
 * 布局：取景台 → 采集模式（二选一 + 主按钮） → 快捷条（立刻录一段 / 直播）
 *      → 数据与连接 → 智能分析 → 设置
 *
 * 命名原则：主标题两到四个字的动词短语，副标题一行小字说人话；没上线写"预留"。
 */
@Composable
fun HomeScreen(
    ui: RecorderUiState,
    hasCameraPermission: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    onPreviewViewReady: (PreviewView) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRecordNow: () -> Unit,
    onToggleLive: (Boolean) -> Unit,
    onOpenEvents: () -> Unit,
    onOpenShare: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHive: () -> Unit = {},
    onToggleMonitor: (Boolean) -> Unit = {},
    onOpenAi: () -> Unit = {},
    onOpenStreamTest: () -> Unit = {},
    onOpenScreenBoard: () -> Unit = {}
) {
    val fullRunning = ui.monitorActive
    // 注意：全程录进行中时 state 也是 RECORDING，所以必须排除 monitorActive，
    // 否则两张卡会同时挂"进行中"。
    val changeRunning = !ui.monitorActive && (
        ui.state == RecorderState.SAMPLING ||
            ui.state == RecorderState.COMPARING ||
            ui.state == RecorderState.RECORDING
        )

    // 用户选中的采集模式；实际在跑的时候以"正在跑的"为准，免得显示和事实不一致
    var isFullMode by rememberSaveable { mutableStateOf(true) }
    val mode = if (isFullMode) RecordMode.FULL else RecordMode.CHANGE
    LaunchedEffect(fullRunning, changeRunning) {
        if (fullRunning) isFullMode = true
        else if (changeRunning) isFullMode = false
    }

    val scope = rememberCoroutineScope()
    val sections = buildSections(
        ui = ui,
        onOpenEvents = onOpenEvents,
        onOpenShare = onOpenShare,
        onOpenSettings = onOpenSettings,
        onOpenHive = onOpenHive,
        onOpenAi = onOpenAi,
        onOpenStreamTest = onOpenStreamTest,
        onOpenScreenBoard = onOpenScreenBoard
    )

    Column(
        Modifier
            .fillMaxSize()
            .background(Palette.page)
            .verticalScroll(rememberScrollState())
    ) {
        StagePanel(ui = ui, hasCameraPermission = hasCameraPermission, onPreviewViewReady = onPreviewViewReady)

        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(top = 14.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!hasCameraPermission) {
                PermissionCard(onRequestPermission = onRequestPermission, onOpenSystemSettings = onOpenSystemSettings)
            }
            ui.errorMessage?.let { ErrorCard(message = it, onRetry = onStart) }

            // ── 采集模式：二选一，互斥 ──
            SectionHeader(title = "采集模式", hint = "二选一 · 同时只能跑一个", accent = Palette.brand)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ModeCard(
                    modifier = Modifier.weight(1f),
                    icon = "🎥",
                    title = if (ui.captureMode == CaptureMode.AUDIO_ONLY) "一直听" else "全程录",
                    subtitle = if (ui.captureMode == CaptureMode.AUDIO_ONLY) {
                        "从头录到尾 · 按段存 · 停止后合成"
                    } else {
                        "一直录 · 每 ${ui.monitorSegmentSec} 秒一段 · 停止后压缩拼接"
                    },
                    selected = isFullMode,
                    running = fullRunning,
                    enabled = !ui.cameraRestarting,
                    onSelect = { isFullMode = true }
                )
                ModeCard(
                    modifier = Modifier.weight(1f),
                    icon = "🎯",
                    title = if (ui.captureMode == CaptureMode.AUDIO_ONLY) "有动静才录" else "变化才录",
                    subtitle = "画面有变化才录一段 · 阈值可调 · 更省空间",
                    selected = isFullMode.not(),
                    running = changeRunning,
                    enabled = !ui.cameraRestarting,
                    onSelect = { isFullMode = false }
                )
            }

            // ── 主按钮：按选中的模式执行 ──
            PrimaryAction(
                ui = ui,
                mode = mode,
                fullRunning = fullRunning,
                changeRunning = changeRunning,
                onClick = {
                    when (mode) {
                        RecordMode.FULL -> {
                            if (fullRunning) {
                                onToggleMonitor(false)
                            } else if (changeRunning) {
                                // 互斥：先把"变化才录"停掉，等相机放开再开全程录
                                onStop()
                                scope.launch { delay(1500); onToggleMonitor(true) }
                            } else {
                                onToggleMonitor(true)
                            }
                        }
                        RecordMode.CHANGE -> {
                            if (changeRunning) {
                                onStop()
                            } else if (fullRunning) {
                                onToggleMonitor(false)
                                scope.launch { delay(1500); onStart() }
                            } else {
                                onStart()
                            }
                        }
                    }
                }
            )

            // ── 快捷条：立刻录一段 / 直播（直播可与任一并存） ──
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                QuickTile(
                    modifier = Modifier.weight(1f),
                    icon = "⏱",
                    title = "立刻录一段",
                    subtitle = "带前 10 秒",
                    enabled = !ui.cameraRestarting && !fullRunning && !changeRunning,
                    onClick = onRecordNow
                )
                QuickTile(
                    modifier = Modifier.weight(1f),
                    icon = "📡",
                    title = if (ui.liveActive) "直播中" else "实时直播",
                    subtitle = if (ui.liveActive) "点一下关掉" else "别的设备看画面",
                    enabled = !ui.cameraRestarting,
                    highlighted = ui.liveActive,
                    onClick = { onToggleLive(!ui.liveActive) }
                )
            }

            StatusPanel(ui)

            sections.forEach { SectionBlock(it) }

            Spacer(Modifier.height(14.dp))
        }
    }
}

private enum class RecordMode { FULL, CHANGE }

// ─────────────────────────── 配色 ───────────────────────────

private object Palette {
    val page = Color(0xFFF3F6F7)
    val card = Color(0xFFFFFFFF)
    val cardOff = Color(0xFFEDF1F2)
    val ink = Color(0xFF17282A)
    val inkSoft = Color(0xFF5C7074)
    val inkFaint = Color(0xFF94A5A8)
    val brand = Color(0xFF00897B)
    val brandDeep = Color(0xFF00695C)
    val brandWash = Color(0xFFD9F0EC)
    val stop = Color(0xFF37474F)
    val danger = Color(0xFFC62828)
    val stage = Color(0xFF0C1517)
    val line = Color(0xFFE3EAEB)
}

// ─────────────────────────── 取景台 ───────────────────────────

@Composable
private fun StagePanel(
    ui: RecorderUiState,
    hasCameraPermission: Boolean,
    onPreviewViewReady: (PreviewView) -> Unit
) {
    Box(
        Modifier
            .fillMaxWidth()
            .height(196.dp)
            .clipToBounds()
            .background(Palette.stage)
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
                "没有相机权限\n看不到画面",
                color = Color(0xFF9FB3B6),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier.align(Alignment.Center)
            )
        }

        Box(
            Modifier
                .fillMaxWidth()
                .height(92.dp)
                .align(Alignment.BottomCenter)
                .background(
                    Brush.verticalGradient(listOf(Color(0x00000000), Color(0xE6081012)))
                )
        )

        Row(
            Modifier
                .align(Alignment.TopStart)
                .padding(12.dp)
                .background(Color(0xCC000000), RoundedCornerShape(20.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                Modifier
                    .size(7.dp)
                    .background(stateColor(ui), RoundedCornerShape(50))
            )
            Spacer(Modifier.width(6.dp))
            Text(stateLabel(ui), color = Color.White, fontSize = 12.sp)
        }

        Text(
            modeChipText(ui),
            color = Color.White,
            fontSize = 11.sp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(12.dp)
                .background(modeChipColor(ui), RoundedCornerShape(20.dp))
                .padding(horizontal = 10.dp, vertical = 5.dp)
        )

        Column(
            Modifier
                .align(Alignment.BottomStart)
                .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
        ) {
            Text(
                stageHeadline(ui),
                color = Color.White,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(stageDetail(ui), color = Color(0xFFAFBFC2), fontSize = 11.sp)
        }
    }
}

private fun stageHeadline(ui: RecorderUiState): String = when {
    ui.liveActive && ui.monitorActive -> "边播边全程录"
    ui.liveActive && (ui.state == RecorderState.SAMPLING || ui.state == RecorderState.COMPARING) -> "边播边盯变化"
    ui.liveActive -> "有人在看"
    ui.monitorActive -> "全程录着"
    ui.state == RecorderState.RECORDING -> "有变化，正在录"
    ui.state == RecorderState.SAMPLING -> "盯着变化"
    ui.state == RecorderState.COMPARING -> "在比对画面"
    ui.state == RecorderState.SAVING -> "正在保存"
    ui.state == RecorderState.INITIALIZING -> "相机准备中"
    ui.state == RecorderState.ERROR -> "出问题了"
    else -> "还没开始"
}

private fun stageDetail(ui: RecorderUiState): String {
    val parts = mutableListOf<String>()
    parts.add(
        if (ui.videoTargetWidth > 0 && ui.videoTargetHeight > 0) {
            "${ui.videoTargetWidth}×${ui.videoTargetHeight}"
        } else {
            "分辨率自动"
        }
    )
    when (ui.captureMode) {
        CaptureMode.AUDIO_ONLY -> parts.add("不拍画面，只收声音")
        CaptureMode.VISION_ONLY -> parts.add("只拍画面，不录音")
        else -> parts.add(if (ui.recordAudio) "画音同录" else "只拍画面")
    }
    if (ui.monitorActive) parts.add("已录 ${ui.monitorSegments} 段")
    ui.events.takeIf { it.isNotEmpty() }?.let { parts.add("库里 ${it.size} 条") }
    return parts.joinToString(" · ")
}

private fun stateColor(ui: RecorderUiState): Color = when {
    ui.liveActive -> Color(0xFF42A5F5)
    ui.monitorActive -> Color(0xFFFF7043)
    ui.state == RecorderState.RECORDING -> Color(0xFFE53935)
    ui.state == RecorderState.SAMPLING -> Color(0xFF66BB6A)
    ui.state == RecorderState.ERROR -> Color(0xFFEF5350)
    else -> Color(0xFF9E9E9E)
}

private fun stateLabel(ui: RecorderUiState): String = when {
    ui.liveActive -> "直播中"
    ui.monitorActive -> "全程录中"
    ui.state == RecorderState.RECORDING -> "正在录像"
    ui.state == RecorderState.SAMPLING -> "守候中"
    ui.state == RecorderState.COMPARING -> "比对中"
    ui.state == RecorderState.INITIALIZING -> "准备中"
    ui.state == RecorderState.SAVING -> "保存中"
    ui.state == RecorderState.ERROR -> "出错了"
    else -> "空闲"
}

private fun modeChipText(ui: RecorderUiState): String = when (ui.captureMode) {
    CaptureMode.AUDIO_ONLY -> "只听"
    CaptureMode.VISION_ONLY -> "只看"
    else -> if (ui.recordAudio) "声音 开" else "声音 关"
}

private fun modeChipColor(ui: RecorderUiState): Color = when {
    ui.captureMode == CaptureMode.AUDIO_ONLY -> Color(0xFF4E342E)
    ui.recordAudio -> Color(0xCC1B5E20)
    else -> Color(0xAA37474F)
}

// ─────────────────────────── 模式卡 ───────────────────────────

@Composable
private fun ModeCard(
    modifier: Modifier,
    icon: String,
    title: String,
    subtitle: String,
    selected: Boolean,
    running: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit
) {
    Card(
        modifier = modifier.height(96.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = when {
                selected -> Palette.brandWash
                else -> Palette.card
            }
        ),
        border = if (selected) BorderStroke(1.5.dp, Palette.brand) else BorderStroke(1.dp, Palette.line),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        onClick = onSelect,
        enabled = enabled
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(icon, fontSize = 14.sp)
                Spacer(Modifier.width(5.dp))
                Text(
                    title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected) Palette.brandDeep else Palette.ink,
                    maxLines = 1
                )
                if (running) {
                    Spacer(Modifier.width(5.dp))
                    Badge("进行中", true)
                } else if (selected) {
                    Spacer(Modifier.width(5.dp))
                    Badge("已选", true)
                }
            }
            Text(
                subtitle,
                fontSize = 10.sp,
                lineHeight = 14.sp,
                color = if (selected) Palette.brandDeep else Palette.inkSoft,
                maxLines = 2
            )
        }
    }
}

// ─────────────────────────── 主按钮 ───────────────────────────

@Composable
private fun PrimaryAction(
    ui: RecorderUiState,
    mode: RecordMode,
    fullRunning: Boolean,
    changeRunning: Boolean,
    onClick: () -> Unit
) {
    val audioOnly = ui.captureMode == CaptureMode.AUDIO_ONLY
    val isRunning = if (mode == RecordMode.FULL) fullRunning else changeRunning
    val label = when {
        mode == RecordMode.FULL && fullRunning -> "停止并合成一条"
        mode == RecordMode.FULL && audioOnly -> "开始一直听"
        mode == RecordMode.FULL -> "开始全程录"
        audioOnly -> "开始听动静"
        changeRunning -> "停止守候"
        else -> "开始守候"
    }
    val hint = when {
        mode == RecordMode.FULL && fullRunning -> "已录 ${ui.monitorSegments} 段 · 停下后自动压画质并拼成一整条"
        mode == RecordMode.FULL -> "从头录到尾，不漏任何一刻；长时间录很占空间"
        changeRunning -> "正在按间隔比对画面，有变化才录一段"
        else -> "画面有变化才录一段，平时几乎不占空间"
    }

    Column {
        Button(
            onClick = onClick,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            enabled = !ui.cameraRestarting,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (isRunning) Palette.stop else Palette.brand,
                disabledContainerColor = Color(0xFFB9C6C8),
                disabledContentColor = Color.White
            ),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text(label, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(6.dp))
        Text(hint, fontSize = 11.sp, color = Palette.inkFaint)
    }
}

// ─────────────────────────── 快捷条 ───────────────────────────

@Composable
private fun QuickTile(
    modifier: Modifier,
    icon: String,
    title: String,
    subtitle: String,
    enabled: Boolean,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Card(
        modifier = modifier.height(58.dp),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = when {
                highlighted -> Color(0xFFDCEBFB)
                enabled -> Palette.card
                else -> Palette.cardOff
            }
        ),
        border = BorderStroke(1.dp, if (highlighted) Color(0xFF90CAF9) else Palette.line),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        onClick = onClick,
        enabled = enabled
    ) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(icon, fontSize = 14.sp)
            Spacer(Modifier.width(7.dp))
            Column {
                Text(
                    title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (enabled) Palette.ink else Palette.inkFaint,
                    maxLines = 1
                )
                Text(
                    subtitle,
                    fontSize = 10.sp,
                    color = if (enabled) Palette.inkSoft else Palette.inkFaint,
                    maxLines = 1
                )
            }
        }
    }
}

// ─────────────────────────── 状态条 ───────────────────────────

@Composable
private fun StatusPanel(ui: RecorderUiState) {
    val aiLine = buildString {
        ui.aiSummary?.let { append(it) }
        ui.lastSpeaker?.let {
            if (isNotEmpty()) append(" ｜ ")
            append("声音：")
            append(it)
        }
    }
    val rows = buildList {
        if (ui.statusText.isNotBlank()) add(ui.statusText to Palette.inkSoft)
        if (aiLine.isNotBlank()) add("分析：$aiLine" to Color(0xFF6A1B9A))
        ui.activityMarkText?.let { add("上次有变化：$it（那次没触发录像）" to Color(0xFF8D6E63)) }
        ui.noticeMessage?.let { add(it to Color(0xFF2E7D32)) }
        if (ui.compressionActive > 0) add("正在后台压缩 ${ui.compressionActive} 条…" to Palette.brandDeep)
    }
    if (rows.isEmpty()) return

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Palette.card),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            rows.forEach { (text, color) ->
                Row(verticalAlignment = Alignment.Top) {
                    Box(
                        Modifier
                            .padding(top = 6.dp)
                            .size(4.dp)
                            .background(color, RoundedCornerShape(50))
                    )
                    Spacer(Modifier.width(7.dp))
                    Text(text, fontSize = 12.sp, color = color)
                }
            }
        }
    }
}

// ─────────────────────────── 分组 ───────────────────────────

@Composable
private fun SectionHeader(title: String, hint: String, accent: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .width(3.dp)
                .height(13.dp)
                .background(accent, RoundedCornerShape(2.dp))
        )
        Spacer(Modifier.width(7.dp))
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF45585B))
        if (hint.isNotBlank()) {
            Spacer(Modifier.width(6.dp))
            Text(hint, fontSize = 10.sp, color = Palette.inkFaint)
        }
    }
}

@Composable
private fun SectionBlock(section: HomeSection) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SectionHeader(section.title, section.hint, section.accent)
        section.modules.chunked(2).forEach { row ->
            if (row.size == 1) {
                WideModuleCard(row.first(), Modifier.fillMaxWidth())
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.forEach { module -> ModuleCard(module, Modifier.weight(1f)) }
                }
            }
        }
    }
}

/** 首页分组清单——扩展点。加新能力在这里补一条；未上线写 enabled = false, badge = "预留"。 */
private fun buildSections(
    ui: RecorderUiState,
    onOpenEvents: () -> Unit,
    onOpenShare: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenHive: () -> Unit = {},
    onOpenAi: () -> Unit = {},
    onOpenStreamTest: () -> Unit = {},
    onOpenScreenBoard: () -> Unit = {}
): List<HomeSection> {
    val modeText = when (ui.captureMode) {
        CaptureMode.VISION_ONLY -> "只看"
        CaptureMode.AUDIO_ONLY -> "只听"
        else -> "视听"
    }
    val resolutionText = if (ui.videoTargetWidth > 0 && ui.videoTargetHeight > 0) {
        "${ui.videoTargetWidth}×${ui.videoTargetHeight}"
    } else {
        "自动"
    }
    return listOf(
        HomeSection(
            title = "数据与连接",
            hint = "存哪 · 怎么给出去",
            accent = Color(0xFF1E88E5),
            modules = listOf(
                HomeModule(
                    id = "events",
                    icon = "🗂",
                    title = "录像库",
                    subtitle = if (ui.events.isEmpty()) "还没有记录 · 按天分组" else "${ui.events.size} 条 · 按天分组",
                    badge = if (ui.events.isEmpty()) null else "${ui.events.size}",
                    onOpen = onOpenEvents
                ),
                HomeModule(
                    id = "share",
                    icon = "🔗",
                    title = "设备互联",
                    subtitle = "同一 Wi-Fi 互传 · 电脑下载",
                    onOpen = onOpenShare
                ),
                HomeModule(
                    id = "hive",
                    icon = "🐝",
                    title = "蜂群网络",
                    subtitle = "局域网发现 · 配对 · 签名声明",
                    onOpen = onOpenHive
                ),
                HomeModule(
                    id = "screenboard",
                    icon = "📺",
                    title = "提示屏",
                    subtitle = "电脑发一句话 · 手机大字显示（无线）",
                    onOpen = onOpenScreenBoard
                ),
                HomeModule(
                    id = "push",
                    icon = "📤",
                    title = "推送电脑",
                    subtitle = if (ui.pushUrl.isBlank()) "没设置 · 结论只留在手机" else "已设置 · 录完自动送",
                    badge = if (ui.pushUrl.isBlank()) null else "开",
                    onOpen = onOpenSettings
                ),
                HomeModule(
                    id = "streamtest",
                    icon = "🧪",
                    title = "推流测试",
                    subtitle = "拍照/录像/录音 + USB/局域网/蓝牙/本地 推流探测",
                    enabled = true,
                    onOpen = onOpenStreamTest
                )
            )
        ),
        HomeSection(
            title = "智能分析",
            hint = "本机算 · 不上云",
            accent = Color(0xFF7E57C2),
            modules = listOf(
                HomeModule(
                    id = "ai",
                    icon = "🧠",
                    title = "分析中心",
                    subtitle = if (AiRegistry.isAvailable()) {
                        "${AiRegistry.analyzers().size} 个分析器 · 模型 · 白名单"
                    } else {
                        "没接分析器 · 点进来导入模型"
                    },
                    badge = if (AiRegistry.isAvailable()) "${AiRegistry.analyzers().size}" else "空",
                    onOpen = onOpenAi
                ),
                HomeModule(
                    id = "llm",
                    icon = "✨",
                    title = "看图说话",
                    subtitle = "接大模型后，用一句话讲清发生了什么",
                    badge = "预留",
                    enabled = false,
                    onOpen = {}
                )
            )
        ),
        HomeSection(
            title = "设置",
            hint = "参数",
            accent = Color(0xFF78909C),
            modules = listOf(
                HomeModule(
                    id = "audio",
                    icon = "🎙",
                    title = "声音细则",
                    subtitle = "只听 / 音量门限 / 声纹",
                    onOpen = onOpenSettings
                ),
                HomeModule(
                    id = "settings",
                    icon = "⚙",
                    title = "采集设置",
                    subtitle = "$modeText · 间隔 ${ui.sampleIntervalSec}s · 时长 ${ui.recordDurationSec}s · " +
                        "阈值 ${ui.thresholdPercent}% · $resolutionText",
                    onOpen = onOpenSettings
                )
            )
        )
    )
}

data class HomeSection(
    val title: String,
    val modules: List<HomeModule>,
    val hint: String = "",
    val accent: Color = Color(0xFF00897B)
)

data class HomeModule(
    val id: String,
    val title: String,
    val subtitle: String,
    val icon: String = "•",
    val badge: String? = null,
    val enabled: Boolean = true,
    val onOpen: () -> Unit
)

@Composable
private fun ModuleCard(module: HomeModule, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.height(88.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (module.enabled) Palette.card else Palette.cardOff
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (module.enabled) 1.dp else 0.dp),
        onClick = { if (module.enabled) module.onOpen() },
        enabled = module.enabled
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 13.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(module.icon, fontSize = 14.sp)
                Spacer(Modifier.width(6.dp))
                Text(
                    module.title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (module.enabled) Palette.ink else Palette.inkFaint,
                    maxLines = 1
                )
                module.badge?.let {
                    Spacer(Modifier.width(5.dp))
                    Badge(it, module.enabled)
                }
            }
            Text(
                module.subtitle,
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = if (module.enabled) Palette.inkSoft else Palette.inkFaint,
                maxLines = 2
            )
        }
    }
}

@Composable
private fun WideModuleCard(module: HomeModule, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.height(68.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (module.enabled) Palette.card else Palette.cardOff
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (module.enabled) 1.dp else 0.dp),
        onClick = { if (module.enabled) module.onOpen() },
        enabled = module.enabled
    ) {
        Row(
            Modifier
                .fillMaxSize()
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(module.icon, fontSize = 15.sp)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        module.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (module.enabled) Palette.ink else Palette.inkFaint,
                        maxLines = 1
                    )
                    module.badge?.let {
                        Spacer(Modifier.width(5.dp))
                        Badge(it, module.enabled)
                    }
                }
                Text(
                    module.subtitle,
                    fontSize = 11.sp,
                    color = if (module.enabled) Palette.inkSoft else Palette.inkFaint,
                    maxLines = 1
                )
            }
            Text("›", fontSize = 20.sp, color = Palette.inkFaint)
        }
    }
}

@Composable
private fun Badge(text: String, enabled: Boolean) {
    Text(
        text,
        fontSize = 10.sp,
        color = if (enabled) Palette.brandDeep else Palette.inkFaint,
        modifier = Modifier
            .background(
                if (enabled) Palette.brandWash else Color(0xFFE0E6E7),
                RoundedCornerShape(7.dp)
            )
            .padding(horizontal = 6.dp, vertical = 1.dp)
    )
}
