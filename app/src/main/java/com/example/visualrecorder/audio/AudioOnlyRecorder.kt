package com.example.visualrecorder.audio

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * 「只听」模式的录音机：不碰相机，只录一条连续的声音，停止后整条入库。
 *
 * 输出是 mp4 容器里的 AAC 单声道（扩展名 .m4a），任何播放器都能放；
 * 与视频录制完全解耦——相机在只听模式下根本不启动，所以不亮相机指示灯、也更省电。
 */
class AudioOnlyRecorder(private val context: Context) {

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAtMs = 0L

    fun isRecording(): Boolean = recorder != null

    /** 开始录音；已授权且设备有麦克风时才可能成功。 */
    fun start(): File {
        check(recorder == null) { "已经在录音" }
        val dir = File(context.cacheDir, "audio_only").apply { mkdirs() }
        val file = File(dir, "voice_${System.currentTimeMillis()}.m4a")
        val mr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            mr.setAudioSource(MediaRecorder.AudioSource.MIC)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            mr.setAudioSamplingRate(44_100)
            mr.setAudioChannels(1)
            mr.setAudioEncodingBitRate(64_000)
            mr.setOutputFile(file.absolutePath)
            mr.prepare()
            mr.start()
        } catch (t: Throwable) {
            runCatching { mr.release() }
            runCatching { file.delete() }
            throw t
        }
        recorder = mr
        outputFile = file
        startedAtMs = SystemClock.elapsedRealtime()
        Log.i(TAG, "开始录音：${file.name}")
        return file
    }

    /** 停止并把时长一起返回；失败返回 null（不产出坏文件）。 */
    fun stop(): Pair<File, Long>? {
        val mr = recorder ?: return null
        val file = outputFile
        val duration = (SystemClock.elapsedRealtime() - startedAtMs).coerceAtLeast(0L)
        recorder = null
        outputFile = null
        return try {
            mr.stop()
            mr.release()
            if (file != null && file.exists() && file.length() > 0) {
                Log.i(TAG, "录音结束：${file.name}，约 $duration ms，${file.length()} 字节")
                file to duration
            } else {
                runCatching { file?.delete() }
                null
            }
        } catch (t: Throwable) {
            Log.w(TAG, "停止录音失败，丢弃本次录音", t)
            runCatching { mr.release() }
            runCatching { file?.delete() }
            null
        }
    }

    /** 出错时强制丢弃。 */
    fun cancel() {
        val mr = recorder ?: return
        recorder = null
        runCatching { mr.stop() }
        runCatching { mr.release() }
        runCatching { outputFile?.delete() }
        outputFile = null
    }

    companion object {
        private const val TAG = "AudioOnlyRecorder"
    }
}
