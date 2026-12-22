package com.example.visualrecorder.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.visualrecorder.share.RemoteEvent
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ShareUiState(
    val enabled: Boolean = false,
    val starting: Boolean = false,
    val address: String? = null,
    val pairingCode: String? = null,
    val serverError: String? = null,
    /** 电量守护暂停/恢复提示（如「电量守护已暂停：电量低于 20%」）；未暂停时为 null。 */
    val guardNotice: String? = null,
    val remoteLoading: Boolean = false,
    val remoteEvents: List<RemoteEvent> = emptyList(),
    val remoteError: String? = null,
    val fetchedRemote: Boolean = false,
    val downloadingFileName: String? = null,
    val importMessage: String? = null,
    val whitelistCount: Int = 0,
    val clearingWhitelist: Boolean = false,
    val whitelistMessage: String? = null,
    val whitelistError: String? = null,
    /** 共享服务启动时探到的能力摘要（如「可录制 8 档分辨率」）；探不到就是 null，界面不显示这一行。 */
    val capabilitySummary: String? = null
)

private val remoteTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

@Composable
fun ShareScreen(
    state: ShareUiState,
    onToggleServer: (Boolean) -> Unit,
    onFetchRemote: (String, String) -> Unit,
    onDownloadRemote: (String, String, RemoteEvent) -> Unit,
    onClearWhitelist: () -> Unit
) {
    var remoteAddress by rememberSaveable { mutableStateOf("") }
    var remoteCode by rememberSaveable { mutableStateOf("") }
    val clientBusy = state.remoteLoading || state.downloadingFileName != null
    val scrollState = rememberScrollState()
    var codeFocused by remember { mutableStateOf(false) }
    var showClearConfirm by remember { mutableStateOf(false) }

    // 键盘一弹出来，页面自动滚到最下面，让「查看共享列表」始终露出来可点
    LaunchedEffect(codeFocused) {
        if (codeFocused) {
            // 等键盘完成弹出后再滚，否则算出来的最大滚动量偏小
            kotlinx.coroutines.delay(300)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            // 键盘弹出时把内容顶上去，否则下半页的「查看共享列表」会被键盘盖住、点不到
            .imePadding()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("本机共享", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                        Text(
                            "把本机事件临时共享给同一 Wi-Fi / 热点下的电脑或另一台手机。",
                            fontSize = 12.sp,
                            color = Color(0xFF607D8B)
                        )
                    }
                    Switch(
                        checked = state.enabled,
                        onCheckedChange = onToggleServer,
                        enabled = !state.starting
                    )
                }

                state.guardNotice?.let {
                    Text(
                        text = it,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFE65100)
                    )
                }

                if (state.starting) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 10.dp))
                        Text("正在启动局域网共享", fontSize = 13.sp)
                    }
                } else if (state.enabled) {
                    Text("本机地址", fontSize = 12.sp, color = Color(0xFF607D8B))
                    Text(
                        text = state.address ?: "未找到 Wi-Fi / 热点 IPv4 地址，请确认本机已连接局域网。",
                        fontSize = if (state.address == null) 13.sp else 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = if (state.address == null) FontFamily.Default else FontFamily.Monospace,
                        color = if (state.address == null) Color(0xFFC62828) else Color(0xFF00695C)
                    )
                    Text(
                        text = shareListeningSentence(state.address),
                        fontSize = 13.sp,
                        color = Color(0xFF00695C)
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("6 位配对码", fontSize = 12.sp, color = Color(0xFF607D8B))
                            Text(
                                text = state.pairingCode ?: "------",
                                fontSize = 34.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFF1565C0)
                            )
                        }
                        Text(
                            "访问电脑浏览器：\n${state.address ?: "http://手机IP:端口"}\n输入配对码后下载",
                            fontSize = 12.sp,
                            color = Color(0xFF455A64)
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "已配对设备：${state.whitelistCount} 台",
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF455A64),
                            modifier = Modifier.weight(1f)
                        )
                        if (state.whitelistCount > 0) {
                            TextButton(
                                onClick = { showClearConfirm = true },
                                enabled = !state.clearingWhitelist
                            ) {
                                Text(if (state.clearingWhitelist) "清空中" else "清空配对")
                            }
                        }
                    }
                    state.whitelistMessage?.let {
                        Text(it, fontSize = 12.sp, color = Color(0xFF2E7D32))
                    }
                    state.whitelistError?.let {
                        Text(it, fontSize = 12.sp, color = Color(0xFFC62828))
                    }
                    Text(
                        "只读开放，每次开启随机生成 6 位配对码；开关打开期间一直有效（切到别的页、回桌面、锁屏也不断），关掉开关才释放端口。已配对设备会记住，重开共享/重启 App 不用重新配对；可点「清空配对」全部作废。开着共享会保持唤醒，耗电略增。",
                        fontSize = 11.sp,
                        color = Color(0xFF8D6E63)
                    )
                } else {
                    Text(
                        "开关打开后，本机将监听一个局域网端口",
                        fontSize = 13.sp,
                        color = Color(0xFF455A64)
                    )
                }

                state.capabilitySummary?.let {
                    Text("能力：$it", fontSize = 12.sp, color = Color(0xFF455A64))
                }

                state.serverError?.let {
                    Text(it, fontSize = 12.sp, color = Color(0xFFC62828))
                }
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("从其它设备下载", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                Text(
                    "在另一台装了本应用的手机上填写A机地址和配对码，读取对方列表后可下载并导入本机事件列表。",
                    fontSize = 12.sp,
                    color = Color(0xFF607D8B)
                )
                val keyboard = LocalSoftwareKeyboardController.current
                OutlinedTextField(
                    value = remoteAddress,
                    onValueChange = { remoteAddress = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("对端地址，例如 http://192.168.1.8:8899") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    enabled = !clientBusy
                )
                OutlinedTextField(
                    value = remoteCode,
                    onValueChange = { value -> remoteCode = value.filter(Char::isDigit).take(6) },
                    singleLine = true,
                    label = { Text("6 位配对码（兼容旧版 4 位）") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.NumberPassword,
                        imeAction = ImeAction.Done
                    ),
                    // 键盘弹出时按钮可能被盖住：输完码直接按键盘上的「完成」就能取列表
                    keyboardActions = KeyboardActions(onDone = {
                        keyboard?.hide()
                        if (!clientBusy && remoteAddress.isNotBlank() && isValidRemoteCode(remoteCode)) {
                            onFetchRemote(remoteAddress.trim(), remoteCode.trim())
                        }
                    }),
                    modifier = Modifier.fillMaxWidth().onFocusChanged { codeFocused = it.isFocused },
                    enabled = !clientBusy
                )
                Button(
                    onClick = {
                        // 先收起键盘再拉列表：键盘弹出时会盖住下方内容，点了像没反应
                        keyboard?.hide()
                        onFetchRemote(remoteAddress.trim(), remoteCode.trim())
                    },
                    enabled = !clientBusy && remoteAddress.isNotBlank() && isValidRemoteCode(remoteCode),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (state.remoteLoading) "正在读取" else "查看共享列表")
                }

                state.remoteError?.let {
                    Text(it, fontSize = 12.sp, color = Color(0xFFC62828))
                }
                state.importMessage?.let {
                    Text(it, fontSize = 12.sp, color = Color(0xFF2E7D32))
                }

                if (state.remoteLoading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.padding(end = 10.dp))
                        Text("正在联系对端手机", fontSize = 12.sp)
                    }
                } else if (state.fetchedRemote && state.remoteEvents.isEmpty() && state.remoteError == null) {
                    Text("对端手机当前没有可下载的事件。", fontSize = 12.sp, color = Color(0xFF607D8B))
                }
            }
        }

        state.remoteEvents.forEach { remote ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = Color(0xFFFFFDF7)),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(remote.fileName, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(
                        "${remoteTimeFormat.format(Date(remote.createdAtMs.takeIf { it > 0 } ?: 0L))}    " +
                            "时长 ${formatRemoteDuration(remote.durationMs)}    大小 ${formatRemoteSize(remote.sizeBytes)}",
                        fontSize = 12.sp,
                        color = Color(0xFF607D8B)
                    )
                    Text(remote.trigger, fontSize = 11.sp, color = Color(0xFF8D6E63))
                    TextButton(
                        onClick = { onDownloadRemote(remoteAddress.trim(), remoteCode.trim(), remote) },
                        enabled = !clientBusy,
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text(if (state.downloadingFileName == remote.fileName) "下载并导入中" else "下载并导入本机")
                    }
                }
            }
        }

        Text(
            "安全说明：共享页不开放目录遍历，只能下载事件索引里列出的确切视频；配对码错误返回 401，token 未在白名单返回 403。传输在局域网内进行，未额外加密。",
            fontSize = 11.sp,
            color = Color(0xFF78909C)
        )
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { if (!state.clearingWhitelist) showClearConfirm = false },
            title = { Text("清空已配对设备？") },
            text = { Text("将立即作废全部 token，当前已连接的其它设备需要重新输入配对码。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearWhitelist()
                    },
                    enabled = !state.clearingWhitelist
                ) { Text("清空") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showClearConfirm = false },
                    enabled = !state.clearingWhitelist
                ) { Text("取消") }
            }
        )
    }
}

private fun isValidRemoteCode(code: String): Boolean =
    code.length == 6 || code.length == 4

/** 从共享地址（http://192.168.1.8:8899）里解析端口；解析不出来返回 null，界面就不显示数字。 */
private fun portOfShareAddress(address: String?): Int? {
    if (address.isNullOrBlank()) return null
    val hostPort = address.substringAfter("://", address).substringBefore('/')
    val colon = hostPort.lastIndexOf(':')
    if (colon <= 0 || colon == hostPort.length - 1) return null
    val port = hostPort.substring(colon + 1).toIntOrNull() ?: return null
    return port.takeIf { it in 1..65535 }
}

/** 开关打开时的端口文案；地址里解析不出端口时就不写死数字。 */
private fun shareListeningSentence(address: String?): String {
    val port = portOfShareAddress(address)
    return if (port == null) "本机正在共享" else "本机正在 端口 $port 上共享"
}

private fun formatRemoteDuration(ms: Long): String =
    if (ms <= 0L) "未知" else String.format(Locale.US, "%.1f 秒", ms / 1000.0)

private fun formatRemoteSize(bytes: Long): String = when {
    bytes <= 0L -> "未知"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}





