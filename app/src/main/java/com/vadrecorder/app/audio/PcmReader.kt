package com.vadrecorder.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把一段已存在的音频文件**流式**解码成「单声道 16-bit PCM」并按固定帧吐出。
 *
 * 存在的意义：录音循环是「AudioRecord -> SmartVad -> 编码器」，离线 VAD 处理
 * 只需把最前面的数据源换成本类，后面整条流水线（VAD 判定 + 编码器）原样复用，
 * 因此输出格式、判定参数、降频档位与实时录音完全一致。
 *
 * 两条解码路径：
 *  - WAV(PCM16)：直接解析 RIFF chunk 读 PCM，最稳，不依赖设备解码器；
 *  - 其它(M4A/MP3/AAC/FLAC/OGG…)：MediaExtractor + MediaCodec。
 *
 * 多声道会 downmix 成单声道（各声道取平均），采样率保持源文件原值，
 * 调用方据此决定 VAD 的 sourceRate 与编码器采样率。
 *
 * 全程不把整段音频读进内存，长录音也不会 OOM。只在录音/处理线程调用。
 */
class PcmReader private constructor(
    val sampleRate: Int,
    private val producer: Producer
) : AutoCloseable {

    private var pending = ShortArray(16 * 1024)
    private var pendingLen = 0

    /**
     * 读一帧（最多 [wanted] 个单声道样本）到 [dst]。
     * @return 实际样本数；文件读尽返回 -1。最后一帧可能不足 [wanted]。
     */
    fun readFrame(dst: ShortArray, wanted: Int): Int {
        while (pendingLen < wanted && !producer.eof) {
            val chunk = producer.nextChunk() ?: break
            if (chunk.isEmpty()) break
            if (pending.size < pendingLen + chunk.size) {
                pending = pending.copyOf(maxOf(pending.size * 2, pendingLen + chunk.size))
            }
            System.arraycopy(chunk, 0, pending, pendingLen, chunk.size)
            pendingLen += chunk.size
        }
        if (pendingLen == 0) return -1
        val n = minOf(wanted, pendingLen)
        System.arraycopy(pending, 0, dst, 0, n)
        val rest = pendingLen - n
        if (rest > 0) System.arraycopy(pending, n, pending, 0, rest)
        pendingLen = rest
        return n
    }

    override fun close() = producer.close()

    private interface Producer {
        val eof: Boolean
        /** 产出一块单声道 PCM；null / 空数组表示已到结尾 */
        fun nextChunk(): ShortArray?
        fun close()
    }

    companion object {
        private const val TIMEOUT_US = 10_000L

        /**
         * 打开音频源。[file] 非空时按本地文件处理（WAV 走直读），
         * 否则按 [uri] 用 ContentResolver 交给 MediaCodec 解码。
         */
        fun open(context: Context, uri: Uri, file: File?, name: String): PcmReader {
            if (file != null && AudioTypes.isWav(name)) {
                runCatching { WavProducer(file) }
                    .getOrNull()
                    ?.let { return PcmReader(it.sampleRate, it) }
                // 非 PCM16 的 WAV：回退到 MediaCodec 再试
            }
            val producer = CodecProducer(context, uri)
            return PcmReader(producer.sampleRate, producer)
        }
    }

    /** WAV / RIFF PCM16 直读：用 RandomAccessFile 扫描 chunk 精确定位 fmt 与 data，
     *  支持 LIST/fact 等额外块与奇数字节对齐，随后顺序读 PCM 小端样本。 */
    private class WavProducer(file: File) : Producer {
        val sampleRate: Int
        private val channels: Int
        private val raf: RandomAccessFile
        private var remaining: Long
        override var eof: Boolean = false
            private set
        private val byteBuf = ByteArray(16 * 1024)

        init {
            val r = RandomAccessFile(file, "r")
            var rate = 0
            var ch = 0
            var bits = 0
            var audioFormat = 0
            var dataOffset = -1L
            var dataSize = 0L
            try {
                val head = ByteArray(12)
                r.readFully(head)
                val riff = String(head, 0, 4, Charsets.US_ASCII)
                val wave = String(head, 8, 4, Charsets.US_ASCII)
                if (riff != "RIFF" || wave != "WAVE") {
                    throw IllegalArgumentException("不是标准 RIFF/WAVE 文件")
                }
                var pos = 12L
                val len = r.length()
                while (pos + 8 <= len) {
                    r.seek(pos)
                    val chHead = ByteArray(8)
                    r.readFully(chHead)
                    val id = String(chHead, 0, 4, Charsets.US_ASCII)
                    val size = leInt(chHead, 4).toLong() and 0xFFFFFFFFL
                    val bodyStart = pos + 8
                    when (id) {
                        "fmt " -> {
                            val body = ByteArray(minOf(size.toInt(), 40))
                            r.readFully(body)
                            if (body.size >= 16) {
                                audioFormat = leShort(body, 0)
                                ch = leShort(body, 2)
                                rate = leInt(body, 4)
                                bits = leShort(body, 14)
                            }
                        }
                        "data" -> {
                            dataOffset = bodyStart
                            dataSize = size
                            break
                        }
                    }
                    // RIFF chunk 按偶数字节对齐：size 为奇数时有一个 padding 字节
                    pos = bodyStart + size + (size and 1L)
                }
                if (audioFormat != 1 || bits != 16 || ch <= 0 || rate <= 0 ||
                    dataOffset < 0 || dataSize <= 0
                ) {
                    throw IllegalArgumentException("仅支持 PCM16 WAV")
                }
            } catch (e: Exception) {
                r.close()
                throw e
            }
            sampleRate = rate
            channels = ch
            raf = r
            remaining = dataSize
            raf.seek(dataOffset)
        }

        override fun nextChunk(): ShortArray? {
            if (eof || remaining <= 0) { eof = true; return null }
            val frameBytes = channels * 2
            val want = minOf(byteBuf.size.toLong(), remaining).toInt()
            val aligned = (want / frameBytes) * frameBytes
            if (aligned <= 0) { eof = true; return null }
            var read = 0
            while (read < aligned) {
                val n = raf.read(byteBuf, read, aligned - read)
                if (n <= 0) break
                read += n
            }
            if (read <= 0) { eof = true; return null }
            remaining -= read
            val frames = read / frameBytes
            val out = ShortArray(frames)
            val bb = ByteBuffer.wrap(byteBuf, 0, read).order(ByteOrder.LITTLE_ENDIAN)
            val sb = bb.asShortBuffer()
            for (i in 0 until frames) {
                if (channels == 1) {
                    out[i] = sb.get(i)
                } else {
                    var sum = 0
                    for (c in 0 until channels) sum += sb.get(i * channels + c).toInt()
                    out[i] = (sum / channels).toShort()
                }
            }
            return out
        }

        override fun close() {
            runCatching { raf.close() }
        }

        private fun leShort(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

        private fun leInt(b: ByteArray, o: Int): Int =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                    ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    }

    /** MediaExtractor + MediaCodec 通用解码：产出单声道 PCM 块 */
    private class CodecProducer(context: Context, uri: Uri) : Producer {
        var sampleRate: Int = 16000
            private set
        private var channels = 1
        private val extractor = MediaExtractor()
        private val codec: MediaCodec
        private val info = MediaCodec.BufferInfo()
        private var inputEos = false
        override var eof: Boolean = false
            private set

        init {
            val app = context.applicationContext
            when {
                "file".equals(uri.scheme, ignoreCase = true) ->
                    extractor.setDataSource(uri.path ?: "")
                else -> extractor.setDataSource(app, uri, null)
            }
            var trackIndex = -1
            var mime = ""
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val m = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (m.startsWith("audio/")) {
                    trackIndex = i
                    mime = m
                    sampleRate = runCatching {
                        f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    }.getOrDefault(16000)
                    channels = runCatching {
                        f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }.getOrDefault(1).coerceAtLeast(1)
                    break
                }
            }
            if (trackIndex < 0) {
                extractor.release()
                throw IllegalArgumentException("文件中没有音频轨道")
            }
            extractor.selectTrack(trackIndex)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(extractor.getTrackFormat(trackIndex), null, null, 0)
            codec.start()
        }

        override fun nextChunk(): ShortArray? {
            if (eof) return null
            var spins = 0
            while (spins++ < 1024) {
                // 1) 喂一个输入样本
                if (!inputEos) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)
                        val size = if (buf != null) extractor.readSampleData(buf, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                // 2) 取一个输出块
                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        runCatching {
                            channels = codec.outputFormat
                                .getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                        }
                        continue
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (eof) return null
                        continue
                    }
                    outIdx < 0 -> continue
                    else -> {
                        val buf = codec.getOutputBuffer(outIdx)
                        val chunk = if (buf != null && info.size > 0) toMono(buf) else ShortArray(0)
                        val end = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        codec.releaseOutputBuffer(outIdx, false)
                        if (end) eof = true
                        if (chunk.isNotEmpty()) return chunk
                        if (eof) return null
                    }
                }
            }
            // 兜底：极端情况下未能推进，避免死循环卡死处理线程
            eof = true
            return null
        }

        private fun toMono(buf: ByteBuffer): ShortArray {
            val dup = buf.duplicate().apply {
                position(info.offset)
                limit(info.offset + info.size)
                order(ByteOrder.LITTLE_ENDIAN)
            }
            val sb = dup.asShortBuffer()
            val total = sb.remaining()
            val ch = channels.coerceAtLeast(1)
            val frames = total / ch
            if (frames <= 0) return ShortArray(0)
            val out = ShortArray(frames)
            for (i in 0 until frames) {
                if (ch == 1) {
                    out[i] = sb.get(i)
                } else {
                    var sum = 0
                    for (c in 0 until ch) sum += sb.get(i * ch + c).toInt()
                    out[i] = (sum / ch).toShort()
                }
            }
            return out
        }

        override fun close() {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }
    }
}
