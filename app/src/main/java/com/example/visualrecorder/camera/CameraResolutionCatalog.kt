package com.example.visualrecorder.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaRecorder
import android.util.Size

/** 本机主摄可录制的一档分辨率。fps 取设备声明的最高帧率上界，只用于粗略估算。 */
data class CameraResolutionOption(
    val width: Int,
    val height: Int,
    val fps: Int,
    /** 档位名，如 "4K" / "1080p" / "720p" / "480p"；未知档位为空串。 */
    val tierLabel: String = ""
)

/**
 * 读取"可以真正录出来"的分辨率档位。
 *
 * 为什么不再把所有原始尺寸都列出来：
 * 相机报告的 getOutputSizes(MediaRecorder) 里既有 4000×3000 这类**拍照**尺寸，
 * 也有录像管线其实不支持的尺寸。用户选了它们，录像时会被 CameraX 回退，
 * 界面就出现「该分辨率不可用」。所以这里只保留与 CameraX 质量档一一对应的尺寸：
 * 4K / 1080p / 720p / 480p（含 720×480、640×480 两种横向 480p）。
 *
 * 只列确实存在的档；缺哪档就不显示哪档，绝不"伪造"一个看起来正常的档位。
 */
object CameraResolutionCatalog {

    private data class Tier(val label: String, val sizes: List<Size>)

    private val TIERS = listOf(
        Tier("4K", listOf(Size(3840, 2160))),
        Tier("1080p", listOf(Size(1920, 1080))),
        Tier("720p", listOf(Size(1280, 720))),
        Tier("480p", listOf(Size(720, 480), Size(640, 480)))
    )

    fun probe(context: Context, cameraId: String = ""): List<CameraResolutionOption> = runCatching {
        val manager = context.applicationContext
            .getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return@runCatching emptyList()
        val entries = manager.cameraIdList.mapNotNull { id ->
            runCatching { id to manager.getCameraCharacteristics(id) }.getOrNull()
        }
        if (entries.isEmpty()) return@runCatching emptyList()

        // 指定了 cameraId 就优先用那颗；空或找不到时退回原来的「后置优先」逻辑。
        val primary = (if (cameraId.isNotBlank()) {
            entries.firstOrNull { it.first == cameraId }?.second
        } else {
            null
        }) ?: entries.firstOrNull { (_, ch) ->
            ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        }?.second ?: entries.first().second

        val map = primary.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?: return@runCatching emptyList()
        val supported = map.getOutputSizes(MediaRecorder::class.java)
            ?.toList()
            .orEmpty()
            .filter { it.width > 0 && it.height > 0 }
        if (supported.isEmpty()) return@runCatching emptyList()

        val fps = primary
            .get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.maxOfOrNull { it.upper }
            ?.coerceIn(1, 120)
            ?: 30

        // 逐档找"严格相等"的尺寸（含横竖互换）；找到就用它，找不到整档跳过。
        val result = ArrayList<CameraResolutionOption>(TIERS.size)
        for (tier in TIERS) {
            val hit = tier.sizes.firstOrNull { candidate ->
                supported.any { size ->
                    (size.width == candidate.width && size.height == candidate.height) ||
                        (size.width == candidate.height && size.height == candidate.width)
                }
            } ?: continue
            result.add(
                CameraResolutionOption(
                    width = hit.width,
                    height = hit.height,
                    fps = fps,
                    tierLabel = tier.label
                )
            )
        }
        result
    }.getOrDefault(emptyList())

    /** 本机可录档位里像素数最小的一档；探不到时返回 null。 */
    fun smallestNative(context: Context, cameraId: String = ""): CameraResolutionOption? =
        probe(context, cameraId).minByOrNull { it.width.toLong() * it.height }

    /**
     * 把用户选择的目标尺寸映射成相机真正该录的尺寸。
     *
     * 用户选的是比本机最小原生档更小的「需压缩」档时，相机仍按最小原生档录制；
     * 其余情况保持原目标（自动为 00）。这样 CameraX 永远不会收到它不支持的尺寸。
     */
    fun recordingTargetFor(
        context: Context,
        requestedWidth: Int,
        requestedHeight: Int,
        cameraId: String = ""
    ): Pair<Int, Int> {
        if (requestedWidth <= 0 || requestedHeight <= 0) return 0 to 0
        val options = probe(context, cameraId)
        if (options.isEmpty()) return requestedWidth to requestedHeight
        val exactNative = options.any {
            it.width == requestedWidth && it.height == requestedHeight
        }
        if (exactNative) return requestedWidth to requestedHeight
        val smallest = options.minByOrNull { it.width.toLong() * it.height }
            ?: return requestedWidth to requestedHeight
        val requestedArea = requestedWidth.toLong() * requestedHeight
        val smallestArea = smallest.width.toLong() * smallest.height
        val fitsInside = requestedWidth <= smallest.width && requestedHeight <= smallest.height
        if (fitsInside && requestedArea < smallestArea) {
            return smallest.width to smallest.height
        }
        // 用户挑的是"设备原生但不在四档里"的尺寸（例如 1440×1080）：
        // 取"面积不小于它的最小可录档"来录，录完再压到它——这样 CameraX 不会收到不支持的尺寸；
        // 若比最大档还大（压不下去），就退回最大档，交给上层判断"无需压缩"。
        val sorted = options.sortedBy { it.width.toLong() * it.height }
        val enough = sorted.firstOrNull { it.width.toLong() * it.height >= requestedArea }
        val picked = enough ?: sorted.lastOrNull() ?: return requestedWidth to requestedHeight
        return picked.width to picked.height
    }
}

