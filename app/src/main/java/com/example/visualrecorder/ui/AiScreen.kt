package com.example.visualrecorder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import com.example.visualrecorder.ai.AiRegistry
import com.example.visualrecorder.ai.ModelStore
import com.example.visualrecorder.event.RecorderUiState
import org.json.JSONArray
import java.io.File
import com.example.visualrecorder.ai.ModelFile
import androidx.compose.foundation.clickable
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import com.example.visualrecorder.ai.SelfCheck
import com.example.visualrecorder.ai.WhitelistManager

/**
 * 分析中心：把"智能分析"从一句灰色占位，变成能进去看的显式入口。
 *
 * 看得到：开了哪些分析器、装了哪些模型、白名单里有几个人、总开关在哪；
 * 能动手：开关总闸、导入模型（单文件/整个文件夹）、删掉不用的模型。
 */
@Composable
fun AiScreen(
    ui: RecorderUiState,
    onAiEnabledChange: (Boolean) -> Unit = {},
    onFaceRecognitionChange: (Boolean) -> Unit = {},
    onSpeakerRecognitionChange: (Boolean) -> Unit = {},
    onPickModelFile: () -> Unit = {},
    onPickModelFolder: () -> Unit = {},
    onOpenSettings: () -> Unit = {},
    onCompareMethodChange: (com.example.visualrecorder.settings.CompareMethod) -> Unit = {},
    onThresholdChange: (Int) -> Unit = {},
    onTuningChange: (com.example.visualrecorder.settings.AiTuning) -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var models by remember { mutableStateOf(emptyList<ModelFile>()) }
    var faceNames by remember { mutableStateOf(emptyList<String>()) }
    var voiceNames by remember { mutableStateOf(emptyList<String>()) }
    var message by remember { mutableStateOf<String?>(null) }
    var checking by remember { mutableStateOf(false) }
    var checkResults by remember { mutableStateOf(emptyList<com.example.visualrecorder.ai.SelfCheck.Item>()) }

    fun reload() {
        models = ModelStore(context).list()
        faceNames = WhitelistManager.entries(context, WhitelistManager.Kind.FACE)
        voiceNames = WhitelistManager.entries(context, WhitelistManager.Kind.VOICE)
    }

    LaunchedEffect(Unit) { reload() }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("分析中心", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(
            "这里能看到手机现在「能算什么」，也能换模型、看白名单。全部在本机计算，不上传。",
            fontSize = 12.sp,
            color = Color(0xFF607D8B)
        )

        // 总开关
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("智能分析总开关", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (ui.aiEnabled) "开：采样时会跑所有分析器" else "关：完全不跑分析（只保留内置画面活动判断）",
                        fontSize = 12.sp,
                        color = Color(0xFF607D8B)
                    )
                }
                Switch(checked = ui.aiEnabled, onCheckedChange = onAiEnabledChange)
            }
        }

        // 画面比较：要不要算、用什么算、算出来给谁
        SectionTitle("画面比较（决定「要不要录」）")
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "手机每隔 ${ui.sampleIntervalSec} 秒看一眼画面：跟上一张比，变化够大就录一段。" +
                        "下面选「用哪种方法比」，阈值越低越敏感。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B),
                    lineHeight = 17.sp
                )
                com.example.visualrecorder.settings.CompareMethod.entries.forEach { method ->
                    val selected = ui.compareMethod == method
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                if (selected) Color(0xFFE3F2FD) else Color(0xFFF5F7F8),
                                RoundedCornerShape(8.dp)
                            )
                            .clickable { onCompareMethodChange(method) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                method.label + if (selected) "（当前）" else "",
                                fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            Text(method.hint, fontSize = 12.sp, color = Color(0xFF78909C))
                        }
                    }
                }
                Text("阈值：${ui.thresholdPercent}%（低于它就录）", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                androidx.compose.material3.Slider(
                    value = ui.thresholdPercent.toFloat(),
                    onValueChange = { onThresholdChange(it.toInt()) },
                    valueRange = 50f..99f,
                    steps = 48
                )
                Text(
                    "出错时怎么办：选了在线学习但模型没接上 / 还没学到第一帧，会自动退回「像素差」，" +
                        "并在日志里留一行说明——不会因为选错方法就永远不录像。",
                    fontSize = 12.sp,
                    color = Color(0xFF8D6E63),
                    lineHeight = 17.sp
                )
            }
        }

        // 算出来的东西给谁
        SectionTitle("结果给谁看")
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("① 本机：首页那行「分析：…」+ 每条记录里的「画面：…」", fontSize = 13.sp)
                Text(
                    "② 局域网：开「设备互联」后，同 Wi-Fi 的电脑可读 /api/v1/ai（实时）与 /api/v1/ai/recent（增量）；" +
                        "网页实时页右侧也有面板。用 6 位配对码就能读，关了共享立刻失效。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B)
                )
                Text(
                    "③ 主动推送：在「采集设置 → 推送到电脑」填地址后，录完一条就 POST 过去（失败不影响录制）。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B)
                )
                Text(
                    "④ 声纹/人脸只给名字与分数，不给特征值；白名单文件始终在手机本地，谁的名单由电脑生成。",
                    fontSize = 12.sp,
                    color = Color(0xFF2E7D32)
                )
            }
        }

        // 声音分析
        SectionTitle("声音分析")
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (ui.captureMode == com.example.visualrecorder.settings.CaptureMode.VISION_ONLY) {
                        "当前「只看」：不录音、也不算声音"
                    } else if (ui.recordAudio) {
                        "当前：录音开启，录完会算声纹"
                    } else {
                        "当前：录音关闭，声音不参与分析"
                    },
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text("门限：最响的 50 毫秒低于 −42 dB 就跳过（避免把环境噪声当成人声）", fontSize = 12.sp, color = Color(0xFF607D8B))
                Text(
                    "出错时：没有声纹模型 / 白名单为空 / 音频太短，都只记「不认人」或空，不影响录像；" +
                        "录音失败也不会中断守候。",
                    fontSize = 12.sp,
                    color = Color(0xFF8D6E63)
                )
            }
        }
        // 能力自检：不依赖外部条件，点一下就验
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("能力自检", fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "在手机内部造两张测试图跑一遍：画面活动、在线学习（学过就认得吗）、检测器是否接入、白名单人数。" +
                        "不用等有人经过、也不用管光线。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B),
                    lineHeight = 17.sp
                )
                Button(
                    onClick = {
                        checking = true
                        checkResults = emptyList()
                        scope.launch {
                            checkResults = runCatching { SelfCheck.run(context) }
                                .getOrElse { emptyList() }
                            checking = false
                        }
                    },
                    enabled = !checking
                ) { Text(if (checking) "正在自检…" else "跑一次自检") }
                checkResults.forEach { item ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (item.ok) "✓" else "!", color = if (item.ok) Color(0xFF2E7D32) else Color(0xFFEF6C00), fontSize = 15.sp)
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(item.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            Text(item.detail, fontSize = 11.sp, color = Color(0xFF78909C), lineHeight = 15.sp)
                        }
                    }
                }
            }
        }
        // 已接入分析器
        SectionTitle("已接入的分析器")
        if (!AiRegistry.isAvailable()) {
            Hint("一个都没接入。导入模型文件下面那张卡片。")
        } else {
            AiRegistry.analyzers().forEach { analyzer ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(analyzer.displayName, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        Text("编号 ${analyzer.id}", fontSize = 12.sp, color = Color(0xFF78909C))
                    }
                }
            }
        }

        // 数值微调：用户想改哪个就改哪个
        SectionTitle("数值微调（每项都能自己定）")
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    "改了立刻生效（下一次采样就用新值），不用重启。右边是当前值。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B)
                )
                NumberRow(
                    label = "声纹最短片段",
                    valueText = "${"%.1f".format(ui.tuning.speakerMinSeconds)} 秒",
                    hint = "短于它的片段不算声纹（太小容易误判陌生人）",
                    value = ui.tuning.speakerMinSeconds,
                    range = com.example.visualrecorder.settings.AiTuning.MIN_SPEAKER_SECONDS..
                        com.example.visualrecorder.settings.AiTuning.MAX_SPEAKER_SECONDS,
                    steps = 8,
                    onChange = { onTuningChange(ui.tuning.copy(speakerMinSeconds = it)) }
                )
                NumberRow(
                    label = "声纹音量门限",
                    valueText = "${"%.0f".format(ui.tuning.speakerLoudnessDb)} dB",
                    hint = "峰值低于它就不算（越接近 0 越严格）",
                    value = ui.tuning.speakerLoudnessDb,
                    range = com.example.visualrecorder.settings.AiTuning.MIN_SPEAKER_DB..
                        com.example.visualrecorder.settings.AiTuning.MAX_SPEAKER_DB,
                    steps = 15,
                    onChange = { onTuningChange(ui.tuning.copy(speakerLoudnessDb = it)) }
                )
                NumberRow(
                    label = "人脸相似度阈值",
                    valueText = "${ui.tuning.faceMatchPercent}%",
                    hint = "越像才算认识（越高越严格）",
                    value = ui.tuning.faceMatchPercent.toFloat(),
                    range = com.example.visualrecorder.settings.AiTuning.MIN_FACE_PERCENT.toFloat()..
                        com.example.visualrecorder.settings.AiTuning.MAX_FACE_PERCENT.toFloat(),
                    steps = 9,
                    onChange = { onTuningChange(ui.tuning.copy(faceMatchPercent = it.toInt())) }
                )
                NumberRow(
                    label = "人数检测置信度",
                    valueText = "${ui.tuning.yoloConfidencePercent}%",
                    hint = "低于它的「疑似人」不算人",
                    value = ui.tuning.yoloConfidencePercent.toFloat(),
                    range = com.example.visualrecorder.settings.AiTuning.MIN_YOLO_PERCENT.toFloat()..
                        com.example.visualrecorder.settings.AiTuning.MAX_YOLO_PERCENT.toFloat(),
                    steps = 15,
                    onChange = { onTuningChange(ui.tuning.copy(yoloConfidencePercent = it.toInt())) }
                )
                NumberRow(
                    label = "在线学习「熟悉」线",
                    valueText = "${ui.tuning.snnFamiliarPercent}%",
                    hint = "相似度高于它就算「见过」（越低越容易认成旧画面）",
                    value = ui.tuning.snnFamiliarPercent.toFloat(),
                    range = com.example.visualrecorder.settings.AiTuning.MIN_SNN_PERCENT.toFloat()..
                        com.example.visualrecorder.settings.AiTuning.MAX_SNN_PERCENT.toFloat(),
                    steps = 8,
                    onChange = { onTuningChange(ui.tuning.copy(snnFamiliarPercent = it.toInt())) }
                )
                TextButton(onClick = {
                    onTuningChange(com.example.visualrecorder.settings.AiTuning())
                }) { Text("恢复默认值") }
            }
        }
        // 白名单：清单 + 删除 + 导出
        SectionTitle("白名单（谁算「认识」）")
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("人脸：${faceNames.size} 人 · 声音：${voiceNames.size} 人", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                // 认人 / 认声音 两个闸门（只停「认出是谁」，不停数脸与录音）
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("认人", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (ui.faceRecognition) "开：认出是谁就记名字（仍会数脸）" else "关：只数脸，不认是谁",
                            fontSize = 12.sp,
                            color = if (ui.faceRecognition) Color(0xFF607D8B) else Color(0xFFB26A00),
                            lineHeight = 16.sp
                        )
                    }
                    Switch(checked = ui.faceRecognition, onCheckedChange = onFaceRecognitionChange)
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("认声音", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        Text(
                            if (ui.speakerRecognition) "开：录音/录像里会判是谁在说话" else "关：不判谁在说话（录音录像照常）",
                            fontSize = 12.sp,
                            color = if (ui.speakerRecognition) Color(0xFF607D8B) else Color(0xFFB26A00),
                            lineHeight = 16.sp
                        )
                    }
                    Switch(checked = ui.speakerRecognition, onCheckedChange = onSpeakerRecognitionChange)
                }
                if (faceNames.isEmpty() && voiceNames.isEmpty()) {
                    Text(
                        "还没有名单。名单文件由电脑生成（工具-从录像生成人脸白名单.py / 工具-从录音生成声纹白名单.py），" +
                            "放进手机后这里会列出来；0 人时只数数量、不猜是谁。",
                        fontSize = 12.sp,
                        color = Color(0xFF607D8B),
                        lineHeight = 17.sp
                    )
                }
                faceNames.forEach { name ->
                    EntryRow(name = name, kindLabel = "人脸") {
                        WhitelistManager.delete(context, WhitelistManager.Kind.FACE, name)
                        reload()
                        message = "已删除人脸名单：$name"
                    }
                }
                voiceNames.forEach { name ->
                    EntryRow(name = name, kindLabel = "声音") {
                        WhitelistManager.delete(context, WhitelistManager.Kind.VOICE, name)
                        reload()
                        message = "已删除声音名单：$name"
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { reload() }) { Text("刷新") }
                    TextButton(onClick = {
                        val exported = WhitelistManager.exportForAssistant(context)
                        message = if (exported != null) "已导出：${exported.absolutePath}" else "导出失败"
                    }) { Text("导出（assistant 兼容）") }
                    TextButton(onClick = onOpenSettings) { Text("去设置导入") }
                }
            }
        }

        // 附近设备（多机自动发现）：只在「设备互联」开启时才有广播
        var nearby by remember { mutableStateOf(emptyList<com.example.visualrecorder.share.Discovery.Peer>()) }
        LaunchedEffect(Unit) {
            while (true) {
                nearby = com.example.visualrecorder.share.Discovery.nearby()
                kotlinx.coroutines.delay(3_000)
            }
        }
        SectionTitle("附近设备（${nearby.size} 台）")
        Card(
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (com.example.visualrecorder.share.Discovery.isRunning())
                        "正在向局域网广播自己（每 4 秒一次），别的设备能自动看到这台手机。"
                    else
                        "现在没在广播：打开「设备互联」后，这台手机才会被别的设备自动发现。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B),
                    lineHeight = 17.sp
                )
                nearby.forEach { peer ->
                    Text(
                        "${peer.name} · ${peer.address}:${peer.port}",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                if (nearby.isEmpty()) {
                    Text("（暂时没发现别的设备）", fontSize = 12.sp, color = Color(0xFF90A4AE))
                }
            }
        }

        // 模型文件
        SectionTitle("模型文件（${models.size} 个）")
        if (models.isEmpty()) {
            Hint("还没有模型。点下面的「＋ 选一个模型文件」或「＋ 选整个文件夹」。")
        } else {
            models.forEach { model ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color.White),
                    elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(model.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                            Text(
                                "${model.kind} · ${formatSize(model.file.length())}" +
                                    if (model.runnable) "" else " · 不能直接跑（要先转成 .onnx/.tflite）",
                                fontSize = 12.sp,
                                color = if (model.runnable) Color(0xFF2E7D32) else Color(0xFFEF6C00)
                            )
                        }
                        TextButton(
                            onClick = {
                                val ok = runCatching { ModelStore(context).delete(model) }.isSuccess
                                message = if (ok) "已删除 ${model.name}" else "删除失败：${model.name}"
                                reload()
                            }
                        ) { Text("删除", color = Color(0xFFC62828)) }
                    }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onPickModelFile) { Text("＋ 选一个模型文件") }
            Button(
                onClick = onPickModelFolder,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF455A64))
            ) { Text("＋ 选整个文件夹") }
        }

        message?.let {
            Text(it, fontSize = 12.sp, color = Color(0xFF1565C0))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "提示：模型名里有 yolo → 数人；有 det_/face → 数脸；有 w600k/arcface → 认人；" +
                "有 campplus/speaker → 声纹。内置「画面活动」和「在线学习」不需要模型文件。",
            fontSize = 11.sp,
            color = Color(0xFF90A4AE),
            lineHeight = 16.sp
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF37474F))
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        color = Color(0xFF607D8B),
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFFF1F5F7), RoundedCornerShape(8.dp))
            .padding(12.dp)
    )
}

private fun countEntries(file: File): Int = runCatching {
    if (!file.exists()) 0 else JSONArray(file.readText()).length()
}.getOrDefault(0)

private fun formatSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> "%.1f GB".format(bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024)
    bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/** 一行"标签 + 当前值 + 一句说明 + 滑块"，滑块松开才回调。 */
@Composable
private fun NumberRow(
    label: String,
    valueText: String,
    hint: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int,
    onChange: (Float) -> Unit
) {
    var local by remember(value) { mutableStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Text(valueText, fontSize = 14.sp, color = Color(0xFF1565C0), fontWeight = FontWeight.SemiBold)
        }
        Text(hint, fontSize = 11.sp, color = Color(0xFF78909C), lineHeight = 15.sp)
        androidx.compose.material3.Slider(
            value = local,
            onValueChange = { local = it },
            onValueChangeFinished = { onChange(local) },
            valueRange = range,
            steps = steps
        )
    }
}

/** 一行名单：名字 + 类型 + 删除 */
@Composable
private fun EntryRow(name: String, kindLabel: String, onDelete: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFFF5F7F8), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(kindLabel, fontSize = 11.sp, color = Color(0xFF78909C))
        }
        TextButton(onClick = onDelete) { Text("删除", color = Color(0xFFC62828)) }
    }
}
