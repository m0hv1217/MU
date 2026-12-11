package com.example.visualrecorder.video

import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * 纯 MediaCodec + ByteBuffer 的 H.264 转码器。
 *
 * 流程：MediaExtractor 读视频轨 -> MediaCodec 解码为 YUV420 -> CPU 最近邻缩放 ->
 * MediaCodec 编码 H.264 -> MediaMuxer 写入 MP4。全程不依赖 OpenGL，不引第三方库。
 *
 * 只做缩小：目标宽高必须不大于源画面宽高，且像素数必须更少；任何无法识别的
 * 解码/编码颜色格式都会直接失败，宁可保留原片也不产出绿屏/花屏文件。
 */
object VideoTranscoder {

    private const val TAG = "VideoTranscoder"
    private const val MIME_H264 = "video/avc"
    private const val TIMEOUT_US = 10_000L
    private const val MAX_TRANSCODE_MS = 15 * 60 * 1000L

    /**
     * 把 source 转成 widthheight 的新文件，返回成品或 false（失败）。
     * 必须在后台线程调用；本方法内部也会切到 Dispatchers.IO。
     */
    suspend fun transcode(
        context: Context,
        sourceUri: Uri,
        targetWidth: Int,
        targetHeight: Int,
        outputFile: File,
        onProgress: ((Float) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        if (targetWidth < 2 || targetHeight < 2) return@withContext false
        if (targetWidth % 2 != 0 || targetHeight % 2 != 0) {
            Log.w(TAG, "目标尺寸必须为偶数：${targetWidth}x$targetHeight")
            return@withContext false
        }

        outputFile.parentFile?.mkdirs()
        if (outputFile.exists() && !outputFile.delete()) {
            Log.w(TAG, "无法删除旧的转码临时文件：${outputFile.absolutePath}")
            return@withContext false
        }

        var extractor: MediaExtractor? = null
        var sourceFd: ParcelFileDescriptor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var success = false

        try {
            extractor = MediaExtractor()
            // 兼容本地文件（cache 里的合并件）：contentResolver 打不开 file:// 时改用路径直读
            val localPath = if (sourceUri.scheme == "file") sourceUri.path else null
            if (localPath != null) {
                extractor.setDataSource(localPath)
            } else {
                sourceFd = context.contentResolver.openFileDescriptor(sourceUri, "r")
                    ?: return@withContext false
                extractor.setDataSource(sourceFd.fileDescriptor)
            }

            val videoTrack = selectVideoTrack(extractor) ?: return@withContext false
            extractor.selectTrack(videoTrack)
            val sourceFormat = extractor.getTrackFormat(videoTrack)
            val mime = sourceFormat.getString(MediaFormat.KEY_MIME) ?: return@withContext false
            if (!mime.startsWith("video/")) return@withContext false

            val sourceWidth = sourceFormat.optInt(MediaFormat.KEY_WIDTH, 0)
            val sourceHeight = sourceFormat.optInt(MediaFormat.KEY_HEIGHT, 0)
            if (!isValidDownscale(sourceWidth, sourceHeight, targetWidth, targetHeight)) {
                Log.w(
                    TAG,
                    "拒绝转码：目标 ${targetWidth}x$targetHeight 不小于源 ${sourceWidth}x$sourceHeight"
                )
                return@withContext false
            }

            val durationUs = sourceFormat.optLong(MediaFormat.KEY_DURATION, 0L)
            val frameRate = sourceFormat.frameRateOr(30).coerceIn(1, 120)
            val frameIntervalUs = (1_000_000L / frameRate).coerceAtLeast(1L)

            decoder = createDecoder(mime, sourceFormat) ?: return@withContext false
            decoder.start()

            encoder = MediaCodec.createEncoderByType(MIME_H264)
            val encoderColor = chooseEncoderColor(encoder) ?: run {
                Log.w(TAG, "编码器没有可用的 YUV420 输入颜色格式")
                return@withContext false
            }

            val bitRate = (targetWidth.toLong() * targetHeight * frameRate * 0.12)
                .toInt()
                .coerceIn(300_000, 8_000_000)
            val encoderFormat = MediaFormat.createVideoFormat(
                MIME_H264,
                targetWidth,
                targetHeight
            ).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, encoderColor.format)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder.configure(encoderFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val loopOk = runEncodeLoop(
                extractor = extractor,
                decoder = decoder,
                encoder = encoder,
                muxer = muxer,
                encoderColor = encoderColor,
                targetWidth = targetWidth,
                targetHeight = targetHeight,
                durationUs = durationUs,
                frameIntervalUs = frameIntervalUs,
                onProgress = onProgress
            )
            if (!loopOk) return@withContext false
            if (!outputFile.isFile || outputFile.length() <= 0L) {
                Log.w(TAG, "转码输出为空文件")
                return@withContext false
            }
            success = true
            true
        } catch (t: Throwable) {
            Log.w(TAG, "转码失败", t)
            false
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { extractor?.release() }
            runCatching { sourceFd?.close() }
            if (!success) runCatching { outputFile.delete() }
        }
    }

    /** 转码主循环：喂解码器 -> 取 YUV -> 缩放 -> 喂编码器 -> 写 muxer。 */
    private fun runEncodeLoop(
        extractor: MediaExtractor,
        decoder: MediaCodec,
        encoder: MediaCodec,
        muxer: MediaMuxer,
        encoderColor: EncoderColor,
        targetWidth: Int,
        targetHeight: Int,
        durationUs: Long,
        frameIntervalUs: Long,
        onProgress: ((Float) -> Unit)?
    ): Boolean {
        val decoderInfo = MediaCodec.BufferInfo()
        val encoderInfo = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + MAX_TRANSCODE_MS
        var extractorDone = false
        var decoderDone = false
        var encoderInputDone = false
        var encoderOutputDone = false
        var muxerStarted = false
        var trackIndex = -1
        var lastPtsUs = -1L
        var framesDecoded = 0L
        var lastReportedPercent = -1
        val estimatedFrames = if (durationUs > 0L) {
            (durationUs / frameIntervalUs).coerceAtLeast(1L)
        } else {
            0L
        }

        fun ensureTimeLeft(): Boolean {
            if (SystemClock.elapsedRealtime() > deadline) {
                Log.w(TAG, "转码超时")
                return false
            }
            return true
        }

        fun drainEncoder(): Boolean {
            while (true) {
                val outIndex = encoder.dequeueOutputBuffer(encoderInfo, 0L)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> return true
                    outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        if (muxerStarted) {
                            Log.w(TAG, "编码器重复报告输出格式变化")
                            return false
                        }
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    outIndex >= 0 -> {
                        val outBuffer = encoder.getOutputBuffer(outIndex) ?: return false
                        if ((encoderInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            encoderInfo.size = 0
                        }
                        if (encoderInfo.size > 0) {
                            if (!muxerStarted || trackIndex < 0) {
                                Log.w(TAG, "编码器在 muxer 启动前就输出了样本")
                                return false
                            }
                            val end = encoderInfo.offset + encoderInfo.size
                            if (encoderInfo.offset < 0 || end > outBuffer.capacity()) {
                                Log.w(TAG, "编码器输出 BufferInfo 越界")
                                return false
                            }
                            outBuffer.position(encoderInfo.offset)
                            outBuffer.limit(end)
                            muxer.writeSampleData(trackIndex, outBuffer, encoderInfo)
                        }
                        val endOfStream =
                            (encoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        encoder.releaseOutputBuffer(outIndex, false)
                        if (endOfStream) {
                            encoderOutputDone = true
                            return true
                        }
                    }
                    else -> {
                        Log.w(TAG, "编码器 dequeueOutputBuffer 失败：$outIndex")
                        return false
                    }
                }
            }
        }

        fun queueEncoderFrame(frame: Yuv420Frame, ptsUs: Long): Boolean {
            var inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
            var attempts = 0
            while (inputIndex < 0) {
                if (!ensureTimeLeft()) return false
                if (!drainEncoder()) return false
                if (++attempts > 500) {
                    Log.w(TAG, "等待编码器输入缓冲超时")
                    return false
                }
                inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
            }

            when (encoderColor.kind) {
                EncoderColorKind.FLEXIBLE_IMAGE -> {
                    val inputBuffer = encoder.getInputBuffer(inputIndex)
                    val capacity = inputBuffer?.capacity() ?: 0
                    val inputImage = encoder.getInputImage(inputIndex)
                    if (inputImage == null) {
                        Log.w(TAG, "编码器未返回可写的输入 Image")
                        return false
                    }
                    if (!fillEncoderImage(inputImage, frame)) {
                        Log.w(TAG, "写入编码器输入 Image 失败")
                        return false
                    }
                    encoder.queueInputBuffer(
                        inputIndex,
                        0,
                        if (capacity > 0) capacity else frame.byteCount,
                        ptsUs,
                        0
                    )
                }
                EncoderColorKind.PLANAR, EncoderColorKind.SEMI_PLANAR -> {
                    val bytes = frame.toByteArray(encoderColor.kind)
                    val inputBuffer = encoder.getInputBuffer(inputIndex) ?: return false
                    inputBuffer.clear()
                    if (inputBuffer.remaining() < bytes.size) {
                        Log.w(
                            TAG,
                            "编码器输入缓冲太小：需要 ${bytes.size}，实际 ${inputBuffer.remaining()}"
                        )
                        return false
                    }
                    inputBuffer.put(bytes)
                    encoder.queueInputBuffer(inputIndex, 0, bytes.size, ptsUs, 0)
                }
            }
            return true
        }

        fun queueEncoderEos(): Boolean {
            while (!encoderInputDone) {
                if (!ensureTimeLeft()) return false
                val inputIndex = encoder.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    val eosPts = max(lastPtsUs, 0L) + frameIntervalUs
                    encoder.queueInputBuffer(
                        inputIndex,
                        0,
                        0,
                        eosPts,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                    encoderInputDone = true
                    return true
                }
                if (!drainEncoder()) return false
            }
            return true
        }

        while (!encoderOutputDone) {
            if (!ensureTimeLeft()) return false

            if (!extractorDone) {
                val inputIndex = decoder.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    val inputBuffer = decoder.getInputBuffer(inputIndex) ?: return false
                    inputBuffer.clear()
                    val sampleSize = extractor.readSampleData(inputBuffer, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            0L,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        extractorDone = true
                    } else {
                        val sampleTime = extractor.sampleTime.coerceAtLeast(0L)
                        decoder.queueInputBuffer(inputIndex, 0, sampleSize, sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            if (!decoderDone) {
                val outIndex = decoder.dequeueOutputBuffer(decoderInfo, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> Unit
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.d(TAG, "解码输出格式：${decoder.outputFormat}")
                    }
                    outIndex >= 0 -> {
                        val endOfStream =
                            (decoderInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (decoderInfo.size > 0) {
                            val image = decoder.getOutputImage(outIndex)
                            if (image == null) {
                                Log.w(TAG, "解码器没有返回 YUV Image，无法安全缩放")
                                decoder.releaseOutputBuffer(outIndex, false)
                                return false
                            }
                            val frame = try {
                                scaleImageToYuv420(image, targetWidth, targetHeight)
                            } finally {
                                image.close()
                            }
                            if (frame == null) {
                                Log.w(TAG, "解码帧无法转换为目标 YUV420")
                                decoder.releaseOutputBuffer(outIndex, false)
                                return false
                            }
                            val ptsUs = max(decoderInfo.presentationTimeUs, lastPtsUs + 1L)
                            if (!queueEncoderFrame(frame, ptsUs)) {
                                decoder.releaseOutputBuffer(outIndex, false)
                                return false
                            }
                            lastPtsUs = ptsUs
                            framesDecoded++
                            if (estimatedFrames > 0L) {
                                val percent = ((framesDecoded * 100L) / estimatedFrames)
                                    .toInt()
                                    .coerceIn(0, 99)
                                if (percent != lastReportedPercent) {
                                    lastReportedPercent = percent
                                    runCatching {
                                        onProgress?.invoke(percent / 100f)
                                    }
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIndex, false)
                        if (endOfStream) {
                            decoderDone = true
                            if (!queueEncoderEos()) return false
                        }
                    }
                    else -> {
                        Log.w(TAG, "解码器 dequeueOutputBuffer 失败：$outIndex")
                        return false
                    }
                }
            }

            if (!drainEncoder()) return false
        }

        if (!muxerStarted || framesDecoded <= 0L) {
            Log.w(TAG, "转码未产生任何视频帧")
            return false
        }
        runCatching { onProgress?.invoke(1f) }
        return true
    }

    private fun selectVideoTrack(extractor: MediaExtractor): Int? {
        for (i in 0 until extractor.trackCount) {
            val format = runCatching { extractor.getTrackFormat(i) }.getOrNull() ?: continue
            val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("video/")) return i
        }
        return null
    }

    /**
     * 优先让解码器输出 COLOR_FormatYUV420Flexible/Planar/SemiPlanar。
     * 只要 MediaCodec 能返回 Image，就按 plane 的 rowStride/pixelStride 逐像素读取，
     * 不假设具体内存布局。
     */
    private fun createDecoder(mime: String, sourceFormat: MediaFormat): MediaCodec? {
        val probe = runCatching { MediaCodec.createDecoderByType(mime) }.getOrNull() ?: return null
        val colors = runCatching {
            probe.codecInfo.getCapabilitiesForType(mime).colorFormats.toSet()
        }.getOrDefault(emptySet())
        runCatching { probe.release() }

        val candidates = LinkedHashSet<Int?>()
        if (colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)) {
            candidates.add(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        }
        if (colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)) {
            candidates.add(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
        }
        if (colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)) {
            candidates.add(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar)
        }
        if (candidates.isEmpty()) candidates.add(null)

        for (color in candidates) {
            val codec = runCatching { MediaCodec.createDecoderByType(mime) }.getOrNull() ?: continue
            val format = sourceFormat
            if (color != null) {
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
            } else {
                runCatching { format.removeKey(MediaFormat.KEY_COLOR_FORMAT) }
            }
            val configured = runCatching {
                codec.configure(format, null, null, 0)
            }
            if (configured.isSuccess) return codec
            Log.w(TAG, "解码器配置颜色格式 $color 失败", configured.exceptionOrNull())
            runCatching { codec.release() }
        }
        return null
    }

    private fun chooseEncoderColor(encoder: MediaCodec): EncoderColor? {
        val colors = runCatching {
            encoder.codecInfo.getCapabilitiesForType(MIME_H264).colorFormats.toSet()
        }.getOrNull() ?: return null

        return when {
            colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible) ->
                EncoderColor(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                    EncoderColorKind.FLEXIBLE_IMAGE
                )
            colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                EncoderColor(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                    EncoderColorKind.SEMI_PLANAR
                )
            colors.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                EncoderColor(
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                    EncoderColorKind.PLANAR
                )
            else -> null
        }
    }

    private fun isValidDownscale(
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int
    ): Boolean {
        if (sourceWidth <= 0 || sourceHeight <= 0) return false
        if (targetWidth <= 0 || targetHeight <= 0) return false
        if (targetWidth > sourceWidth || targetHeight > sourceHeight) return false
        return targetWidth.toLong() * targetHeight < sourceWidth.toLong() * sourceHeight
    }

    /**
     * 从 Image 的 Y/U/V 三个 Plane 直接采样到目标尺寸的 YUV420。
     * 使用最近邻缩放，按 plane 的 rowStride/pixelStride 读，支持 planar 与
     * semi-planar（U/V 交错）两种实际布局。
     */
    private fun scaleImageToYuv420(
        image: Image,
        targetWidth: Int,
        targetHeight: Int
    ): Yuv420Frame? {
        val crop = runCatching { image.cropRect }
            .getOrElse { Rect(0, 0, image.width, image.height) }
        val cropWidth = crop.width()
        val cropHeight = crop.height()
        if (cropWidth < 2 || cropHeight < 2) return null
        if (targetWidth > cropWidth || targetHeight > cropHeight) {
            Log.w(TAG, "实际解码帧 ${cropWidth}x$cropHeight 小于目标 ${targetWidth}x$targetHeight")
            return null
        }

        val planes = image.planes
        if (planes.size < 3) return null
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        if (yPlane.rowStride <= 0 || yPlane.pixelStride <= 0) return null
        if (uPlane.rowStride <= 0 || uPlane.pixelStride <= 0) return null
        if (vPlane.rowStride <= 0 || vPlane.pixelStride <= 0) return null

        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val chromaWidth = (targetWidth + 1) / 2
        val chromaHeight = (targetHeight + 1) / 2
        val yOut = ByteArray(targetWidth * targetHeight)
        val uOut = ByteArray(chromaWidth * chromaHeight)
        val vOut = ByteArray(chromaWidth * chromaHeight)

        val xMap = IntArray(targetWidth) { x ->
            ((x.toLong() * cropWidth) / targetWidth).toInt().coerceIn(0, cropWidth - 1)
        }
        val yMap = IntArray(targetHeight) { y ->
            ((y.toLong() * cropHeight) / targetHeight).toInt().coerceIn(0, cropHeight - 1)
        }

        // Y 平面逐行采样。
        for (targetY in 0 until targetHeight) {
            val sourceY = yMap[targetY]
            val sourceRowStart = (crop.top + sourceY) * yPlane.rowStride +
                crop.left * yPlane.pixelStride
            val outRowStart = targetY * targetWidth
            for (targetX in 0 until targetWidth) {
                val index = sourceRowStart + xMap[targetX] * yPlane.pixelStride
                if (index < 0 || index >= yBuffer.limit()) return null
                yOut[outRowStart + targetX] = yBuffer.get(index)
            }
        }

        // 色度平面：目标 (cx,cy) 对应目标亮度 (2cx,2cy) 的源位置，再除以 2。
        val chromaLeft = crop.left / 2
        val chromaTop = crop.top / 2
        val maxSourceChromaX = ((cropWidth - 1) / 2).coerceAtLeast(0)
        val maxSourceChromaY = ((cropHeight - 1) / 2).coerceAtLeast(0)
        for (cy in 0 until chromaHeight) {
            val sourceLumaY = yMap[min(cy * 2, targetHeight - 1)]
            val sourceChromaY = (sourceLumaY / 2).coerceIn(0, maxSourceChromaY)
            val uRowStart = (chromaTop + sourceChromaY) * uPlane.rowStride +
                chromaLeft * uPlane.pixelStride
            val vRowStart = (chromaTop + sourceChromaY) * vPlane.rowStride +
                chromaLeft * vPlane.pixelStride
            val outRowStart = cy * chromaWidth
            for (cx in 0 until chromaWidth) {
                val sourceLumaX = xMap[min(cx * 2, targetWidth - 1)]
                val sourceChromaX = (sourceLumaX / 2).coerceIn(0, maxSourceChromaX)
                val uIndex = uRowStart + sourceChromaX * uPlane.pixelStride
                val vIndex = vRowStart + sourceChromaX * vPlane.pixelStride
                if (uIndex < 0 || uIndex >= uBuffer.limit()) return null
                if (vIndex < 0 || vIndex >= vBuffer.limit()) return null
                uOut[outRowStart + cx] = uBuffer.get(uIndex)
                vOut[outRowStart + cx] = vBuffer.get(vIndex)
            }
        }

        return Yuv420Frame(targetWidth, targetHeight, yOut, uOut, vOut)
    }

    /** 把缩放后的 YUV420 写入编码器的输入 Image，严格使用目标 plane 的 stride。 */
    private fun fillEncoderImage(image: Image, frame: Yuv420Frame): Boolean {
        if (image.width < frame.width || image.height < frame.height) return false
        val planes = image.planes
        if (planes.size < 3) return false
        if (!writePlane(planes[0], frame.y, frame.width, frame.height)) return false
        val chromaWidth = (frame.width + 1) / 2
        val chromaHeight = (frame.height + 1) / 2
        if (!writePlane(planes[1], frame.u, chromaWidth, chromaHeight)) return false
        if (!writePlane(planes[2], frame.v, chromaWidth, chromaHeight)) return false
        return true
    }

    private fun writePlane(plane: Image.Plane, data: ByteArray, width: Int, height: Int): Boolean {
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) return false
        for (row in 0 until height) {
            var index = row * rowStride
            val dataRowStart = row * width
            for (col in 0 until width) {
                if (index < 0 || index >= buffer.limit()) return false
                buffer.put(index, data[dataRowStart + col])
                index += pixelStride
            }
        }
        return true
    }

    private fun MediaFormat.optInt(key: String, fallback: Int): Int {
        if (!containsKey(key)) return fallback
        val integer = runCatching { getInteger(key) }.getOrNull()
        if (integer != null) return integer
        return runCatching { getFloat(key).toInt() }.getOrDefault(fallback)
    }

    private fun MediaFormat.optLong(key: String, fallback: Long): Long {
        if (!containsKey(key)) return fallback
        return runCatching { getLong(key) }.getOrDefault(fallback)
    }

    private fun MediaFormat.frameRateOr(fallback: Int): Int {
        if (!containsKey(MediaFormat.KEY_FRAME_RATE)) return fallback
        val integer = runCatching { getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrNull()
        if (integer != null) return integer
        return runCatching { getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }.getOrDefault(fallback)
    }

    private data class EncoderColor(val format: Int, val kind: EncoderColorKind)

    private enum class EncoderColorKind { FLEXIBLE_IMAGE, PLANAR, SEMI_PLANAR }

    private data class Yuv420Frame(
        val width: Int,
        val height: Int,
        val y: ByteArray,
        val u: ByteArray,
        val v: ByteArray
    ) {
        val byteCount: Int get() = y.size + u.size + v.size

        fun toByteArray(kind: EncoderColorKind): ByteArray {
            val ySize = y.size
            val chromaSize = u.size
            val out = ByteArray(ySize + chromaSize * 2)
            y.copyInto(out, 0)
            when (kind) {
                EncoderColorKind.PLANAR -> {
                    u.copyInto(out, ySize)
                    v.copyInto(out, ySize + chromaSize)
                }
                EncoderColorKind.SEMI_PLANAR -> {
                    for (i in 0 until chromaSize) {
                        out[ySize + i * 2] = u[i]
                        out[ySize + i * 2 + 1] = v[i]
                    }
                }
                EncoderColorKind.FLEXIBLE_IMAGE ->
                    error("FLEXIBLE_IMAGE 不使用连续 ByteArray")
            }
            return out
        }
    }
}
