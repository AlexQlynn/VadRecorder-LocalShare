package com.vadrecorder.app

import android.net.Uri
import java.io.File

/**
 * 一个已完成的录音文件（本地 File 或自定义 SAF 位置的 DocumentFile）。
 *
 * 顶层共享模型：文件列表页 [FileListActivity]、主界面「最近录音」、
 * 轻量加载器 [com.vadrecorder.app.storage.RecentRecordings] 全部用它，
 * 保证文件名 / 时长 / 大小 / 云同步 key / 长按动作在两处完全一致。
 *
 * [key] 与 [com.vadrecorder.app.ima.UploadQueue] 的键规则一致：
 * 本地 = 绝对路径，SAF = uri 字符串。
 * [file] 与 [uri] 互斥：本地文件 file 非空、uri 为 null；SAF 反之。
 */
data class RecordingItem(
    val key: String,
    val file: File?,
    val uri: Uri?,
    val name: String,
    val dayKey: String,
    val sizeBytes: Long,
    val durationMs: Long
)
