package com.example.visualrecorder.power

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.ai.ResultPusher
import com.example.visualrecorder.notify.Notifier
import com.example.visualrecorder.service.KeepAliveService
import com.example.visualrecorder.settings.AppSettings
import com.example.visualrecorder.settings.RecorderSettings
import com.example.visualrecorder.share.ShareServer
import com.example.visualrecorder.share.buildMuNotSharingStatusJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Locale

/** 一次电池读数的快照。 */
data class BatteryReading(
    val level: Int,
    val charging: Boolean,
    val temperatureC: Double?
)

/** 暂停时保存下来的采集状态快照（只有内存快照，进程被杀后不恢复）。 */
data class CaptureSnapshot(
    val monitor: Boolean = false,
    val live: Boolean = false,
    val sampling: Boolean = false,
    val monitorSegmentSec: Int = 60
)

/** 给设置页/共享页/Status 用的实时电量守护快照。 */
data class PowerGuardSnapshot(
    val level: Int = 100,
    val charging: Boolean = true,
    val temperatureC: Double? = null,
    val pauseReason: PauseReason? = null,
    val paused: Boolean = false,
    val downgraded: Boolean = false,
    val guardEnabled: Boolean = true,
    val mode: String = PowerGuardModes.AUTO,
    val tempGuardEnabled: Boolean = true
) {
    /** 设置页「当前实读」一行：87% · 充电中 · 28.5℃ · 未暂停 */
    fun readingLine(): String {
        val power = if (charging) "充电中" else "未插电"
        val temp = temperatureC?.let { String.format(Locale.US, "%.1f℃", it) } ?: "温度 --"
        val state = pauseReason?.let { "已暂停：${it.text}" } ?: "未暂停"
        return "$level% · $power · $temp · $state"
    }
}

/** Activity 接入电量守护的统一入口（M1：共享开关必须走 Activity 的同一入口）。 */
interface PowerGuardHost {
    fun isShareActive(): Boolean
    fun stopShareForGuard(): Boolean
    fun startShareForGuard(onResult: (Boolean) -> Unit)
    fun captureSnapshot(): CaptureSnapshot
    fun stopCaptureForGuard(snapshot: CaptureSnapshot)
    fun restoreCaptureForGuard(snapshot: CaptureSnapshot)
    fun notifyUser(text: String)
}

/**
 * 进程级电量守护协调器（由 MuApplication 持有）。
 *
 * - 读电池：ACTION_BATTERY_CHANGED 粘性广播 + 每 15 秒轮询兜底。
 * - 决策：交给纯函数 PowerGuardPolicy（可单测）。
 * - 暂停/恢复：有实际任务在跑时，经 Activity 回调走统一入口停共享、停采集、发固定 ID 通知、
 *   立即上报 share:false；恢复时按快照恢复（共享/守候含段长/直播/采样/只听）。
 * - 空转：没有任何任务在跑时只更新状态，不发通知、不弹提示。
 */
class PowerGuard(private val app: MuApplication) {

    private val appContext = app.applicationContext
    private val settingsStore = AppSettings(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _snapshot = MutableStateFlow(PowerGuardSnapshot())
    val snapshot: StateFlow<PowerGuardSnapshot> = _snapshot.asStateFlow()

    private val _effectiveKeepScreenOn = MutableStateFlow(false)
    val effectiveKeepScreenOn: StateFlow<Boolean> = _effectiveKeepScreenOn.asStateFlow()

    @Volatile
    private var host: PowerGuardHost? = null
    private var started = false

    private var settings = RecorderSettings()
    private var battery = BatteryReading(level = 100, charging = true, temperatureC = null)
    private var wasPausedBy: PauseReason? = null
    private var tempPauseUntilMs: Long = 0L

    private data class PausedWork(
        val shared: Boolean,
        val capture: CaptureSnapshot,
        var reason: PauseReason
    )

    private var pausedWork: PausedWork? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent ?: return
            val reading = parseBatteryIntent(intent) ?: return
            battery = reading
            evaluate("battery")
        }
    }

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshBattery()
            evaluate("poll")
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (started) return
        started = true
        refreshBattery()
        registerBatteryReceiver()
        scope.launch {
            settingsStore.settings.collect { s ->
                settings = s
                evaluate("settings")
            }
        }
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        evaluate("start")
    }

    fun attachHost(host: PowerGuardHost) {
        this.host = host
        evaluate("host-attach")
    }

    fun detachHost(host: PowerGuardHost) {
        if (this.host === host) this.host = null
    }

    /** 界面回到前台/需要立刻刷新时调用。 */
    fun refreshNow() {
        refreshBattery()
        evaluate("refresh")
    }

    fun isPaused(): Boolean = _snapshot.value.paused
    fun pauseReasonText(): String? = _snapshot.value.pauseReason?.text
    fun isDowngraded(): Boolean = _snapshot.value.downgraded
    fun currentBattery(): BatteryReading = battery

    private fun registerBatteryReceiver() {
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        runCatching {
            ContextCompat.registerReceiver(
                appContext,
                batteryReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { Log.w(TAG, "注册电池广播失败，改用 15 秒轮询", it) }
    }

    private fun refreshBattery(): Boolean {
        val reading = readBattery(appContext) ?: return false
        battery = reading
        return true
    }

    private fun evaluate(trigger: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { evaluate(trigger) }
            return
        }
        val now = System.currentTimeMillis()
        val decision = PowerGuardPolicy.decide(
            levelPct = battery.level,
            plugged = battery.charging,
            tempC = battery.temperatureC,
            mode = settings.powerGuardMode,
            guardEnabled = settings.powerGuardEnabled,
            tempGuardEnabled = settings.tempGuardEnabled,
            wasPausedBy = wasPausedBy,
            tempPauseUntilMs = tempPauseUntilMs,
            nowMs = now
        )
        val previousSnapshot = _snapshot.value
        val wasPaused = previousSnapshot.paused
        wasPausedBy = decision.pauseReason
        tempPauseUntilMs = decision.tempPauseUntilMs

        val mode = PowerGuardModes.normalize(settings.powerGuardMode)
        val reason = decision.pauseReason
        val nextSnapshot = PowerGuardSnapshot(
            level = battery.level,
            charging = battery.charging,
            temperatureC = battery.temperatureC,
            pauseReason = reason,
            paused = reason != null,
            downgraded = PowerGuardPolicy.isDowngraded(
                guardEnabled = settings.powerGuardEnabled,
                mode = mode,
                plugged = battery.charging,
                pauseReason = reason
            ),
            guardEnabled = settings.powerGuardEnabled,
            mode = mode,
            tempGuardEnabled = settings.tempGuardEnabled
        )
        _snapshot.value = nextSnapshot
        if (nextSnapshot != previousSnapshot) {
            val tempText = battery.temperatureC
                ?.let { String.format(Locale.US, "%.1f℃", it) } ?: "--"
            Log.i(
                TAG,
                "状态更新[$trigger]：电量 ${battery.level}% ${if (battery.charging) "充电中" else "未插电"} " +
                    "温度 $tempText 暂停原因=${reason?.text ?: "无"} 降档=${nextSnapshot.downgraded}"
            )
        }
        val keepScreenOn = PowerGuardPolicy.effectiveKeepScreenOn(
            userKeepScreenOn = settings.keepScreenOn,
            guardEnabled = settings.powerGuardEnabled,
            mode = mode,
            plugged = battery.charging
        )
        if (keepScreenOn != _effectiveKeepScreenOn.value) {
            Log.i(
                TAG,
                "有效屏幕常亮→$keepScreenOn（用户设置=${settings.keepScreenOn} 模式=$mode 插电=${battery.charging}）"
            )
            _effectiveKeepScreenOn.value = keepScreenOn
        }

        if (reason != null) {
            handlePause(reason)
        } else {
            handleResume(wasPaused)
        }
    }

    private fun handlePause(reason: PauseReason) {
        val work = pausedWork
        if (work != null) {
            if (work.reason != reason) {
                work.reason = reason
                Log.i(TAG, "电量守护暂停原因变化：${reason.text}")
                Notifier.notifyGuard(appContext, "电量守护已暂停", notificationText(reason))
            }
            return
        }

        val currentHost = host
        val sharedActive = currentHost?.isShareActive() ?: app.shareServer.isRunning
        val capture = currentHost?.captureSnapshot() ?: CaptureSnapshot()
        val anythingActive = sharedActive || capture.monitor || capture.live || capture.sampling
        if (!anythingActive) {
            Log.i(TAG, "电量守护暂停（${reason.text}）：当前没有运行中的共享/采集，仅更新状态")
            return
        }

        val snapshotWork = PausedWork(
            shared = sharedActive,
            capture = capture.copy(monitorSegmentSec = settings.monitorSegmentSec),
            reason = reason
        )
        pausedWork = snapshotWork
        Log.i(
            TAG,
            "电量守护暂停：${reason.text}（shared=$sharedActive monitor=${capture.monitor} " +
                "live=${capture.live} sampling=${capture.sampling}）"
        )

        if (sharedActive) {
            if (currentHost != null) {
                runCatching { currentHost.stopShareForGuard() }
                    .onFailure { Log.w(TAG, "电量守护停止共享失败", it) }
            } else {
                // Activity 不在：兜底停共享 + 停前台服务；pausedWork 留在进程级，重建界面时据此显示原因。
                // 上报统一由本方法末尾只发一次，这里让 ShareServer.stop() 不上报，避免重复 share:false。
                runCatching { app.shareServer.stop(notifyStatus = false) }
                    .onFailure { Log.w(TAG, "电量守护停止共享（无 Activity）失败", it) }
                KeepAliveService.stop(app)
            }
        }
        if (currentHost != null) {
            runCatching { currentHost.stopCaptureForGuard(snapshotWork.capture) }
                .onFailure { Log.w(TAG, "电量守护停止采集失败", it) }
        }

        val posted = Notifier.notifyGuard(appContext, "电量守护已暂停", notificationText(reason))
        if (posted) {
            Log.i(TAG, "已发送电量守护暂停通知（固定 ID ${Notifier.ID_POWER_GUARD}）")
        } else {
            Log.i(TAG, "通知权限不可用，暂停原因仅在应用界面显示")
        }

        // 暂停时立即按 share:false 上报一次（带 battery）；即使共享没开也让 assistant 知道节点已暂停。
        // 这是电量守护暂停路径唯一的上报点：上面停共享时已让 ShareServer.stop(notifyStatus=false) 不再重复发。
        runCatching { ResultPusher.pushStatus(buildMuNotSharingStatusJson(appContext)) }
            .onFailure { Log.w(TAG, "电量守护暂停状态上报失败", it) }
    }

    private fun handleResume(wasPaused: Boolean) {
        if (wasPaused || pausedWork != null) Notifier.cancelGuard(appContext)
        val work = pausedWork ?: return
        pausedWork = null
        // 恢复守候段长取当前设置里的值（暂停期间用户可能改过设置）
        val capture = work.capture.copy(monitorSegmentSec = settings.monitorSegmentSec)
        Log.i(
            TAG,
            "电量守护恢复：shared=${work.shared} monitor=${capture.monitor} " +
                "live=${capture.live} sampling=${capture.sampling} segmentSec=${capture.monitorSegmentSec}"
        )

        val currentHost = host
        if (work.shared) {
            if (currentHost != null) {
                currentHost.startShareForGuard { ok ->
                    if (ok) {
                        Log.i(TAG, "电量守护已恢复共享")
                    } else {
                        Log.w(TAG, "电量守护恢复共享失败，保持关闭")
                        runCatching { currentHost.notifyUser("电量守护恢复共享失败，请检查后手动开启共享") }
                    }
                }
            } else {
                // Activity 不在：直接在进程级恢复共享服务；Activity 重建时会从 currentInfo 恢复界面
                scope.launch {
                    runCatching { app.shareServer.start() }
                        .onFailure { Log.w(TAG, "电量守护后台恢复共享调用异常", it) }
                        .getOrNull()
                        ?.onSuccess { info ->
                            Log.i(TAG, "电量守护已在后台恢复共享（端口 ${info.port}）")
                        }
                        ?.onFailure { error ->
                            Log.w(TAG, "电量守护后台恢复共享失败，保持关闭", error)
                        }
                }
            }
        }
        if (currentHost != null) {
            runCatching { currentHost.restoreCaptureForGuard(capture) }
                .onFailure { Log.w(TAG, "电量守护恢复采集失败", it) }
        }
    }

    private fun notificationText(reason: PauseReason): String = when (reason) {
        PauseReason.LOW_BATTERY ->
            "电量低于 20%，已暂停共享与采集；充回 25% 或插电后自动恢复。"
        PauseReason.CHARGE_ONLY ->
            "当前未插电（只在充电时共享），已暂停共享与采集；插电后自动恢复。"
        PauseReason.HIGH_TEMP ->
            "电池温度 ≥43℃，已暂停共享与采集；5 分钟后复测，降下来自动恢复。"
    }

    companion object {
        private const val TAG = "PowerGuard"
        const val POLL_INTERVAL_MS = 15_000L

        /** 同步读取系统粘性电池广播；读不到返回 null。 */
        fun readBattery(context: Context): BatteryReading? {
            val appContext = context.applicationContext
            val intent = runCatching {
                ContextCompat.registerReceiver(
                    appContext,
                    null,
                    IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                    ContextCompat.RECEIVER_NOT_EXPORTED
                )
            }.getOrNull() ?: return null
            return parseBatteryIntent(intent)
        }

        /** 解析电池广播：电量按 scale 折算；插电看 EXTRA_PLUGGED（不用 STATUS）；温度 /10。 */
        fun parseBatteryIntent(intent: Intent): BatteryReading? {
            val rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (rawLevel < 0 || scale <= 0) return null
            val level = (rawLevel * 100 / scale).coerceIn(0, 100)
            val charging = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val tempC = if (rawTemp == Int.MIN_VALUE) null else rawTemp / 10.0
            return BatteryReading(level = level, charging = charging, temperatureC = tempC)
        }

        /** /status 兜底用：取不到粘性广播时返回最近一次进程内读数（再不行给安全默认值）。 */
        fun cachedBattery(context: Context): BatteryReading {
            val guard = (context.applicationContext as? MuApplication)?.powerGuard
            return guard?.currentBattery() ?: BatteryReading(level = 100, charging = true, temperatureC = null)
        }
    }
}
