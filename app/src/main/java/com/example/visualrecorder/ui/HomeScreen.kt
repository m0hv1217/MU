package com.example.visualrecorder.ui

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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.visualrecorder.ai.AiRegistry
import com.example.visualrecorder.event.RecorderState
import com.example.visualrecorder.event.RecorderUiState
import com.example.visualrecorder.settings.CaptureMode

/**
 * 首页（采集中心）。
 *
 * 布局思路：上面是"看得到镜头、按得到主按钮"的操作区，下面按用途分成三组：
 *  · 采集模式：连续录制 / 即时录像 / 实时查看
 *  · 数据与连接：录像库 / 设备互联 / 采集设置
 *  · 智能分析：预留接口，接入大模型后在这里出现
 *
 * 命名原则：主标题用两到四个字的动词短语，副标题一行小字解释"它是干什么的"。
 * 加新能力只需往 [buildSections] 里补一条，不用动布局。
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
    onToggleMonitor: (Boolean) -> Unit = {},
    onOpenAi: () -> Unit = {}
) {
    val running = (ui.state != RecorderState.IDLE && ui.state != RecorderState.ERROR) || ui.liveActive
    val sections = buildSections(
        ui = ui,
        onOpenEvents = onOpenEvents,
        onOpenShare = onOpenShare,
        onOpenSettings = onOpenSettings,
        onRecordNow = onRecordNow,
        onToggleLive = onToggleLive,
        onToggleMonitor = onToggleMonitor,
        onOpenAi = onOpenAi
    )

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
    ) {
        // 取景区：让用户一眼看到镜头画面与当前状态
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(190.dp)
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
                    "未获得相机权限\n无法预览画面",
                    color = Color.White,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            Row(
                Modifier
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
                                ui.monitorActive -> Color(0xFFFF7043)
                                ui.state == RecorderState.RECORDING -> Color(0xFFE53935)
                                ui.state == RecorderState.SAMPLING -> Color(0xFF43A047)
                                else -> Color(0xFF9E9E9E)
                            },
                            RoundedCornerShape(50)
                        )
                )
                Spacer(Modifier.width(6.dp))
                Text(stateLabel(ui), color = Color.White, fontSize = 12.sp)
            }
            // 右上角：声音开关状态，一眼可见
            Text(
                when (ui.captureMode) {
            com.example.visualrecorder.settings.CaptureMode.AUDIO_ONLY -> "只听"
            com.example.visualrecorder.settings.CaptureMode.VISION_ONLY -> "只看"
            else -> if (ui.recordAudio) "声音 开" else "声音 关"
        },
                color = Color.White,
                fontSize = 11.sp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .background(
                        if (ui.recordAudio) Color(0xCC1B5E20) else Color(0xAA424242),
                        RoundedCornerShape(20.dp)
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp)
            )
        }

        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (!hasCameraPermission) {
                PermissionCard(onRequestPermission = onRequestPermission, onOpenSystemSettings = onOpenSystemSettings)
            }
            if (ui.errorMessage != null) {
                ErrorCard(message = ui.errorMessage, onRetry = onStart)
            }

            // 主操作：守候（定时比对、有变化自动录）
            Button(
                onClick = { if (running) onStop() else onStart() },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
                enabled = running || (!ui.cameraRestarting && ui.state != RecorderState.RECORDING),
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (running) Color(0xFF455A64) else Color(0xFF00897B)
                ),
                shape = RoundedCornerShape(14.dp)
            ) {
                Text(
                    when {
                        ui.liveActive -> "停止实时查看"
                        ui.captureMode == com.example.visualrecorder.settings.CaptureMode.AUDIO_ONLY && running -> "停止听"
                        ui.captureMode == com.example.visualrecorder.settings.CaptureMode.AUDIO_ONLY -> "开始听"
                        running -> "停止守候"
                        ui.state == RecorderState.ERROR -> "重新开始守候"
                        else -> "开始守候"
                    },
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                if (running) "正在按间隔比对画面，有变化就自动录像" else "定时比对画面，有变化自动录像",
                fontSize = 11.sp,
                color = Color(0xFF78909C)
            )

            // 连续录制进行中：停止键常驻首屏，绝不放滚动区
            if (ui.monitorActive) {
                Button(
                    onClick = { onToggleMonitor(false) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        "停止并合成一条（已录 ${ui.monitorSegments} 段）",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            InfoLine(ui.statusText, Color(0xFF37474F))
                        // 一行汇总：画面结论 + 最近一次声纹结论
            val summaryLine = buildString {
                ui.aiSummary?.let { append(it) }
                ui.lastSpeaker?.let {
                    if (isNotEmpty()) append(" ｜ ")
                    append("声音：")
                    append(it)
                }
            }
            if (summaryLine.isNotBlank()) {
                InfoLine("分析：$summaryLine", Color(0xFF6A1B9A))
            }
            ui.activityMarkText?.let { InfoLine("最近有变化：$it（没触发录像）", Color(0xFF8D6E63)) }
            ui.noticeMessage?.let { InfoLine(it, Color(0xFF2E7D32)) }
            if (ui.compressionActive > 0) {
                InfoLine("正在后台压缩 ${ui.compressionActive} 条…", Color(0xFF00897B))
            }

            sections.forEach { section ->
                Text(
                    section.title,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF546E7A)
                )
                section.modules.chunked(2).forEach { rowItems ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        rowItems.forEach { module ->
                            ModuleCard(module, Modifier.weight(1f))
                        }
                        if (rowItems.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }

            Text(
                "采集模式说明：连续录制=一直录、按段存、停止后合成一条；即时录像=现在录一段；实时查看=别人用浏览器看现场。",
                fontSize = 11.sp,
                color = Color(0xFF90A4AE)
            )
        }
    }
}

private fun stateLabel(ui: RecorderUiState): String = when {
    ui.liveActive -> "实时查看中"
    ui.monitorActive -> "连续录制中 · ${ui.monitorSegments} 段"
    ui.state == RecorderState.RECORDING -> "正在录像"
    ui.state == RecorderState.SAMPLING -> "守候中"
    ui.state == RecorderState.COMPARING -> "比对中"
    ui.state == RecorderState.INITIALIZING -> "准备中"
    ui.state == RecorderState.SAVING -> "保存中"
    ui.state == RecorderState.ERROR -> "出错了"
    else -> "空闲"
}

/**
 * 首页分组清单——**扩展点**。
 * 加新能力：在对应分组的 modules 里加一条 HomeModule；未上线的写 enabled = false, badge = "预留"。
 */
private fun buildSections(
    ui: RecorderUiState,
    onOpenEvents: () -> Unit,
    onOpenShare: () -> Unit,
    onOpenSettings: () -> Unit,
    onRecordNow: () -> Unit,
    onToggleLive: (Boolean) -> Unit,
    onToggleMonitor: (Boolean) -> Unit,
    onOpenAi: () -> Unit = {}
): List<HomeSection> {
    val canRecordNow = ui.state == RecorderState.SAMPLING || ui.state == RecorderState.COMPARING
    val resolutionText = if (ui.videoTargetWidth > 0 && ui.videoTargetHeight > 0) {
        "${ui.videoTargetWidth}×${ui.videoTargetHeight}"
    } else {
        "自动"
    }
    val modeText = when (ui.captureMode) {
        CaptureMode.VISION_ONLY -> "只看"
        CaptureMode.AUDIO_ONLY -> "只听"
        else -> "视听"
    }
    return listOf(
        HomeSection(
            title = "录制",
            modules = listOf(
                HomeModule(
                    id = "monitor",
                    title = if (ui.monitorActive) "停止录制" else "连续录制",
                    subtitle = if (ui.monitorActive) {
                        "已录 ${ui.monitorSegments} 段 · 停止后合成一条"
                    } else {
                        "一直录 · 每 ${ui.monitorSegmentSec} 秒一段 · 停止后合成"
                    },
                    badge = if (ui.monitorActive) "进行中" else null,
                    onOpen = { onToggleMonitor(!ui.monitorActive) }
                ),
                HomeModule(
                    id = "record_now",
                    title = "即时录像",
                    subtitle = "现在录一段 · 含前 10 秒",
                    enabled = !ui.cameraRestarting,
                    onOpen = onRecordNow
                ),
                HomeModule(
                    id = "live",
                    title = if (ui.liveActive) "停止查看" else "实时查看",
                    subtitle = if (ui.liveActive) "别人正在看画面" else "电脑浏览器看现场",
                    badge = if (ui.liveActive) "进行中" else null,
                    enabled = !ui.cameraRestarting,
                    onOpen = { onToggleLive(!ui.liveActive) }
                )
            )
        ),
        HomeSection(
            title = "看记录",
            modules = listOf(
                HomeModule(
                    id = "events",
                    title = "录像库",
                    subtitle = if (ui.events.isEmpty()) {
                        "还没有记录 · 按天分组 · 可筛选"
                    } else {
                        "${ui.events.size} 条 · 按天分组 · 可筛选"
                    },
                    badge = if (ui.events.isEmpty()) null else "${ui.events.size}",
                    onOpen = onOpenEvents
                ),
                HomeModule(
                    id = "share",
                    title = "设备互联",
                    subtitle = "同一 Wi-Fi 下互传 · 电脑下载",
                    onOpen = onOpenShare
                )
            )
        ),
        HomeSection(
            title = "智能",
            modules = listOf(
                HomeModule(
                    id = "ai",
                    title = "分析中心",
                    subtitle = if (AiRegistry.isAvailable()) {
                        "${AiRegistry.analyzers().size} 个分析器 · 模型 · 白名单"
                    } else {
                        "还没接入分析器 · 点进来导入模型"
                    },
                    badge = if (AiRegistry.isAvailable()) "${AiRegistry.analyzers().size}" else "空",
                    onOpen = onOpenAi
                ),
                HomeModule(
                    id = "push",
                    title = "推送到电脑",
                    subtitle = if (ui.pushUrl.isBlank()) "未设置 · 识别结果只留在手机" else "已设置 · 录完自动送过去",
                    badge = if (ui.pushUrl.isBlank()) null else "开",
                    onOpen = onOpenSettings
                )
            )
        ),
        HomeSection(
            title = "设置",
            modules = listOf(
                HomeModule(
                    id = "settings",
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
    val modules: List<HomeModule>
)

data class HomeModule(
    val id: String,
    val title: String,
    val subtitle: String,
    val badge: String? = null,
    val enabled: Boolean = true,
    val onOpen: () -> Unit
)

@Composable
private fun ModuleCard(module: HomeModule, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.height(92.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (module.enabled) Color.White else Color(0xFFF3F6F7)
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = if (module.enabled) 1.dp else 0.dp),
        onClick = { if (module.enabled) module.onOpen() },
        enabled = module.enabled
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .padding(12.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    module.title,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (module.enabled) Color(0xFF1B2B2B) else Color(0xFF7A8A8D)
                )
                module.badge?.let {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        it,
                        fontSize = 10.sp,
                        color = Color(0xFF00695C),
                        modifier = Modifier
                            .background(Color(0xFFD7F0EA), RoundedCornerShape(6.dp))
                            .padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
            }
            Text(
                module.subtitle,
                fontSize = 11.sp,
                color = if (module.enabled) Color(0xFF607D8B) else Color(0xFF9AA5A8),
                maxLines = 2
            )
        }
    }
}

@Composable
private fun InfoLine(text: String, color: Color) {
    Text(text, fontSize = 12.sp, color = color)
}
