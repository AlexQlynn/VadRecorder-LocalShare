package com.vadrecorder.app.audio

import com.vadrecorder.app.OutputFormat
import java.util.Locale

/**
 * 音频类型工具：文件列表可展示 / 可导入 / 可分享接收的扩展名集合，
 * 以及「离线 VAD 产物」的输出格式判定、文件名清洗。
 *
 * 集中在一处，避免 FileListActivity / PartRecovery / 导入 / 分享 / 离线处理
 * 各自维护一份不一致的白名单。
 */
object AudioTypes {

    /** 列表扫描、导入、分享接收都按这个白名单过滤 */
    val SUPPORTED = setOf(
        "m4a", "mp3", "wav", "aac",
        "flac", "ogg", "oga", "opus", "amr", "3gp", "mp4", "m4b"
    )

    /** App 自身编码器能产出的三种格式：离线 VAD 产物优先保持与源文件相同格式 */
    private val ENCODABLE = setOf("m4a", "mp3", "wav")

    fun extOf(name: String): String =
        name.substringAfterLast('.', "").lowercase(Locale.US)

    fun isSupported(name: String): Boolean = extOf(name) in SUPPORTED

    fun isWav(name: String): Boolean = extOf(name) == "wav"

    /** VAD 产物扩展名：能编码的保持原样，其它（flac/ogg/aac…）统一降级为 m4a */
    fun outputExt(ext: String): String =
        if (ext.lowercase(Locale.US) in ENCODABLE) ext.lowercase(Locale.US) else "m4a"

    fun outputFormat(ext: String): OutputFormat = when (ext.lowercase(Locale.US)) {
        "mp3" -> OutputFormat.MP3
        "wav" -> OutputFormat.WAV
        else -> OutputFormat.M4A
    }

    fun mimeOf(ext: String): String = when (ext.lowercase(Locale.US)) {
        "mp3" -> "audio/mpeg"
        "wav" -> "audio/wav"
        "aac" -> "audio/aac"
        "flac" -> "audio/flac"
        "ogg", "oga", "opus" -> "audio/ogg"
        "amr" -> "audio/3gpp"
        "3gp" -> "audio/3gpp"
        "mp4", "m4b" -> "audio/mp4"
        else -> "audio/x-m4a"
    }

    /** 去掉路径分隔符与控制字符，避免外部文件名写入本地时非法或越界 */
    fun sanitize(name: String): String {
        val cleaned = name
            .replace('/', '_').replace('\\', '_')
            .filter { it.code >= 32 && it != ':' && it != '*' && it != '?' && it != '"' && it != '<' && it != '>' && it != '|' }
            .trim()
        return cleaned.ifEmpty { "audio.m4a" }
    }

    /** 原文件名 + "_VAD" 后缀；已是 _VAD 结尾的不重复追加 */
    fun vadBaseName(name: String): String {
        val base = name.substringBeforeLast('.', name)
        return if (base.endsWith("_VAD")) base else "${base}_VAD"
    }
}
