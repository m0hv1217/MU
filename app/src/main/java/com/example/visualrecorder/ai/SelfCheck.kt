package com.example.visualrecorder.ai

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import org.json.JSONArray

/**
 * 能力自检：不用外部条件（不用真有人、不用等光线），在手机内部造两张测试图，
 * 把「画面活动 / 在线学习 / 检测器是否接入 / 白名单人数」逐项跑一遍，给出可读结论。
 *
 * 为什么要它：在线学习需要"有纹理的画面"才学得动，环境太暗时会一直落在「无纹理 · 不学」，
 * 这种时候没法判断是"环境不合适"还是"代码坏了"。自检用内置纹理图绕开环境，一次就能分清。
 */
object SelfCheck {

    private const val TAG = "SelfCheck"

    data class Item(val name: String, val ok: Boolean, val detail: String)

    suspend fun run(context: Context): List<Item> {
        val results = ArrayList<Item>()

        // ① 画面活动：两张不同的图，第二次应该判“有变化”
        runCatching {
            val a = FrameData(patternJpeg(shift = 0), System.currentTimeMillis(), 320, 240)
            val b = FrameData(patternJpeg(shift = 20), System.currentTimeMillis(), 320, 240)   // 平移一格 = 棋盘反相
            val analyzer = MotionAnalyzer()
            val first = analyzer.analyze(a)
            val second = analyzer.analyze(b)
            val ok = second.label.contains("有活动") || second.label.contains("轻微变化")
            results.add(Item("画面活动（帧差）", ok, "第1次：${first.label}｜第2次：${second.label}"))
        }.onFailure {
            Log.w(TAG, "画面活动自检失败", it)
            results.add(Item("画面活动（帧差）", false, "跑不起来：${it.javaClass.simpleName}"))
        }

        // ② 在线学习：同一张图喂两次，第二次应该“熟悉”
        runCatching {
            val analyzer = SnnMotionAnalyzer(prototypeFile = null)
            val frame = FrameData(patternJpeg(shift = 0), System.currentTimeMillis(), 320, 240)
            val first = analyzer.analyze(frame)
            val second = analyzer.analyze(frame)
            val ok = first.label.contains("新画面") && second.label.contains("熟悉")
            results.add(Item("在线学习（学过就认得）", ok, "第1次：${first.label}｜第2次：${second.label}"))
        }.onFailure {
            Log.w(TAG, "在线学习自检失败", it)
            results.add(Item("在线学习（学过就认得）", false, "跑不起来：${it.javaClass.simpleName}"))
        }

        // ③ 各检测器是否接入
        val ids = AiRegistry.analyzers().map { it.id }
        results.add(
            Item(
                "检测器接入",
                ids.contains("yolo-onnx") && ids.contains("face-scrfd"),
                "已接入：${if (ids.isEmpty()) "无" else ids.joinToString("、")}"
            )
        )

        // ④ 模型文件
        val models = ModelStore(context).list()
        results.add(Item("模型文件", models.isNotEmpty(), models.joinToString("、") { it.name }.ifEmpty { "一个也没有" }))

        // ⑤ 白名单
        val faces = countEntries(File(context.filesDir, "face_whitelist.json"))
        val voices = countEntries(File(context.filesDir, "voice_whitelist.json"))
        results.add(
            Item(
                "白名单",
                faces > 0 || voices > 0,
                "人脸 $faces 人 · 声音 $voices 人" + if (faces == 0 && voices == 0) "（空着只数数量、不认人）" else ""
            )
        )

        return results
    }

    /** 造一张有结构、且有位移的测试图（棋盘格 + 斜线），保证"有纹理"。 */
    private fun patternJpeg(shift: Int): ByteArray {
        val width = 320
        val height = 240
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(40, 60, 80))
        val light = Paint().apply { color = Color.rgb(230, 230, 225) }
        val dark = Paint().apply { color = Color.rgb(30, 35, 40) }
        val cell = 20
        var y = 0
        var row = 0
        while (y < height) {
            var x = -cell + (shift % (cell * 2))
            var col = row
            while (x < width) {
                canvas.drawRect(
                    x.toFloat(), y.toFloat(), (x + cell).toFloat(), (y + cell).toFloat(),
                    if (col % 2 == 0) light else dark
                )
                x += cell
                col++
            }
            y += cell
            row++
        }
        val line = Paint().apply {
            color = Color.rgb(255, 120, 40)
            strokeWidth = 6f
        }
        canvas.drawLine(0f, 0f, width.toFloat(), height.toFloat(), line)
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bitmap.recycle()
        return out.toByteArray()
    }

    private fun countEntries(file: File): Int = runCatching {
        if (!file.exists()) 0 else JSONArray(file.readText()).length()
    }.getOrDefault(0)
}
