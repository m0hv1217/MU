package com.example.visualrecorder.video

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.max

/**
 * 不重编码拼接 CameraX 生成的 MP4 分段。
 *
 * 输出格式以最后一个输入（事发后正片）为基准，只收录编码参数一致的前置段。
 * 这样即使某个缓存段异常，也绝不会用一段前置缓存替换掉事发后画面。
 */
object Mp4Concat {
    data class Result(
        val file: File,
        val durationMs: Long,
        val includedInputIndexes: List<Int>,
        val skippedInputIndexes: List<Int>
    )

    internal data class TrackSignature(
        val mime: String,
        val width: Int,
        val height: Int,
        val rotation: Int
    )

    fun concat(inputFiles: List<File>, outputFile: File): Result {
        require(inputFiles.isNotEmpty()) { "没有可拼接的视频分段" }
        require(inputFiles.any { it.isFile && it.length() > 0L }) { "所有视频分段都不存在或为空" }

        val referenceIndex = inputFiles.lastIndex
        val referenceFile = inputFiles[referenceIndex]
        require(referenceFile.isFile && referenceFile.length() > 0L) { "事发后视频分段无效" }

        val referenceInfo = readVideoInfo(referenceFile)
        val referenceSignature = signatureOf(referenceInfo.format)
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists() && !outputFile.delete()) {
            error("无法覆盖旧临时视频")
        }

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        val included = ArrayList<Int>()
        val skipped = ArrayList<Int>()
        val segmentDurationsUs = ArrayList<Long>()
        var muxerStarted = false
        try {
            muxer.setOrientationHint(referenceSignature.rotation)
            // 声音轨：取第一个有效分段里的音频格式（没有音频就跳过）
            val audioFormat = inputFiles.asSequence()
                .filter { it.isFile && it.length() > 0L }
                .mapNotNull { file -> runCatching { readAudioFormat(file) }.getOrNull() }
                .firstOrNull()
            val outputTrack = muxer.addTrack(referenceInfo.format)
            val outputAudioTrack = audioFormat?.let { muxer.addTrack(it) } ?: -1
            muxer.start()
            muxerStarted = true

            var basePresentationUs = 0L
            val segmentStartsUs = HashMap<Int, Long>()
            var outputBuffer = ByteBuffer.allocateDirect(INITIAL_SAMPLE_BUFFER_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()

            inputFiles.forEachIndexed { index, file ->
                if (!file.isFile || file.length() <= 0L) {
                    skipped.add(index)
                    Log.w(TAG, "跳过无效分段：${file.name}")
                    return@forEachIndexed
                }
                val info = runCatching { readVideoInfo(file) }.getOrElse { error ->
                    skipped.add(index)
                    Log.w(TAG, "跳过分段（无法读取）：${file.name}", error)
                    return@forEachIndexed
                }
                if (!sameEncodingParameters(signatureOf(info.format), referenceSignature)) {
                    info.extractor.release()
                    skipped.add(index)
                    Log.w(TAG, "跳过分段（编码参数不一致）：${file.name}")
                    return@forEachIndexed
                }

                var firstSampleUs = -1L
                var lastSampleUs = 0L
                var sampleCount = 0
                try {
                    while (true) {
                        val sampleSize = info.extractor.readSampleData(outputBuffer, 0)
                        if (sampleSize < 0) break
                        if (sampleSize > outputBuffer.capacity()) {
                            outputBuffer = ByteBuffer.allocateDirect(sampleSize)
                            continue
                        }
                        val sampleTimeUs = info.extractor.sampleTime
                        if (sampleTimeUs < 0L) {
                            info.extractor.advance()
                            continue
                        }
                        if (firstSampleUs < 0L) firstSampleUs = sampleTimeUs
                        val relativeUs = (sampleTimeUs - firstSampleUs).coerceAtLeast(0L)
                        val flags = info.extractor.sampleFlags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                        bufferInfo.set(0, sampleSize, basePresentationUs + relativeUs, flags)
                        muxer.writeSampleData(outputTrack, outputBuffer, bufferInfo)
                        lastSampleUs = relativeUs
                        sampleCount++
                        info.extractor.advance()
                    }
                } finally {
                    info.extractor.release()
                }

                if (sampleCount == 0) {
                    skipped.add(index)
                    Log.w(TAG, "跳过分段（没有视频样本）：${file.name}")
                    return@forEachIndexed
                }

                val declaredDurationUs = info.durationUs
                val frameDurationUs = if (info.frameRate > 0f) {
                    (1_000_000f / info.frameRate).toLong()
                } else {
                    DEFAULT_FRAME_DURATION_US
                }
                val measuredDurationUs = max(lastSampleUs + frameDurationUs, 0L)
                val segmentDurationUs = max(declaredDurationUs, measuredDurationUs)
                if (segmentDurationUs <= 0L) {
                    skipped.add(index)
                    Log.w(TAG, "跳过分段（时长为零）：${file.name}")
                    return@forEachIndexed
                }
                segmentStartsUs[index] = basePresentationUs
                basePresentationUs += segmentDurationUs
                segmentDurationsUs.add(segmentDurationUs)
                included.add(index)
            }

            if (included.isEmpty()) error("没有编码参数兼容的视频分段")
            if (referenceIndex !in included) error("事发后视频分段未能写入")

            // 第二遍：把各分段的声音按同样的时间偏移写入，保证音画同步
            if (outputAudioTrack >= 0) {
                var audioBuffer = ByteBuffer.allocateDirect(INITIAL_SAMPLE_BUFFER_BYTES)
                val audioInfo = MediaCodec.BufferInfo()
                var audioSamples = 0
                included.forEach { index ->
                    val file = inputFiles[index]
                    val startUs = segmentStartsUs[index] ?: return@forEach
                    val extractor = MediaExtractor()
                    try {
                        extractor.setDataSource(file.absolutePath)
                        val audioTrack = (0 until extractor.trackCount).firstOrNull { t ->
                            extractor.getTrackFormat(t).getString(MediaFormat.KEY_MIME)
                                ?.startsWith("audio/") == true
                        } ?: return@forEach
                        extractor.selectTrack(audioTrack)
                        var firstUs = -1L
                        while (true) {
                            val size = extractor.readSampleData(audioBuffer, 0)
                            if (size < 0) break
                            if (size > audioBuffer.capacity()) {
                                audioBuffer = ByteBuffer.allocateDirect(size)
                                continue
                            }
                            val sampleUs = extractor.sampleTime
                            if (sampleUs < 0L) { extractor.advance(); continue }
                            if (firstUs < 0L) firstUs = sampleUs
                            val relativeUs = (sampleUs - firstUs).coerceAtLeast(0L)
                            val flags = extractor.sampleFlags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv()
                            audioInfo.set(0, size, startUs + relativeUs, flags)
                            muxer.writeSampleData(outputAudioTrack, audioBuffer, audioInfo)
                            audioSamples++
                            extractor.advance()
                        }
                    } catch (t: Throwable) {
                        Log.w(TAG, "写入分段声音失败：${file.name}", t)
                    } finally {
                        runCatching { extractor.release() }
                    }
                }
                Log.i(TAG, "已写入音频样本 $audioSamples 个")
            }
            muxer.stop()
            muxerStarted = false
            val durationMs = durationMsFromSegmentsUs(segmentDurationsUs)
            check(outputFile.length() > 0L) { "拼接后的视频为空文件" }
            return Result(outputFile, durationMs, included.toList(), skipped.toList())
        } catch (t: Throwable) {
            runCatching { outputFile.delete() }
            throw t
        } finally {
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
            runCatching { referenceInfo.extractor.release() }
        }
    }

    /** 供 JVM 单元测试验证兼容性；实际拼接只使用 MIME、尺寸和旋转。 */
    internal fun sameEncodingParameters(first: TrackSignature, second: TrackSignature): Boolean =
        first == second

    /** 供 JVM 单元测试验证时间轴累加，不依赖 Android MediaMuxer。 */
    internal fun durationMsFromSegmentsUs(segmentDurationsUs: List<Long>): Long {
        require(segmentDurationsUs.isNotEmpty()) { "没有时长为正的分段" }
        val totalUs = segmentDurationsUs.sumOf { it.coerceAtLeast(0L) }
        require(totalUs > 0L) { "分段总时长为零" }
        return totalUs / 1_000L
    }

    private fun readAudioFormat(file: File): MediaFormat? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val track = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            } ?: return null
            extractor.getTrackFormat(track)
        } catch (t: Throwable) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun readVideoInfo(file: File): VideoInfo {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith("video/") == true
            } ?: error("没有视频轨道：${file.name}")
            val format = extractor.getTrackFormat(trackIndex)
            extractor.selectTrack(trackIndex)
            val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) {
                format.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }
            val frameRate = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
            } else {
                0f
            }
            return VideoInfo(extractor, format, durationUs, frameRate)
        } catch (t: Throwable) {
            extractor.release()
            throw t
        }
    }

    private fun signatureOf(format: MediaFormat): TrackSignature {
        val mime = format.getString(MediaFormat.KEY_MIME) ?: "unknown"
        val width = format.getInteger(MediaFormat.KEY_WIDTH)
        val height = format.getInteger(MediaFormat.KEY_HEIGHT)
        val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            format.getInteger(MediaFormat.KEY_ROTATION)
        } else {
            0
        }
        return TrackSignature(mime, width, height, rotation)
    }

    private data class VideoInfo(
        val extractor: MediaExtractor,
        val format: MediaFormat,
        val durationUs: Long,
        val frameRate: Float
    )

    private const val TAG = "Mp4Concat"
    private const val INITIAL_SAMPLE_BUFFER_BYTES = 8 * 1024 * 1024
    private const val DEFAULT_FRAME_DURATION_US = 33_333L
}
