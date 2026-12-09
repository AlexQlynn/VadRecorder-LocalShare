package com.vadrecorder.app.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.vadrecorder.app.Prefs
import java.io.File
import java.util.Locale

/**
 * 自定义保存位置：用户用系统文件选择器（ACTION_OPEN_DOCUMENT_TREE）挑一个目录，
 * 我们拿到可持久化的 tree Uri，之后每完成一个分段就在该目录下按
 * yyyyMMdd/ 复制一份，和本地「每日一个文件夹」的层级完全一致。
 *
 * 用纯 framework 的 DocumentsContract 实现，不依赖 androidx.documentfile，
 * 因此零新增依赖。App 内部仍保留一份主文件用于上传与崩溃恢复
 * （见 README「自定义保存位置」）。
 */
object ExternalStore {

    private const val TAG = "ExternalStore"
    private val DIR_MIME = DocumentsContract.Document.MIME_TYPE_DIR
    private val PROJECTION = arrayOf(
        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
        DocumentsContract.Document.COLUMN_MIME_TYPE
    )

    fun isConfigured(context: Context) = Prefs.outputTreeUri(context).isNotEmpty()

    /** 给界面看的当前保存位置描述 */
    fun description(context: Context): String {
        val raw = Prefs.outputTreeUri(context)
        if (raw.isEmpty()) return "应用专属目录 / Recordings / yyyyMMdd"
        val id = runCatching {
            DocumentsContract.getTreeDocumentId(Uri.parse(raw))
        }.getOrNull() ?: return "自定义目录"
        val path = Uri.decode(id.substringAfter(':', id))
        return "自定义目录 / $path / yyyyMMdd"
    }

    /**
     * 把已收尾的文件复制到 <选定根目录>/<day>/ 下。
     * @return 成功时返回新建文档的 Uri（调用方据此删除本地副本，做到「只在自定义位置保存」）；
     *         失败返回 null（调用方保留本地文件作为兜底，不丢数据）。
     */
    fun copyCompleted(context: Context, file: File, day: String): Uri? {
        val raw = Prefs.outputTreeUri(context)
        if (raw.isEmpty()) {
            Log.w(TAG, "未配置自定义保存位置，跳过复制")
            return null
        }
        if (!file.isFile) {
            Log.w(TAG, "源文件不存在，跳过复制：${file.name}")
            return null
        }
        return try {
            val resolver = context.contentResolver
            val tree = Uri.parse(raw)
            val dayDir = ensureDayDir(resolver, tree, day)
            if (dayDir == null) {
                Log.e(TAG, "自定义位置：无法在选中目录下创建/定位 $day 子目录（tree=$raw）")
                return null
            }
            val ext = file.extension.lowercase(Locale.US)
            val mime = mimeOf(ext)

            var displayName = file.name
            var n = 2
            while (findChild(resolver, tree, dayDir, displayName) != null && n < 1000) {
                displayName = "${file.nameWithoutExtension}-$n.$ext"
                n++
            }
            val doc = DocumentsContract.createDocument(resolver, dayDir, mime, displayName)
            if (doc == null) {
                Log.e(TAG, "自定义位置：createDocument 返回 null，无法创建文件 $displayName")
                return null
            }
            val out = resolver.openOutputStream(doc, "w")
            if (out == null) {
                Log.e(TAG, "自定义位置：openOutputStream 返回 null，无法写入 $displayName")
                return null
            }
            out.use { o ->
                file.inputStream().use { input -> input.copyTo(o, 64 * 1024) }
            }
            Log.i(TAG, "已复制到自定义位置：$day/$displayName")
            doc
        } catch (e: Exception) {
            Log.e(TAG, "复制到自定义位置失败（${e.javaClass.simpleName}: ${e.message}）", e)
            null
        }
    }

    private fun ensureDayDir(
        resolver: android.content.ContentResolver, tree: Uri, day: String
    ): Uri? {
        // 同名项必须是文件夹才能复用，否则换个名字会让层级乱掉
        findChild(resolver, tree, tree, day, requireDir = true)?.let { return it }
        // 在树的根目录下创建子目录：父文档 Uri 必须用 buildDocumentUriUsingTree 构造，
        // 直接把 tree Uri 当父文档传入在部分机型/提供器上会静默失败，导致复制永远不生效。
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree)
        )
        return runCatching {
            DocumentsContract.createDocument(resolver, rootUri, DIR_MIME, day)
        }.onFailure {
            Log.e(TAG, "自定义位置：创建 $day 子目录失败（${it.javaClass.simpleName}: ${it.message}）")
        }.getOrNull()
    }

    /** 在 parent 下按显示名查找子项；parent 可以是 tree Uri 本身 */
    private fun findChild(
        resolver: android.content.ContentResolver,
        tree: Uri,
        parent: Uri,
        name: String,
        requireDir: Boolean = false
    ): Uri? {
        val parentId = if (parent == tree) {
            DocumentsContract.getTreeDocumentId(tree)
        } else {
            DocumentsContract.getDocumentId(parent)
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        return resolver.query(children, PROJECTION, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val mime = c.getString(2) ?: ""
                if (c.getString(1) == name && (!requireDir || mime == DIR_MIME)) {
                    val id = c.getString(0)
                    return@use DocumentsContract.buildDocumentUriUsingTree(tree, id)
                }
            }
            null
        }
    }

    private fun mimeOf(ext: String): String = when (ext) {
        "m4a" -> "audio/x-m4a"
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        else -> "application/octet-stream"
    }
}
