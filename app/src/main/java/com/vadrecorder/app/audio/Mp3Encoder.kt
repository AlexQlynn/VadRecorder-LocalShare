package com.vadrecorder.app.audio

import java.io.File
import java.io.FileOutputStream

/**
 * MP3 编码器：通过 JNI 调用内嵌的 LAME 3.100，CBR 流式编码。
 * 因为静音帧不会送进 write()，MP3 里自然只包含语音段。
 */
class Mp3Encoder : AudioEncoder {

    private var handle = 0L
    private var out: FileOutputStream? = null
    private var outFile: File? = null
    private var mp3Buf = ByteArray(16 * 1024)
    private var closed = true
    /** O(1) 已写字节数：主循环每 20ms 调 bytesWritten()，绝不能做文件 stat */
    private var writtenBytes = 0L
    /** 上次真正 fsync 的时刻（nanoTime 毫秒） */
    private var lastFsyncMs = -1L

    override fun start(file: File, params: EncoderParams) {
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()

        // LAME 文档给出的最坏上界：1.25 * nsamples + 7200
        val needed = (params.frameSamples * 1.25).toInt() + 7200 + 64
        mp3Buf = ByteArray(maxOf(16 * 1024, needed))

        handle = Lame.nativeInit(params.sampleRate, params.channels, params.bitRateKbps, QUALITY)
        check(handle != 0L) {
            "LAME 初始化失败（采样率 ${params.sampleRate}Hz / 码率 ${params.bitRateKbps}kbps）"
        }
        out = FileOutputStream(file)
        outFile = file
        writtenBytes = 0L
        lastFsyncMs = -1L
        closed = false
    }

    override fun write(pcm: ShortArray, length: Int) {
        if (handle == 0L || closed) return
        val n = Lame.nativeEncode(handle, pcm, length, mp3Buf)
        when {
            n > 0 -> {
                out?.write(mp3Buf, 0, n)
                writtenBytes += n
            }
            n < 0 -> throw IllegalStateException("LAME 编码失败，错误码 $n")
        }
    }

    override fun sync() {
        if (closed) return
        // MP3 是纯流式容器：没有需要回填的头，flush 很便宜每 5s 都做；
        // fsync 唤醒刷盘则节流到 30s 一次，close() 仍无条件强制落盘。
        runCatching { out?.flush() }
        val now = System.nanoTime() / 1_000_000L
        if (lastFsyncMs < 0 || now - lastFsyncMs >= FSYNC_INTERVAL_MS) {
            lastFsyncMs = now
            runCatching { out?.fd?.sync() }
        }
    }

    override fun bytesWritten(): Long = writtenBytes

    override fun close() {
        if (closed) return
        closed = true
        try {
            if (handle != 0L) {
                val n = Lame.nativeFlush(handle, mp3Buf)
                if (n > 0) {
                    out?.write(mp3Buf, 0, n)
                    writtenBytes += n
                }
                out?.flush()
            }
        } finally {
            runCatching { out?.close() }
            if (handle != 0L) Lame.nativeClose(handle)
            handle = 0L
            out = null
        }
    }

    private companion object {
        /** 编码质量 0(最好/最慢) ~ 9(最快)，3 是长时间录音的合理折中 */
        const val QUALITY = 3
        /** fsync 节流间隔：flush 已保证数据可见，刷盘不必每 5s 一次 */
        private const val FSYNC_INTERVAL_MS = 30_000L
    }
}
