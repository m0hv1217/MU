package com.example.visualrecorder.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 用 CameraX ImageAnalysis 持续取最新画面，并压成 JPEG 供共享页读取。
 *
 * 相机是独占资源：调用方必须先停止采样/录像并释放 CameraController 的用例，
 * 再调用 [start]；关闭直播时必须调用 [stop]，之后才能重新开始采样。
 */
class LiveSnapshotSource {

    private val latestFrame = AtomicReference<ByteArray?>(null)

    @Volatile
    private var latestFrameAtMs: Long = 0L

    @Volatile
    private var provider: ProcessCameraProvider? = null

    @Volatile
    private var analysis: ImageAnalysis? = null

    @Volatile
    private var analyzerExecutor: ExecutorService? = null

    @Volatile
    private var running: Boolean = false

    /** 非空表示这一路分析用例搭在 CameraController 的相机上（可边看边录），解绑要交给它。 */
    @Volatile
    private var boundCamera: CameraController? = null

    private val ownsGlobalSlot = AtomicBoolean(false)

    // ---- 每帧复用的缓冲（原来每帧都新分配一份 NV21 + OutputStream）----
    private var nv21Buffer: ByteArray = ByteArray(0)
    private val jpegBuffer = ByteArrayOutputStream(96 * 1024)

    // ---- 帧率与耗时统计（每 5 秒一条日志，用来判断瓶颈在转换还是编码）----
    private var fpsWindowStartMs = SystemClock.elapsedRealtime()
    private var framesInWindow = 0
    private var sumNv21Ms = 0L
    private var sumJpegMs = 0L
    private var lastConvertMs = 0L

    /** 快路径整条不适用时只提醒一次。 */
    private val fastPathWarned = AtomicBoolean(false)

    /** 快路径有行不满、用中性色补齐时提醒一次（能看出真机缓冲区的真实形状）。 */
    private val padWarned = AtomicBoolean(false)

    fun latestJpeg(): ByteArray? = latestFrame.get()

    fun latestFrameTimestampMs(): Long = latestFrameAtMs

    fun isRunning(): Boolean = running

    private fun logPaddedOnce(plane: String, rows: Int, need: Int, rowStride: Int, limit: Int) {
        if (padWarned.compareAndSet(false, true)) {
            Log.i(
                TAG,
                "NV21 快路径已启用（$plane 平面有 $rows 行不满：每行需 $need 字节，rowStride=$rowStride，" +
                    "buffer.limit=$limit，缺的已用中性色补齐）"
            )
        }
    }

    /**
     * 绑定所选摄像头（默认后置）的 ImageAnalysis，只保留最新一帧。
     * 同一进程内同一时刻只允许一个 LiveSnapshotSource 占用相机。
     */
    suspend fun start(
        context: Context,
        lifecycleOwner: LifecycleOwner,
        camera: CameraController? = null,
        cameraId: String = ""
    ) {
        check(ownsGlobalSlot.compareAndSet(false, true)) { "监控直播已经在运行" }
        try {
            withContext(Dispatchers.Main.immediate) {
                check(!running) { "监控直播已经在运行" }
                val cameraProvider = awaitCameraProvider(context)
                if (!ownsGlobalSlot.get()) {
                    throw CancellationException("监控直播已取消")
                }
                val executor = Executors.newSingleThreadExecutor { runnable ->
                    Thread(runnable, "VisualRecorder-Live-Analysis").apply { isDaemon = true }
                }
                val imageAnalysis = ImageAnalysis.Builder()
                    // CameraX 1.4 起 setTargetResolution 会被忽略，必须用 ResolutionSelector，
                    // 否则拿到的是传感器默认方形尺寸（实测 1088×1088），又大又费流量。
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(TARGET_WIDTH, TARGET_HEIGHT),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()
                    )
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                val analyzer = object : ImageAnalysis.Analyzer {
                    private var lastAcceptedElapsedMs = 0L

                    override fun analyze(image: ImageProxy) {
                        try {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastAcceptedElapsedMs < MIN_FRAME_INTERVAL_MS) return
                            val conversionStart = SystemClock.elapsedRealtime()
                            val jpeg = image.toJpegOrNull(JPEG_QUALITY) ?: return
                            val doneAt = SystemClock.elapsedRealtime()
                            lastAcceptedElapsedMs = now
                            latestFrame.set(jpeg)
                            latestFrameAtMs = System.currentTimeMillis()

                            // 统计：每 5 秒报一次真实帧率与两段耗时，方便判断瓶颈
                            framesInWindow++
                            sumNv21Ms += lastConvertMs
                            sumJpegMs += (doneAt - conversionStart) - lastConvertMs
                            val window = doneAt - fpsWindowStartMs
                            if (window >= 5_000) {
                                val fps = framesInWindow * 1000f / window
                                val avgConvert = sumNv21Ms.toFloat() / framesInWindow
                                val avgEncode = sumJpegMs.toFloat() / framesInWindow
                                Log.i(
                                    TAG,
                                    String.format(
                                        java.util.Locale.US,
                                        "实时画面 %.1f fps · 每帧 NV21 %.1fms + JPEG %.1fms",
                                        fps, avgConvert, avgEncode
                                    )
                                )
                                framesInWindow = 0
                                sumNv21Ms = 0
                                sumJpegMs = 0
                                fpsWindowStartMs = doneAt
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "实时画面分析失败", t)
                        } finally {
                            image.close()
                        }
                    }
                }

                latestFrame.set(null)
                latestFrameAtMs = 0L
                imageAnalysis.setAnalyzer(executor, analyzer)
                try {
                    if (camera != null) {
                        // 交给 CameraController 与 Preview/ImageCapture/VideoCapture 一起并行绑定：
                        // 这样「边看实时画面边连续录制」才成立；它内部失败会退回不带分析的组合。
                        val result = camera.attachLiveAnalysis(imageAnalysis)
                        val failure = result.exceptionOrNull()
                        if (failure != null) throw failure
                        boundCamera = camera
                    } else {
                        // CameraController 在前面已经 release；这里再兜底解绑一次，保证只绑实时分析用例。
                        cameraProvider.unbindAll()
                        cameraProvider.bindToLifecycle(
                            lifecycleOwner,
                            CameraCatalog.resolveSelector(cameraProvider, cameraId),
                            imageAnalysis
                        )
                    }
                } catch (t: Throwable) {
                    runCatching { imageAnalysis.clearAnalyzer() }
                    runCatching { cameraProvider.unbind(imageAnalysis) }
                    executor.shutdownNow()
                    latestFrame.set(null)
                    throw t
                }

                if (!ownsGlobalSlot.get()) {
                    runCatching { cameraProvider.unbind(imageAnalysis) }
                    throw CancellationException("监控直播已取消")
                }
                provider = cameraProvider
                analysis = imageAnalysis
                analyzerExecutor = executor
                running = true
            }
        } catch (t: Throwable) {
            releaseResources()
            ownsGlobalSlot.set(false)
            throw t
        }
    }

    /** 解绑实时分析并清空最新帧；重复调用安全。 */
    fun stop() {
        releaseResources()
        ownsGlobalSlot.set(false)
    }

    private fun releaseResources() {
        running = false
        latestFrame.set(null)
        latestFrameAtMs = 0L
        val currentAnalysis = analysis
        analysis = null
        val currentProvider = provider
        provider = null
        val currentExecutor = analyzerExecutor
        analyzerExecutor = null
        val currentBoundCamera = boundCamera
        boundCamera = null

        currentAnalysis?.let { useCase ->
            runCatching { useCase.clearAnalyzer() }
            if (currentBoundCamera != null) {
                // 用例是和 CameraController 一起绑的，交给它下次重新绑定时自然摘掉
                runCatching { currentBoundCamera.detachLiveAnalysis() }
            } else {
                runCatching { currentProvider?.unbind(useCase) }
            }
        }
        currentExecutor?.shutdownNow()
    }

    private suspend fun awaitCameraProvider(context: Context): ProcessCameraProvider =
        suspendCancellableCoroutine { continuation ->
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener(
                {
                    runCatching { future.get() }
                        .onSuccess { provider -> if (continuation.isActive) continuation.resume(provider) }
                        .onFailure { error -> if (continuation.isActive) continuation.resumeWithException(error) }
                },
                ContextCompat.getMainExecutor(context)
            )
        }

    private fun ImageProxy.toJpegOrNull(quality: Int): ByteArray? {
        if (format != ImageFormat.YUV_420_888 || width <= 0 || height <= 0) return null
        val convertStart = SystemClock.elapsedRealtime()
        val nv21 = toNv21() ?: return null
        lastConvertMs = SystemClock.elapsedRealtime() - convertStart
        val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        // 复用输出流，避免每帧新分配
        jpegBuffer.reset()
        return if (yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, jpegBuffer)) {
            jpegBuffer.toByteArray()
        } else {
            null
        }
    }

    /**
     * 转成 NV21。
     *
     * 先走快路径（整行批量拷贝）；**快路径只要判定排布不规整，就退回原来的逐像素实现**——
     * 宁可慢一点，也绝不丢帧。（曾把"数据不完整"当失败直接丢帧，导致真机实时画面 100% 空。）
     */
    private fun ImageProxy.toNv21(): ByteArray? {
        val fast = tryFastNv21()
        if (fast != null) return fast
        if (fastPathWarned.compareAndSet(false, true)) {
            val planes = planes
            Log.i(
                TAG,
                "NV21 快路径不适用，改用逐像素兜底（Y rowStride=${planes.getOrNull(0)?.rowStride}" +
                    " pixelStride=${planes.getOrNull(0)?.pixelStride}，" +
                    "U rowStride=${planes.getOrNull(1)?.rowStride} pixelStride=${planes.getOrNull(1)?.pixelStride}）"
            )
        }
        return slowNv21()
    }

    /**
     * 快路径：整行批量拷贝。真机上 Y 平面 pixelStride=1、色度为半平面 pixelStride=2。
     * 关键细节：三星等设备的 U 切片 limit 常比"整行字节数"少 1（V 的最后一个字节留在同一块内存里），
     * 差的那点用中性色补齐即可——千万不要因此丢帧。
     */
    private fun ImageProxy.tryFastNv21(): ByteArray? = runCatching {
        val planes = planes
        if (planes.size < 3) return@runCatching null
        val imageWidth = width
        val imageHeight = height
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val ySize = imageWidth * imageHeight
        val chromaWidth = (imageWidth + 1) / 2
        val chromaHeight = (imageHeight + 1) / 2
        val total = ySize + chromaWidth * chromaHeight * 2

        if (nv21Buffer.size != total) nv21Buffer = ByteArray(total)
        val output = nv21Buffer
        val yBuffer = yPlane.buffer

        // ---- Y 平面 ----
        if (yPlane.pixelStride == 1) {
            var written = 0
            var padded = 0
            for (row in 0 until imageHeight) {
                val rowStart = row * yPlane.rowStride
                val avail = minOf(imageWidth, yBuffer.limit() - rowStart)
                if (avail <= 0) return@runCatching null
                yBuffer.position(rowStart)
                yBuffer.get(output, written, avail)
                if (avail < imageWidth) {
                    java.util.Arrays.fill(output, written + avail, written + imageWidth, 16.toByte())
                    padded++
                }
                written += imageWidth
            }
            if (padded > 0) logPaddedOnce("Y", padded, imageWidth, yPlane.rowStride, yBuffer.limit())
        } else {
            var written = 0
            for (row in 0 until imageHeight) {
                val rowStart = row * yPlane.rowStride
                for (column in 0 until imageWidth) {
                    val index = rowStart + column * yPlane.pixelStride
                    if (index >= yBuffer.limit()) return@runCatching null
                    output[written++] = yBuffer.get(index)
                }
            }
        }

        // ---- 色度平面 → NV21 的 VU 交错 ----
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val rowBytes = chromaWidth * 2
        if (uPlane.pixelStride == 2 && vPlane.pixelStride == 2) {
            val tmp = ByteArray(rowBytes)
            var written = ySize
            var padded = 0
            for (row in 0 until chromaHeight) {
                val uPos = row * uPlane.rowStride
                val avail = minOf(rowBytes, uBuffer.limit() - uPos)
                if (avail <= 0) return@runCatching null
                uBuffer.position(uPos)
                uBuffer.get(tmp, 0, avail)
                if (avail < rowBytes) {
                    java.util.Arrays.fill(tmp, avail, rowBytes, 128.toByte())
                    padded++
                }
                var i = 0
                while (i < rowBytes) {
                    output[written++] = tmp[i + 1]             // V
                    output[written++] = tmp[i]                 // U
                    i += 2
                }
            }
            if (padded > 0) logPaddedOnce("UV", padded, rowBytes, uPlane.rowStride, uBuffer.limit())
            if (written != total) return@runCatching null
        } else {
            var written = ySize
            for (row in 0 until chromaHeight) {
                val uRowStart = row * uPlane.rowStride
                val vRowStart = row * vPlane.rowStride
                for (column in 0 until chromaWidth) {
                    val uIndex = uRowStart + column * uPlane.pixelStride
                    val vIndex = vRowStart + column * vPlane.pixelStride
                    if (uIndex >= uBuffer.limit() || vIndex >= vBuffer.limit()) return@runCatching null
                    output[written++] = vBuffer.get(vIndex)
                    output[written++] = uBuffer.get(uIndex)
                }
            }
        }
        output
    }.getOrNull()

    /** 兜底：原来的逐像素实现（慢但稳，任何排布都能出画面）。 */
    private fun ImageProxy.slowNv21(): ByteArray? = runCatching {
        val planes = planes
        if (planes.size < 3) return@runCatching null
        val imageWidth = width
        val imageHeight = height
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val ySize = imageWidth * imageHeight
        val chromaWidth = (imageWidth + 1) / 2
        val chromaHeight = (imageHeight + 1) / 2
        val total = ySize + chromaWidth * chromaHeight * 2
        val output = ByteArray(total)
        val yBuffer = yPlane.buffer
        var written = 0

        for (row in 0 until imageHeight) {
            val rowStart = row * yPlane.rowStride
            for (column in 0 until imageWidth) {
                output[written++] = yBuffer.get(rowStart + column * yPlane.pixelStride)
            }
        }

        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        for (row in 0 until chromaHeight) {
            val uRowStart = row * uPlane.rowStride
            val vRowStart = row * vPlane.rowStride
            for (column in 0 until chromaWidth) {
                val uIndex = uRowStart + column * uPlane.pixelStride
                val vIndex = vRowStart + column * vPlane.pixelStride
                output[written++] = vBuffer.get(vIndex)
                output[written++] = uBuffer.get(uIndex)
            }
        }
        output
    }.getOrNull()

    private companion object {
        const val TAG = "LiveSnapshotSource"
        const val TARGET_WIDTH = 640
        const val TARGET_HEIGHT = 480
        const val MIN_FRAME_INTERVAL_MS = 30L
        const val JPEG_QUALITY = 50
    }
}
