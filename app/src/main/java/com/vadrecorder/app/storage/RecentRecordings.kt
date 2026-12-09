package com.vadrecorder.app.storage

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.vadrecorder.app.Prefs
import com.vadrecorder.app.RecordingItem
import com.vadrecorder.app.audio.AudioTypes
import com.vadrecorder.app.util.AudioProbe
import java.io.File

/**
 * 主界面「最近录音」的轻量数据源。
 *
 * 与 [com.vadrecorder.app.FileListActivity] 的完整 loadList() 刻意分开：那套会做
 * 崩溃恢复、扫描全部日期目录、逐文件解析音频时长，适合文件列表页，但**不适合主界面**——
 * 7×24 录音后文件可能几百上千个，每次回前台都全量扫一遍会直接把刚修好的耗电问题带回来。
 *
 * 这里的约束：
 *  - 只读最近 2 个日期目录（默认本地 + 自定义 SAF 目录各一份），不递归全量遍历；
 *  - 只对最终入选的最多 [limit] 个文件解析音频时长（其余文件不读音频头），
 *    让主界面行元信息「大小 · 时长」与文件列表完全一致，同时把开销压到最低；
 *  - 排除临时文件（.part / .parts / .orphan / -REC-）与隐藏文件，只显示已完成录音；
 *  - 合并本地与 SAF 镜像后按修改时间倒序去重，取前 [limit] 个。
 *
 * 刷新时机由 MainActivity 控制：仅 onResume 与「停止录音」后各一次，绝不轮询。
 *
 * 返回 [RecordingItem]（与文件列表共用的顶层模型），因此主界面能直接复用同一个
 * `file_list_item.xml` 行样式、同一个云同步 key、以及同一套长按菜单动作。
 */
object RecentRecordings {

    /** 内部候选：需按修改时间排序，但 [RecordingItem] 本身不含 modified 字段 */
    private data class Candidate(val item: RecordingItem, val modified: Long)

    fun load(context: Context, limit: Int = 3): List<RecordingItem> {
        val byName = LinkedHashMap<String, Candidate>()

        // ---- 1. 自定义 SAF 保存位置：只取最近 2 个日期目录（先收集，去重时本地覆盖它）----
        val treeRaw = Prefs.outputTreeUri(context)
        if (treeRaw.isNotEmpty()) {
            runCatching {
                val tree = DocumentFile.fromTreeUri(context, Uri.parse(treeRaw))
                    ?: return@runCatching
                val days = tree.listFiles()
                    .filter { it.isDirectory && isDayDir(it.name ?: "") }
                    .sortedByDescending { it.name }
                    .take(2)
                for (dir in days) {
                    val day = dir.name ?: ""
                    for (f in dir.listFiles()) {
                        val n = f.name ?: continue
                        if (!f.isFile || !isCompleted(n)) continue
                        val u = f.uri
                        byName[n] = Candidate(
                            RecordingItem(
                                key = u.toString(),
                                file = null,
                                uri = u,
                                name = n,
                                dayKey = day,
                                sizeBytes = f.length(),
                                durationMs = 0L   // 入选后统一解析，避免全量读音频头
                            ),
                            f.lastModified()
                        )
                    }
                }
            }
        }

        // ---- 2. 默认本地目录：只取最近 2 个日期目录（同名覆盖 SAF 镜像，与列表页一致）----
        val root = PartRecovery.outputRoot(context)
        if (root.isDirectory) {
            val days = root.listFiles()
                ?.filter { it.isDirectory && isDayDir(it.name) }
                ?.sortedByDescending { it.name }
                ?.take(2) ?: emptyList()
            for (dir in days) {
                dir.listFiles()?.forEach { f ->
                    if (f.isFile && isCompleted(f.name)) {
                        byName[f.name] = Candidate(
                            RecordingItem(
                                key = f.absolutePath,
                                file = f,
                                uri = null,
                                name = f.name,
                                dayKey = dir.name,
                                sizeBytes = f.length(),
                                durationMs = 0L
                            ),
                            f.lastModified()
                        )
                    }
                }
            }
        }

        // ---- 3. 按修改时间倒序取前 limit 个；仅对这几个解析时长 ----
        return byName.values
            .sortedByDescending { it.modified }
            .take(limit)
            .map { c ->
                val item = c.item
                val dur = AudioProbe.durationMs(context, item.file, item.uri)
                item.copy(durationMs = dur)
            }
    }

    private fun isDayDir(name: String) =
        name.length == 8 && name.all { it.isDigit() }

    /** 只保留「已完成、可播放」的正式录音，排除正在写入的临时文件 */
    private fun isCompleted(name: String): Boolean {
        if (name.startsWith(".")) return false
        if (name.endsWith(".part") || name.contains(".orphan") || name.contains("-REC-")) {
            return false
        }
        return AudioTypes.isSupported(name)
    }
}
