package com.example.visualrecorder.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import com.example.visualrecorder.notify.Notifier

/**
 * 值守用的前台服务：只做一件事——把进程"锚"在前台，让锁屏/切后台后
 * 相机与采样协程不被系统回收。真正的采样逻辑仍在 EventController 里。
 *
 * 必须由可见界面启动（Android 14 起后台不能随便开 camera 类型的前台服务）。
 */
class KeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        startForeground(NOTIFICATION_ID, buildNotification("值守中"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "值守中"
        // 每次启动都刷新一下通知内容，避免停在旧文字上
        getSystemService(android.app.NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(text))
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(text: String): Notification =
        Notifier.ongoingNotification(this, "目-MU 值守中", text)

    companion object {
        private const val NOTIFICATION_ID = 9200
        private const val EXTRA_TEXT = "text"

        fun start(context: Context, text: String) {
            runCatching {
                val intent = Intent(context, KeepAliveService::class.java)
                    .putExtra(EXTRA_TEXT, text)
                context.startForegroundService(intent)
            }
        }

        fun update(context: Context, text: String) {
            start(context, text)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, KeepAliveService::class.java)) }
        }
    }
}
