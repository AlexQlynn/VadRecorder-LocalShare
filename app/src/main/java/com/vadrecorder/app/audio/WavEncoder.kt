package com.vadrecorder.app.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * WAV (PCM 16-bit) 编码器：直接写 PCM。
 *
 * 崩溃安全：不再只在 close() 时回填 44 字节头，而是
 *  1) start() 立刻写入一个 dataSize=0 的**合法** RIFF 头；
 *  2) 录音循环每几秒调用一次 [sync]，按文件当前长度回写头并 fsync。
 * 因此进程在任意时刻被杀，磁盘上都是一个头部 size 正确的可播放 WAV，
 * 最多丢失最后一次 sync 之后追加的 PCM（数据仍在文件里，只是头里的长度略小）。
 * 残留文件由 PartRecovery 按实际长度再次修头后重命名，不删除。
 */
class WavEncoder : AudioEncoder {

    private var raf: RandomAccessFile? = null
    private var params: EncoderParams? = null
    private var pcmBuffer = ByteArray(0)
    private var closed = true
    /** O(1) 已写字节数：主循环每 20ms 调 bytesWritten()，绝不能做文件 stat */
    private var writtenBytes = 0L
    /** 上次真正 fsync 的时刻（nanoTime 毫秒）；-1 表示尚未 fsync 过 */
    private var lastFsyncMs = -1L

    override fun start(file: File, params: EncoderParams) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        this.params = params
        closed = false
        pcmBuffer = ByteArray(params.frameSamples * 2)
        raf = RandomAccessFile(file, "rw").apply {
            setLength(0L)
            write(buildHeader(params, 0L))   // 先写一个合法空头，任意时刻崩溃都可播放
        }
        writtenBytes = HEADER_SIZE.toLong()   // 44B 头已落盘
        lastFsyncMs = -1L
    }

    override fun write(pcm: ShortArray, length: Int) {
        val r = raf ?: return
        if (closed) return
        val buf = Encoders.pcmToBytes(pcm, length, pcmBuffer)
        if (buf !== pcmBuffer) pcmBuffer = buf
        // 指针必须位于文件末尾：sync()/close() 回写头后会把指针 seek 回末尾
        r.write(buf, 0, length * 2)
        writtenBytes += length * 2L
    }

    override fun sync() {
        val r = raf ?: return
        val p = params ?: return
        if (closed) return
        // 回写头很便宜（seek + 44B），每 5s 都做，保证任意时刻崩溃后头里长度正确
        runCatching { writeHeaderAt(r, p) }
        // fsync 会唤醒刷盘，30s 一次足够；close() 仍无条件强制落盘
        val now = System.nanoTime() / 1_000_000L
        if (lastFsyncMs < 0 || now - lastFsyncMs >= FSYNC_INTERVAL_MS) {
            lastFsyncMs = now
            runCatching { r.fd.sync() }
        }
    }

    override fun bytesWritten(): Long = writtenBytes

    override fun close() {
        if (closed) return
        closed = true
        val r = raf ?: return
        try {
            val p = params
            if (p != null) {
                writeHeaderAt(r, p)
                runCatching { r.fd.sync() }
            }
        } finally {
            runCatching { r.close() }
            raf = null
        }
    }

    /** 回写头后必须把指针移回文件末尾，否则后续 write 会覆盖已有 PCM */
    private fun writeHeaderAt(r: RandomAccessFile, p: EncoderParams) {
        val len = r.length()
        r.seek(0L)
        r.write(buildHeader(p, (len - HEADER_SIZE).coerceAtLeast(0L)))
        r.seek(len)
    }

    companion object {
        const val HEADER_SIZE = 44
        private const val BITS_PER_SAMPLE = 16
        /** fsync 节流间隔：崩溃安全靠按秒回写的头，刷盘不必每 5s 一次 */
        private const val FSYNC_INTERVAL_MS = 30_000L

        /**
         * 崩溃恢复用：按文件实际长度重写一个正确的 RIFF/ data 长度。
         * 采样率写在临时文件名里（见 RecordingService），保证恢复后播放速度正确。
         */
        fun fixHeader(file: File, sampleRate: Int, channels: Int = 1): Boolean {
            if (!file.isFile || file.length() < HEADER_SIZE.toLong()) return false
            return runCatching {
                RandomAccessFile(file, "rw").use { r ->
                    val len = r.length()
                    r.seek(0L)
                    r.write(buildHeader(EncoderParams(sampleRate, channels, 64, 0), len - HEADER_SIZE))
                    r.fd.sync()
                }
                true
            }.getOrDefault(false)
        }

        fun buildHeader(p: EncoderParams, dataSize: Long): ByteArray {
            val blockAlign = p.channels * BITS_PER_SAMPLE / 8
            val byteRate = p.sampleRate * blockAlign
            // RIFF 的 size 字段是无符号 32 位；toInt() 溢出后的位模式仍然正确
            val riffSize = (36L + dataSize).toInt()

            return ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(riffSize)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)                                  // fmt chunk 长度
                putShort(1)                                 // PCM
                putShort(p.channels.toShort())
                putInt(p.sampleRate)
                putInt(byteRate)
                putShort(blockAlign.toShort())
                putShort(BITS_PER_SAMPLE.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataSize.toInt())
            }.array()
        }
    }
}
