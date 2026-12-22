package com.example.visualrecorder.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.visualrecorder.MuApplication
import com.example.visualrecorder.audio.LiveAudioSource
import com.example.visualrecorder.camera.CameraCatalog
import com.example.visualrecorder.camera.CameraOption
import com.example.visualrecorder.event.RecorderState
import com.example.visualrecorder.event.RecorderUiState
import com.example.visualrecorder.hive.HiveUiState
import com.example.visualrecorder.streamtest.StreamProbeResult
import com.example.visualrecorder.streamtest.StreamTestFiles
import com.example.visualrecorder.streamtest.StreamTestProbe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.sqrt

private const val AUDIO_SOUND_RMS_THRESHOLD = 120f
private const val AUDIO_SOUND_SMOOTH_CHUNKS = 8
private const val AUDIO_SOUND_RUN_CHUNKS = 3
private const val AUDIO_SOUND_HOLD_MS = 500L
private const val VIDEO_SIZE_REFRESH_DELAY_MS = 450L

private enum class StreamTestTab(val label: String) {
    PHOTO("拍照"),
    VIDEO("录像"),
    AUDIO("录音")
}

private enum class StreamModeButton(val label: String) {
    USB("USB"),
    LAN("局域网"),
    BT("蓝牙"),
    LOCAL("本地")
}

private data class StreamPhotoResult(
    val file: File,
    val width: Int,
    val height: Int,
    val bytes: Long,
    val bitmap: Bitmap?
)

private data class StreamVideoResult(
    val file: File,
    val durationMs: Long,
    val bytes: Long
)

private data class StreamAudioResult(
    val file: File,
    val durationMs: Long,
    val bytes: Long
)

private class StreamCameraSession {
    var provider: ProcessCameraProvider? = null
    var preview: Preview? = null
    var imageCapture: ImageCapture? = null
    var videoCapture: VideoCapture<Recorder>? = null
    var recorder: Recorder? = null
    var owned: List<UseCase> = emptyList()
    var previewView: PreviewView? = null

    fun attachPreviewView(view: PreviewView?) {
        previewView = view
        preview?.setSurfaceProvider(view?.surfaceProvider)
    }

    fun unbindOwn() {
        val p = provider
        if (p != null && owned.isNotEmpty()) {
            runCatching { p.unbind(*owned.toTypedArray()) }
        }
        runCatching { preview?.setSurfaceProvider(null) }
        owned = emptyList()
        preview = null
        imageCapture = null
        videoCapture = null
        recorder = null
    }
}

private class ActiveVideo(
    val recording: Recording,
    val file: File,
    val startElapsed: Long,
    val finalize: CompletableDeferred<VideoRecordEvent.Finalize>
)

private class AudioCaptureSession(
    val file: File,
    val record: AudioRecord,
    val startElapsed: Long
) {
    val stopRequested = AtomicBoolean(false)
    val dataBytes = AtomicLong(0L)
    @Volatile var readError: String? = null
    var job: Job? = null
}

private suspend fun awaitCameraProvider(context: Context): ProcessCameraProvider =
    suspendCancellableCoroutine { continuation ->
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                continuation.resume(future.get())
            } catch (t: Throwable) {
                continuation.resumeWithException(t)
            }
        }, ContextCompat.getMainExecutor(context))
    }

private fun reserveUniqueFile(dir: File, base: String, ext: String, reserved: MutableSet<String>): File {
    if (!dir.exists()) dir.mkdirs()
    var candidate = File(dir, "$base.$ext")
    var index = 2
    while (candidate.exists() || candidate.name in reserved) {
        candidate = File(dir, "${base}_${index}.$ext")
        index++
    }
    reserved += candidate.name
    return candidate
}

private fun decodeImageInfo(file: File): Triple<Int, Int, Bitmap?> {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width <= 0 || height <= 0) return Triple(0, 0, null)
    var sample = 1
    while (maxOf(width, height) / sample > 900) sample *= 2
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val bitmap = runCatching { BitmapFactory.decodeFile(file.absolutePath, options) }.getOrNull()
    return Triple(width, height, bitmap)
}

private fun leInt(value: Int): ByteArray = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value ushr 8) and 0xFF).toByte(),
    ((value ushr 16) and 0xFF).toByte(),
    ((value ushr 24) and 0xFF).toByte()
)

private fun leShort(value: Int): ByteArray = byteArrayOf(
    (value and 0xFF).toByte(),
    ((value ushr 8) and 0xFF).toByte()
)

private fun writeWavHeader(raf: RandomAccessFile, dataBytes: Long) {
    val sampleRate = 16_000
    val channels = 1
    val bits = 16
    val byteRate = sampleRate * channels * bits / 8
    val blockAlign = channels * bits / 8
    val dataSize = dataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    raf.seek(0)
    raf.write("RIFF".toByteArray(Charsets.US_ASCII))
    raf.write(leInt(36 + dataSize))
    raf.write("WAVE".toByteArray(Charsets.US_ASCII))
    raf.write("fmt ".toByteArray(Charsets.US_ASCII))
    raf.write(leInt(16))
    raf.write(leShort(1))
    raf.write(leShort(channels))
    raf.write(leInt(sampleRate))
    raf.write(leInt(byteRate))
    raf.write(leShort(blockAlign))
    raf.write(leShort(bits))
    raf.write("data".toByteArray(Charsets.US_ASCII))
    raf.write(leInt(dataSize))
}

@OptIn(ExperimentalCamera2Interop::class)
@SuppressLint("MissingPermission")
@Composable
fun StreamTestScreen(
    ui: RecorderUiState,
    hiveState: HiveUiState,
    hasCameraPermission: Boolean,
    onRequestPermission: () -> Unit
) {
    val context = LocalContext.current
    val appContext = context.applicationContext
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val cameraSession = remember { StreamCameraSession() }
    val reservedNames = remember { mutableSetOf<String>() }
    val audioScope = remember { CoroutineScope(SupervisorJob() + Dispatchers.IO) }
    val videoExecutor = remember {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "StreamTest-Video").apply { isDaemon = true }
        }
    }
    val rootDir = remember { StreamTestFiles.root(appContext) }
    val detailLines = remember { mutableListOf<String>() }
    val terminalLines = remember { mutableStateListOf<String>() }
    val terminalScroll = rememberScrollState()

    var tab by remember { mutableStateOf(StreamTestTab.PHOTO) }
    var selectedId by remember { mutableStateOf(ui.cameraId) }
    var cameraOptions by remember { mutableStateOf<List<CameraOption>>(emptyList()) }
    var showCameraList by remember { mutableStateOf(false) }
    var actualCameraId by remember { mutableStateOf<String?>(null) }
    var cameraBound by remember { mutableStateOf(false) }
    var cameraStatusText by remember { mutableStateOf<String?>(null) }
    var cameraFallbackNotice by remember { mutableStateOf(false) }
    var providerReady by remember { mutableStateOf(false) }
    var cameraInitError by remember { mutableStateOf<String?>(null) }
    var retryNonce by remember { mutableStateOf(0) }
    var isStarted by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
    }

    var photoResult by remember { mutableStateOf<StreamPhotoResult?>(null) }
    var photoMessage by remember { mutableStateOf<String?>(null) }

    var activeVideo by remember { mutableStateOf<ActiveVideo?>(null) }
    var isVideoRecording by remember { mutableStateOf(false) }
    var videoStopping by remember { mutableStateOf(false) }
    var videoElapsedMs by remember { mutableStateOf(0L) }
    var videoResult by remember { mutableStateOf<StreamVideoResult?>(null) }
    var videoMessage by remember { mutableStateOf<String?>(null) }

    var activeAudio by remember { mutableStateOf<AudioCaptureSession?>(null) }
    var audioActive by remember { mutableStateOf(false) }
    var audioElapsedMs by remember { mutableStateOf(0L) }
    var waveform by remember { mutableStateOf<List<Float>>(emptyList()) }
    var hasSound by remember { mutableStateOf(false) }
    var audioResult by remember { mutableStateOf<StreamAudioResult?>(null) }
    var audioMessage by remember { mutableStateOf<String?>(null) }
    var recordPermissionGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    var selectedMode by remember { mutableStateOf<StreamModeButton?>(null) }
    var probeInFlight by remember { mutableStateOf(false) }
    var lastVerdict by remember { mutableStateOf<String?>(null) }
    var lastVerdictOk by remember { mutableStateOf(true) }
    var btPermissionGranted by remember {
        mutableStateOf(
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
                ContextCompat.checkSelfPermission(appContext, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var savedLogFile by remember { mutableStateOf<File?>(null) }
    var savedLogMessage by remember { mutableStateOf<String?>(null) }
    var savingLog by remember { mutableStateOf(false) }

    val recordPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        recordPermissionGranted = granted
        if (!granted) audioMessage = "未授予录音权限，无法开始录音"
    }
    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        btPermissionGranted = granted
    }

    val cameraOccupied = (ui.state != RecorderState.IDLE && ui.state != RecorderState.ERROR) ||
        ui.liveActive || ui.monitorActive || ui.cameraRestarting || ui.usbAttachActive || ui.audioOnlyActive
    fun addDetail(text: String) {
        detailLines += "[${StreamTestFiles.dateTime()}] $text"
    }

    fun appendSummaryLine(ok: Boolean, text: String) {
        terminalLines += "${StreamTestFiles.clock()} ${if (ok) "✓" else "✗"} $text"
        while (terminalLines.size > 200) terminalLines.removeAt(0)
    }

    fun applyVideoFinalize(file: File, event: VideoRecordEvent.Finalize?, fallbackMs: Long) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { applyVideoFinalize(file, event, fallbackMs) }
            return
        }
        val hasError = event?.hasError() == true
        val eventDurationMs = event?.recordingStats?.recordedDurationNanos?.div(1_000_000L) ?: 0L
        if (hasError) {
            videoMessage = "录像失败（错误码 ${event?.error ?: "未知"}）"
            if (!file.exists() || file.length() <= 0L) runCatching { file.delete() }
            addDetail("录像失败 file=${file.absolutePath} error=${event?.error}")
            return
        }
        if (!file.exists() || file.length() <= 0L) {
            videoMessage = "录像文件为空，未保存"
            runCatching { file.delete() }
            return
        }
        val duration = if (eventDurationMs > 0L) eventDurationMs else fallbackMs.coerceAtLeast(0L)
        val initialBytes = file.length()
        videoResult = StreamVideoResult(file, duration, initialBytes)
        videoMessage = null
        addDetail(
            "录像完成 file=${file.absolutePath} durationMs=$duration bytes=$initialBytes " +
                "cameraId=${actualCameraId ?: "未知"}"
        )
        // Finalize 可能早于 MP4 尾部的 moov 写完；延迟后在 IO 重取大小并回主线程刷新。
        scope.launch {
            delay(VIDEO_SIZE_REFRESH_DELAY_MS)
            val finalBytes = withContext(Dispatchers.IO) {
                if (file.exists()) file.length() else initialBytes
            }
            val current = videoResult
            if (current != null && current.file.absolutePath == file.absolutePath && finalBytes > 0L) {
                videoResult = current.copy(bytes = finalBytes)
                addDetail(
                    "录像大小复核 file=${file.absolutePath} bytes=$finalBytes " +
                        "(finalize时=$initialBytes)"
                )
            }
        }
    }

    fun stopVideoSync() {
        val av = activeVideo ?: return
        if (videoStopping) return
        videoStopping = true
        val fallbackMs = (SystemClock.elapsedRealtime() - av.startElapsed).coerceAtLeast(0L)
        runCatching { av.recording.stop() }
        val event = runBlocking {
            withTimeoutOrNull(4000L) { av.finalize.await() }
        }
        applyVideoFinalize(av.file, event, fallbackMs)
        if (activeVideo === av) activeVideo = null
        isVideoRecording = false
        videoStopping = false
        videoElapsedMs = 0L
    }

    fun stopAudioSync() {
        val session = activeAudio ?: return
        session.stopRequested.set(true)
        runCatching { session.record.stop() }
        runBlocking {
            withTimeoutOrNull(3500L) { session.job?.join() }
        }
        runCatching { session.record.release() }
        val bytes = session.dataBytes.get()
        val file = session.file
        val err = session.readError
        if (activeAudio === session) activeAudio = null
        audioActive = false
        audioElapsedMs = 0L
        waveform = emptyList()
        hasSound = false
        if (bytes <= 0L || !file.exists() || file.length() <= 44L) {
            runCatching { file.delete() }
            audioMessage = "没有录到声音"
            audioResult = null
            addDetail("录音结束：无有效数据 file=${file.absolutePath} error=${err ?: "无"}")
        } else {
            val durationMs = bytes * 1000L / 32_000L
            audioResult = StreamAudioResult(file, durationMs, file.length())
            audioMessage = err?.let { "录音异常结束：$it" }
            addDetail("录音完成 file=${file.absolutePath} durationMs=$durationMs bytes=${file.length()} error=${err ?: "无"}")
        }
    }

    fun switchTab(newTab: StreamTestTab) {
        if (newTab == tab) return
        stopVideoSync()
        stopAudioSync()
        cameraSession.unbindOwn()
        cameraBound = false
        actualCameraId = null
        cameraFallbackNotice = false
        cameraStatusText = null
        showCameraList = false
        tab = newTab
    }
    fun takePhoto() {
        if (!hasCameraPermission) {
            photoMessage = "未获得相机权限"
            onRequestPermission()
            return
        }
        if (cameraOccupied) {
            photoMessage = "相机正被录制/值守/直播/USB 外接占用"
            return
        }
        val capture = cameraSession.imageCapture
        if (capture == null) {
            photoMessage = cameraStatusText ?: "相机尚未就绪"
            return
        }
        val camId = actualCameraId
        val file = reserveUniqueFile(
            rootDir,
            "streamtest_photo_${StreamTestFiles.timestamp()}",
            "jpg",
            reservedNames
        )
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        photoMessage = null
        capture.takePicture(
            options,
            ContextCompat.getMainExecutor(context),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    scope.launch {
                        val info = withContext(Dispatchers.IO) { decodeImageInfo(file) }
                        val bytes = withContext(Dispatchers.IO) { file.length() }
                        photoResult = StreamPhotoResult(file, info.first, info.second, bytes, info.third)
                        photoMessage = null
                        addDetail(
                            "拍照完成 file=${file.absolutePath} size=${info.first}x${info.second} " +
                                "bytes=$bytes cameraId=${camId ?: "未知"}"
                        )
                    }
                }

                override fun onError(imageCaptureError: ImageCaptureException) {
                    photoMessage = "拍照失败：${imageCaptureError.message ?: imageCaptureError.imageCaptureError}"
                    addDetail(
                        "拍照失败 file=${file.absolutePath} error=${imageCaptureError.imageCaptureError} " +
                            "msg=${imageCaptureError.message}"
                    )
                }
            }
        )
    }

    fun startVideo() {
        if (isVideoRecording) {
            stopVideoSync()
            return
        }
        if (!hasCameraPermission) {
            videoMessage = "未获得相机权限"
            return
        }
        if (cameraOccupied) {
            videoMessage = "相机正被录制/值守/直播/USB 外接占用"
            return
        }
        val recorder = cameraSession.recorder
        if (recorder == null) {
            videoMessage = cameraStatusText ?: "相机尚未就绪"
            return
        }
        val file = reserveUniqueFile(
            rootDir,
            "streamtest_video_${StreamTestFiles.timestamp()}",
            "mp4",
            reservedNames
        )
        val deferred = CompletableDeferred<VideoRecordEvent.Finalize>()
        try {
            val pending = recorder.prepareRecording(
                appContext,
                FileOutputOptions.Builder(file).build()
            )
            val recording = pending.start(videoExecutor) { event ->
                if (event is VideoRecordEvent.Finalize) {
                    deferred.complete(event)
                }
            }
            activeVideo = ActiveVideo(recording, file, SystemClock.elapsedRealtime(), deferred)
            isVideoRecording = true
            videoResult = null
            videoMessage = null
            videoElapsedMs = 0L
            addDetail("录像开始 file=${file.absolutePath} cameraId=${actualCameraId ?: "未知"}")
        } catch (t: Throwable) {
            runCatching { file.delete() }
            videoMessage = "开始录像失败：${t.message ?: t.javaClass.simpleName}"
            addDetail("开始录像失败：${t.javaClass.name}: ${t.message}")
        }
    }
    fun startAudio() {
        if (audioActive) return
        if (!recordPermissionGranted) {
            audioMessage = "未授予录音权限，请先申请"
            recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val app = appContext as? MuApplication
        val occupiedReason = when {
            ui.audioOnlyActive -> "只听模式正在录音"
            ui.state != RecorderState.IDLE && ui.state != RecorderState.ERROR -> "应用正在录制（${ui.state.label}）"
            ui.usbAttachActive || app?.usbAttachActive?.get() == true -> "USB 外接正在使用麦克风"
            LiveAudioSource.subscriberCount() > 0 -> "实时音频订阅正在使用麦克风"
            app?.shareServer?.isRunning == true -> "局域网共享正在使用麦克风"
            else -> null
        }
        if (occupiedReason != null) {
            audioMessage = "麦克风正被录音/共享/USB 外接占用（$occupiedReason）"
            return
        }
        val minBuf = AudioRecord.getMinBufferSize(
            16_000,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            audioMessage = "这台设备的麦克风不支持 16k 单声道"
            return
        }
        val bufferSize = maxOf(minBuf * 2, 16_000 * 2 * 4)
        val rec: AudioRecord
        try {
            rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                16_000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (t: Throwable) {
            audioMessage = "麦克风初始化失败：${t.message ?: t.javaClass.simpleName}"
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { rec.release() }
            audioMessage = "麦克风初始化失败（可能被占用或设备不支持）"
            return
        }
        try {
            rec.startRecording()
        } catch (t: Throwable) {
            runCatching { rec.release() }
            audioMessage = "启动录音失败：${t.message ?: t.javaClass.simpleName}"
            return
        }
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
            audioMessage = "麦克风启动失败（可能被占用）"
            return
        }
        val file = reserveUniqueFile(
            rootDir,
            "streamtest_audio_${StreamTestFiles.timestamp()}",
            "wav",
            reservedNames
        )
        val session = AudioCaptureSession(file, rec, SystemClock.elapsedRealtime())
        activeAudio = session
        audioActive = true
        audioResult = null
        audioMessage = null
        waveform = emptyList()
        hasSound = false
        audioElapsedMs = 0L
        addDetail("录音开始 file=${file.absolutePath}")
        session.job = audioScope.launch {
            var raf: RandomAccessFile? = null
            var dataBytes = 0L
            try {
                file.parentFile?.mkdirs()
                raf = RandomAccessFile(file, "rw")
                raf.setLength(0L)
                raf.write(ByteArray(44))
                val shortBuf = ShortArray(1024)
                val byteBuf = ByteArray(shortBuf.size * 2)
                val rmsWindow = ArrayDeque<Float>()
                val soundWindow = ArrayDeque<Float>()
                var soundRun = 0
                var soundActive = false
                var soundHoldUntil = 0L
                var lastPost = 0L
                while (!session.stopRequested.get()) {
                    val read = rec.read(shortBuf, 0, shortBuf.size)
                    if (read < 0) {
                        session.readError = "AudioRecord 读取失败（$read）"
                        break
                    }
                    if (read == 0) {
                        Thread.sleep(5)
                        continue
                    }
                    var sumSq = 0.0
                    for (i in 0 until read) {
                        val sample = shortBuf[i].toInt()
                        sumSq += sample.toDouble() * sample.toDouble()
                        byteBuf[i * 2] = (sample and 0xFF).toByte()
                        byteBuf[i * 2 + 1] = ((sample ushr 8) and 0xFF).toByte()
                    }
                    raf.write(byteBuf, 0, read * 2)
                    dataBytes += read * 2L
                    val rms = sqrt(sumSq / read).toFloat()
                    rmsWindow.addLast(rms)
                    while (rmsWindow.size > 48) rmsWindow.removeFirst()
                    // 声音判据：约 0.5 秒平滑 RMS >= 120，连续 3 块（约 192ms）才点亮，保持 500ms。
                    soundWindow.addLast(rms)
                    while (soundWindow.size > AUDIO_SOUND_SMOOTH_CHUNKS) soundWindow.removeFirst()
                    val smoothedRms = soundWindow.average().toFloat()
                    val nowElapsed = SystemClock.elapsedRealtime()
                    val aboveThreshold = smoothedRms >= AUDIO_SOUND_RMS_THRESHOLD
                    if (aboveThreshold) {
                        soundRun++
                        if (!soundActive && soundRun >= AUDIO_SOUND_RUN_CHUNKS) {
                            soundActive = true
                        }
                        if (soundActive) {
                            soundHoldUntil = nowElapsed + AUDIO_SOUND_HOLD_MS
                        }
                    } else {
                        soundRun = 0
                        if (soundActive && nowElapsed >= soundHoldUntil) {
                            soundActive = false
                        }
                    }
                    if (nowElapsed - lastPost >= 60L) {
                        lastPost = nowElapsed
                        val snapshot = rmsWindow.toList()
                        val soundNow = soundActive
                        val elapsed = (nowElapsed - session.startElapsed).coerceAtLeast(0L)
                        mainHandler.post {
                            if (activeAudio === session) {
                                waveform = snapshot
                                hasSound = soundNow
                                audioElapsedMs = elapsed
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                if (session.readError == null) session.readError = t.message ?: t.javaClass.simpleName
            } finally {
                runCatching { rec.stop() }
                runCatching { rec.release() }
                if (raf != null) {
                    try {
                        writeWavHeader(raf, dataBytes)
                        raf.close()
                    } catch (t: Throwable) {
                        if (session.readError == null) {
                            session.readError = "回填 WAV 失败：${t.message ?: t.javaClass.simpleName}"
                        }
                        runCatching { raf.close() }
                    }
                }
                session.dataBytes.set(dataBytes)
            }
        }
    }
    fun appendProbeResult(label: String, result: StreamProbeResult) {
        val now = StreamTestFiles.clock()
        val newLines = result.summary.map { line ->
            "$now ${if (line.ok) "✓" else "✗"} ${line.text}"
        }
        terminalLines.addAll(newLines)
        while (terminalLines.size > 200) terminalLines.removeAt(0)
        lastVerdict = result.verdict
        lastVerdictOk = result.verdictOk
        detailLines += ""
        detailLines += "[${StreamTestFiles.dateTime()}] === $label 探测 ==="
        detailLines += "屏幕摘要："
        newLines.forEach { detailLines += "  $it" }
        detailLines += "详细信息："
        result.detail.forEach { detailLines += "  $it" }
        detailLines += "结论：${result.verdict}（ok=${result.verdictOk}）"
    }

    fun runProbe(mode: StreamModeButton) {
        selectedMode = mode
        if (probeInFlight) return
        if (mode == StreamModeButton.BT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !btPermissionGranted) {
            btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
        probeInFlight = true
        scope.launch {
            try {
                val result = when (mode) {
                    StreamModeButton.USB -> StreamTestProbe.probeUsb(appContext)
                    StreamModeButton.LAN -> StreamTestProbe.probeLan(appContext, hiveState)
                    StreamModeButton.BT -> StreamTestProbe.probeBluetooth(appContext)
                    StreamModeButton.LOCAL -> StreamTestProbe.probeLocal(appContext)
                }
                appendProbeResult(mode.label, result)
            } catch (t: Throwable) {
                val msg = "探测失败：${t.message ?: t.javaClass.simpleName}"
                appendSummaryLine(false, msg)
                lastVerdict = msg
                lastVerdictOk = false
                addDetail("${mode.label} 探测异常 ${t.javaClass.name}: ${t.message}")
            } finally {
                probeInFlight = false
            }
        }
    }

    fun saveLog() {
        if (savingLog) return
        savingLog = true
        savedLogMessage = null
        scope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    StreamTestProbe.saveDetailedLog(
                        context = appContext,
                        detailLines = detailLines.toList(),
                        screenSummary = terminalLines.toList(),
                        selectedCameraId = selectedId,
                        actualCameraId = actualCameraId
                    )
                }
                savedLogFile = file
                savedLogMessage = "已保存：${file.absolutePath}"
                addDetail("日志已保存：${file.absolutePath}")
            } catch (t: Throwable) {
                savedLogMessage = "保存日志失败：${t.message ?: t.javaClass.simpleName}"
            } finally {
                savingLog = false
            }
        }
    }

    fun openForView(file: File, mime: String, onError: (String) -> Unit) {
        runCatching {
            val uri = FileProvider.getUriForFile(context, "com.mumu.collector.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                clipData = ClipData.newUri(context.contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
        }.onFailure { onError("打开失败：${it.message ?: it.javaClass.simpleName}") }
    }

    fun shareLog(file: File) {
        runCatching {
            val uri = FileProvider.getUriForFile(context, "com.mumu.collector.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(context.contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(Intent.createChooser(intent, "分享推流测试日志"))
        }.onFailure {
            savedLogMessage = "分享失败：${it.message ?: it.javaClass.simpleName}"
        }
    }
    LaunchedEffect(Unit) {
        val options = withContext(Dispatchers.IO) {
            runCatching { CameraCatalog.enumerate(appContext) }.getOrDefault(emptyList())
        }
        cameraOptions = options
    }

    LaunchedEffect(Unit) {
        runCatching { awaitCameraProvider(context) }
            .onSuccess { provider ->
                cameraSession.provider = provider
                providerReady = true
                cameraInitError = null
            }
            .onFailure { error ->
                cameraInitError = "相机初始化失败：${error.message ?: error.javaClass.simpleName}"
                cameraStatusText = cameraInitError
            }
    }

    LaunchedEffect(tab, selectedId, isStarted, cameraOccupied, hasCameraPermission, providerReady, retryNonce) {
        cameraSession.unbindOwn()
        cameraBound = false
        actualCameraId = null
        cameraFallbackNotice = false
        cameraStatusText = null
        if (tab == StreamTestTab.AUDIO) return@LaunchedEffect
        if (!hasCameraPermission) {
            cameraStatusText = "未获得相机权限"
            return@LaunchedEffect
        }
        if (cameraOccupied) {
            cameraStatusText = "相机正被录制/值守/直播/USB 外接占用"
            return@LaunchedEffect
        }
        if (!isStarted) {
            cameraStatusText = "页面不可见，相机已暂停"
            return@LaunchedEffect
        }
        val provider = cameraSession.provider
        if (provider == null) {
            cameraStatusText = cameraInitError ?: "正在初始化相机…"
            return@LaunchedEffect
        }
        try {
            val selector = CameraCatalog.resolveSelector(provider, selectedId)
            val preview = Preview.Builder().build()
            val useCases = ArrayList<UseCase>(2)
            useCases += preview
            if (tab == StreamTestTab.PHOTO) {
                val capture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .build()
                cameraSession.imageCapture = capture
                useCases += capture
            } else {
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            Quality.FHD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.FHD)
                        )
                    )
                    .build()
                val videoCapture = VideoCapture.withOutput(recorder)
                cameraSession.recorder = recorder
                cameraSession.videoCapture = videoCapture
                useCases += videoCapture
            }
            val camera = provider.bindToLifecycle(lifecycleOwner, selector, *useCases.toTypedArray())
            cameraSession.preview = preview
            cameraSession.owned = useCases
            cameraSession.attachPreviewView(cameraSession.previewView)
            val boundId = runCatching {
                Camera2CameraInfo.from(camera.cameraInfo).cameraId
            }.getOrNull()
            actualCameraId = boundId
            cameraBound = true
            cameraFallbackNotice = selectedId.isNotBlank() && boundId != null && boundId != selectedId
            if (cameraFallbackNotice) {
                cameraStatusText = "所选摄像头不可用，已回退后置主摄"
            }
            addDetail(
                "相机绑定 mode=${tab.label} selectedId=${selectedId.ifBlank { "(默认)" }} actualId=${boundId ?: "未知"}"
            )
        } catch (t: Throwable) {
            cameraSession.unbindOwn()
            cameraBound = false
            actualCameraId = null
            cameraStatusText = "相机绑定失败：${t.message ?: t.javaClass.simpleName}"
            addDetail("相机绑定失败：${t.javaClass.name}: ${t.message}")
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_STOP -> {
                    isStarted = false
                    stopVideoSync()
                    stopAudioSync()
                    cameraSession.unbindOwn()
                    cameraBound = false
                    actualCameraId = null
                }
                Lifecycle.Event.ON_START -> {
                    isStarted = true
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            stopVideoSync()
            stopAudioSync()
            cameraSession.unbindOwn()
            videoExecutor.shutdownNow()
            audioScope.cancel()
        }
    }

    LaunchedEffect(isVideoRecording, activeVideo) {
        val av = activeVideo
        if (!isVideoRecording || av == null) {
            videoElapsedMs = 0L
            return@LaunchedEffect
        }
        videoElapsedMs = 0L
        var autoStop = false
        while (isVideoRecording && activeVideo === av) {
            val elapsed = (SystemClock.elapsedRealtime() - av.startElapsed).coerceAtLeast(0L)
            videoElapsedMs = elapsed
            if (elapsed >= 60_000L) {
                autoStop = true
                break
            }
            delay(100L)
        }
        if (autoStop) {
            stopVideoSync()
            videoMessage = "已到 60 秒，自动停止并保存"
        }
    }

    LaunchedEffect(terminalLines.size, terminalLines.lastOrNull()) {
        if (terminalLines.isNotEmpty()) {
            delay(50L)
            runCatching { terminalScroll.animateScrollTo(terminalScroll.maxValue) }
        }
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF3F6F7))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("功能测试", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF263238))
                    Spacer(Modifier.weight(1f))
                    Text("文件前缀 streamtest_", fontSize = 11.sp, color = Color(0xFF78909C))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StreamTestTab.values().forEach { item ->
                        val selected = tab == item
                        val buttonModifier = Modifier.weight(1f)
                        if (selected) {
                            Button(
                                onClick = { switchTab(item) },
                                modifier = buttonModifier,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(vertical = 8.dp)
                            ) { Text(item.label, fontSize = 13.sp) }
                        } else {
                            OutlinedButton(
                                onClick = { switchTab(item) },
                                modifier = buttonModifier,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(vertical = 8.dp)
                            ) { Text(item.label, fontSize = 13.sp) }
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(250.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                ) {
                    if (tab == StreamTestTab.AUDIO) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (hasSound) "有声音" else "静音",
                                    color = if (hasSound) Color(0xFF66BB6A) else Color(0xFFFFB74D),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                                Spacer(Modifier.weight(1f))
                                if (audioActive || audioElapsedMs > 0L) {
                                    Text(
                                        text = StreamTestFiles.formatTimer(audioElapsedMs),
                                        color = Color(0xFFD0F0D0),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            if (!recordPermissionGranted) {
                                Column(
                                    modifier = Modifier.fillMaxSize(),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.Center
                                ) {
                                    Text("未获得录音权限", color = Color.White, fontSize = 14.sp)
                                    Spacer(Modifier.height(8.dp))
                                    Button(onClick = {
                                        recordPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                    }) { Text("申请录音权限") }
                                }
                            } else {
                                Canvas(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .padding(horizontal = 4.dp)
                                ) {
                                    val mid = size.height / 2f
                                    drawLine(
                                        color = Color(0xFF2E3B3E),
                                        start = Offset(0f, mid),
                                        end = Offset(size.width, mid),
                                        strokeWidth = 1f
                                    )
                                    if (waveform.isNotEmpty()) {
                                        val count = 48
                                        val step = size.width / count
                                        waveform.takeLast(count).forEachIndexed { index, rms ->
                                            val norm = (rms / 3000f).coerceIn(0f, 1f)
                                            val barHeight = maxOf(2f, size.height * norm * 0.9f)
                                            val x = index * step + step / 2f
                                            drawLine(
                                                color = Color(0xFF66BB6A),
                                                start = Offset(x, mid - barHeight / 2f),
                                                end = Offset(x, mid + barHeight / 2f),
                                                strokeWidth = maxOf(2f, step * 0.55f)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    text = when {
                                        audioActive -> "正在录音…"
                                        audioMessage != null -> audioMessage ?: ""
                                        else -> "点击下方按钮开始录音测试"
                                    },
                                    color = if (!audioActive && audioMessage != null) Color(0xFFFFAB91) else Color(0xFFB0BEC5),
                                    fontSize = 12.sp
                                )
                            }
                        }
                    } else {
                        if (hasCameraPermission && !cameraOccupied) {
                            AndroidView(
                                modifier = Modifier.fillMaxSize(),
                                factory = { ctx ->
                                    PreviewView(ctx).also { view ->
                                        view.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                                        cameraSession.attachPreviewView(view)
                                    }
                                }
                            )
                        }
                        when {
                            !hasCameraPermission -> {
                                Column(
                                    modifier = Modifier.align(Alignment.Center),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Text("未获得相机权限", color = Color.White, fontSize = 14.sp)
                                    Spacer(Modifier.height(8.dp))
                                    Button(onClick = onRequestPermission) { Text("申请相机权限") }
                                }
                            }
                            cameraOccupied -> {
                                Column(
                                    modifier = Modifier.align(Alignment.Center),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(
                                        "相机正被录制/值守/直播/USB 外接占用",
                                        color = Color.White,
                                        fontSize = 13.sp
                                    )
                                    Button(onClick = { retryNonce++ }) { Text("重试") }
                                }
                            }
                            cameraStatusText != null && !cameraBound -> {
                                Column(
                                    modifier = Modifier.align(Alignment.Center),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Text(cameraStatusText ?: "", color = Color.White, fontSize = 13.sp)
                                    Button(onClick = { retryNonce++ }) { Text("重试") }
                                }
                            }
                            else -> {
                                Row(
                                    modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (tab == StreamTestTab.VIDEO) {
                                        Text(
                                            text = StreamTestFiles.formatTimer(videoElapsedMs),
                                            color = Color.White,
                                            fontFamily = FontFamily.Monospace,
                                            fontSize = 13.sp,
                                            modifier = Modifier
                                                .background(Color(0x99000000), RoundedCornerShape(8.dp))
                                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                    }
                                    TextButton(
                                        onClick = { showCameraList = !showCameraList },
                                        modifier = Modifier.background(Color(0x99000000), RoundedCornerShape(20.dp))
                                    ) {
                                        Text("摄像头", color = Color.White, fontSize = 12.sp)
                                    }
                                }
                                Column(
                                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    if (tab == StreamTestTab.PHOTO) {
                                        Button(
                                            onClick = { takePhoto() },
                                            shape = CircleShape,
                                            modifier = Modifier.size(62.dp),
                                            contentPadding = PaddingValues(0.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = Color.White,
                                                contentColor = Color(0xFF101418)
                                            )
                                        ) { Text("●", fontSize = 24.sp) }
                                        Spacer(Modifier.height(5.dp))
                                        Text("拍照", color = Color.White, fontSize = 12.sp)
                                    } else {
                                        Button(
                                            onClick = { startVideo() },
                                            shape = CircleShape,
                                            modifier = Modifier.size(62.dp),
                                            contentPadding = PaddingValues(0.dp),
                                            colors = ButtonDefaults.buttonColors(
                                                containerColor = if (isVideoRecording) Color(0xFFE53935) else Color.White,
                                                contentColor = if (isVideoRecording) Color.White else Color(0xFF101418)
                                            )
                                        ) { Text(if (isVideoRecording) "■" else "●", fontSize = 22.sp) }
                                        Spacer(Modifier.height(5.dp))
                                        Text(
                                            if (isVideoRecording) "停止录像" else "开始录像",
                                            color = Color.White,
                                            fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                if (tab != StreamTestTab.AUDIO) {
                    val currentCameraText = if (cameraBound && actualCameraId != null) {
                        val label = cameraOptions.firstOrNull { it.id == actualCameraId }?.label
                            ?: "摄像头 #$actualCameraId"
                        "当前摄像头：ID $actualCameraId · $label"
                    } else {
                        "当前摄像头：未绑定"
                    }
                    Text(currentCameraText, fontSize = 12.sp, color = Color(0xFF45585B))
                    if (cameraFallbackNotice) {
                        Text(
                            "所选摄像头不可用，已回退后置主摄",
                            fontSize = 12.sp,
                            color = Color(0xFFD84315)
                        )
                    }
                    if (showCameraList) {
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFFF5F7F8))
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 220.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(4.dp)
                            ) {
                                TextButton(
                                    onClick = {
                                        selectedId = ""
                                        showCameraList = false
                                        retryNonce++
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text(
                                        "${if (selectedId.isBlank()) "✓ " else ""}默认（后置主摄）",
                                        modifier = Modifier.fillMaxWidth(),
                                        fontSize = 13.sp
                                    )
                                }
                                if (cameraOptions.isEmpty()) {
                                    Text(
                                        "没读到摄像头",
                                        fontSize = 12.sp,
                                        color = Color(0xFF78909C),
                                        modifier = Modifier.padding(12.dp)
                                    )
                                } else {
                                    cameraOptions.forEach { option ->
                                        val selected = selectedId == option.id
                                        val focal = option.equivFocalMm?.takeIf { !option.label.contains("≈") }?.let { " ≈${it}mm" }.orEmpty()
                                        TextButton(
                                            onClick = {
                                                selectedId = option.id
                                                showCameraList = false
                                                retryNonce++
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Text(
                                                "${if (selected) "✓ " else ""}${option.label} · ID ${option.id}$focal",
                                                modifier = Modifier.fillMaxWidth(),
                                                fontSize = 13.sp
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (tab == StreamTestTab.PHOTO) {
                    photoResult?.let { result ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (result.bitmap != null) {
                                Image(
                                    bitmap = result.bitmap.asImageBitmap(),
                                    contentDescription = "拍照缩略图",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(84.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable {
                                            openForView(result.file, "image/jpeg") { photoMessage = it }
                                        }
                                )
                            }
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(result.file.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "${result.width}×${result.height} · ${StreamTestFiles.formatBytes(result.bytes)}",
                                    fontSize = 12.sp,
                                    color = Color(0xFF546E7A)
                                )
                                Text(result.file.absolutePath, fontSize = 10.sp, color = Color(0xFF90A4AE))
                            }
                        }
                    }
                    photoMessage?.let { Text(it, fontSize = 12.sp, color = Color(0xFFD84315)) }
                }
                if (tab == StreamTestTab.VIDEO) {
                    videoResult?.let { result ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(result.file.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "时长 ${StreamTestFiles.formatDuration(result.durationMs)} · " +
                                        StreamTestFiles.formatBytes(result.bytes),
                                    fontSize = 12.sp,
                                    color = Color(0xFF546E7A)
                                )
                                Text(result.file.absolutePath, fontSize = 10.sp, color = Color(0xFF90A4AE))
                            }
                            OutlinedButton(
                                onClick = {
                                    openForView(result.file, "video/mp4") { videoMessage = it }
                                }
                            ) { Text("播放视频", fontSize = 12.sp) }
                        }
                    }
                    videoMessage?.let { Text(it, fontSize = 12.sp, color = Color(0xFFD84315)) }
                }
                if (tab == StreamTestTab.AUDIO) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Button(
                            onClick = { if (audioActive) stopAudioSync() else startAudio() },
                            shape = CircleShape,
                            modifier = Modifier.size(62.dp),
                            contentPadding = PaddingValues(0.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (audioActive) Color(0xFFE53935) else Color(0xFF00897B),
                                contentColor = Color.White
                            )
                        ) { Text(if (audioActive) "■" else "●", fontSize = 22.sp) }
                        Text(
                            if (audioActive) "停止录音" else "开始录音",
                            fontSize = 12.sp,
                            color = Color(0xFF45585B)
                        )
                    }
                    audioResult?.let { result ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(result.file.name, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                Text(
                                    "时长 ${StreamTestFiles.formatDuration(result.durationMs)} · " +
                                        StreamTestFiles.formatBytes(result.bytes),
                                    fontSize = 12.sp,
                                    color = Color(0xFF546E7A)
                                )
                                Text(result.file.absolutePath, fontSize = 10.sp, color = Color(0xFF90A4AE))
                            }
                            OutlinedButton(
                                onClick = {
                                    openForView(result.file, "audio/wav") { audioMessage = it }
                                }
                            ) { Text("播放录音", fontSize = 12.sp) }
                        }
                    }
                    audioMessage?.let { Text(it, fontSize = 12.sp, color = Color(0xFFD84315)) }
                }
                Text("测试文件目录：${rootDir.absolutePath}", fontSize = 11.sp, color = Color(0xFF78909C))
            }
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = Color.White),
            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("连接测试", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Color(0xFF263238))
                    Spacer(Modifier.weight(1f))
                    Text(if (probeInFlight) "探测中…" else "终端摘要", fontSize = 11.sp, color = Color(0xFF78909C))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf(StreamModeButton.USB, StreamModeButton.LAN, StreamModeButton.BT).forEach { mode ->
                        val selected = selectedMode == mode
                        val modifier = Modifier.weight(1f)
                        if (selected) {
                            Button(
                                onClick = { runProbe(mode) },
                                enabled = !probeInFlight,
                                modifier = modifier,
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                            ) { Text(mode.label, fontSize = 12.sp, maxLines = 1) }
                        } else {
                            OutlinedButton(
                                onClick = { runProbe(mode) },
                                enabled = !probeInFlight,
                                modifier = modifier,
                                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 6.dp)
                            ) { Text(mode.label, fontSize = 12.sp, maxLines = 1) }
                        }
                    }
                    OutlinedButton(
                        onClick = { saveLog() },
                        enabled = !savingLog,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp)
                    ) { Text(if (savingLog) "保存中…" else "保存日志", fontSize = 12.sp, maxLines = 1) }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(230.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF101418))
                        .padding(10.dp)
                ) {
                    if (terminalLines.isEmpty()) {
                        Text(
                            "点击上方或下方按钮开始探测…",
                            color = Color(0xFF6F8A7A),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp
                        )
                    } else {
                        Column(Modifier.fillMaxSize().verticalScroll(terminalScroll)) {
                            terminalLines.forEach { line ->
                                Text(
                                    line,
                                    color = Color(0xFFD0F0D0),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp
                                )
                            }
                        }
                    }
                }
                savedLogFile?.let { file ->
                    Text("日志已保存：${file.absolutePath}", fontSize = 11.sp, color = Color(0xFF45585B))
                    OutlinedButton(
                        onClick = { shareLog(file) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) { Text("分享", fontSize = 12.sp) }
                }
                savedLogMessage?.let { message ->
                    if (!message.startsWith("已保存")) {
                        Text(message, fontSize = 11.sp, color = Color(0xFFD84315))
                    }
                }
            }
        }
        }
        // 底部四模式键 + 蓝牙权限提示 + 结论条固定不随上方内容滚动
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StreamModeButton.values().forEach { mode ->
                val selected = selectedMode == mode
                val modifier = Modifier.weight(1f)
                if (selected) {
                    Button(
                        onClick = { runProbe(mode) },
                        enabled = !probeInFlight,
                        modifier = modifier,
                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp)
                    ) { Text(mode.label, fontSize = 12.sp, maxLines = 1) }
                } else {
                    OutlinedButton(
                        onClick = { runProbe(mode) },
                        enabled = !probeInFlight,
                        modifier = modifier,
                        contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp)
                    ) { Text(mode.label, fontSize = 12.sp, maxLines = 1) }
                }
            }
        }
        if (selectedMode == StreamModeButton.BT &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            !btPermissionGranted
        ) {
            TextButton(onClick = {
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            }) {
                Text("申请蓝牙权限（用于蓝牙状态探测）", fontSize = 12.sp)
            }
        }
        val verdictText = lastVerdict ?: "尚未探测"
        val verdictColor = when {
            lastVerdict == null -> Color(0xFF546E7A)
            lastVerdictOk -> Color(0xFF2E7D32)
            else -> Color(0xFFC62828)
        }
        val verdictBackground = when {
            lastVerdict == null -> Color(0xFFECEFF1)
            lastVerdictOk -> Color(0xFFE8F5E9)
            else -> Color(0xFFFFEBEE)
        }
        Text(
            text = verdictText,
            color = verdictColor,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .fillMaxWidth()
                .background(verdictBackground, RoundedCornerShape(8.dp))
                .padding(10.dp)
        )
        Spacer(Modifier.height(8.dp))
    }
}
