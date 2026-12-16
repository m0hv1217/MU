package com.example.visualrecorder.service

import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.example.visualrecorder.notify.Notifier

/**
 * 值守用的前台服务：把进程"锚"在前台，并**持有 CPU 唤醒锁**。
 *
 * 为什么需要唤醒锁：前台服务只保证进程不被回收，但熄屏后 CPU 会进入浅睡，
 * 定时采样、录像分段、网络轮询都会跟着停（表现为"后台息屏后程序就结束了"）。
 * PARTIAL_WAKE_LOCK 只保 CPU、不点屏，适合长时间值守。
 *
 * 必须由可见界面启动（Android 14 起后台不能随便开 camera 类型的前台服务）。
 */
class KeepAliveService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        val started = runCatching { startForeground(NOTIFICATION_ID, buildNotification("值守中")) }
        if (started.isFailure) {
            // targetSdk 35 下缺 camera/microphone 权限时 startForeground 可能抛 SecurityException；
            // 捕获后主动退出，避免整个 App 崩掉（共享功能本身不依赖这个服务）。
            Log.w(TAG, "前台服务启动失败，退出保活", started.exceptionOrNull())
            stopSelf()
            return
        }
        foregroundStarted = true
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foregroundStarted) return START_NOT_STICKY
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "值守中"
        // 每次启动都刷新一下通知内容，避免停在旧文字上；顺带确认唤醒锁还在
        getSystemService(android.app.NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(text))
        acquireWakeLock()
        return START_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "已持有 CPU 唤醒锁：熄屏后采样与录制继续")
        }.onFailure { Log.w(TAG, "CPU 唤醒锁申请失败（熄屏后可能停摆）", it) }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        if (wakeLock != null) Log.i(TAG, "已释放 CPU 唤醒锁")
        wakeLock = null
    }

    private fun buildNotification(text: String): Notification =
        Notifier.ongoingNotification(this, "目-MU 值守中", text)

    companion object {
        private const val TAG = "KeepAliveService"
        private const val NOTIFICATION_ID = 9200
        private const val EXTRA_TEXT = "text"
        private const val WAKE_LOCK_TAG = "mu:keepalive"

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
