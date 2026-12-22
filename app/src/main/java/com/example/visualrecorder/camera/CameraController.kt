package com.example.visualrecorder.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.example.visualrecorder.video.AudioSettings
import com.example.visualrecorder.video.PrerollSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class VideoResult(
    val uri: Uri,
    val durationMs: Long,
    val sizeBytes: Long
)

class CameraController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val storageSizeProvider: (Uri) -> Long
) {

    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    private val recordingStateLock = Any()

    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var recorder: Recorder? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var previewView: PreviewView? = null
    private var activeRecording: Recording? = null
    private var activeStopSignal: CompletableDeferred<Unit>? = null
    private var boundUseCases = BoundUseCases.NONE
    /** 当前相机绑定里是否包含 Preview（不在首页时没有可用 PreviewView，会跳过预览用例）。 */
    private var previewBound = false
    private var videoTargetWidth = 0
    private var videoTargetHeight = 0
    private var resolvedImageTarget: Size? = null

    /**
     * 实时画面分析用例（由 LiveSnapshotSource 提供）。
     * 非空时，下面所有 bind 都会把它一起绑上 —— 这样「边看实时画面边录制」才成立；
     * 设备不支持并行时，绑定会失败并退回原来的组合（见 bindAllOrSamplingFallback）。
     */
    private var liveAnalysis: ImageAnalysis? = null

    /** 当前 Recorder 实际使用的分辨率，供事件索引做按档位体积估算。 */
    @Volatile
    private var resolvedRecordingSize: Size? = null

    /** 最近一次创建 Recorder 时是否发生回退；设置页会原样提示，不谎报已选档位生效。 */
    @Volatile
    var resolutionFallbackMessage: String? = null
        private set

    /** 用户在设置页选中的摄像头 ID；空串 = CameraX 默认后置主摄。不新增构造参数以免尾随 lambda 绑错。 */
    @Volatile
    var selectedCameraId: String = ""

    /** 所选摄像头不可用并回退默认后置时由 selector() 写入；正常为 null。 */
    @Volatile
    var cameraFallbackMessage: String? = null
        private set

    fun setCameraId(id: String) {
        selectedCameraId = id.trim()
    }

    /**
     * 切镜头时无条件丢弃按旧镜头算出的录制定档与用例缓存；
     * 下一次 ensureStarted() 会按新镜头重建 Recorder/ImageCapture。
     */
    fun resetForCameraChange() {
        recorder = null
        imageCapture = null
        videoCapture = null
        resolvedImageTarget = null
        resolvedRecordingSize = null
        resolutionFallbackMessage = null
        cameraFallbackMessage = null
        boundUseCases = BoundUseCases.NONE
        previewBound = false
        initialized = false
    }

    /**
     * 按 selectedCameraId 构造 CameraSelector；空 id 用默认后置主摄。
     * 所选 id 不可用（provider 非空但 hasCamera=false）时回退默认后置并写入 cameraFallbackMessage。
     */
    private fun selector(): CameraSelector {
        val id = selectedCameraId
        if (id.isBlank()) {
            cameraFallbackMessage = null
            return CameraSelector.DEFAULT_BACK_CAMERA
        }
        val p = provider
        val resolved = CameraCatalog.resolveSelector(p, id)
        val fellBack = p != null && resolved === CameraSelector.DEFAULT_BACK_CAMERA
        cameraFallbackMessage = if (fellBack) "所选摄像头不可用，已用后置主摄" else null
        return resolved
    }

    val cacheDirectory: File get() = context.cacheDir
    val recordingResolution: Size? get() = resolvedRecordingSize

    @Volatile
    private var initialized = false

    init {
        PrerollSettings.load(context)
    }

    fun attachPreviewView(view: PreviewView) {
        previewView = view
        // Compose 里 factory 回调时 view 可能还没 attach 到窗口；等 attach 后再设置 surface，
        // 并在相机已启动但当时不在首页（没带 Preview 绑定）的情况下补绑一次预览。
        view.post {
            if (previewView !== view || !view.isAttachedToWindow) return@post
            val pv = preview ?: Preview.Builder().build().also { preview = it }
            pv.setSurfaceProvider(view.surfaceProvider)
            if (initialized && !previewBound) rebindWithPreviewNow()
        }
    }

    /** 只有 PreviewView 真正挂在窗口上时才把 Preview 纳入绑定，避免切到别的页面后相机配置超时。 */
    private fun attachedPreviewOrNull(): Preview? {
        val view = previewView ?: return null
        if (!view.isAttachedToWindow) return null
        val pv = preview ?: Preview.Builder().build().also { preview = it }
        pv.setSurfaceProvider(view.surfaceProvider)
        return pv
    }

    /** 回到首页时，把之前因没有可用 PreviewView 而省掉的预览用例补绑回来。 */
    private fun rebindWithPreviewNow() {
        val p = provider ?: return
        val previewUseCase = attachedPreviewOrNull() ?: return
        val capture = imageCapture
        val video = videoCapture
        val previous = boundUseCases
        val primary = when {
            previous == BoundUseCases.ALL && capture != null && video != null ->
                useCasesWith(previewUseCase, capture, video)
            previous == BoundUseCases.RECORDING && video != null ->
                useCasesWith(previewUseCase, video = video)
            capture != null ->
                useCasesWith(previewUseCase, capture)
            video != null ->
                useCasesWith(previewUseCase, video = video)
            else -> return
        }
        runCatching {
            p.unbindAll()
            p.bindToLifecycle(lifecycleOwner, selector(), *primary)
            previewBound = true
            boundUseCases = when {
                previous == BoundUseCases.ALL && capture != null && video != null -> BoundUseCases.ALL
                previous == BoundUseCases.RECORDING && video != null -> BoundUseCases.RECORDING
                capture != null -> BoundUseCases.SAMPLING
                else -> BoundUseCases.RECORDING
            }
        }.onFailure { t ->
            Log.w(TAG, "补绑预览失败，退回采样用例", t)
            if (capture != null) {
                runCatching {
                    p.unbindAll()
                    p.bindToLifecycle(
                        lifecycleOwner,
                        selector(),
                        *useCasesWith(previewUseCase, capture)
                    )
                    boundUseCases = BoundUseCases.SAMPLING
                    previewBound = true
                }.onFailure { Log.w(TAG, "退回采样用例仍失败", it) }
            }
        }
    }

    /**
     * 设置本次录制目标。调用方必须在相机已启动时先 release()，避免改写正在绑定的用例。
     * 00 表示自动。下一次 ensureStarted() 会按新目标重建 ImageCapture/Recorder。
     */
    fun configureVideoTarget(width: Int, height: Int) {
        val valid = width > 0 && height > 0
        val nextWidth = if (valid) width else 0
        val nextHeight = if (valid) height else 0
        if (nextWidth == videoTargetWidth && nextHeight == videoTargetHeight) return

        videoTargetWidth = nextWidth
        videoTargetHeight = nextHeight
        resolvedImageTarget = null
        resolvedRecordingSize = null
        resolutionFallbackMessage = null
        imageCapture = null
        recorder = null
        videoCapture = null
        boundUseCases = BoundUseCases.NONE
        previewBound = false
    }

    suspend fun ensureStarted(): Result<Unit> = withContext(Dispatchers.Main) {
        try {
            if (provider == null) {
                provider = awaitProvider()
            }
            if (recorder == null) {
                val cameraProvider = provider ?: error("相机未初始化")
                val cameraInfo = cameraProvider.getCameraInfo(selector())
                val config = buildRecorderConfig(cameraInfo)
                resolvedImageTarget = config.imageTargetSize
                resolvedRecordingSize = config.recordingSize
                resolutionFallbackMessage = config.fallbackMessage
                val rec = Recorder.Builder()
                    .setQualitySelector(config.selector)
                    .build()
                recorder = rec
                videoCapture = VideoCapture.withOutput(rec)
            }
            if (imageCapture == null) {
                imageCapture = buildImageCapture()
            }
            // 开启前置缓冲时尽量把 Preview + ImageCapture + VideoCapture 同时绑上；
            // 关闭时只绑采样用例，完整恢复 v2 的轻量前台路径。
            if (PrerollSettings.isEnabled()) {
                // 个别设备不支持三路并行时自动退回 Preview + ImageCapture，至少保证原有采样可用。
                bindAllOrSamplingFallback()
            } else {
                ensureSamplingBinding()
            }
            initialized = true
            Result.success(Unit)
        } catch (t: Throwable) {
            Log.e(TAG, "相机初始化失败", t)
            initialized = false
            provider = null
            boundUseCases = BoundUseCases.NONE
            previewBound = false
            Result.failure(t)
        }
    }

    @Suppress("DEPRECATION")
    private fun buildImageCapture(): ImageCapture {
        val builder = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
        resolvedImageTarget?.let { target -> builder.setTargetResolution(target) }
        return builder.build()
    }

    /**
     * CameraX 1.4.1 的稳定 API 没有 QualitySelector.fromSize(Size)。
     * 这里用 QualitySelector 公开的实际 QualitySize 映射精确匹配用户档位；
     * 匹配不到时按计划回退 FHDHDSD，并把真实回退结果交给界面提示。
     */
    @Suppress("DEPRECATION")
    private fun buildRecorderConfig(cameraInfo: CameraInfo): RecorderConfig {
        val requestedWidth = videoTargetWidth
        val requestedHeight = videoTargetHeight
        if (requestedWidth <= 0 || requestedHeight <= 0) {
            val supported = runCatching {
                QualitySelector.getSupportedQualities(cameraInfo)
            }.getOrDefault(emptyList())
            val automaticQuality = AUTO_QUALITY_ORDER.firstOrNull { it in supported }
            val automaticSize = automaticQuality?.let { quality ->
                runCatching { QualitySelector.getResolution(cameraInfo, quality) }.getOrNull()
            }
            return RecorderConfig(
                selector = QualitySelector.from(
                    Quality.SD,
                    FallbackStrategy.higherQualityOrLowerThan(Quality.SD)
                ),
                imageTargetSize = null,
                recordingSize = automaticSize,
                fallbackMessage = null
            )
        }

        val requested = Size(requestedWidth, requestedHeight)
        val supported = runCatching {
            QualitySelector.getSupportedQualities(cameraInfo)
        }.getOrDefault(emptyList())
        val exactQuality = QUALITY_CANDIDATES.firstOrNull { quality ->
            quality in supported && runCatching {
                QualitySelector.getResolution(cameraInfo, quality) == requested
            }.getOrDefault(false)
        }
        if (exactQuality != null) {
            return RecorderConfig(
                selector = QualitySelector.from(exactQuality),
                imageTargetSize = requested,
                recordingSize = requested,
                fallbackMessage = null
            )
        }

        val fallbackQuality = FALLBACK_QUALITIES.firstOrNull { it in supported }
        val fallbackSize = fallbackQuality?.let { quality ->
            runCatching { QualitySelector.getResolution(cameraInfo, quality) }.getOrNull()
        }
        return RecorderConfig(
            selector = QualitySelector.fromOrderedList(
                FALLBACK_QUALITIES,
                FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
            ),
            imageTargetSize = fallbackSize,
            recordingSize = fallbackSize,
            fallbackMessage = "该分辨率不可用，已回退"
        )
    }

    private suspend fun awaitProvider(): ProcessCameraProvider = suspendCancellableCoroutine { cont ->
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                cont.resume(future.get())
            } catch (t: Throwable) {
                cont.resumeWithException(t)
            }
        }, mainExecutor)
    }

    private suspend fun bindAllOrSamplingFallback(): Boolean = withContext(Dispatchers.Main) {
        val p = provider ?: error("相机未初始化")
        val previewUseCase = attachedPreviewOrNull()
        val capture = imageCapture ?: error("ImageCapture 未创建")
        val video = videoCapture ?: error("VideoCapture 未创建")
        val withAnalysis = liveAnalysis != null
        p.unbindAll()
        try {
            p.bindToLifecycle(
                lifecycleOwner,
                selector(),
                *useCasesWith(previewUseCase, capture, video)
            )
            boundUseCases = BoundUseCases.ALL
            previewBound = previewUseCase != null
            true
        } catch (t: Throwable) {
            Log.w(TAG, "三路用例并行绑定失败，退回采样用例", t)
            p.unbindAll()
            boundUseCases = BoundUseCases.NONE
            if (withAnalysis) {
                // 分析用例就是"边看边录"的那一路，单独退它一次再绑，别连累采样与录制
                Log.w(TAG, "带实时分析用例绑定失败，先退回不带分析用例的组合")
                liveAnalysis = null
            }
            p.bindToLifecycle(
                lifecycleOwner,
                selector(),
                *useCasesWith(previewUseCase, capture)
            )
            boundUseCases = BoundUseCases.SAMPLING
            previewBound = previewUseCase != null
            false
        }
    }

    /** 按当前配置收集要绑的用例；分析用例排最后，方便出问题时优先放弃它。 */
    private fun useCasesWith(
        previewUseCase: Preview?,
        capture: ImageCapture? = null,
        video: VideoCapture<Recorder>? = null
    ): Array<UseCase> {
        val list = ArrayList<UseCase>(4)
        previewUseCase?.let { list.add(it) }
        capture?.let { list.add(it) }
        video?.let { list.add(it) }
        liveAnalysis?.let { list.add(it) }
        return list.toTypedArray()
    }

    /**
     * 绑定实时画面分析用例（与现有用例并行）。
     * 相机还没起来时只是记下来，等 ensureStarted() 一起绑。
     */
    suspend fun attachLiveAnalysis(analysis: ImageAnalysis): Result<Unit> = withContext(Dispatchers.Main) {
        liveAnalysis = analysis
        if (!initialized) return@withContext ensureStarted()
        try {
            val p = provider ?: error("相机未初始化")
            p.unbindAll()
            boundUseCases = BoundUseCases.NONE
            if (PrerollSettings.isEnabled()) bindAllOrSamplingFallback() else ensureSamplingBinding()
            Result.success(Unit)
        } catch (t: Throwable) {
            Log.e(TAG, "绑定实时分析用例失败", t)
            Result.failure(t)
        }
    }

    /** 实时画面关闭时调用：之后重新绑定不再带分析用例。 */
    fun detachLiveAnalysis() {
        liveAnalysis = null
    }

    private suspend fun ensureSamplingBinding() = withContext(Dispatchers.Main) {
        if (boundUseCases == BoundUseCases.SAMPLING || boundUseCases == BoundUseCases.ALL) return@withContext
        val p = provider ?: error("相机未初始化")
        val previewUseCase = attachedPreviewOrNull()
        val capture = imageCapture ?: error("ImageCapture 未创建")
        p.unbindAll()
        p.bindToLifecycle(lifecycleOwner, selector(), *useCasesWith(previewUseCase, capture))
        boundUseCases = BoundUseCases.SAMPLING
        previewBound = previewUseCase != null
    }

    private suspend fun ensureRecordingBinding(): Boolean = withContext(Dispatchers.Main) {
        if (boundUseCases == BoundUseCases.ALL || boundUseCases == BoundUseCases.RECORDING) {
            return@withContext true
        }
        val p = provider ?: error("相机未初始化")
        val previewUseCase = attachedPreviewOrNull()
        val video = videoCapture ?: error("VideoCapture 未创建")
        p.unbindAll()
        p.bindToLifecycle(lifecycleOwner, selector(), *useCasesWith(previewUseCase, video = video))
        boundUseCases = BoundUseCases.RECORDING
        previewBound = previewUseCase != null
        true
    }

    private suspend fun ensurePrerollBinding(): Boolean = withContext(Dispatchers.Main) {
        if (boundUseCases == BoundUseCases.ALL) return@withContext true
        try {
            bindAllOrSamplingFallback()
        } catch (t: Throwable) {
            Log.w(TAG, "预录所需的相机用例绑定失败", t)
            false
        }
    }

    suspend fun captureBitmap(): Bitmap? = withContext(Dispatchers.Main) {
        val capture = imageCapture
        if (capture == null || provider == null) return@withContext null
        try {
            ensureSamplingBinding()
        } catch (t: Throwable) {
            Log.w(TAG, "采样前绑定用例失败", t)
            return@withContext null
        }
        try {
            suspendCancellableCoroutine { cont ->
                capture.takePicture(mainExecutor, object : ImageCapture.OnImageCapturedCallback() {
                    override fun onCaptureSuccess(image: ImageProxy) {
                        var bitmap: Bitmap? = null
                        try {
                            val buffer = image.planes[0].buffer
                            val bytes = ByteArray(buffer.remaining())
                            buffer.get(bytes)
                            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            val rotation = image.imageInfo.rotationDegrees
                            bitmap = if (decoded != null && rotation != 0) {
                                Bitmap.createBitmap(
                                    decoded, 0, 0, decoded.width, decoded.height,
                                    Matrix().apply { postRotate(rotation.toFloat()) }, true
                                ).also { if (it !== decoded) decoded.recycle() }
                            } else {
                                decoded
                            }
                        } catch (t: Throwable) {
                            Log.w(TAG, "解码采样帧失败", t)
                        } finally {
                            image.close()
                        }
                        if (cont.isActive) cont.resume(bitmap)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        Log.w(TAG, "拍照失败", exception)
                        if (cont.isActive) cont.resume(null)
                    }
                })
            }
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            Log.w(TAG, "发起拍照失败", t)
            null
        }
    }

    /** v2 路径：关闭前置缓冲时直接录到 MediaStore。 */
    suspend fun recordVideo(durationMs: Long, baseName: String, values: ContentValues): Result<VideoResult> =
        withContext(Dispatchers.Main) {
            var outcome: Result<VideoResult>
            try {
                val rec = recorder ?: error("录像器未创建")
                ensureRecordingBinding()

                val options = MediaStoreOutputOptions.Builder(
                    context.contentResolver,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                ).setContentValues(values).build()

                val finalized = CompletableDeferred<VideoRecordEvent.Finalize>()
                val stopSignal = CompletableDeferred<Unit>()
                // 不录音：CameraX 默认就不采集音频。
                // 录音：设置里开启且已授权时，把现场声音一起录进视频
                val withAudio = AudioSettings.isEnabled() &&
                    ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
                val prepared = rec.prepareRecording(context, options)
                    .let { if (withAudio) it.withAudioEnabled() else it }
                val recording = prepared
                    .start(mainExecutor) { event ->
                        if (event is VideoRecordEvent.Finalize) {
                            finalized.complete(event)
                        }
                    }
                synchronized(recordingStateLock) {
                    activeRecording = recording
                    activeStopSignal = stopSignal
                }
                withTimeoutOrNull(durationMs) { stopSignal.await() }
                stopOwnedRecording(recording, stopSignal)

                val event = withTimeoutOrNull(STOP_TIMEOUT_MS) { finalized.await() }
                outcome = if (event == null) {
                    Result.failure(IllegalStateException("录像结束超时，未收到完成回调"))
                } else if (event.hasError()) {
                    Result.failure(IllegalStateException("录像失败（错误码 ${event.error}）"))
                } else {
                    val uri = event.outputResults.outputUri
                    val recordedMs = event.recordingStats.recordedDurationNanos / 1_000_000L
                    Result.success(VideoResult(uri, recordedMs, storageSizeProvider(uri)))
                }
            } catch (t: Throwable) {
                Log.e(TAG, "录像异常", t)
                requestStopActiveRecording()
                outcome = Result.failure(t)
            } finally {
                runCatching { bindAllOrSamplingFallback() }
            }
            outcome
        }

    /**
     * 按段录到私有临时文件。预录传 requireImageCapture=true，让录像与定时拍照并行；
     * 事发后正片传 false，可在不支持三路并行的设备上单独绑定录像用例。
     */
    suspend fun recordSegmentToFile(
        targetFile: File,
        durationMs: Long,
        requireImageCapture: Boolean = true
    ): Result<VideoResult> = withContext(Dispatchers.Main) {
        var finalized: CompletableDeferred<VideoRecordEvent.Finalize>? = null
        var recording: Recording? = null
        var stopSignal: CompletableDeferred<Unit>? = null
        try {
            val rec = recorder ?: error("录像器未创建")
            if (requireImageCapture) {
                if (!ensurePrerollBinding()) {
                    return@withContext Result.failure(
                        IllegalStateException("该设备不支持边预录边采样，本次未包含前置画面")
                    )
                }
            } else {
                ensureRecordingBinding()
            }
            if (synchronized(recordingStateLock) { activeRecording != null }) {
                return@withContext Result.failure(IllegalStateException("已有录像正在进行"))
            }

            targetFile.parentFile?.mkdirs()
            if (targetFile.exists() && !targetFile.delete()) {
                return@withContext Result.failure(IllegalStateException("无法覆盖旧的视频分段"))
            }

            val options = FileOutputOptions.Builder(targetFile).build()
            finalized = CompletableDeferred()
            stopSignal = CompletableDeferred()
            // 分段录制同样按设置决定是否录音
            val segmentWithAudio = AudioSettings.isEnabled() &&
                ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val newRecording = rec.prepareRecording(context, options)
                .let { if (segmentWithAudio) it.withAudioEnabled() else it }
                .start(mainExecutor) { event ->
                    if (event is VideoRecordEvent.Finalize) {
                        finalized?.complete(event)
                    }
                }
            recording = newRecording
            synchronized(recordingStateLock) {
                activeRecording = newRecording
                activeStopSignal = stopSignal
            }

            withTimeoutOrNull(durationMs) { stopSignal.await() }
            stopOwnedRecording(newRecording, stopSignal)

            val event = withTimeoutOrNull(STOP_TIMEOUT_MS) { finalized.await() }
                ?: return@withContext Result.failure(IllegalStateException("分段录像结束超时"))
            if (event.hasError()) {
                targetFile.delete()
                return@withContext Result.failure(
                    IllegalStateException("分段录像失败（错误码 ${event.error}）")
                )
            }
            if (!targetFile.isFile || targetFile.length() <= 0L) {
                targetFile.delete()
                return@withContext Result.failure(IllegalStateException("分段录像生成了空文件"))
            }
            val recordedMs = event.recordingStats.recordedDurationNanos / 1_000_000L
                .coerceAtLeast(1L)
            Result.success(VideoResult(Uri.fromFile(targetFile), recordedMs, targetFile.length()))
        } catch (cancelled: CancellationException) {
            requestStopActiveRecording()
            withContext(NonCancellable) {
                val pending = finalized
                if (pending != null) withTimeoutOrNull(STOP_TIMEOUT_MS) { pending.await() }
            }
            runCatching { targetFile.delete() }
            throw cancelled
        } catch (t: Throwable) {
            Log.e(TAG, "分段录像异常", t)
            requestStopActiveRecording()
            runCatching { targetFile.delete() }
            Result.failure(t)
        } finally {
            recording?.let { owned ->
                synchronized(recordingStateLock) {
                    if (activeRecording === owned) {
                        activeRecording = null
                        activeStopSignal = null
                    }
                }
            }
        }
    }

    /** 预录/事件流程主动结束当前段时调用；Finalize 仍由录像协程等待。 */
    fun stopActiveRecording() {
        val recording = synchronized(recordingStateLock) {
            val current = activeRecording
            activeRecording = null
            activeStopSignal?.complete(Unit)
            activeStopSignal = null
            current
        }
        runCatching { recording?.stop() }
    }

    fun release() {
        requestStopActiveRecording()
        runCatching { provider?.unbindAll() }
        boundUseCases = BoundUseCases.NONE
        previewBound = false
        initialized = false
    }

    fun isInitialized(): Boolean = initialized

    private fun stopOwnedRecording(recording: Recording, stopSignal: CompletableDeferred<Unit>) {
        val shouldStop = synchronized(recordingStateLock) {
            val owned = activeRecording === recording
            if (owned) {
                activeRecording = null
                activeStopSignal = null
            }
            owned
        }
        stopSignal.complete(Unit)
        if (shouldStop) runCatching { recording.stop() }
    }

    private fun requestStopActiveRecording() {
        stopActiveRecording()
    }

    private data class RecorderConfig(
        val selector: QualitySelector,
        val imageTargetSize: Size?,
        val recordingSize: Size?,
        val fallbackMessage: String?
    )

    private enum class BoundUseCases { NONE, SAMPLING, RECORDING, ALL }

    private companion object {
        const val TAG = "CameraController"
        const val STOP_TIMEOUT_MS = 15_000L
        val QUALITY_CANDIDATES = listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
        val FALLBACK_QUALITIES = listOf(Quality.FHD, Quality.HD, Quality.SD)
        val AUTO_QUALITY_ORDER = listOf(Quality.SD, Quality.HD, Quality.FHD, Quality.UHD)
    }
}
