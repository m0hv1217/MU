package com.example.visualrecorder.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.visualrecorder.MainActivity

/**
 * 通知小工具：只在系统允许时发通知，任何失败都静默（不能因为通知把功能弄坏）。
 *
 * 两个渠道：
 *  - events：录制完成 / 压缩结果 / 存储告警，有声音
 *  - ongoing：值守状态（采样中、录像中、直播中），低优先级、不可划掉
 */
object Notifier {

    const val CHANNEL_EVENTS = "mu_events"
    const val CHANNEL_ONGOING = "mu_ongoing"

    private const val ID_ONGOING = 9001
    private var nextEventId = 9100

    fun ensureChannels(context: Context) {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_EVENTS,
                    "录制与存储提醒",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "录制完成、压缩结果、存储告警"
                    enableVibration(false)
                }
            )
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ONGOING,
                    "值守状态",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "采样中 / 录像中 / 直播中的状态提示"
                    setShowBadge(false)
                }
            )
        }
    }

    private fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun contentIntent(context: Context): PendingIntent? = runCatching {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        PendingIntent.getActivity(
            context,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }.getOrNull()

    /** 录制完成 / 压缩结果 / 存储告警等一次性提醒。 */
    fun notifyEvent(context: Context, title: String, text: String) {
        if (!canPost(context)) return
        runCatching {
            ensureChannels(context)
            val notification = Notification.Builder(context, CHANNEL_EVENTS)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(contentIntent(context))
                .build()
            context.getSystemService(NotificationManager::class.java)
                ?.notify(nextEventId++, notification)
        }
    }

    /** 给前台服务用的常驻通知对象（服务必须自己 startForeground）。 */
    fun ongoingNotification(context: Context, title: String, text: String): Notification =
        Notification.Builder(context, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent(context))
            .build()

    /** 值守中的常驻提示（不可划掉）；同一 id 反复更新。 */
    fun notifyOngoing(context: Context, title: String, text: String) {
        if (!canPost(context)) return
        runCatching {
            ensureChannels(context)
            val notification = Notification.Builder(context, CHANNEL_ONGOING)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(contentIntent(context))
                .build()
            context.getSystemService(NotificationManager::class.java)
                ?.notify(ID_ONGOING, notification)
        }
    }

    fun cancelOngoing(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(ID_ONGOING)
        }
    }
}
