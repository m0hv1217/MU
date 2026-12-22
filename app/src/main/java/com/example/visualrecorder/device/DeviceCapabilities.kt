package com.example.visualrecorder.device

import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.os.Build
import android.util.Size
import com.example.visualrecorder.camera.CameraResolutionCatalog

/** 一台设备的"能做哪些事"清单，给蜂群/分工和换机排查用。 */
data class DeviceCapabilities(
    val cameras: List<CameraCapability>,
    val sensorNames: List<String>,
    val hasMicrophone: Boolean,
    val abis: List<String>,
    val sdkInt: Int,
    val recordTiers: List<String>
) {
    fun asSummaryText(): String = buildString {
        appendLine("设备：${Build.MANUFACTURER} ${Build.MODEL}（安卓 ${Build.VERSION.RELEASE} / SDK $sdkInt）")
        appendLine("处理器架构：${abis.joinToString("、").ifBlank { "未知" }}")
        appendLine()
        appendLine("摄像头：${cameras.size} 个")
        cameras.forEach { cam ->
            appendLine("  · ${cam.label}：原生可录 ${cam.nativeSizes.size} 档")
            cam.nativeSizes.take(6).forEach { s -> appendLine("      ${s.width}×${s.height}") }
            if (cam.nativeSizes.size > 6) appendLine("      ……等共 ${cam.nativeSizes.size} 档")
        }
        appendLine()
        appendLine("当前可选录像档位：${recordTiers.joinToString("、").ifBlank { "未探测到" }}")
        appendLine()
        appendLine("麦克风：${if (hasMicrophone) "有" else "没有"}")
        appendLine("传感器：${sensorNames.size} 个")
        sensorNames.take(12).forEach { appendLine("  · $it") }
        if (sensorNames.size > 12) appendLine("  ……等共 ${sensorNames.size} 个")
    }
}

data class CameraCapability(
    val label: String,
    val nativeSizes: List<Size>
)

object DeviceCapabilitiesProbe {

    /** 所选摄像头（空或找不到时退回后置优先）能录的原生尺寸，按面积从大到小，已去重。 */
    fun primaryNativeSizes(context: Context, cameraId: String = ""): List<Size> {
        val manager = context.applicationContext
            .getSystemService(Context.CAMERA_SERVICE) as? CameraManager ?: return emptyList()
        val entries = manager.cameraIdList.mapNotNull { id ->
            runCatching { id to manager.getCameraCharacteristics(id) }.getOrNull()
        }
        if (entries.isEmpty()) return emptyList()
        val primary = (if (cameraId.isNotBlank()) {
            entries.firstOrNull { it.first == cameraId }?.second
        } else {
            null
        }) ?: entries.firstOrNull { (_, ch) ->
            ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }?.second ?: entries.first().second
        return primary.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(MediaRecorder::class.java)
            ?.toList()
            .orEmpty()
            .filter { it.width > 0 && it.height > 0 }
            .distinctBy { "${it.width}x${it.height}" }
            .sortedByDescending { it.width.toLong() * it.height }
    }

    fun collect(context: Context, cameraId: String = ""): DeviceCapabilities {
        val app = context.applicationContext
        val cameras = runCatching { readCameras(app) }.getOrDefault(emptyList())
        val sensors = runCatching { readSensors(app) }.getOrDefault(emptyList())
        val hasMic = app.packageManager.hasSystemFeature(PackageManager.FEATURE_MICROPHONE)
        val tiers = runCatching {
            CameraResolutionCatalog.probe(app, cameraId).map { it.tierLabel.ifBlank { "${it.width}×${it.height}" } }
        }.getOrDefault(emptyList())
        return DeviceCapabilities(
            cameras = cameras,
            sensorNames = sensors,
            hasMicrophone = hasMic,
            abis = Build.SUPPORTED_ABIS.toList(),
            sdkInt = Build.VERSION.SDK_INT,
            recordTiers = tiers
        )
    }

    private fun readCameras(context: Context): List<CameraCapability> {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return emptyList()
        val result = ArrayList<CameraCapability>()
        manager.cameraIdList.forEach { id ->
            val characteristics = runCatching { manager.getCameraCharacteristics(id) }.getOrNull() ?: return@forEach
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING)
            val label = when (facing) {
                CameraCharacteristics.LENS_FACING_BACK -> "后置（编号 $id）"
                CameraCharacteristics.LENS_FACING_FRONT -> "前置（编号 $id）"
                else -> "其它（编号 $id）"
            }
            val sizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(MediaRecorder::class.java)
                ?.toList()
                .orEmpty()
                .filter { it.width > 0 && it.height > 0 }
                .distinctBy { "${it.width}x${it.height}" }
                .sortedByDescending { it.width.toLong() * it.height }
            result.add(CameraCapability(label, sizes))
        }
        return result
    }

    private fun readSensors(context: Context): List<String> {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return emptyList()
        return manager.getSensorList(Sensor.TYPE_ALL).map { sensor ->
            val type = when (sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> "加速度"
                Sensor.TYPE_GYROSCOPE -> "陀螺仪"
                Sensor.TYPE_MAGNETIC_FIELD -> "磁力"
                Sensor.TYPE_LIGHT -> "光线"
                Sensor.TYPE_PROXIMITY -> "距离"
                Sensor.TYPE_PRESSURE -> "气压"
                Sensor.TYPE_GRAVITY -> "重力"
                Sensor.TYPE_ROTATION_VECTOR -> "旋转矢量"
                Sensor.TYPE_STEP_COUNTER -> "计步"
                Sensor.TYPE_HEART_RATE -> "心率"
                Sensor.TYPE_AMBIENT_TEMPERATURE -> "环境温度"
                Sensor.TYPE_RELATIVE_HUMIDITY -> "湿度"
                else -> "类型${sensor.type}"
            }
            "$type · ${sensor.name}"
        }
    }
}
