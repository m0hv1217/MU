package com.example.visualrecorder

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.example.visualrecorder.ai.AiRegistry
import com.example.visualrecorder.ai.MotionAnalyzer
import com.example.visualrecorder.data.ActivityLog
import com.example.visualrecorder.data.ActivityStore
import com.example.visualrecorder.data.EventStore
import com.example.visualrecorder.ai.ModelStore
import com.example.visualrecorder.share.ShareServer
import com.example.visualrecorder.storage.StorageManager
import com.example.visualrecorder.power.PowerGuard
import com.example.visualrecorder.share.AttachServer
import com.example.visualrecorder.hive.android.HiveEngine
import com.example.visualrecorder.ai.FaceOnnxAnalyzer
import com.example.visualrecorder.ai.FaceRecognizer
import com.example.visualrecorder.ai.YoloOnnxAnalyzer
import com.example.visualrecorder.ai.VoicePrint

/**
 * 应用级"生命周期主人"。
 *
 * 相机（CameraX）必须绑定到一个 LifecycleOwner 上；以前绑在 Activity 上，
 * 所以一切后台/锁屏，Activity 一 stop，相机就被解绑、采样停掉。
 * 现在绑到这里：只要进程活着它就一直处于 RESUMED，
 * 配合前台服务（KeepAliveService）让进程不被回收，锁屏也能继续值守。
 */
class MuApplication : Application(), LifecycleOwner {

    /** 声纹实例（没有模型时为 null），供启动自检与录音后的识别复用。 */
    var voicePrint: VoicePrint? = null
        private set

    /** 进程级单例：事件索引 / 存储 / 局域网共享服务（Activity 重建也不丢端口与配对码）。 */
    val eventStore: EventStore by lazy { EventStore(this) }
    val storage: StorageManager by lazy { StorageManager(this) }
    val shareServer: ShareServer by lazy { ShareServer(this, eventStore, storage) }

    /** 进程级电量守护：读电池、按策略暂停/恢复共享与采集，并给 /status 提供电量。 */
    val powerGuard: PowerGuard by lazy { PowerGuard(this) }

    /** 进程级蜂群 HiveLink 底座（独立于旧共享服务；UI 打开且 hiveEnabled=true 时才启动）。 */
    val hive: HiveEngine by lazy { HiveEngine(this) }

    /** 进程级 USB 外接服务端（只绑 127.0.0.1:8935；仅 usbAttachActive 时监听）。 */
    val attachServer: AttachServer by lazy { AttachServer(this) }

    /** USB 外接是否处于开启状态（进程级、不落盘；App 重启后不自动开）。 */
    val usbAttachActive = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 最近一次 USB 外接错误文案（设置页红字 / 服务启动失败提示）。 */
    @Volatile var usbAttachError: String? = null

    /** USB 外接开/关次数（状态观察与排查用，不参与业务）。 */
    @Volatile var usbAttachStartCount: Int = 0
    @Volatile var usbAttachStopCount: Int = 0

    /** 进程级外接宿主回调（由 EventController 注册），Activity 销毁后也由这里收口。 */
    @Volatile var attachHost: UsbAttachHost? = null

    /** USB 外接宿主接口：状态不挂在 Activity 的 lifecycleScope 上。 */
    interface UsbAttachHost {
        suspend fun setUsbAttach(on: Boolean): Result<Unit>
        suspend fun ensureAttachCamera(): Result<Unit>
        fun latestAttachFrame(): ByteArray?
        fun attachActiveFlag(): Boolean
        fun attachCameraId(): String
        fun onUsbAttachFailure(message: String)
    }

    private val registry = LifecycleRegistry(this)

    override val lifecycle: Lifecycle
        get() = registry

    override fun onCreate() {
        super.onCreate()
        registry.currentState = Lifecycle.State.RESUMED
        // USB 外接：让 LiveAudioSource 能判断 RECORD_AUDIO 权限（区分"未授权"与"被占用"）
        com.example.visualrecorder.audio.LiveAudioSource.attach(this)
        // 电量守护：先启动，保证电池广播/策略状态在 UI 与共享上报之前就绪
        runCatching { powerGuard.start() }
            .onFailure { android.util.Log.w("MuApplication", "电量守护启动失败", it) }
        // 注册内置的「画面活动」分析器：不需要模型文件，先让 AI 链路真的跑起来。
        // 以后接大模型时，写一个 FrameAnalyzer 实现再注册一个即可，界面无需改动。
        AiRegistry.register(MotionAnalyzer())
        // 若用户已导入 YOLO 的 onnx 模型，就把它接进分析链（没有就只用内置的画面活动判断）
        runCatching {
            val yolo = ModelStore(this).list().firstOrNull {
                it.file.extension.equals("onnx", true) && it.name.contains("yolo", true)
            }
            if (yolo != null) {
                AiRegistry.register(YoloOnnxAnalyzer(yolo.file))
                android.util.Log.i("MuApplication", "已接入 YOLO 模型：${yolo.name}")
            }
        }
        // 人脸检测模型（det_500m.onnx 这类，只数脸、不做身份识别）
        runCatching {
            val face = ModelStore(this).list().firstOrNull {
                it.file.extension.equals("onnx", true) &&
                    (it.name.contains("det_", true) || it.name.contains("face", true))
            }
            if (face != null) {
                // 有 w600k 这类特征模型时，连"认人"也一起接上（白名单文件可为空）
                val recognizerModel = ModelStore(this).list().firstOrNull {
                    it.file.extension.equals("onnx", true) &&
                        (it.name.contains("w600k", true) || it.name.contains("arcface", true) || it.name.contains("embed", true))
                }
                val recognizer = recognizerModel?.let {
                    FaceRecognizer(it.file, FaceRecognizer.whitelistFile(this))
                }
                AiRegistry.register(FaceOnnxAnalyzer(face.file, recognizer))
                android.util.Log.i("MuApplication", "已接入人脸模型：${face.name}")
            }
        }
        // 声纹模型（CAM++ / 3D-Speaker，192 维）；白名单文件可为空
        runCatching {
            val speakerModel = ModelStore(this).list().firstOrNull {
                it.file.extension.equals("onnx", true) &&
                    (it.name.contains("campplus", true) ||
                        it.name.contains("speaker", true) ||
                        it.name.contains("3dspeaker", true))
            }
            if (speakerModel != null) {
                voicePrint = VoicePrint(speakerModel.file, VoicePrint.whitelistFile(this))
                android.util.Log.i("MuApplication", "已接入声纹模型：${speakerModel.name}")
                val probe = java.io.File(filesDir, "debug_voice.wav")
                if (probe.exists()) selfTestVoice(probe)
            }
        }
        // 第二级识别：小型在线学习（参考 see_snn_v2 / SNNPED128 的膜电位 + 竞争学习思路）
        runCatching {
            AiRegistry.register(
                com.example.visualrecorder.ai.SnnMotionAnalyzer(
                    prototypeFile = java.io.File(filesDir, "snn_prototypes.json")
                )
            )
        }.onFailure { android.util.Log.w("MuApplication", "在线学习识别器接入失败", it) }

        // 读取上次留下活动标记（跨重启保留）
        ActivityLog.attach(ActivityStore(this))
        // 识别结果发件箱：录完一条就追加，电脑/assistant 用 /api/v1/ai/recent 增量取
        com.example.visualrecorder.ai.AiOutbox.attach(java.io.File(filesDir, "ai_outbox.jsonl"))

        // 调试自检：把一张 JPEG 放进 files/debug_snn.jpg，启动时连喂三次，验证"第一次学、后面认得"
        val snnProbe = java.io.File(filesDir, "debug_snn.jpg")
        if (snnProbe.exists()) selfTestSnn(snnProbe)
    }

    /** 调试自检：同一张图连喂 3 次，正常应该 第1次「新画面」→ 第2/3次「熟悉 ~100%」。 */
    private fun selfTestSnn(probe: java.io.File) {
        Thread {
            runCatching {
                val analyzer = com.example.visualrecorder.ai.SnnMotionAnalyzer(
                    prototypeFile = java.io.File(filesDir, "snn_selftest.json")
                )
                val bytes = probe.readBytes()
                val frame = com.example.visualrecorder.ai.FrameData(
                    jpeg = bytes,
                    timestampMs = System.currentTimeMillis(),
                    width = 640,
                    height = 480
                )
                for (round in 1..3) {
                    val result = kotlinx.coroutines.runBlocking { analyzer.analyze(frame) }
                    android.util.Log.i("MuApplication", "SNN 自检第 $round 次：${result.label}（置信 ${result.confidence}）")
                }
            }.onFailure { android.util.Log.w("MuApplication", "SNN 自检失败", it) }
        }.start()
    }

    /**
     * 服务启动失败（缺权限 / 锁屏或后台限制 / startForeground 抛异常）时统一收口：
     * 清掉进程级开关、停 8935、把中文错误同步给 EventController / 设置页。
     */
    fun onUsbAttachServiceFailure(message: String) {
        usbAttachActive.set(false)
        usbAttachError = message
        runCatching { attachServer.stop() }
        attachHost?.onUsbAttachFailure(message)
    }

    /** 通知栏「停止外接」按钮 / 服务侧调用的统一关闭入口（幂等）。 */
    suspend fun stopUsbAttachFromService() {
        val host = attachHost
        if (host != null) {
            runCatching { host.setUsbAttach(false) }
        } else {
            usbAttachActive.set(false)
            usbAttachError = null
            runCatching { attachServer.stop() }
            if (!shareServer.isRunning &&
                com.example.visualrecorder.audio.LiveAudioSource.subscriberCount() == 0
            ) {
                com.example.visualrecorder.audio.LiveAudioSource.stop()
            }
        }
    }

    /** 调试自检：把一段 wav 放进 files/debug_voice.wav，启动时算一次声纹并打日志。 */
    private fun selfTestVoice(probe: java.io.File) {
        val printer = voicePrint ?: return
        Thread {
            runCatching {
                val pcm = com.example.visualrecorder.audio.PcmDecoder.decodeFile(this, probe)
                if (pcm == null) {
                    android.util.Log.w("MuApplication", "自检：wav 解码失败")
                    return@runCatching
                }
                android.util.Log.i(
                    "MuApplication",
                    "自检音频：" + "%.2f".format(pcm.size / 16000.0) + " 秒"
                )
                val embedding = printer.embed(pcm)
                if (embedding == null) {
                    android.util.Log.w("MuApplication", "自检：特征提取失败")
                    return@runCatching
                }
                val matched = printer.identify(embedding)
                if (matched != null) {
                    android.util.Log.i(
                        "MuApplication",
                        "自检结果：认识 " + matched.first + "（" + "%.3f".format(matched.second) + "）"
                    )
                } else {
                    android.util.Log.i("MuApplication", "自检结果：不在白名单（或白名单为空）")
                }
            }.onFailure { android.util.Log.w("MuApplication", "自检失败", it) }
        }.start()
    }
}
