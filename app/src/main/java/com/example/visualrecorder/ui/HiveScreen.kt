package com.example.visualrecorder.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.visualrecorder.hive.HiveCapsServiceUi
import com.example.visualrecorder.hive.HiveDiscoveredUi
import com.example.visualrecorder.hive.HiveNodeRowUi
import com.example.visualrecorder.hive.HiveOpsAccessUi
import com.example.visualrecorder.hive.HiveOutgoingUi
import com.example.visualrecorder.hive.HivePendingUi
import com.example.visualrecorder.hive.HiveTrustUi
import com.example.visualrecorder.hive.HiveUiState
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val hiveTimeFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA)
private val hiveFaint = Color(0xFF607D8B)
private val hiveDanger = Color(0xFFC62828)
private val hiveOk = Color(0xFF2E7D32)
private val hiveWarn = Color(0xFFE65100)

private fun nodeStatusLabel(status: String): String = when (status) {
    "ready" -> "就绪"
    "degraded" -> "降级"
    "restarting" -> "启动中"
    "maintenance" -> "维护中"
    else -> status
}

private fun linkStatusLabel(status: String): String = when (status) {
    "up" -> "在线"
    "suspect" -> "可疑"
    "down" -> "离线"
    "unknown" -> "未知"
    else -> status
}

private fun trustStatusLabel(status: String): String = when (status) {
    "trusted" -> "trusted"
    "revoked" -> "revoked"
    else -> "unknown"
}

private fun outgoingStateLabel(state: String): String = when (state) {
    "awaiting_confirm" -> "等待本机确认"
    "waiting_peer_confirm" -> "等待对方确认"
    "trusted" -> "配对成功"
    "failed" -> "失败"
    "expired" -> "已过期"
    "cancelled" -> "已取消"
    else -> state
}

private fun timeText(ms: Long): String =
    if (ms <= 0L) "—" else hiveTimeFormat.format(Date(ms))

@Composable
fun HiveScreen(
    state: HiveUiState,
    onToggleEnabled: (Boolean) -> Unit,
    onSetName: (String) -> Unit,
    onOpenPairWindow: () -> Unit,
    onClosePairWindow: () -> Unit,
    onConfirmPending: (String) -> Unit,
    onDenyPending: (String) -> Unit,
    onPairStart: (String?, String, String) -> Unit,
    onConfirmOutgoing: (String) -> Unit,
    onDenyOutgoing: (String) -> Unit,
    onRevokeTrust: (String) -> Unit,
    onResetIdentity: () -> Unit,
    onScreenOpen: () -> Unit = {},
    onSetAllowedOps: (String, List<String>) -> Unit = { _, _ -> },
    onShowCapsDetail: (String) -> Unit = {},
    onClearCapsDetail: () -> Unit = {},
    onOpenAccessLog: () -> Unit = {}
) {
    LaunchedEffect(Unit) { onScreenOpen() }
    var nameInput by remember { mutableStateOf("") }
    LaunchedEffect(state.identity?.nodeId, state.identity?.name) {
        nameInput = state.identity?.name ?: ""
    }
    var addressInput by rememberSaveable { mutableStateOf("") }
    var codeInput by rememberSaveable { mutableStateOf("") }
    var selectedNodeId by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedName by rememberSaveable { mutableStateOf("") }
    var revokeTarget by remember { mutableStateOf<HiveTrustUi?>(null) }
    var showResetConfirm by remember { mutableStateOf(false) }
    var authTarget by remember { mutableStateOf<HiveTrustUi?>(null) }
    var authLocalOps by remember(authTarget?.nodeId) { mutableStateOf<List<String>?>(null) }
    var nodeNotice by remember { mutableStateOf<String?>(null) }
    var showAccessLog by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // N1：顶部提示条固定在外层 Column 顶部，不随内层 verticalScroll 滚走
        HiveMessageBanner(state.message, state.messageExpiresAt)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
        state.error?.let { err ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFEBEE))
            ) {
                Text(err, color = hiveDanger, modifier = Modifier.padding(12.dp), fontSize = 13.sp)
            }
        }
        state.guardNotice?.let { notice ->
            Card(
                Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0))
            ) {
                Text("电量守护已暂停：$notice", color = hiveWarn, modifier = Modifier.padding(12.dp), fontSize = 13.sp)
            }
        }
        if (state.busy) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.padding(4.dp))
                Text("处理中…", fontSize = 13.sp, color = hiveFaint)
            }
        }

        // ① 开关「开启蜂群」
        HiveSection("开启蜂群") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("开启蜂群", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text(
                        when {
                            !state.tlsSupported -> state.tlsMessage ?: "本机不支持 TLS 1.3，蜂群已禁用"
                            state.running -> "运行中 · 主端口 ${state.mainPort}"
                            state.starting -> "正在启动…"
                            else -> "已关闭（默认关）"
                        },
                        fontSize = 12.sp,
                        color = if (state.tlsSupported) hiveFaint else hiveDanger
                    )
                    Text(
                        "开关状态：${if (state.enabled) "已开启" else "已关闭"}",
                        fontSize = 12.sp,
                        color = hiveFaint
                    )
                }
                Switch(
                    checked = state.enabled,
                    onCheckedChange = onToggleEnabled,
                    enabled = state.tlsSupported && !state.busy && !state.starting
                )
            }
        }

        // ② 本机身份
        HiveSection("本机身份") {
            val ident = state.identity
            if (ident == null) {
                Text("尚未生成身份（开启蜂群后自动创建）", fontSize = 13.sp, color = hiveFaint)
            } else {
                Text("显示名：${ident.displayName}", fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { if (it.length <= 32) nameInput = it },
                        label = { Text("名字（≤32 字）") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = { onSetName(nameInput) }, enabled = nameInput.trim().isNotEmpty()) {
                        Text("保存")
                    }
                }
                Text("node_id：${ident.nodeId}", fontFamily = FontFamily.Monospace, fontSize = 12.sp)
                Text("指纹：${ident.shortFingerprint}", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                Text("完整指纹：${ident.keyFingerprint}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = hiveFaint)
                Text("密钥存储：${ident.keyStorage} · key_version=${ident.keyVersion}", fontSize = 12.sp, color = hiveFaint)
                if (state.running) {
                    val statusLine = if (state.status.pauseReason != null) {
                        "当前状态：${nodeStatusLabel(state.status.nodeStatus)}（原因：${state.status.pauseReason}）"
                    } else {
                        "当前状态：${nodeStatusLabel(state.status.nodeStatus)}"
                    }
                    Text(statusLine, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "电量 ${state.status.battery.level}% · ${if (state.status.battery.charging) "充电中" else "未插电"}" +
                            (state.status.temperatureC?.let { " · 温度 ${it}℃" } ?: "") +
                            " · 可用存储 ${state.status.storageFreeBytes / (1024 * 1024)} MB",
                        fontSize = 12.sp,
                        color = hiveFaint
                    )
                    Text("能力表 caps_revision=${state.capsRevision}", fontSize = 11.sp, color = hiveFaint)
                }
            }
        }

        // ③ 发现列表
        HiveSection("发现列表") {
            if (state.discovered.isEmpty()) {
                Text("暂未发现其它蜂群节点（每 4 秒 UDP 8931 广播）", fontSize = 13.sp, color = hiveFaint)
            } else {
                state.discovered.forEach { d ->
                    DiscoveredRow(d) {
                        selectedNodeId = d.nodeId
                        selectedName = d.name
                        addressInput = if (d.pairing && d.pairPort != null) "${d.address}:${d.pairPort}" else "${d.address}:${d.port}"
                    }
                }
            }
        }
        // ④ 配对区
        HiveSection("配对区") {
            Button(
                onClick = { if (state.pairingWindowOpen) onClosePairWindow() else onOpenPairWindow() },
                enabled = state.running && !state.guardPaused && !state.busy
            ) {
                Text(if (state.pairingWindowOpen) "关闭配对窗口" else "允许新设备配对")
            }
            if (!state.running) {
                Text("请先开启蜂群", fontSize = 12.sp, color = hiveFaint)
            } else if (state.guardPaused) {
                Text("电量守护暂停中，不能开启配对窗口", fontSize = 12.sp, color = hiveWarn)
            }
            if (state.pairingWindowOpen) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F7FB))
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("本机配对码（6 位一次性）", fontSize = 12.sp, color = hiveFaint)
                        Text(
                            state.pairCode ?: "------",
                            fontSize = 36.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            "剩余 ${state.pairRemainingSec} 秒 · 配对端口 ${state.pairPort ?: 0}",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        state.identity?.let {
                            Text("本机：${it.displayName} · 指纹 ${it.shortFingerprint}", fontSize = 12.sp, color = hiveFaint)
                        }
                    }
                }
            }
            if (state.pending.isNotEmpty()) {
                Text("待确认请求", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                state.pending.forEach { p -> PendingCard(p, onConfirmPending, onDenyPending) }
            }

            Text("添加设备（发起配对）", fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
            if (selectedNodeId != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("已选发现设备：$selectedName（$selectedNodeId）", fontSize = 12.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { selectedNodeId = null; selectedName = "" }) { Text("清除") }
                }
            }
            OutlinedTextField(
                value = addressInput,
                onValueChange = {
                    addressInput = it
                    if (selectedNodeId != null) selectedNodeId = null
                },
                label = { Text("地址:配对端口（也可点发现列表「填入」）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = codeInput,
                    onValueChange = { codeInput = it.filter { ch -> ch.isDigit() }.take(6) },
                    label = { Text("6 位配对码") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { onPairStart(selectedNodeId, addressInput, codeInput) },
                    enabled = state.running && !state.guardPaused && addressInput.isNotBlank() && codeInput.length == 6
                ) {
                    Text("发起配对")
                }
            }
            if (state.outgoing.isNotEmpty()) {
                Text("我发起的配对", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                state.outgoing.forEach { o -> OutgoingCard(o, onConfirmOutgoing, onDenyOutgoing) }
            }
        }

        // ⑤ 信任列表
        HiveSection("信任列表") {
            if (state.trust.isEmpty()) {
                Text("还没有已配对的设备", fontSize = 13.sp, color = hiveFaint)
            } else {
                state.trust.forEach { t ->
                    Card(
                        Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFFF7F9FA))
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(t.name.ifBlank { t.nodeId.take(8) }, fontWeight = FontWeight.SemiBold)
                                    Text("短指纹：${t.shortFingerprint}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                                    Text(
                                        "trust_status=${trustStatusLabel(t.trustStatus)}" +
                                            (t.address?.let { " · $it" } ?: "") +
                                            (t.port?.let { ":$it" } ?: ""),
                                        fontSize = 12.sp,
                                        color = if (t.trustStatus == "trusted") hiveOk else hiveDanger
                                    )
                                    Text("配对时间：${timeText(t.pairedAt)}", fontSize = 11.sp, color = hiveFaint)
                                    t.revokedAt?.let { Text("撤销时间：${timeText(it)}", fontSize = 11.sp, color = hiveFaint) }
                                }
                                if (t.trustStatus == "trusted") {
                                    Column(horizontalAlignment = Alignment.End) {
                                        TextButton(
                                            onClick = {
                                                authTarget = t
                                                authLocalOps = null
                                            },
                                            enabled = state.running
                                        ) { Text("授权") }
                                        if (!state.running) {
                                            Text("先开启蜂群", fontSize = 10.sp, color = hiveWarn)
                                        }
                                        TextButton(onClick = { revokeTarget = t }) { Text("撤销", color = hiveDanger) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // ⑥ 节点表 + 重置本机身份
        HiveSection("节点表") {
            Row(Modifier.fillMaxWidth()) {
                Text("名称", fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.weight(1.2f))
                Text("它自己说", fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.weight(1f))
                Text("我这边", fontWeight = FontWeight.Bold, fontSize = 12.sp, modifier = Modifier.weight(1f))
            }
            if (state.nodes.isEmpty()) {
                Text("暂无节点", fontSize = 13.sp, color = hiveFaint)
            } else {
                state.nodes.forEach { n ->
                    NodeTableRow(
                        n = n,
                        onClick = {
                            when {
                                n.isSelf -> Unit
                                n.trustStatus == "trusted" && n.sourceKind == "direct" -> onShowCapsDetail(n.nodeId)
                                n.sourceKind == "relayed" -> nodeNotice =
                                    "经中继看到/未信任，不能直接取能力详情（该节点经中继看到）"
                                else -> nodeNotice =
                                    "经中继看到/未信任，不能直接取能力详情（尚未信任该设备）"
                            }
                        }
                    )
                }
            }
            Button(
                onClick = { showResetConfirm = true },
                colors = ButtonDefaults.buttonColors(containerColor = hiveDanger),
                enabled = !state.busy,
                modifier = Modifier.padding(top = 6.dp)
            ) {
                Text("重置本机身份")
            }
            Text("重置会生成新 node_id + 新密钥 + 新证书，并清空信任/counter/能力表版本/端口/节点表记录。", fontSize = 11.sp, color = hiveFaint)
        }

        // ⑦ 访问记录（保留原 6 区块文案，新增入口）
        HiveSection("访问记录") {
            Text("最近 20 条 ops 访问（含被拒/限流等错误）", fontSize = 12.sp, color = hiveFaint)
            Button(onClick = {
                onOpenAccessLog()
                showAccessLog = true
            }) { Text("查看访问记录") }
        }
        }
    }

    revokeTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { revokeTarget = null },
            title = { Text("撤销信任") },
            text = {
                Text("撤销后将立刻断开与「${target.name.ifBlank { target.nodeId.take(8) }}」的所有连接，且不再接受它的证书。确定撤销？")
            },
            confirmButton = {
                TextButton(onClick = {
                    onRevokeTrust(target.nodeId)
                    revokeTarget = null
                }) { Text("确认撤销", color = hiveDanger) }
            },
            dismissButton = { TextButton(onClick = { revokeTarget = null }) { Text("取消") } }
        )
    }

    if (showResetConfirm) {
        AlertDialog(
            onDismissRequest = { showResetConfirm = false },
            title = { Text("重置本机身份") },
            text = {
                Text("将生成新的 node_id、新密钥和新证书，并清空全部信任记录、counter、能力表版本、端口与节点表记录。旧设备需要重新配对，操作不可撤销。确定重置？")
            },
            confirmButton = {
                TextButton(onClick = {
                    onResetIdentity()
                    showResetConfirm = false
                }) { Text("确认重置", color = hiveDanger) }
            },
            dismissButton = { TextButton(onClick = { showResetConfirm = false }) { Text("取消") } }
        )
    }


    authTarget?.let { target ->
        val current = state.trust.firstOrNull { it.nodeId == target.nodeId } ?: target
        val allowed = authLocalOps ?: current.allowedOps
        AlertDialog(
            onDismissRequest = { authTarget = null },
            title = { Text("设备授权") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "设备：${current.name.ifBlank { current.nodeId.take(8) }}（${current.shortFingerprint}）",
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("看事件清单（events.list）", fontSize = 14.sp)
                            Text("允许对方查看事件清单（仅元数据，无路径）", fontSize = 11.sp, color = hiveFaint)
                        }
                        Switch(
                            checked = allowed.contains("events.list"),
                            onCheckedChange = { checked ->
                                val next = if (checked) {
                                    (allowed + "events.list").distinct()
                                } else {
                                    allowed.filter { it != "events.list" }
                                }
                                authLocalOps = next
                                onSetAllowedOps(current.nodeId, next)
                            },
                            enabled = state.running
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("看缩略图（events.thumb）", fontSize = 14.sp)
                            Text("允许对方获取视频缩略图（JPEG）", fontSize = 11.sp, color = hiveFaint)
                        }
                        Switch(
                            checked = allowed.contains("events.thumb"),
                            onCheckedChange = { checked ->
                                val next = if (checked) {
                                    (allowed + "events.thumb").distinct()
                                } else {
                                    allowed.filter { it != "events.thumb" }
                                }
                                authLocalOps = next
                                onSetAllowedOps(current.nodeId, next)
                            },
                            enabled = state.running
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("取原文件（events.file）", fontSize = 14.sp)
                            Text("允许对方下载原始录像/录音（单文件 ≤200MB）；随时可关，关掉立即生效", fontSize = 11.sp, color = hiveFaint)
                        }
                        Switch(
                            checked = allowed.contains("events.file"),
                            onCheckedChange = { checked ->
                                val next = if (checked) {
                                    (allowed + "events.file").distinct()
                                } else {
                                    allowed.filter { it != "events.file" }
                                }
                                authLocalOps = next
                                onSetAllowedOps(current.nodeId, next)
                            },
                            enabled = state.running
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("听手机麦克风（mic.chunk）", fontSize = 14.sp)
                            Text("允许对方实时听手机麦克风（仅使用中取 16 kHz 单声道 PCM，30 秒无人取自动关）", fontSize = 11.sp, color = hiveFaint)
                        }
                        Switch(
                            checked = allowed.contains("mic.chunk"),
                            onCheckedChange = { checked ->
                                val next = if (checked) {
                                    (allowed + "mic.chunk").distinct()
                                } else {
                                    allowed.filter { it != "mic.chunk" }
                                }
                                authLocalOps = next
                                onSetAllowedOps(current.nodeId, next)
                            },
                            enabled = state.running
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("看手机摄像头（camera.snapshot）", fontSize = 14.sp)
                            Text("允许对方实时看手机摄像头画面（JPEG 快照；需先打开设置里的「USB 外接」开关，不用插线）", fontSize = 11.sp, color = hiveFaint)
                        }
                        Switch(
                            checked = allowed.contains("camera.snapshot"),
                            onCheckedChange = { checked ->
                                val next = if (checked) {
                                    (allowed + "camera.snapshot").distinct()
                                } else {
                                    allowed.filter { it != "camera.snapshot" }
                                }
                                authLocalOps = next
                                onSetAllowedOps(current.nodeId, next)
                            },
                            enabled = state.running
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("手机提示屏（screen.show）", fontSize = 14.sp)
                            Text("允许对方在手机前台打开「提示屏」页面时，把一句话大字显示出来（不发声、不震动、不改亮度；最长 10 分钟）", fontSize = 11.sp, color = hiveFaint)
                        }
                        Switch(
                            checked = allowed.contains("screen.show"),
                            onCheckedChange = { checked ->
                                val next = if (checked) {
                                    (allowed + "screen.show").distinct()
                                } else {
                                    allowed.filter { it != "screen.show" }
                                }
                                authLocalOps = next
                                onSetAllowedOps(current.nodeId, next)
                            },
                            enabled = state.running
                        )
                    }
                    Text(
                        "打开后，对方可以查看你的事件清单、缩略图并下载原始文件，也可以实时听手机麦克风、看手机摄像头（打开后对方能实时听到/看到你手机）、把一句话显示到手机提示屏（需手机前台开着「提示屏」页面）；随时可关，关闭立即生效（逐请求复读）。",
                        fontSize = 11.sp,
                        color = hiveFaint
                    )
                    if (!state.running) {
                        Text("先开启蜂群", fontSize = 12.sp, color = hiveWarn)
                    }
                }
            },
            confirmButton = { TextButton(onClick = { authTarget = null }) { Text("完成") } }
        )
    }

    nodeNotice?.let { msg ->
        AlertDialog(
            onDismissRequest = { nodeNotice = null },
            title = { Text("无法查看能力详情") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { nodeNotice = null }) { Text("知道了") } }
        )
    }

    if (showAccessLog) {
        AlertDialog(
            onDismissRequest = { showAccessLog = false },
            title = { Text("访问记录") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.accessLog.isEmpty()) {
                        Text("暂无访问记录", fontSize = 13.sp, color = hiveFaint)
                    } else {
                        state.accessLog.forEach { e ->
                            Column {
                                Text(
                                    "${timeText(e.ts)} · ${e.peerName.ifBlank { e.peerNodeId.take(8) }}",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Text(
                                    "动作：${e.op} · 结果：${accessResultLabel(e)}",
                                    fontSize = 12.sp,
                                    color = when {
                                        e.ok -> hiveOk
                                        e.error == "forbidden" -> hiveWarn
                                        else -> hiveDanger
                                    }
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showAccessLog = false }) { Text("关闭") } }
        )
    }

    state.capsDetail?.let { d ->
        AlertDialog(
            onDismissRequest = { onClearCapsDetail() },
            title = { Text("能力详情") },
            text = {
                Column(
                    Modifier
                        .heightIn(max = 460.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(d.name.ifBlank { d.nodeId.take(8) }, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("短指纹：${d.shortFingerprint}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    Text("它自己说的状态：${nodeStatusLabel(d.ownStatus)}", fontSize = 13.sp)
                    Text(
                        "我这边看到的链路：${linkStatusLabel(d.linkStatus)} · session=${d.sessionStatus}",
                        fontSize = 13.sp
                    )
                    Text(
                        "caps_revision：${d.capsRevision?.toString() ?: "—"}" +
                            (d.capsSchemaVersion?.let { " · schema=$it" } ?: ""),
                        fontSize = 12.sp,
                        color = hiveFaint
                    )
                    Text(
                        if (d.declaredAvailable) {
                            "已收到签名声明（rev=${d.declaredRevision ?: "—"}）"
                        } else {
                            "尚未收到签名声明"
                        },
                        fontSize = 12.sp,
                        color = if (d.declaredAvailable) hiveOk else hiveWarn
                    )
                    if (d.loading) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(Modifier.padding(4.dp))
                            Text("加载中…", fontSize = 13.sp, color = hiveFaint)
                        }
                    } else {
                        d.error?.let { err ->
                            Text(err, color = hiveDanger, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                        }
                        d.note?.let { note ->
                            Text(note, fontSize = 11.sp, color = hiveFaint)
                        }
                        if (d.checkText.isNotBlank()) {
                            Text(
                                "摘要核对：${d.checkText}",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = when (d.checkResult) {
                                    "pass" -> hiveOk
                                    "mismatch" -> hiveDanger
                                    "no_declaration" -> hiveWarn
                                    else -> hiveFaint
                                }
                            )
                        }
                        if (d.services.isNotEmpty()) {
                            Text("逐项服务", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            d.services.forEach { s -> CapsServiceLine(s) }
                        }
                        if (d.limits.isNotEmpty()) {
                            Text("limits", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            d.limits.forEach { l ->
                                Text("· ${l.name} = ${l.value}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { onClearCapsDetail() }) { Text("关闭") } }
        )
    }
}
@Composable
private fun HiveMessageBanner(message: String?, expiresAt: Long) {
    // 与引擎 9 秒过期双保险：即使状态更新稍有延迟，界面也在到期时自动隐藏提示条
    var visible by remember(message, expiresAt) {
        mutableStateOf(
            message?.takeIf { expiresAt == 0L || expiresAt > System.currentTimeMillis() }
        )
    }
    LaunchedEffect(message, expiresAt) {
        val msg = message
        if (msg == null) {
            visible = null
            return@LaunchedEffect
        }
        if (expiresAt > 0L) {
            val remaining = expiresAt - System.currentTimeMillis()
            if (remaining <= 0L) {
                visible = null
                return@LaunchedEffect
            }
            visible = msg
            delay(remaining)
            if (visible == msg) visible = null
        } else {
            visible = msg
        }
    }
    visible?.let { msg ->
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color(0xFFE8F5E9))
        ) {
            Text(msg, color = hiveOk, modifier = Modifier.padding(12.dp), fontSize = 13.sp)
        }
    }
}

@Composable
private fun HiveSection(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            content()
        }
    }
}

@Composable
private fun DiscoveredRow(d: HiveDiscoveredUi, onFill: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(d.name, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text("${d.address}:${d.port} · caps_revision=${d.capsRevision}", fontSize = 12.sp, color = hiveFaint)
            Text(
                if (d.pairing && d.pairPort != null) "可配对 · 配对端口 ${d.pairPort}" else "未开配对窗口",
                fontSize = 12.sp,
                color = if (d.pairing) hiveOk else hiveFaint
            )
        }
        if (d.pairing && d.pairPort != null) {
            TextButton(onClick = onFill) { Text("填入配对") }
        }
    }
}

@Composable
private fun PendingCard(
    p: HivePendingUi,
    onConfirm: (String) -> Unit,
    onDeny: (String) -> Unit
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F7FB))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("对端：${p.peerName}", fontWeight = FontWeight.SemiBold)
            Text("短指纹：${p.shortFingerprint}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Text("校验码 SAS：", fontSize = 12.sp, color = hiveFaint)
            Text(p.sas, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, fontFamily = FontFamily.Monospace)
            Text("剩余 ${p.remainingSec} 秒", fontSize = 12.sp, color = hiveFaint)
            if (p.confirmed) {
                Text("已确认，等待对方提交签名", fontSize = 13.sp, color = hiveOk)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { onConfirm(p.pairId) }) { Text("确认") }
                    TextButton(onClick = { onDeny(p.pairId) }) { Text("拒绝", color = hiveDanger) }
                }
            }
        }
    }
}

@Composable
private fun OutgoingCard(
    o: HiveOutgoingUi,
    onConfirm: (String) -> Unit,
    onDeny: (String) -> Unit
) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFFF3F7FB))
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("对端：${o.peerName}", fontWeight = FontWeight.SemiBold)
            Text("短指纹：${o.shortFingerprint}", fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            Text("校验码 SAS：", fontSize = 12.sp, color = hiveFaint)
            Text(o.sas, fontSize = 24.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp, fontFamily = FontFamily.Monospace)
            Text(
                "状态：${outgoingStateLabel(o.state)} · 剩余 ${o.remainingSec} 秒",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = when (o.state) {
                    "trusted" -> hiveOk
                    "failed", "expired" -> hiveDanger
                    else -> hiveWarn
                }
            )
            o.lastError?.let { Text(it, fontSize = 12.sp, color = hiveDanger) }
            when (o.state) {
                "awaiting_confirm" -> {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { onConfirm(o.pairId) }) { Text("确认") }
                        TextButton(onClick = { onDeny(o.pairId) }) { Text("拒绝", color = hiveDanger) }
                    }
                }
                "waiting_peer_confirm" -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("已确认，等待对方确认（每 0.5 秒自动重试）", fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = { onDeny(o.pairId) }) { Text("取消", color = hiveDanger) }
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeTableRow(n: HiveNodeRowUi, onClick: () -> Unit) {
    val canClick = !n.isSelf
    val rowModifier = if (canClick) {
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 3.dp)
    } else {
        Modifier.fillMaxWidth().padding(vertical = 3.dp)
    }
    Column(rowModifier) {
        Row(Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1.2f)) {
                Text(
                    n.name.ifBlank { n.nodeId.take(8) } + (if (n.isSelf) "（本机）" else ""),
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp
                )
                Text(
                    "trust=${n.trustStatus} · sig=${n.signatureValid?.toString() ?: "null"} · verified=${n.identityVerified}",
                    fontSize = 10.sp,
                    color = hiveFaint
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    nodeStatusLabel(n.nodeStatus),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (n.nodeStatus == "maintenance") hiveWarn else Color.Unspecified
                )
                if (n.conflict) Text("冲突", fontSize = 10.sp, color = hiveDanger)
            }
            Column(Modifier.weight(1f)) {
                Text(
                    linkStatusLabel(n.linkStatus),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = when (n.linkStatus) {
                        "down" -> hiveDanger
                        "suspect" -> hiveWarn
                        "up" -> hiveOk
                        else -> hiveFaint
                    }
                )
                Text("session=${n.sessionStatus}", fontSize = 10.sp, color = hiveFaint)
            }
        }
        if (canClick && n.trustStatus == "trusted" && n.sourceKind == "direct") {
            Text("点按查看能力详情", fontSize = 10.sp, color = hiveOk)
        }
        val extra = buildString {
            append("来源：").append(n.sourceText)
            n.capsRevision?.let { append(" · caps_revision=").append(it) }
            append(" · 观测 ").append(timeText(n.observedAt))
            n.acceptedCounter?.let { append(" · counter ").append(it) }
            n.localExpiry?.let { append(" · 本机TTL至 ").append(timeText(it)) }
        }
        Text(extra, fontSize = 10.sp, color = hiveFaint)
        if (n.capsConflict) {
            Text("能力表冲突", fontSize = 11.sp, color = hiveDanger, fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun accessResultLabel(e: HiveOpsAccessUi): String = when {
    e.ok -> "成功"
    e.error == "forbidden" -> "被拒"
    else -> "错误（${e.error ?: "未知"}）"
}

@Composable
private fun CapsServiceLine(s: HiveCapsServiceUi) {
    val label = when (s.state) {
        "available" -> "可用"
        "unavailable" -> "不可用" + (s.reason?.let { "（$it）" } ?: "")
        "degraded" -> "降级" + (s.reason?.let { "（$it）" } ?: "")
        else -> s.state + (s.reason?.let { "（$it）" } ?: "")
    }
    val color = when (s.state) {
        "available" -> hiveOk
        "unavailable" -> hiveDanger
        "degraded" -> hiveWarn
        else -> hiveFaint
    }
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(s.name, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = color)
        }
        s.detail?.let { Text(it, fontSize = 10.sp, color = hiveFaint) }
    }
}