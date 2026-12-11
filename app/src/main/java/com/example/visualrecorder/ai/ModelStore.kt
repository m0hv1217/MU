package com.example.visualrecorder.ai

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File

/** 已导入手机的一个模型文件。 */
data class ModelFile(
    val file: File
) {
    val name: String get() = file.name
    val sizeBytes: Long get() = file.length()
    val kind: String
        get() = when (file.extension.lowercase()) {
            "tflite" -> "TFLite"
            "onnx" -> "ONNX"
            "pt" -> "PyTorch（手机不能直接跑，需转 ONNX/TFLite）"
            else -> file.extension.uppercase().ifBlank { "未知" }
        }
    val runnable: Boolean get() = file.extension.lowercase() in setOf("tflite", "onnx")
}

/**
 * 模型的落地方式：全部复制进应用私有目录 `files/models/`。
 *
 * 为什么不直接扫外部文件夹：安卓 11+ 里直接按路径读 Download/Movies 里别人的文件
 * 需要额外授权，而"复制进来"这条路对用户最省事，也不依赖任何存储权限。
 */
class ModelStore(private val context: Context) {

    private val dir: File get() = File(context.filesDir, "models").apply { mkdirs() }

    fun list(): List<ModelFile> = dir.listFiles()
        ?.filter { it.isFile && it.length() > 0 }
        ?.sortedBy { it.name.lowercase() }
        ?.map { ModelFile(it) }
        .orEmpty()

    /** 从一个 content:// Uri 导入（系统文件选择器给的就是这种）。 */
    fun importFromUri(uri: Uri, displayName: String?): Result<ModelFile> = runCatching {
        val name = (displayName ?: uri.lastPathSegment ?: "model.bin").substringAfterLast('/')
        val target = uniqueTarget(name)
        context.contentResolver.openInputStream(uri)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
        } ?: error("打不开所选文件")
        if (target.length() <= 0L) {
            target.delete()
            error("文件是空的")
        }
        Log.i(TAG, "已导入模型：${target.name}（${target.length()} 字节）")
        ModelFile(target)
    }

    /** 把某个文件夹里所有 .onnx / .tflite 都复制进来，返回成功导入的列表。 */
    fun importFromTree(treeUri: Uri): Result<List<ModelFile>> = runCatching {
        val docId = android.provider.DocumentsContract.getTreeDocumentId(treeUri)
        val childrenUri = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val projection = arrayOf(
            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val imported = ArrayList<ModelFile>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(0) ?: continue
                val documentId = cursor.getString(1) ?: continue
                val mime = cursor.getString(2)
                if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) continue
                val ext = name.substringAfterLast('.', "").lowercase()
                if (ext != "onnx" && ext != "tflite") continue
                val fileUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                importFromUri(fileUri, name).getOrNull()?.let { imported.add(it) }
            }
        }
        imported
    }

    fun delete(model: ModelFile): Boolean = runCatching { model.file.delete() }.getOrDefault(false)

    private fun uniqueTarget(name: String): File {
        val safe = name.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        var candidate = File(dir, safe)
        if (!candidate.exists()) return candidate
        val base = safe.substringBeforeLast('.', safe)
        val ext = safe.substringAfterLast('.', "")
        var index = 2
        while (candidate.exists()) {
            candidate = File(dir, if (ext.isBlank()) "$base-$index" else "$base-$index.$ext")
            index++
        }
        return candidate
    }

    companion object {
        private const val TAG = "ModelStore"
    }
}
