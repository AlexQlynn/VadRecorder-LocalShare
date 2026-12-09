package com.vadrecorder.app.audio

import com.vadrecorder.app.OutputFormat
import java.io.File

data class EncoderParams(
    val sampleRate: Int,
    val channels: Int = 1,
    val bitRateKbps: Int = 64,
    val frameSamples: Int,
    /** 崩溃安全固化间隔（微秒量级用 ms 传，M4A 分片的轮转周期）；0 = 不分片 */
    val checkpointMs: Long = 0L
)

/**
 * 流式音频编码器。VAD 判定为语音的 PCM 帧才会被送进 [write]，
 * 因此编码器输出的正是「去掉静音后的连续音频」。
 *
 * 崩溃安全约定：
 *  - [sync] 会在录音循环里被周期性调用，实现必须把「已写入的数据」变成
 *    **即使进程立刻被杀也仍然可播放**的状态（回写文件头 / fsync / 固化分片）。
 *  - [close] 只负责正常收尾；异常退出时不会调用它，数据完整性由 [sync] 保证。
 */
interface AudioEncoder {
    /** 打开（或覆盖）输出文件，准备接收 PCM。 */
    fun start(file: File, params: EncoderParams)

    /** 写入一段 16-bit PCM；length 是「样本数」，不是字节数。 */
    fun write(pcm: ShortArray, length: Int)

    /** 周期性固化：不改变流状态，可反复调用；绝不能在这里结束编码。 */
    fun sync()

    /** 当前已落盘的输出字节数，供「按大小切割」与界面显示使用（实时值）。 */
    fun bytesWritten(): Long = 0L

    /**
     * close() 之后除了主输出文件之外额外产生的完整文件。
     * 正常为空；M4A 分片合并失败兜底时会返回若干完整可播放的分片，
     * 调用方必须把它们一并命名 / 入队，不能丢。
     */
    fun extraCompletedFiles(): List<File> = emptyList()

    /** 补齐文件头 / 冲刷编码器缓冲 / 释放资源。可重复调用。 */
    fun close()
}

object Encoders {
    fun create(format: OutputFormat): AudioEncoder = when (format) {
        OutputFormat.WAV -> WavEncoder()
        OutputFormat.M4A -> M4aEncoder()
        OutputFormat.MP3 -> Mp3Encoder()
    }

    /** 16-bit PCM short -> little-endian byte[]（三种编码器共用） */
    fun pcmToBytes(pcm: ShortArray, length: Int, reuse: ByteArray? = null): ByteArray {
        val need = length * 2
        val out = if (reuse != null && reuse.size >= need) reuse else ByteArray(need)
        for (i in 0 until length) {
            val v = pcm[i].toInt()
            out[i * 2] = (v and 0xFF).toByte()
            out[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        return out
    }
}
