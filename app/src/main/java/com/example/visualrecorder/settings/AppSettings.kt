package com.example.visualrecorder.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** 应用的可调参数。分辨率为 00 表示自动，存储上限为 0 表示不限制。 */
data class RecorderSettings(
    val sampleIntervalSec: Int = DEFAULT_INTERVAL,
    val recordDurationSec: Int = DEFAULT_DURATION,
    val similarityThreshold: Int = DEFAULT_THRESHOLD,
    /** 识别数值微调（声纹/人脸/人数/在线学习阈值）。 */
    val tuning: com.example.visualrecorder.settings.AiTuning = com.example.visualrecorder.settings.AiTuning(),
    /** 画面相似度用哪种方法算（像素差 / 在线学习 / 两者都判）。 */
    val compareMethod: com.example.visualrecorder.settings.CompareMethod = com.example.visualrecorder.settings.CompareMethod.PIXEL,
    val keepScreenOn: Boolean = DEFAULT_KEEP_SCREEN_ON,
    val videoTargetWidth: Int = 0,
    val videoTargetHeight: Int = 0,
    val storageLimitMb: Int = DEFAULT_STORAGE_LIMIT_MB,
    /** 监控录制每段时长（秒）。 */
    val monitorSegmentSec: Int = DEFAULT_MONITOR_SEGMENT,
    /** 录像时是否同时录下声音。 */
    val recordAudio: Boolean = DEFAULT_RECORD_AUDIO,
    /** 采集模式：只看 / 视听 / 只听。 */
    val captureMode: CaptureMode = CaptureMode.BOTH,
    /** 智能分析总开关：关掉后不跑任何分析器。 */
    val aiEnabled: Boolean = DEFAULT_AI_ENABLED,
    /** 识别结果主动推送到这台电脑的地址（例如 http://192.168.x.x:8930）；空=不推。 */
    val pushUrl: String = "",
    /** 认人开关：关掉只数脸、不认是谁（不影响「几 张脸」）。 */
    val faceRecognition: Boolean = DEFAULT_FACE_RECOGNITION,
    /** 声纹开关：关掉不判谁在说话（录音录像照常）。 */
    val speakerRecognition: Boolean = DEFAULT_SPEAKER_RECOGNITION,
    /** 电量守护总开关（默认开）：关闭后不再按电量/温度自动暂停或降档。 */
    val powerGuardEnabled: Boolean = DEFAULT_POWER_GUARD_ENABLED,
    /** 电量守护模式：auto=自动 / charge_only=只在充电时共享 / always=始终共享。 */
    val powerGuardMode: String = DEFAULT_POWER_GUARD_MODE,
    /** 电池温度保护：≥43℃ 暂停共享与采集，5 分钟后复测（默认开）。 */
    val tempGuardEnabled: Boolean = DEFAULT_TEMP_GUARD_ENABLED,
    /** 蜂群网络总开关（默认关）：开启后启动 Hive 底座与前台下发保活；冷启动时由 UI 恢复。 */
    val hiveEnabled: Boolean = false,
    /** 设置页选中的摄像头 ID；空串 = CameraX 默认后置主摄。 */
    val cameraId: String = ""
) {
    companion object {
        const val MIN_INTERVAL = 3
        const val MAX_INTERVAL = 300
        const val MIN_DURATION = 5
        const val MAX_DURATION = 120
        const val MIN_THRESHOLD = 50
        const val MAX_THRESHOLD = 99
        const val DEFAULT_INTERVAL = 10
        const val MIN_MONITOR_SEGMENT = 15
        const val MAX_MONITOR_SEGMENT = 600
        const val DEFAULT_MONITOR_SEGMENT = 60

        /** 0 = 不限时：连续录制只录一段，一直录到用户点停止或空间不足。 */
        const val MONITOR_SEGMENT_UNLIMITED = 0

        /** 允许 0（不限时）；其余值夹在 15–600 秒之间，避免存进脏数据。 */
        fun normalizeMonitorSegment(sec: Int): Int =
            if (sec <= MONITOR_SEGMENT_UNLIMITED) MONITOR_SEGMENT_UNLIMITED
            else sec.coerceIn(MIN_MONITOR_SEGMENT, MAX_MONITOR_SEGMENT)
        const val DEFAULT_AI_ENABLED = true
        const val DEFAULT_FACE_RECOGNITION = true
        const val DEFAULT_SPEAKER_RECOGNITION = true
        const val DEFAULT_RECORD_AUDIO = true
        const val DEFAULT_DURATION = 10
        const val DEFAULT_THRESHOLD = 80
        const val DEFAULT_KEEP_SCREEN_ON = true
        const val DEFAULT_STORAGE_LIMIT_MB = 2048
        const val DEFAULT_POWER_GUARD_ENABLED = true
        const val DEFAULT_POWER_GUARD_MODE = "auto"
        const val DEFAULT_TEMP_GUARD_ENABLED = true

        /** 未知/空值一律按 auto 处理。 */
        fun normalizePowerGuardMode(mode: String?): String = when (mode) {
            "charge_only" -> "charge_only"
            "always" -> "always"
            else -> DEFAULT_POWER_GUARD_MODE
        }
    }
}

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "recorder_settings")

class AppSettings(private val context: Context) {

    private object Keys {
        val SAMPLE_INTERVAL = intPreferencesKey("sample_interval_sec")
        val RECORD_DURATION = intPreferencesKey("record_duration_sec")
        val THRESHOLD = intPreferencesKey("similarity_threshold")
        val COMPARE_METHOD = stringPreferencesKey("compare_method")
        val SPEAKER_MIN_SECONDS = floatPreferencesKey("speaker_min_seconds")
        val SPEAKER_DB = floatPreferencesKey("speaker_loudness_db")
        val FACE_MATCH_PERCENT = intPreferencesKey("face_match_percent")
        val YOLO_CONF_PERCENT = intPreferencesKey("yolo_conf_percent")
        val SNN_FAMILIAR_PERCENT = intPreferencesKey("snn_familiar_percent")
        val KEEP_SCREEN_ON = booleanPreferencesKey("keep_screen_on")
        val VIDEO_TARGET_WIDTH = intPreferencesKey("video_target_width")
        val VIDEO_TARGET_HEIGHT = intPreferencesKey("video_target_height")
        val STORAGE_LIMIT_MB = intPreferencesKey("storage_limit_mb")
        val MONITOR_SEGMENT_SEC = intPreferencesKey("monitor_segment_sec")
        val RECORD_AUDIO = booleanPreferencesKey("record_audio")
        val CAPTURE_MODE = stringPreferencesKey("capture_mode")
        val PUSH_URL = stringPreferencesKey("push_url")
        val AI_ENABLED = booleanPreferencesKey("ai_enabled")
        val FACE_RECOGNITION = booleanPreferencesKey("face_recognition")
        val SPEAKER_RECOGNITION = booleanPreferencesKey("speaker_recognition")
        val POWER_GUARD_ENABLED = booleanPreferencesKey("power_guard_enabled")
        val POWER_GUARD_MODE = stringPreferencesKey("power_guard_mode")
        val TEMP_GUARD_ENABLED = booleanPreferencesKey("temp_guard_enabled")
        val HIVE_ENABLED = booleanPreferencesKey("hive_enabled")
        val CAMERA_ID = stringPreferencesKey("camera_id")
    }

    val settings: Flow<RecorderSettings> = context.settingsDataStore.data.map { prefs ->
        val rawWidth = prefs[Keys.VIDEO_TARGET_WIDTH] ?: 0
        val rawHeight = prefs[Keys.VIDEO_TARGET_HEIGHT] ?: 0
        val hasTarget = rawWidth > 0 && rawHeight > 0
        RecorderSettings(
            sampleIntervalSec = (prefs[Keys.SAMPLE_INTERVAL] ?: RecorderSettings.DEFAULT_INTERVAL)
                .coerceIn(RecorderSettings.MIN_INTERVAL, RecorderSettings.MAX_INTERVAL),
            recordDurationSec = (prefs[Keys.RECORD_DURATION] ?: RecorderSettings.DEFAULT_DURATION)
                .coerceIn(RecorderSettings.MIN_DURATION, RecorderSettings.MAX_DURATION),
            similarityThreshold = (prefs[Keys.THRESHOLD] ?: RecorderSettings.DEFAULT_THRESHOLD)
                .coerceIn(RecorderSettings.MIN_THRESHOLD, RecorderSettings.MAX_THRESHOLD),
            compareMethod = com.example.visualrecorder.settings.CompareMethod.from(prefs[Keys.COMPARE_METHOD]),
            tuning = com.example.visualrecorder.settings.AiTuning(
                speakerMinSeconds = prefs[Keys.SPEAKER_MIN_SECONDS] ?: com.example.visualrecorder.settings.AiTuning.DEFAULT_SPEAKER_MIN_SECONDS,
                speakerLoudnessDb = prefs[Keys.SPEAKER_DB] ?: com.example.visualrecorder.settings.AiTuning.DEFAULT_SPEAKER_LOUDNESS_DB,
                faceMatchPercent = prefs[Keys.FACE_MATCH_PERCENT] ?: com.example.visualrecorder.settings.AiTuning.DEFAULT_FACE_MATCH_PERCENT,
                yoloConfidencePercent = prefs[Keys.YOLO_CONF_PERCENT] ?: com.example.visualrecorder.settings.AiTuning.DEFAULT_YOLO_CONFIDENCE_PERCENT,
                snnFamiliarPercent = prefs[Keys.SNN_FAMILIAR_PERCENT] ?: com.example.visualrecorder.settings.AiTuning.DEFAULT_SNN_FAMILIAR_PERCENT
            ),
            keepScreenOn = prefs[Keys.KEEP_SCREEN_ON] ?: RecorderSettings.DEFAULT_KEEP_SCREEN_ON,
            videoTargetWidth = if (hasTarget) rawWidth else 0,
            videoTargetHeight = if (hasTarget) rawHeight else 0,
            storageLimitMb = (prefs[Keys.STORAGE_LIMIT_MB] ?: RecorderSettings.DEFAULT_STORAGE_LIMIT_MB)
                .coerceAtLeast(0),
            recordAudio = prefs[Keys.RECORD_AUDIO] ?: RecorderSettings.DEFAULT_RECORD_AUDIO,
            captureMode = CaptureMode.fromStored(prefs[Keys.CAPTURE_MODE]),
            aiEnabled = prefs[Keys.AI_ENABLED] ?: RecorderSettings.DEFAULT_AI_ENABLED,
            faceRecognition = prefs[Keys.FACE_RECOGNITION] ?: RecorderSettings.DEFAULT_FACE_RECOGNITION,
            speakerRecognition = prefs[Keys.SPEAKER_RECOGNITION] ?: RecorderSettings.DEFAULT_SPEAKER_RECOGNITION,
            powerGuardEnabled = prefs[Keys.POWER_GUARD_ENABLED] ?: RecorderSettings.DEFAULT_POWER_GUARD_ENABLED,
            powerGuardMode = RecorderSettings.normalizePowerGuardMode(prefs[Keys.POWER_GUARD_MODE]),
            tempGuardEnabled = prefs[Keys.TEMP_GUARD_ENABLED] ?: RecorderSettings.DEFAULT_TEMP_GUARD_ENABLED,
            hiveEnabled = prefs[Keys.HIVE_ENABLED] ?: false,
            cameraId = prefs[Keys.CAMERA_ID]?.trim().orEmpty(),
            pushUrl = prefs[Keys.PUSH_URL] ?: "",
            monitorSegmentSec = RecorderSettings.normalizeMonitorSegment(
                prefs[Keys.MONITOR_SEGMENT_SEC] ?: RecorderSettings.DEFAULT_MONITOR_SEGMENT
            )
        )
    }

    suspend fun setSampleInterval(sec: Int) {
        context.settingsDataStore.edit {
            it[Keys.SAMPLE_INTERVAL] = sec.coerceIn(RecorderSettings.MIN_INTERVAL, RecorderSettings.MAX_INTERVAL)
        }
    }

    suspend fun setRecordDuration(sec: Int) {
        context.settingsDataStore.edit {
            it[Keys.RECORD_DURATION] = sec.coerceIn(RecorderSettings.MIN_DURATION, RecorderSettings.MAX_DURATION)
        }
    }

    suspend fun setTuning(tuning: com.example.visualrecorder.settings.AiTuning) {
        context.settingsDataStore.edit { prefs ->
            prefs[Keys.SPEAKER_MIN_SECONDS] = tuning.speakerMinSeconds
            prefs[Keys.SPEAKER_DB] = tuning.speakerLoudnessDb
            prefs[Keys.FACE_MATCH_PERCENT] = tuning.faceMatchPercent
            prefs[Keys.YOLO_CONF_PERCENT] = tuning.yoloConfidencePercent
            prefs[Keys.SNN_FAMILIAR_PERCENT] = tuning.snnFamiliarPercent
        }
    }

    suspend fun setCompareMethod(method: com.example.visualrecorder.settings.CompareMethod) {
        context.settingsDataStore.edit { prefs -> prefs[Keys.COMPARE_METHOD] = method.key }
    }

    suspend fun setSimilarityThreshold(percent: Int) {
        context.settingsDataStore.edit {
            it[Keys.THRESHOLD] = percent.coerceIn(RecorderSettings.MIN_THRESHOLD, RecorderSettings.MAX_THRESHOLD)
        }
    }

    suspend fun setKeepScreenOn(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.KEEP_SCREEN_ON] = enabled }
    }

    suspend fun setVideoTarget(width: Int, height: Int) {
        val valid = width > 0 && height > 0
        context.settingsDataStore.edit {
            it[Keys.VIDEO_TARGET_WIDTH] = if (valid) width else 0
            it[Keys.VIDEO_TARGET_HEIGHT] = if (valid) height else 0
        }
    }

    suspend fun setRecordAudio(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.RECORD_AUDIO] = enabled }
    }

    /** 切换采集模式（只看 / 视听 / 只听）。 */
    suspend fun setPushUrl(url: String) {
        context.settingsDataStore.edit { prefs -> prefs[Keys.PUSH_URL] = url.trim() }
    }

    suspend fun setAiEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.AI_ENABLED] = enabled }
    }

    /** 认人开关：只影响「认出是谁」，不影响「数脸」。 */
    suspend fun setFaceRecognition(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.FACE_RECOGNITION] = enabled }
    }

    /** 声纹开关：只影响「判谁在说话」，录音录像照旧。 */
    suspend fun setSpeakerRecognition(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.SPEAKER_RECOGNITION] = enabled }
    }

    suspend fun setCaptureMode(mode: CaptureMode) {
        context.settingsDataStore.edit { it[Keys.CAPTURE_MODE] = mode.storedValue }
    }

    suspend fun setMonitorSegmentSec(sec: Int) {
        context.settingsDataStore.edit {
            it[Keys.MONITOR_SEGMENT_SEC] = RecorderSettings.normalizeMonitorSegment(sec)
        }
    }

    suspend fun setStorageLimitMb(limitMb: Int) {
        context.settingsDataStore.edit {
            it[Keys.STORAGE_LIMIT_MB] = limitMb.coerceAtLeast(0)
        }
    }

    suspend fun setPowerGuardEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.POWER_GUARD_ENABLED] = enabled }
    }

    suspend fun setPowerGuardMode(mode: String) {
        context.settingsDataStore.edit {
            it[Keys.POWER_GUARD_MODE] = RecorderSettings.normalizePowerGuardMode(mode)
        }
    }

    suspend fun setTempGuardEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.TEMP_GUARD_ENABLED] = enabled }
    }

    suspend fun setHiveEnabled(enabled: Boolean) {
        context.settingsDataStore.edit { it[Keys.HIVE_ENABLED] = enabled }
    }

    /** 保存设置页选中的摄像头 ID；空串 = 默认后置主摄。 */
    suspend fun setCameraId(id: String) {
        context.settingsDataStore.edit { it[Keys.CAMERA_ID] = id.trim() }
    }
}
