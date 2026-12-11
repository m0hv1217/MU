package com.example.visualrecorder.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.visualrecorder.data.ActivityLog
import com.example.visualrecorder.data.EventRecord
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 录像库的筛选：全部 / 录到人 / 仅声音 / 已压缩。 */
private enum class RecordFilter { ALL, WITH_PEOPLE, AUDIO_ONLY, COMPRESSED }

private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA)

/**
 * 近 60 分钟的活动时间轴：一格 = 1 分钟。
 *  橙色 = 这一分钟里有"画面有变化但没触发录像"的标记
 *  蓝色 = 这一分钟里录了视频
 *  灰色 = 都没有
 * 上面一行小字给数量，方便不看颜色也能核对。
 */
@Composable
private fun ActivityTimeline(events: List<EventRecord>) {
    val markers = ActivityLog.recent(ActivityLog.MAX_SIZE)
    val nowMs = System.currentTimeMillis()
    val slots = 60
    val slotMs = 60_000L
    val startMs = nowMs - slots * slotMs

    val recorded = BooleanArray(slots)
    events.forEach { e ->
        val begin = e.createdAtMs
        val end = begin + e.durationMs.coerceAtLeast(1L)
        for (i in 0 until slots) {
            val slotStart = startMs + i * slotMs
            val slotEnd = slotStart + slotMs
            if (begin < slotEnd && end > slotStart) recorded[i] = true
        }
    }
    val changed = BooleanArray(slots)
    markers.forEach { m ->
        val idx = ((m.timeMs - startMs) / slotMs).toInt()
        if (idx in 0 until slots) changed[idx] = true
    }

    val bothCount = (0 until slots).count { recorded[it] && changed[it] }
    val recordCount = recorded.count { it }
    val changeCount = markers.count { it.timeMs >= startMs }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text("近 60 分钟", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF37474F))
            Spacer(Modifier.height(6.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                for (i in 0 until slots) {
                    val color = when {
                        recorded[i] && changed[i] -> Color(0xFF6A1B9A)   // 既有录像又有变化
                        recorded[i] -> Color(0xFF1565C0)
                        changed[i] -> Color(0xFFEF6C00)
                        else -> Color(0xFFE0E0E0)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(22.dp)
                            .background(color, RoundedCornerShape(1.dp))
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "蓝=有录像 $recordCount 段 · 橙=有变化没录像 $changeCount 次 · 紫=两者都有 $bothCount 次 · 灰=静止",
                fontSize = 11.sp,
                color = Color(0xFF607D8B)
            )
        }
    }
}


/**
 * 事件列表。
 *
 * 交互：
 *  - 点一下 = 播放；长按 = 进入多选（顶部出现批量操作条）
 *  - 多选态下点卡片 = 勾选/取消；点「全选」「发送」「压缩」「删除」做批量处理
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun EventListScreen(
    events: List<EventRecord>,
    onPlay: (EventRecord) -> Unit,
    onDelete: (EventRecord) -> Unit,
    onShare: (EventRecord) -> Unit = {},
    onRefresh: () -> Unit,
    onDeleteMany: (List<EventRecord>) -> Unit = {},
    onShareMany: (List<EventRecord>) -> Unit = {},
    onCompressMany: (List<EventRecord>) -> Unit = {},
    onMergeMany: (List<EventRecord>) -> Unit = {}
) {
    var pendingDelete by remember { mutableStateOf<EventRecord?>(null) }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showBatchDelete by remember { mutableStateOf(false) }
    val selecting = selectedIds.isNotEmpty()
    var recordFilter by remember { mutableStateOf(RecordFilter.ALL) }
    val withPeople = events.count { (it.personCount ?: 0) > 0 }
    val audioOnly = events.count { it.videoWidth <= 0 || it.videoHeight <= 0 }
    val compressedCount = events.count { it.compressed }
    val shown = when (recordFilter) {
        RecordFilter.ALL -> events
        RecordFilter.WITH_PEOPLE -> events.filter { (it.personCount ?: 0) > 0 }
        RecordFilter.AUDIO_ONLY -> events.filter { it.videoWidth <= 0 || it.videoHeight <= 0 }
        RecordFilter.COMPRESSED -> events.filter { it.compressed }
    }
    val grouped = shown.groupBy { dayKeyOf(it.createdAtMs) }.toList().sortedByDescending { it.first }
    var collapsedDays by remember { mutableStateOf<Set<String>>(emptySet()) }
    val selectedEvents = events.filter { it.id in selectedIds }

    Column(Modifier.fillMaxSize()) {
        ActivityTimeline(events = events)
        if (selecting) {
            BatchActionBar(
                count = selectedEvents.size,
                onSelectAll = { selectedIds = events.mapTo(mutableSetOf()) { it.id } },
                onCancel = { selectedIds = emptySet() },
                onShare = { onShareMany(selectedEvents) },
                onCompress = { onCompressMany(selectedEvents) },
                onMerge = { onMergeMany(selectedEvents) },
                onDelete = { showBatchDelete = true }
            )
        }

        if (events.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("还没有事件", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(
                        "触发录像或点「立刻录一段」后，这里会出现记录。",
                        fontSize = 13.sp,
                        color = Color(0xFF607D8B)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                    item {
                Column(Modifier.fillMaxWidth()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        RecordFilter.entries.forEach { option ->
                            val active = recordFilter == option
                            Text(
                                when (option) {
                                    RecordFilter.ALL -> "全部 ${events.size}"
                                    RecordFilter.WITH_PEOPLE -> "录到人 $withPeople"
                                    RecordFilter.AUDIO_ONLY -> "仅声音 $audioOnly"
                                    RecordFilter.COMPRESSED -> "已压缩 $compressedCount"
                                },
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) Color(0xFF1565C0) else Color(0xFF607D8B),
                                modifier = Modifier
                                    .background(
                                        if (active) Color(0xFFE3F2FD) else Color(0xFFF5F5F5),
                                        RoundedCornerShape(10.dp)
                                    )
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                    .clickable { recordFilter = option }
                            )
                        }
                    }
                    if (shown.isEmpty()) {
                        Text(
                            "这个筛选下没有记录",
                            fontSize = 12.sp,
                            color = Color(0xFF90A4AE),
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            }
        grouped.forEach { (dayKey, dayItems) ->
            val collapsed = dayKey in collapsedDays
            item(key = "header-$dayKey") {
                val peopleCount = dayItems.count { (it.personCount ?: 0) > 0 }
                Text(
                    buildString {
                        append(if (collapsed) "▸ " else "▾ ")
                        append(dayLabelOf(dayKey))
                        append(" · ")
                        append(dayItems.size)
                        append(" 条")
                        if (peopleCount > 0) {
                            append(" · 录到人 ")
                            append(peopleCount)
                            append(" 条")
                        }
                        if (collapsed) append("（已收起）")
                    },
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF37474F),
                    modifier = Modifier
                        .padding(top = 4.dp)
                        .clickable {
                            collapsedDays = if (collapsed) collapsedDays - dayKey else collapsedDays + dayKey
                        }
                )
            }
            items(if (collapsed) emptyList() else dayItems, key = { it.id }) { event ->
                    val isSelected = event.id in selectedIds
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) Color(0xFFE0F2F1) else Color.White
                        ),
                        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .combinedClickable(
                                    onClick = {
                                        if (selecting) {
                                            selectedIds = if (isSelected) selectedIds - event.id
                                            else selectedIds + event.id
                                        } else {
                                            onPlay(event)
                                        }
                                    },
                                    onLongClick = {
                                        selectedIds = if (isSelected) selectedIds - event.id
                                        else selectedIds + event.id
                                    }
                                )
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (selecting) {
                                Checkbox(checked = isSelected, onCheckedChange = {
                                    selectedIds = if (isSelected) selectedIds - event.id
                                    else selectedIds + event.id
                                })
                                Spacer(Modifier.width(4.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                                Text(event.fileName, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Text(
                                    timeFormat.format(Date(event.createdAtMs)),
                                    fontSize = 12.sp,
                                    color = Color(0xFF607D8B)
                                )
                                Text(
                                    "时长 ${formatDuration(event.durationMs)}  大小 ${formatSize(event.sizeBytes)}" +
                                        if (event.videoWidth <= 0 || event.videoHeight <= 0) {
                                            "  仅声音"
                                        } else {
                                            "  分辨率 ${event.videoWidth}\u00D7${event.videoHeight}"
                                        },
                                    fontSize = 12.sp,
                                    color = Color(0xFF607D8B)
                                )
                                event.speakerName?.let { who ->
                                    Text(
                                        if (who == "陌生人") "陌生声音" else "声音：$who",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (who == "陌生人") Color(0xFFEF6C00) else Color(0xFF1565C0)
                                    )
                                }
                                event.faceName?.let { who ->
                                    Text(
                                        if (who == "陌生人") "陌生人" else "认识：$who",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (who == "陌生人") Color(0xFFEF6C00) else Color(0xFF2E7D32)
                                    )
                                }
                                if ((event.faceCount ?: 0) > 0) {
                                    Text(
                                        "录到 ${event.faceCount} 张脸",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF00695C)
                                    )
                                }
                                if ((event.personCount ?: 0) > 0) {
                                    Text(
                                        "录到 ${event.personCount} 人",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF2E7D32)
                                    )
                                }
                                event.aiLabel?.let { label ->
                                    Text(
                                        "画面：$label",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF6A1B9A)
                                    )
                                }
            if (event.hadPreroll) {
                                    Text(
                                        "含事发前约 10 秒",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF1565C0)
                                    )
                                }
                                if (event.compressed) {
                                    val width = event.targetWidth ?: event.videoWidth
                                    val height = event.targetHeight ?: event.videoHeight
                                    Text(
                                        "已压缩 ${width}\u00D7$height",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF00897B)
                                    )
                                } else if (event.compressFailed) {
                                    Text(
                                        "压缩失败原始画质",
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFFC62828)
                                    )
                                }
                                Text(event.trigger, fontSize = 11.sp, color = Color(0xFF00897B))
                            }
                            if (!selecting) {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("点播放 · 长按多选", fontSize = 10.sp, color = Color(0xFF90A4AE))
                                    // 发送：走系统分享面板，蓝牙 / 快速共享 / 微信 / QQ 都能选
                                    TextButton(onClick = { onShare(event) }) { Text("发送") }
                                    TextButton(onClick = { pendingDelete = event }) { Text("删除") }
                                }
                            }
            }   // 关闭 grouped.forEach
                        }
                    }
                }
            }
        }
    }

    pendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这条事件？") },
            text = { Text("${target.fileName}\n\n视频文件也会从手机媒体库中删除，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    pendingDelete = null
                    onDelete(target)
                }) { Text("确认删除") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            }
        )
    }

    if (showBatchDelete) {
        AlertDialog(
            onDismissRequest = { showBatchDelete = false },
            title = { Text("删除选中的 ${selectedEvents.size} 条？") },
            text = { Text("这些视频文件也会从手机媒体库中删除，无法恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    showBatchDelete = false
                    onDeleteMany(selectedEvents)
                    selectedIds = emptySet()
                }) { Text("确认删除") }
            },
            dismissButton = {
                TextButton(onClick = { showBatchDelete = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun BatchActionBar(
    count: Int,
    onSelectAll: () -> Unit,
    onCancel: () -> Unit,
    onShare: () -> Unit,
    onCompress: () -> Unit,
    onMerge: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFFE0F2F1))
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("已选 $count 条", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF004D40))
            Spacer(Modifier.weight(1f))
            TextButton(onClick = onSelectAll) { Text("全选", fontSize = 13.sp) }
            TextButton(onClick = onCancel) { Text("取消", fontSize = 13.sp) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(
                onClick = onShare,
                modifier = Modifier
                    .weight(1f)
                    .background(Color.White, RoundedCornerShape(10.dp))
            ) { Text("批量发送", fontSize = 13.sp) }
            TextButton(
                onClick = onCompress,
                modifier = Modifier
                    .weight(1f)
                    .background(Color.White, RoundedCornerShape(10.dp))
            ) { Text("批量压缩", fontSize = 13.sp) }
            TextButton(
                onClick = onMerge,
                modifier = Modifier
                    .weight(1f)
                    .background(Color.White, RoundedCornerShape(10.dp))
            ) { Text("合并", fontSize = 13.sp) }
            TextButton(
                onClick = onDelete,
                modifier = Modifier
                    .weight(1f)
                    .background(Color(0xFFFFEBEE), RoundedCornerShape(10.dp))
            ) { Text("批量删除", fontSize = 13.sp, color = Color(0xFFC62828)) }
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000.0)
    return String.format(Locale.US, "%.1f 秒", totalSec)
}

private fun formatSize(bytes: Long): String = when {
    bytes <= 0L -> "未知"
    bytes < 1024 * 1024 -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
    else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}


/** 把时间戳归到"哪一天"，用作分组键（yyyyMMdd）。 */
private fun dayKeyOf(ms: Long): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ms))

/** 分组标题：今天 / 昨天 / M月d日。 */
private fun dayLabelOf(dayKey: String): String {
    val today = dayKeyOf(System.currentTimeMillis())
    val yesterday = dayKeyOf(System.currentTimeMillis() - 24L * 60 * 60 * 1000)
    return when (dayKey) {
        today -> "今天"
        yesterday -> "昨天"
        else -> runCatching {
            SimpleDateFormat("M月d日", Locale.CHINA).format(SimpleDateFormat("yyyyMMdd", Locale.US).parse(dayKey)!!)
        }.getOrDefault(dayKey)
    }
}
