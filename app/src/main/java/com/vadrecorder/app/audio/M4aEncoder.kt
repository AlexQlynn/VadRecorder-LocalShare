package com.vadrecorder.app.audio

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * M4A (AAC-LC) 编码器：MediaCodec 编码 + **ADTS AAC 流式封装**。
 *
 * 为什么是 ADTS 而不是 MediaMuxer 的 MP4 分片：
 * MP4 的 moov box 只在 stop() 时写入，进程被强杀时未 stop 的文件没有 moov，
 * 整段录音无法播放 —— 这正是「录几小时后强退，数据全没了 / 生成的文件打不开」的根因。
 * ADTS AAC 每帧自带 7 字节帧头（含采样率/声道/帧长），**没有 moov 依赖**，
 * 截断的最后一片仍然可被播放器逐帧读到（最多丢最后一帧 ~23ms），分片之间可直接拼接。
 *
 * 因此：
 *  - 录制过程把数据写成一个个 ADTS 分片（`.aac`），checkpoint 到达就换下一片；
 *  - 正常收尾（close）时由 [M4aMerger] 把所有分片 remux 成**标准 MP4 .m4a**（兼容性最好）；
 *  - 崩溃/划掉 App 时，每个分片本身就是完整可播放的 ADTS，恢复时同样 remux 合并，
 *    绝不会再产出「能生成但打不开」的损坏文件，已经录制的音频几乎零丢失。
 */
class M4aEncoder : AudioEncoder {

    private var finalFile: File? = null
    private var partsDir: File? = null
    private var codec: MediaCodec? = null
    private var out: BufferedOutputStream? = null
    private var trackFormat: MediaFormat? = null
    private var csdBytes: ByteArray? = null
    private var sampleRate = 0
    private var channels = 1
    private var pcmBytes = ByteArray(0)
    /** MediaCodec 单个输入缓冲可容纳的最大样本数 = KEY_MAX_INPUT_SIZE / 2 */
    private var maxInputSamples = 0
    private var presentationTimeUs = 0L
    private var shardStartPtsUs = 0L
    private var checkpointUs = 0L
    private var partIndex = 0
    private var closed = true
    /**
     * 已写入的 ADTS 字节累计数。bytesWritten() 会被录音主循环每 20ms 调用一次，
     * 绝不能在里面做 listFiles() 目录枚举；这里用 O(1) 累加替代，语义与原来
     * 「所有分片长度之和」一致。
     */
    private var writtenBytes = 0L
    private val extraFiles = ArrayList<File>()
    private val bufferInfo = MediaCodec.BufferInfo()

    // ADTS 帧头字段，优先从编码器的 csd-0(AudioSpecificConfig) 推导，否则用配置兜底
    private var adtsProfile = 1          // AAC LC: objectType 2 -> ADTS profile = objectType-1 = 1
    private var adtsFreqIdx = 8          // 16000 Hz 的索引，兜底值
    private var adtsChan = 1
    private var adtsReady = false

    override fun start(file: File, params: EncoderParams) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()

        finalFile = file
        sampleRate = params.sampleRate
        channels = params.channels.coerceAtLeast(1)
        // 最小 30 秒，避免过短周期产生海量小分片；ADTS 下 checkpoint 只影响文件拆分，不丢数据
        checkpointUs = params.checkpointMs.coerceAtLeast(30_000L) * 1000L
        presentationTimeUs = 0L
        shardStartPtsUs = 0L
        partIndex = 0
        trackFormat = null
        csdBytes = null
        adtsReady = false
        adtsProfile = 1
        adtsFreqIdx = freqIndex(sampleRate)
        adtsChan = channels.coerceIn(1, 7)
        closed = false
        extraFiles.clear()
        writtenBytes = 0L
        pcmBytes = ByteArray(params.frameSamples * 2)
        maxInputSamples = params.frameSamples.coerceAtLeast(1)

        val pd = File(file.parentFile, file.name + PARTS_SUFFIX)
        if (pd.exists()) {
            // 正常不会出现（临时文件名带会话时间戳）；真出现了就改名保留，交给恢复流程
            val orphan = File(pd.parentFile, pd.name + ".orphan-" + System.currentTimeMillis())
            if (!pd.renameTo(orphan)) pd.deleteRecursively()
        }
        pd.mkdirs()
        partsDir = pd

        val format = MediaFormat.createAudioFormat(
            MediaFormat.MIMETYPE_AUDIO_AAC, params.sampleRate, params.channels
        ).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, params.bitRateKbps * 1000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, params.frameSamples * 2)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        openShard()
    }

    private fun openShard() {
        val pd = partsDir ?: return
        partIndex++
        val part = File(pd, partIndex.toString().padStart(6, '0') + ".aac")
        out = BufferedOutputStream(FileOutputStream(part), 64 * 1024)
        shardStartPtsUs = presentationTimeUs
    }

    private fun closeShard() {
        runCatching { out?.flush() }
        runCatching { out?.close() }
        out = null
    }

    override fun write(pcm: ShortArray, length: Int) {
        val c = codec ?: return
        if (closed) return
        // 防御：MediaCodec 输入缓冲容量由 KEY_MAX_INPUT_SIZE 限死（16kHz 下
        // 仅 640 字节）。超大缓冲（如整段报时 PCM）若直接 inBuf.put 会抛
        // BufferOverflowException 并冒泡终止录音循环。按单帧切块后走下面
        // 原本已验证的路径，行为与逐帧采集完全一致。
        val step = maxInputSamples.coerceAtLeast(1)
        if (length > step) {
            var off = 0
            while (off < length) {
                val n = minOf(step, length - off)
                write(pcm.copyOfRange(off, off + n), n)
                off += n
            }
            return
        }
        val byteCount = length * 2
        if (pcmBytes.size < byteCount) pcmBytes = ByteArray(byteCount)
        for (i in 0 until length) {
            val v = pcm[i].toInt()
            pcmBytes[i * 2] = (v and 0xFF).toByte()
            pcmBytes[i * 2 + 1] = ((v ushr 8) and 0xFF).toByte()
        }

        var inputIndex = c.dequeueInputBuffer(TIMEOUT_US)
        var retry = 0
        while (inputIndex < 0 && retry < 8) {
            drain(false)
            inputIndex = c.dequeueInputBuffer(TIMEOUT_US)
            retry++
        }
        if (inputIndex < 0) {
            Log.w(TAG, "获取输入缓冲超时，丢弃一帧")
            return
        }

        val inBuf = c.getInputBuffer(inputIndex) ?: return
        inBuf.clear()
        inBuf.put(pcmBytes, 0, byteCount)
        val pts = presentationTimeUs
        // 时间戳按「实际写入的样本数」递增：静音被丢弃后，语音段仍连续无跳变
        presentationTimeUs += length * 1_000_000L / sampleRate
        c.queueInputBuffer(inputIndex, 0, byteCount, pts, 0)
        drain(false)
        maybeRotate()
    }

    private fun drain(endOfStream: Boolean) {
        val c = codec ?: return
        for (i in 0 until MAX_DRAIN) {
            val index = c.dequeueOutputBuffer(bufferInfo, if (endOfStream) TIMEOUT_US else 0L)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) break
            if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                trackFormat = c.outputFormat
                captureCsd(trackFormat)
                continue
            }
            if (index < 0) continue

            val outBuf = c.getOutputBuffer(index)
            if (outBuf != null) {
                if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                    captureCsdFromBuffer(outBuf, bufferInfo)
                } else if (bufferInfo.size > 0) {
                    ensureAdts()
                    outBuf.position(bufferInfo.offset)
                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                    val frame = ByteArray(bufferInfo.size)
                    outBuf.get(frame, 0, bufferInfo.size)
                    // 每个 AAC 访问单元前加 ADTS 帧头，变成自描述的流式帧
                    val header = adtsHeader(7 + frame.size)
                    runCatching {
                        out?.write(header)
                        out?.write(frame)
                        // O(1) 累加，替代 bytesWritten() 里的目录枚举
                        writtenBytes += header.size + frame.size
                    }
                }
            }
            c.releaseOutputBuffer(index, false)
            if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
    }

    private fun captureCsd(fmt: MediaFormat?) {
        val b = fmt?.getByteBuffer("csd-0") ?: return
        val arr = ByteArray(b.remaining())
        b.get(arr)
        if (arr.size >= 2) csdBytes = arr
    }

    private fun captureCsdFromBuffer(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (csdBytes != null) return
        val arr = ByteArray(info.size)
        buf.position(info.offset)
        buf.get(arr, 0, info.size)
        if (arr.size >= 2) csdBytes = arr
    }

    /** 从 csd-0(AudioSpecificConfig) 推导 ADTS 字段；推导失败则用构造时的兜底值 */
    private fun ensureAdts() {
        if (adtsReady) return
        val csd = csdBytes ?: return
        if (csd.size < 2) return
        val b0 = csd[0].toInt() and 0xFF
        val b1 = csd[1].toInt() and 0xFF
        val aot = (b0 shr 3) and 0x1F
        adtsProfile = (aot - 1).coerceIn(0, 3)
        adtsFreqIdx = ((b0 and 0x07) shl 1) or ((b1 shr 7) and 0x01)
        adtsChan = (b1 shr 3) and 0x0F
        adtsReady = true
    }

    /** 构造 7 字节 ADTS 帧头（无 CRC） */
    private fun adtsHeader(frameLen: Int): ByteArray {
        val h = ByteArray(7)
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()
        h[2] = ((adtsProfile and 0x3) shl 6
                or ((adtsFreqIdx and 0xF) shl 2)
                or ((adtsChan shr 2) and 0x1)).toByte()
        h[3] = (((adtsChan and 0x3) shl 6)
                or ((frameLen shr 11) and 0x3)).toByte()
        h[4] = ((frameLen shr 3) and 0xFF).toByte()
        h[5] = (((frameLen and 0x7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h
    }

    /** 达到固化周期就关闭当前分片（已写入数据自然落盘）并开启新分片 */
    private fun maybeRotate() {
        if (out == null) return
        if (presentationTimeUs - shardStartPtsUs < checkpointUs) return
        rotate()
    }

    private fun rotate() {
        closeShard()
        openShard()
    }

    override fun sync() {
        if (closed) return
        runCatching { out?.flush() }
        maybeRotate()
    }

    /**
     * 直接返回累计字节数（O(1)）。旧实现每 20ms 对整个 .parts 目录做 listFiles()
     * + 逐文件 length() stat，分片随时间越来越多，是持续录音时最重的无用 I/O。
     */
    override fun bytesWritten(): Long = writtenBytes

    override fun extraCompletedFiles(): List<File> = extraFiles.toList()

    override fun close() {
        if (closed) return
        closed = true
        val c = codec
        try {
            if (c != null) {
                var idx = c.dequeueInputBuffer(TIMEOUT_US)
                var retry = 0
                while (idx < 0 && retry < 8) {
                    drain(true)
                    idx = c.dequeueInputBuffer(TIMEOUT_US)
                    retry++
                }
                if (idx >= 0) {
                    c.queueInputBuffer(
                        idx, 0, 0, presentationTimeUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drain(true)
            }
        } catch (e: Exception) {
            Log.e(TAG, "结束编码时异常", e)
        } finally {
            runCatching { c?.stop() }
            runCatching { c?.release() }
            codec = null
            closeShard()
            finalizeParts()
        }
    }

    private fun finalizeParts() {
        val target = finalFile ?: return
        val pd = partsDir ?: return
        val parts = runCatching {
            pd.listFiles()
                ?.filter { it.isFile && isShard(it.name) }
                ?.sortedBy { it.name } ?: emptyList()
        }.getOrDefault(emptyList())
        if (parts.isEmpty()) {
            pd.deleteRecursively()
            return
        }
        val ok = M4aMerger.merge(parts, target)
        if (!ok) {
            // 绝不丢数据：每个分片本身就是完整可播放的 ADTS，逐个另存
            val base = target.name.removeSuffix(".part") + ".orphan"
            extraFiles += M4aMerger.splitFallback(parts, target.parentFile!!, base, "m4a")
            Log.w(TAG, "remux 失败，已另存 ${extraFiles.size} 个完整分片")
        }
        pd.deleteRecursively()
    }

    private fun isShard(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".aac") || lower.endsWith(".m4a")
    }

    private fun freqIndex(rate: Int): Int = when (rate) {
        96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4; 32000 -> 5
        24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9; 11025 -> 10; 8000 -> 11
        7350 -> 12; else -> 8
    }

    companion object {
        const val PARTS_SUFFIX = ".parts"
        private const val TAG = "M4aEncoder"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_DRAIN = 64
    }
}
