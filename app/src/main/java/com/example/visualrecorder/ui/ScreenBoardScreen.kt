package com.example.visualrecorder.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.visualrecorder.hive.android.ScreenBoardHub
import kotlinx.coroutines.delay

/** 按 Unicode 码点数分档字号（<=8 → 72sp，<=20 → 52sp，<=60 → 36sp，否则 26sp）。 */
private fun screenBoardFontSize(message: String): TextUnit {
    val codePoints = message.codePointCount(0, message.length)
    return when {
        codePoints <= 8 -> 72.sp
        codePoints <= 20 -> 52.sp
        codePoints <= 60 -> 36.sp
        else -> 26.sp
    }
}

/**
 * 提示屏页面（v2.14）：全屏黑底大字显示电脑经无线蜂群 screen.show 发来的一句话。
 *
 * - 「页面活跃」按 Activity 生命周期（ON_START / ON_STOP）判定，切后台/锁屏/退出即非活跃；
 * - 保持亮屏由 AppRoot 的 DisposableEffect 统一管理（本页不碰 window / 亮度 / 声音 / 震动）；
 * - 到点自动清空回待机；点屏幕提前关闭；左上角「← 返回」退出。
 */
@Composable
fun ScreenBoardScreen(onExit: () -> Unit) {
    val ui by ScreenBoardHub.ui.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> ScreenBoardHub.onActive()
                Lifecycle.Event.ON_STOP -> ScreenBoardHub.onInactive()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            ScreenBoardHub.onActive()
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            ScreenBoardHub.onInactive()
        }
    }

    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(ui.message, ui.expireAtMs, ui.seq) {
        nowMs = System.currentTimeMillis()
        if (ui.message.isEmpty()) return@LaunchedEffect
        while (true) {
            val now = System.currentTimeMillis()
            nowMs = now
            if (now >= ui.expireAtMs) {
                ScreenBoardHub.expireIfNeeded()
                break
            }
            delay(250L)
        }
    }

    val remainingSec = if (ui.message.isEmpty()) {
        0L
    } else {
        ((ui.expireAtMs - nowMs + 999L) / 1000L).coerceAtLeast(0L)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .systemBarsPadding()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { ScreenBoardHub.clear() }
    ) {
        TextButton(
            onClick = onExit,
            colors = ButtonDefaults.textButtonColors(contentColor = Color(0xFF9E9E9E)),
            modifier = Modifier.padding(start = 4.dp, top = 2.dp)
        ) {
            Text("← 返回", fontSize = 14.sp)
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center
        ) {
            if (ui.message.isEmpty()) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(horizontal = 24.dp)
                ) {
                    Text(
                        text = "等电脑发来提示…",
                        color = Color(0xFFBDBDBD),
                        fontSize = 26.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "从电脑网页『手机提示屏』输入一句话发出；页面开着时屏幕保持常亮",
                        color = Color(0xFF757575),
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            } else {
                val fontSize = screenBoardFontSize(ui.message)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = ui.message,
                        color = Color.White,
                        fontSize = fontSize,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                        lineHeight = fontSize * 1.15f
                    )
                }
            }
        }
        if (ui.message.isNotEmpty()) {
            Text(
                text = "还剩 $remainingSec 秒 · 点屏幕提前关闭",
                color = Color(0xFF9E9E9E),
                fontSize = 13.sp,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp)
            )
        } else {
            Spacer(Modifier.height(12.dp))
        }
    }
}
