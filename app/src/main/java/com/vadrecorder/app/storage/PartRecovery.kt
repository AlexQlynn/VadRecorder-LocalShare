package com.vadrecorder.app.storage

import android.content.Context
import android.util.Log
import com.vadrecorder.app.RecordingConfig
import com.vadrecorder.app.RecordingState
import com.vadrecorder.app.audio.M4aEncoder
import com.vadrecorder.app.audio.M4aMerger
import com.vadrecorder.app.audio.WavEncoder
import com.vadrecorder.app.ima.ImaUploader
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃恢复：**绝不删除**任何残留录音。
 *
 * 旧实现把进程被杀后留下的 .part 文件直接 delete 掉，这正是「强退再打开数据就没了」
 * 的直接原因。现在所有残留都会被修复成完整可播放文件、按起止时间命名、
 * 加入 IMA 上传队列，并复制到用户自定义保存位置：
 *
 *  - WAV  .part   -> 按文件真实长度重写 RIFF/data 长度 -> 重命名
 *  - MP3  .part   -> 流式容器无需收尾，直接重命名
 *  - M4A  .parts/ -> ADTS .aac 分片（无 moov 依赖），remux 合并成标准 MP4；
 *                    截断的最后一片也能被 MediaExtractor 逐帧读到，绝不产出损坏文件；
 *                    合并失败则逐个另存为 .orphan-N.m4a（本身可播放，数据不丢）
 *  - *.orphan-N.m4a -> remux 兜底留下的完整分片，直接命名
 *
 * 调用时机都选在「当前录音还没创建文件」的时刻（进程启动 / 录音循环开头），
 * 再加 1.5 秒 mtime 保护，确保不会误处理正在写入的活跃文件。
 */
object PartRecovery {

    private const val TAG = "PartRecovery"
    private const val PART_SUFFIX = ".part"
    private const val DEFAULT_RATE = 16000
    private val hmFmt = SimpleDateFormat("HHmm", Locale.US)

    fun outputRoot(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "Recordings")
    }

    /** @return 本次恢复出的文件数量 */
    fun recover(context: Context, minAgeMs: Long = 1500L): Int {
        val root = outputRoot(context)
        if (!root.isDirectory) return 0
        val now = System.currentTimeMillis()
        var count = 0

        for (dir in root.listFiles()?.filter { it.isDirectory } ?: return 0) {
            val day = dir.name
            val entries = dir.listFiles() ?: continue

            // ---- A. M4A 分片目录 ----
            for (pd in entries.filter { it.isDirectory && isPartsDir(it.name) }) {
                val parts = pd.listFiles()
                    ?.filter {
                        it.isFile && isShard(it.name)
                    }
                    ?.sortedBy { it.name } ?: emptyList()
                if (parts.isEmpty()) {
                    pd.deleteRecursively()
                    continue
                }
                val endWall = parts.maxOf { it.lastModified() }
                if (now - endWall < minAgeMs) continue       // 正在写入，属于当前录音
                val stem = stemFromPartsDir(pd.name) ?: continue
                val base = baseName(stem, endWall) ?: continue
                val target = uniqueTarget(dir, base, "m4a")
                val produced = if (M4aMerger.merge(parts, target)) {
                    listOf(target)
                } else {
                    M4aMerger.splitFallback(parts, dir, base, "m4a")
                }
                if (produced.isNotEmpty()) {
                    pd.deleteRecursively()
                    // 删除与分片目录同名的空 .m4a.part 容器文件，避免留下 0 字节垃圾
                    val container =
                        File(pd.parentFile, pd.name.removeSuffix(M4aEncoder.PARTS_SUFFIX))
                    if (container.isFile && container.length() <= 0L) container.delete()
                    produced.forEach { onRecovered(context, it, day); count++ }
                }
            }

            // ---- B. .part 文件（WAV / MP3；M4A 的 .part 只是空容器，跳过）----
            for (f in entries.filter { it.isFile && it.name.endsWith(PART_SUFFIX) }) {
                if (now - f.lastModified() < minAgeMs) continue
                val stem = f.name.removeSuffix(PART_SUFFIX)
                val meta = parseStem(stem) ?: continue
                // M4A 的 .part 只是个空容器，真实音频在 .parts 分片目录里已由 A 段合并；
                // 就算独立存在（从未写入分片）也只是 0 字节，重命名会变成无法播放的损坏文件。
                if (meta.ext == "m4a") continue
                // 远小于一个最小合法音频（WAV 头都不到）的残留直接丢弃，避免产出垃圾文件
                if (f.length() < 44) continue
                val base = baseName(stem, f.lastModified()) ?: continue
                if (meta.ext == "wav") WavEncoder.fixHeader(f, meta.rate)
                val target = uniqueTarget(dir, base, meta.ext)
                if (f.renameTo(target)) {
                    onRecovered(context, target, day)
                    count++
                } else {
                    Log.w(TAG, "重命名失败，保留原文件：${f.name}")
                }
            }

            // ---- C. remux 失败兜底留下的完整分片 ----
            for (f in entries.filter {
                it.isFile && it.name.contains(".orphan-") && it.name.endsWith(".m4a")
            }) {
                if (now - f.lastModified() < minAgeMs) continue
                val stem = f.name.substringBefore(".orphan-")
                val base = baseName(stem, f.lastModified()) ?: continue
                val target = uniqueTarget(dir, base, "m4a")
                if (f.renameTo(target)) {
                    onRecovered(context, target, day)
                    count++
                }
            }
        }

        if (count > 0) {
            Log.i(TAG, "共恢复 $count 个上次未保存完的录音文件")
            RecordingState.update { copy(recoveredFiles = recoveredFiles + count) }
        }
        return count
    }

    private data class Meta(val ext: String, val rate: Int)

    /** 临时名格式：yyyyMMdd_HHmm-REC-<会话戳>-<序号>-<采样率>.<ext> */
    private fun parseStem(stem: String): Meta? {
        val ext = stem.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext !in setOf("wav", "mp3", "m4a")) return null
        val rate = stem.substringBeforeLast('.')
            .substringAfterLast('-').toIntOrNull() ?: DEFAULT_RATE
        return Meta(ext, rate.coerceIn(8000, 48000))
    }

    private fun baseName(stem: String, endWall: Long): String? {
        if (stem.length < 13 || stem[8] != '_') return null
        val day = stem.take(8)
        val hm = stem.substring(9, 13)
        if (!day.all { it.isDigit() } || !hm.all { it.isDigit() }) return null
        // 临时名里带 -VAD- 标记（开启人声检测）或恢复出的分片名已带 _VAD 时，
        // 恢复出的正式文件名也追加 _VAD 后缀，与正常收尾保持一致。
        // 旧版残留文件没有标记，回退为不加后缀。
        val vad = stem.contains("-${RecordingConfig.VAD_TEMP_MARK}-") ||
                stem.contains(RecordingConfig.VAD_NAME_SUFFIX)
        val suffix = if (vad) RecordingConfig.VAD_NAME_SUFFIX else ""
        return "${day}_${hm}-${hmFmt.format(Date(endWall))}$suffix"
    }

    private fun stemFromPartsDir(name: String): String? {
        var s = name
        if (s.contains(".parts.orphan-")) s = s.substringBefore(".parts.orphan-")
        s = s.removeSuffix(".parts").removeSuffix(PART_SUFFIX)
        return s.takeIf { it.isNotEmpty() }
    }

    private fun isPartsDir(name: String) =
        name.endsWith(M4aEncoder.PARTS_SUFFIX) || name.contains(".parts.orphan-")

    /** 合并用的分片：ADTS .aac 或旧的 .m4a 分片 */
    private fun isShard(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".aac") || lower.endsWith(".m4a")
    }

    private fun uniqueTarget(dir: File, base: String, ext: String): File {
        var target = File(dir, "$base.$ext")
        var n = 2
        while (target.exists() && n < 1000) {
            target = File(dir, "$base-$n.$ext")
            n++
        }
        return target
    }

    private fun onRecovered(context: Context, target: File, day: String) {
        // 恢复出来的文件同样要复制到自定义位置并上传；配置了自定义位置时，
        // 镜像成功后删除本地副本，保持「只在设置的位置保存、不双份」。
        runCatching {
            val uri = if (ExternalStore.isConfigured(context)) {
                ExternalStore.copyCompleted(context, target, day)
            } else null
            if (uri != null) {
                val name = target.name
                val size = target.length()
                runCatching { ImaUploader.onFileCompleted(context, uri, name, size, 0L) }
                runCatching { target.delete() }
            } else {
                runCatching { ImaUploader.onFileCompleted(context, target, 0L) }
            }
        }
    }
}
