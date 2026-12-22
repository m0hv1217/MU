package com.example.visualrecorder.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import com.example.visualrecorder.MainActivity
import com.example.visualrecorder.service.AttachService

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
    const val CHANNEL_ATTACH = "mu_attach"

    private const val ID_ONGOING = 9001
    private var nextEventId = 9100

    /** 电量守护暂停原因通知的固定 ID（避开 9001 值守 / 9200 前台服务 / 9100+ 一次性事件）。 */
    const val ID_POWER_GUARD = 9201

    /** USB 外接前台服务通知的固定 ID（9202；不复用 9001/9200/9201）。 */
    const val ID_ATTACH = 9202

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
            manager.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ATTACH,
                    "USB 外接",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "USB 外接（给电脑当麦克风/摄像头）进行中的状态提示"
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

    /**
     * USB 外接前台服务的常驻通知对象（ID 9202，含「停止外接」按钮）。
     * 按钮走 PendingIntent.getService → AttachService.ACTION_STOP。
     */
    fun attachNotification(context: Context, title: String, text: String): Notification {
        val stopIntent = Intent(context, AttachService::class.java).apply {
            action = AttachService.ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            context,
            ID_ATTACH,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopAction = Notification.Action.Builder(
            Icon.createWithResource(context, android.R.drawable.ic_media_pause),
            "停止外接",
            stopPending
        ).build()
        return Notification.Builder(context, CHANNEL_ATTACH)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentIntent(contentIntent(context))
            .addAction(stopAction)
            .build()
    }

    fun cancelAttach(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(ID_ATTACH)
        }
    }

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

    /**
     * 电量守护暂停原因通知（固定 ID，可反复更新/撤回）。
     * 没有通知权限时不报错、返回 false；界面会同时显示暂停原因。
     */
    fun notifyGuard(context: Context, title: String, text: String): Boolean {
        if (!canPost(context)) return false
        return runCatching {
            ensureChannels(context)
            val notification = Notification.Builder(context, CHANNEL_EVENTS)
                .setSmallIcon(android.R.drawable.stat_notify_more)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(contentIntent(context))
                .build()
            context.getSystemService(NotificationManager::class.java)
                ?.notify(ID_POWER_GUARD, notification)
            true
        }.getOrDefault(false)
    }

    fun cancelGuard(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java)?.cancel(ID_POWER_GUARD)
        }
    }
}
