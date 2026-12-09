package com.vadrecorder.app.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File
import java.nio.ByteBuffer

/**
 * M4A 分片合并器。
 *
 * MediaMuxer 只在 stop() 时写 moov，进程被杀时未 stop 的文件永远无法播放，
 * 这是「强退后整段录音全没了」的根因。M4aEncoder 因此在录制过程中定期把
 * 已完成的数据固化成一个个**完整可播放**的 .m4a 分片；正常收尾时用本类
 * 做一次纯 remux（不重编码）合并成单个目标文件。
 *
 * 崩溃时没有机会调用 merge，但每个分片都完整；PartRecovery 会调用同一个
 * [merge]，失败则走 [splitFallback] 把分片逐个另存，保证一个字节都不丢。
 */
object M4aMerger {

    private const val TAG = "M4aMerger"
    private const val BUFFER_SIZE = 256 * 1024

    /**
     * 把按时间顺序排列的分片（ADTS .aac / .m4a）合并到 [target]，统一 remux 成标准 MP4 .m4a。
     *
     * 始终走 remux（而不是单分片直接改名），保证最终产出是兼容性最好的标准 MP4；
     * ADTS 没有 moov 依赖，MediaExtractor 能逐帧读到最后一个完整帧，因此即使分片是
     * 被强杀时截断的最后一片，也能合并出可播放文件，绝不会产出「能生成但打不开」的损坏文件。
     *
     * @return true = 合并成功且目标文件有效；false = 没有任何可读分片，调用方应改用 [splitFallback]
     */
    fun merge(parts: List<File>, target: File): Boolean {
        if (parts.isEmpty()) return false
        if (target.exists()) target.delete()

        var muxer: MediaMuxer? = null
        var success = false
        var usableShards = 0
        try {
            var trackIndex = -1
            var ptsOffsetUs = 0L
            val info = MediaCodec.BufferInfo()
            val buf = ByteBuffer.allocate(BUFFER_SIZE)

            for (part in parts) {
                val ex = MediaExtractor()
                try {
                    ex.setDataSource(part.absolutePath)
                    if (ex.trackCount == 0) {
                        Log.w(TAG, "分片无可用轨道，跳过（可能为空或截断损坏）：${part.name}")
                        continue
                    }
                    val fmt = ex.getTrackFormat(0)
                    if (muxer == null) {
                        muxer = MediaMuxer(
                            target.absolutePath,
                            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
                        )
                        trackIndex = muxer.addTrack(fmt)
                        muxer.start()
                    }
                    ex.selectTrack(0)
                    var lastPts = 0L
                    while (true) {
                        buf.clear()
                        val size = ex.readSampleData(buf, 0)
                        if (size < 0) break
                        lastPts = ex.sampleTime
                        // 每个分片内部 pts 都从 0 开始，合并时按分片顺序累加偏移
                        info.set(0, size, ptsOffsetUs + lastPts, ex.sampleFlags)
                        muxer.writeSampleData(trackIndex, buf, info)
                        ex.advance()
                    }
                    usableShards++
                    // 优先用分片 track 声明的时长；拿不到时用「末帧 pts + 一个 AAC 帧」
                    val partDurationUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        fmt.getLong(MediaFormat.KEY_DURATION)
                    } else {
                        val rate = runCatching {
                            fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        }.getOrDefault(44100)
                        lastPts + 1024L * 1_000_000L / rate.coerceAtLeast(8000)
                    }
                    ptsOffsetUs += partDurationUs.coerceAtLeast(0L)
                } finally {
                    runCatching { ex.release() }
                }
            }

            val m = muxer ?: return false
            if (usableShards == 0) {
                runCatching { m.release() }
                muxer = null
                return false
            }
            m.stop()
            m.release()
            muxer = null
            success = target.isFile && target.length() > 0
        } catch (e: Exception) {
            Log.e(TAG, "分片合并失败，将改用分片另存兜底", e)
        } finally {
            muxer?.let { m ->
                runCatching { m.stop() }
                runCatching { m.release() }
            }
            if (!success && target.exists()) target.delete()
        }
        return success
    }

    /**
     * remux 失败时的兜底：每个分片本来就是完整可播放的 m4a，
     * 直接各自另存为 <base>-1.m4a / -2.m4a …，数据一个字节都不丢。
     */
    fun splitFallback(parts: List<File>, dir: File, base: String, ext: String): List<File> {
        val out = ArrayList<File>()
        parts.forEachIndexed { i, p ->
            val target = File(dir, "$base-${i + 1}.$ext")
            val ok = runCatching {
                if (!p.renameTo(target)) p.copyTo(target, overwrite = true)
                target.isFile
            }.getOrDefault(false)
            if (ok) out += target
        }
        return out
    }
}
