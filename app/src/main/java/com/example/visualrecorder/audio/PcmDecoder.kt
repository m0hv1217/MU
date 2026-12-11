package com.example.visualrecorder.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import java.io.File
import java.nio.ByteOrder

/**
 * 把一段音频文件（m4a / wav / mp3）解码成 16 kHz 单声道 16bit PCM。
 *
 * 声纹需要"波形"，而「只听」录出来的是 AAC。这里用系统解码器把它还原，
 * 再按需要做一次线性重采样到 16 kHz——不需要额外库。
 */
object PcmDecoder {

    private const val TAG = "PcmDecoder"
    private const val TARGET_RATE = 16000

    fun decodeFile(context: Context, file: File): ShortArray? =
        runCatching { decodeInternal(context, file) }
            .onFailure { Log.w(TAG, "解码失败：${file.name}", it) }
            .getOrNull()

    fun decodeUri(context: Context, uri: Uri): ShortArray? = runCatching {
        val extractor = MediaExtractor()
        extractor.setDataSource(context, uri, null)
        try {
            decodeWith(extractor)
        } finally {
            runCatching { extractor.release() }
        }
    }.onFailure { Log.w(TAG, "解码失败：$uri", it) }.getOrNull()

    private fun decodeInternal(context: Context, file: File): ShortArray? {
        val extractor = MediaExtractor()
        extractor.setDataSource(file.absolutePath)
        try {
            return decodeWith(extractor)
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun decodeWith(extractor: MediaExtractor): ShortArray? {
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until extractor.trackCount) {
            val f = extractor.getTrackFormat(i)
            val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = f
                break
            }
        }
        if (trackIndex < 0 || format == null) return null
        extractor.selectTrack(trackIndex)

        val sourceRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)

        // 已经是裸 PCM（wav）时直接读
        val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
        if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
            val pcm = readRaw(extractor, format)
            return pcm?.let { toMono16k(it, sourceRate, channels) }
        }

        val codec = MediaCodec.createDecoderByType(mime)
        codec.configure(format, null, null, 0)
        codec.start()
        val bufferInfo = MediaCodec.BufferInfo()
        val chunks = ArrayList<ShortArray>()
        var sawInputEnd = false
        var outputEnd = false
        while (!outputEnd) {
            if (!sawInputEnd) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex) ?: continue
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        sawInputEnd = true
                    } else {
                        codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, 10_000)
            when {
                outIndex >= 0 -> {
                    val buffer = codec.getOutputBuffer(outIndex)
                    if (buffer != null && bufferInfo.size > 0) {
                        buffer.position(bufferInfo.offset)
                        buffer.limit(bufferInfo.offset + bufferInfo.size)
                        val shorts = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
                        val arr = ShortArray(shorts.remaining())
                        shorts.get(arr)
                        if (arr.isNotEmpty()) chunks.add(arr)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputEnd = true
                }
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> if (sawInputEnd) outputEnd = true
            }
        }
        runCatching { codec.stop() }
        runCatching { codec.release() }

        // 声道布局的 PCM 也要合并成单声道
        val merged = mergeChunks(chunks, channels)
        return toMono16k(merged, sourceRate, 1)
    }

    private fun readRaw(extractor: MediaExtractor, format: MediaFormat): ShortArray? {
        // WAV 这类裸 PCM 轨道不一定带 KEY_MAX_INPUT_SIZE，缺了就用 256 KB 兜底
        val size = runCatching { format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) }
            .getOrDefault(0)
            .let { if (it > 0) it else 256 * 1024 }
        .coerceAtLeast(64 * 1024)
        val bytes = ByteArray(maxOf(size, 64 * 1024))
        val out = ArrayList<Short>()
        while (true) {
            val read = extractor.readSampleData(java.nio.ByteBuffer.wrap(bytes), 0)
            if (read < 0) break
            val shorts = java.nio.ByteBuffer.wrap(bytes, 0, read).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (shorts.hasRemaining()) out.add(shorts.get())
            extractor.advance()
        }
        return if (out.isEmpty()) null else ShortArray(out.size) { out[it] }
    }

    /** 解码器给出的是交错多声道，这里平均成单声道。 */
    private fun mergeChunks(chunks: List<ShortArray>, channels: Int): ShortArray {
        if (chunks.isEmpty()) return ShortArray(0)
        val total = chunks.sumOf { it.size }
        val mono = ShortArray(total / channels.coerceAtLeast(1))
        var index = 0
        for (chunk in chunks) {
            var i = 0
            while (i + channels <= chunk.size) {
                var sum = 0
                for (c in 0 until channels) sum += chunk[i + c]
                if (index < mono.size) mono[index++] = (sum / channels).toShort()
                i += channels
            }
        }
        return mono
    }

    /** 线性重采样到 16 kHz。 */
    private fun toMono16k(input: ShortArray, sourceRate: Int, channels: Int): ShortArray? {
        if (input.isEmpty()) return null
        val mono = if (channels > 1) {
            val m = ShortArray(input.size / channels)
            for (i in m.indices) {
                var sum = 0
                for (c in 0 until channels) sum += input[i * channels + c]
                m[i] = (sum / channels).toShort()
            }
            m
        } else input

        if (sourceRate == TARGET_RATE) return mono
        val ratio = sourceRate.toDouble() / TARGET_RATE
        val outLen = (mono.size / ratio).toInt()
        if (outLen <= 0) return null
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val position = i * ratio
            val left = position.toInt().coerceIn(0, mono.size - 1)
            val right = (left + 1).coerceAtMost(mono.size - 1)
            val frac = position - left
            val value = mono[left] * (1 - frac) + mono[right] * frac
            out[i] = value.toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }
}
