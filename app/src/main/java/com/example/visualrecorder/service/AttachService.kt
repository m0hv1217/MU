package com.example.visualrecorder.service

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.notify.Notifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * USB 外接（给电脑当麦克风/摄像头）的前台服务。
 *
 * - 通知 ID 固定 9202，带「停止外接」按钮（PendingIntent.getService → ACTION_STOP）；
 * - startForeground 用 3 参形式，按已授权子集传 microphone/camera 类型；
 * - 持 PARTIAL_WAKE_LOCK；START_NOT_STICKY（App 重启不自动开）；
 * - 启动失败（权限不足 / 锁屏或后台限制）时中文错误并 stopSelf，不留无 FGS 的服务。
 */
class AttachService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var foregroundStarted = false
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        val types = foregroundTypes()
        if (types == 0) {
            failAndStop("未授予麦克风/相机权限，无法启动 USB 外接")
            return
        }
        val notification: Notification = Notifier.attachNotification(
            this,
            "USB 外接中：麦克风 / 摄像头",
            "只走 USB 线；点「停止外接」结束"
        )
        val started = runCatching {
            startForeground(Notifier.ID_ATTACH, notification, types)
        }
        if (started.isFailure) {
            val reason = started.exceptionOrNull()?.message ?: "未知原因"
            failAndStop("USB 外接服务启动失败（请解锁屏幕并保持 App 在前台后重试）：$reason")
            return
        }
        foregroundStarted = true
        acquireWakeLock()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            val app = application as? MuApplication
            serviceScope.launch {
                app?.stopUsbAttachFromService()
                stopSelf()
            }
            return START_NOT_STICKY
        }
        if (!foregroundStarted) return START_NOT_STICKY
        // 多次 --es attach on 也幂等：刷新通知并确认唤醒锁还在
        runCatching {
            getSystemService(android.app.NotificationManager::class.java)?.notify(
                Notifier.ID_ATTACH,
                Notifier.attachNotification(
                    this,
                    "USB 外接中：麦克风 / 摄像头",
                    "只走 USB 线；点「停止外接」结束"
                )
            )
        }
        acquireWakeLock()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** 按已授权子集传前台服务类型；两边都没授权返回 0（上层转中文错误并退出）。 */
    private fun foregroundTypes(): Int {
        var types = 0
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        return types
    }

    private fun failAndStop(message: String) {
        val app = application as? MuApplication
        if (app != null) {
            app.onUsbAttachServiceFailure(message)
        } else {
            Log.w(TAG, message)
        }
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "USB 外接已持有 CPU 唤醒锁")
        }.onFailure { Log.w(TAG, "USB 外接 CPU 唤醒锁申请失败", it) }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    companion object {
        private const val TAG = "AttachService"
        const val ACTION_START = "com.example.visualrecorder.action.USB_ATTACH_START"
        const val ACTION_STOP = "com.example.visualrecorder.action.USB_ATTACH_STOP"
        private const val WAKE_LOCK_TAG = "mu:usbattach"

        /** 启动前台服务；失败（如后台限制）时返回失败，由调用方转中文错误并回滚状态。 */
        fun start(context: Context): Result<Unit> = runCatching {
            val intent = Intent(context, AttachService::class.java).apply { action = ACTION_START }
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, AttachService::class.java)) }
        }
    }
}
