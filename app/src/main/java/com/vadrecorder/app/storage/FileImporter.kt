package com.vadrecorder.app.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.vadrecorder.app.audio.AudioTypes
import com.vadrecorder.app.util.AudioProbe
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 文件导入：把一个外部 content:// 音频（系统文件选择器 / 其它 App 分享）
 * 复制到 App 的 Recordings/yyyyMMdd/ 下，成为和录音平等的「一条文件」。
 *
 * 落到这个目录后，列表扫描、原地播放、分享、重命名、删除、IMA 同步、
 * 长按 VAD 处理 **全部天然复用**，无需为导入文件另建一套数据模型。
 */
object FileImporter {

    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)

    data class Result(
        val success: Boolean,
        val message: String,
        val file: File? = null
    )

    /** 从 Uri 猜一个显示名；拿不到就用带时间戳的兜底名 */
    fun displayNameOf(context: Context, uri: Uri): String {
        val fromProvider = runCatching {
            context.contentResolver.query(
                uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx) else null
                } else null
            }
        }.getOrNull()
        val raw = fromProvider
            ?: uri.lastPathSegment?.substringAfterLast('/')
            ?: "导入音频_${System.currentTimeMillis()}"
        var name = AudioTypes.sanitize(raw)
        // 没有可识别扩展名时，按来源 mime 补一个，保证列表能识别
        if (AudioTypes.extOf(name).isEmpty()) {
            val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull().orEmpty()
            val ext = when {
                mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
                mime.contains("wav") || mime.contains("x-wav") -> "wav"
                mime.contains("aac") -> "aac"
                mime.contains("flac") -> "flac"
                mime.contains("ogg") || mime.contains("opus") -> "ogg"
                else -> "m4a"
            }
            name = "$name.$ext"
        }
        return name
    }

    /**
     * 导入单个 Uri。
     * @param publishNow true = 立即走「自定义保存位置 + IMA 队列」入库（导入按钮用）；
     *        false = 只落地到录音目录，由调用方做完后续处理（如离线 VAD）后再统一入库，
     *        避免本地副本被 publish 移走而读不到源文件。
     * @return 导入后的本地文件（供后续 VAD 处理复用其 file:// 源）
     */
    fun import(
        context: Context,
        uri: Uri,
        displayName: String? = null,
        publishNow: Boolean = true
    ): Result {
        val app = context.applicationContext
        return try {
            val name = AudioTypes.sanitize(displayName ?: displayNameOf(app, uri))
            if (!AudioTypes.isSupported(name)) {
                return Result(false, "不支持的音频格式：$name")
            }
            val day = dayFmt.format(Date())
            val dir = File(PartRecovery.outputRoot(app), day)
            if (!dir.exists() && !dir.mkdirs()) {
                return Result(false, "无法创建录音目录")
            }
            val target = uniqueTarget(dir, name)

            val staging = File(dir, "." + target.name + ".tmp")
            val input = app.contentResolver.openInputStream(uri)
                ?: return Result(false, "无法读取该文件（可能已被删除或无访问权限）")
            input.use { i -> staging.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
            if (staging.length() <= 0L) {
                staging.delete()
                return Result(false, "文件内容为空")
            }
            if (!staging.renameTo(target)) {
                staging.copyTo(target, overwrite = true)
                staging.delete()
            }

            if (publishNow) {
                val durMs = AudioProbe.durationMs(app, target, null)
                // 与录音收尾一致：自定义保存位置 + IMA 上传队列
                CompletedPublisher.publish(app, target, day, target.name, durMs)
            }
            // publishNow 且自定义位置生效时，本地副本已被移走（列表会通过 SAF 扫描看到它）；
            // 否则本地文件仍在，供调用方继续做离线 VAD 处理。
            Result(true, "已导入 ${target.name}", if (target.isFile) target else null)
        } catch (e: Exception) {
            Result(false, "导入失败：${e.message?.take(120) ?: e.javaClass.simpleName}")
        }
    }

    private fun uniqueTarget(dir: File, name: String): File {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot + 1) else "m4a"
        var target = File(dir, name)
        var n = 2
        while (target.exists() && n < 1000) {
            target = File(dir, "$base-$n.$ext")
            n++
        }
        return target
    }
}
