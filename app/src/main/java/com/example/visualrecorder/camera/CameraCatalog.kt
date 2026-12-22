package com.example.visualrecorder.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.util.Log
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 本机一颗可被 CameraX 绑定的摄像头。lensFacing 取值与 CameraCharacteristics.LENS_FACING_* 一致。 */
data class CameraOption(
    val id: String,
    val lensFacing: Int,
    val label: String,
    val equivFocalMm: Int?,
    val focalMm: Float?
)

/**
 * 摄像头目录：枚举本机全部摄像头、生成可读名称，并把设置页选中的 cameraId 解析成 CameraSelector。
 */
object CameraCatalog {

    /** 与 CameraCharacteristics 常量同值；纯函数 labelFor 不依赖 android.*。 */
    const val FACING_FRONT = 0
    const val FACING_BACK = 1
    const val FACING_EXTERNAL = 2

    private const val TAG = "CameraCatalog"
    private const val FULL_FRAME_DIAGONAL_MM = 43.27f

    /**
     * 生成摄像头显示名（纯函数，不 touch android 类型）。
     *
     * 规则（AC-C1/M9）：
     * - 外接 → 「外接 #id」；朝向未知 → 「摄像头 #id」；
     * - 焦距列表只有 1 个且能算出等效焦距：
     *   - 同朝向只有 1 颗 → 「后置/前置摄像头（≈xxmm）」；
     *   - 同朝向多颗 → ≤16mm「超广角」、≥60mm「长焦」、其余「主摄」；
     * - 焦距列表 > 1（logical 多摄）或缺 sensor：不套主摄/超广角/长焦，
     *   写「后置/前置摄像头 #id」（能算就带 ≈xxmm，算不出不带）。
     */
    fun labelFor(
        lensFacing: Int,
        focalCount: Int,
        equivMm: Int?,
        id: String,
        sameFacingCount: Int
    ): String {
        if (lensFacing == FACING_EXTERNAL) return "外接 #$id"
        val facingName = when (lensFacing) {
            FACING_BACK -> "后置"
            FACING_FRONT -> "前置"
            else -> return "摄像头 #$id"
        }
        if (focalCount == 1 && equivMm != null) {
            if (sameFacingCount <= 1) {
                return "${facingName}摄像头（≈${equivMm}mm）"
            }
            val kind = when {
                equivMm <= 16 -> "超广角"
                equivMm >= 60 -> "长焦"
                else -> "主摄"
            }
            return "${facingName}${kind}（≈${equivMm}mm）"
        }
        val focalText = equivMm?.let { "（≈${it}mm）" }.orEmpty()
        return "${facingName}摄像头 #${id}${focalText}"
    }

    /** 枚举本机全部摄像头；任何一步失败返回空列表（界面显示「没读到摄像头」）。 */
    fun enumerate(context: Context): List<CameraOption> = runCatching {
        val manager = context.applicationContext
            .getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@runCatching emptyList()
        val raw = manager.cameraIdList.mapNotNull { id ->
            val characteristics = runCatching { manager.getCameraCharacteristics(id) }
                .getOrNull() ?: return@mapNotNull null
            val facing = characteristics.get(CameraCharacteristics.LENS_FACING) ?: -1
            val focals = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.filter { it.isFinite() && it > 0f }
                .orEmpty()
            val sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val diagonalMm = if (sensorSize != null && sensorSize.width > 0f && sensorSize.height > 0f) {
                hypot(sensorSize.width.toDouble(), sensorSize.height.toDouble())
            } else {
                0.0
            }
            val focalMm = focals.minOrNull()
            val equivMm = if (focalMm != null && diagonalMm > 0.0) {
                (focalMm * FULL_FRAME_DIAGONAL_MM / diagonalMm).roundToInt()
            } else {
                null
            }
            RawCamera(id, facing, focals.size, focalMm, equivMm)
        }
        val facingCounts = raw.groupingBy { it.facing }.eachCount()
        raw.map { cam ->
            CameraOption(
                id = cam.id,
                lensFacing = cam.facing,
                label = labelFor(
                    lensFacing = cam.facing,
                    focalCount = cam.focalCount,
                    equivMm = cam.equivMm,
                    id = cam.id,
                    sameFacingCount = facingCounts[cam.facing] ?: 1
                ),
                equivFocalMm = cam.equivMm,
                focalMm = cam.focalMm
            )
        }.sortedWith(
            compareBy<CameraOption> { facingRank(it.lensFacing) }
                .thenBy { it.equivFocalMm ?: Int.MAX_VALUE }
                .thenBy { it.id.toIntOrNull() ?: Int.MAX_VALUE }
                .thenBy { it.id }
        )
    }.getOrElse {
        Log.w(TAG, "枚举摄像头失败", it)
        emptyList()
    }

    /**
     * 把选中的 cameraId 解析为 CameraSelector。
     * - id 为空 → DEFAULT_BACK_CAMERA；
     * - 非空 → 用 Camera2CameraInfo.cameraId 精确过滤；
     * - provider 非空且 hasCamera(sel) 为 false → 回退 DEFAULT_BACK_CAMERA。
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun resolveSelector(provider: ProcessCameraProvider?, id: String): CameraSelector {
        if (id.isBlank()) return CameraSelector.DEFAULT_BACK_CAMERA
        val selector = CameraSelector.Builder()
            .addCameraFilter { infos ->
                infos.filter { info ->
                    runCatching { Camera2CameraInfo.from(info).cameraId == id }.getOrDefault(false)
                }
            }
            .build()
        if (provider == null) return selector
        val hasSelected = runCatching { provider.hasCamera(selector) }.getOrDefault(false)
        return if (hasSelected) selector else CameraSelector.DEFAULT_BACK_CAMERA
    }

    private fun facingRank(lensFacing: Int): Int = when (lensFacing) {
        FACING_BACK -> 0
        FACING_FRONT -> 1
        else -> 2
    }

    private data class RawCamera(
        val id: String,
        val facing: Int,
        val focalCount: Int,
        val focalMm: Float?,
        val equivMm: Int?
    )
}
