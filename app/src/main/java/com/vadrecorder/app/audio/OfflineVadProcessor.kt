package com.vadrecorder.app.audio

import android.content.Context
import android.net.Uri
import android.util.Log
import com.vadrecorder.app.Prefs
import com.vadrecorder.app.RecordingConfig
import com.vadrecorder.app.storage.CompletedPublisher
import com.vadrecorder.app.storage.PartRecovery
import com.vadrecorder.app.util.AudioProbe
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 离线 VAD 处理：对一个**已存在的音频文件**做人声检测，丢弃无人声片段，
 * 把剩下的语音重新编码成一个「原文件名 + _VAD」后缀的新文件。
 *
 * 流水线与实时录音完全同构，只是把 PCM 来源从 AudioRecord 换成 [PcmReader]：
 *
 *   PcmReader(解码成 16k/源采样率 单声道帧)
 *        -> SmartVad(Silero 神经网络 + 对话段状态机，与录音共用同一套参数/预设)
 *        -> Encoders.create(源文件同格式) 写出
 *
 * 因此：
 *  - 输出与源文件**同采样率、同容器格式**（m4a/mp3/wav 保持一致；
 *    flac/ogg/aac 等无法编码的格式统一降级输出 m4a）；
 *  - 判定阈值 / 最短段 / 句间停顿 / 字头补录 全部取当前设置，行为可预期；
 *  - 降频档位同样生效（标准/省电/极限省电）。
 *
 * 全程流式、内存恒定；产物在 cache 下的临时工作区生成，成功后才移到录音目录，
 * 中途失败/无人声不会在列表里留下半个坏文件。全部为同步阻塞调用，须在 IO 线程执行。
 */
object OfflineVadProcessor {

    private const val TAG = "OfflineVad"
    /** 离线不需要崩溃安全分片，给一个超大 checkpoint 让编码器只产生一个分片 */
    private const val NO_CHECKPOINT_MS = 24L * 60 * 60 * 1000
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)

    data class Result(
        val success: Boolean,
        val message: String,
        val outputFile: File? = null,
        val outputName: String = "",
        /** 处理后保留的语音时长(ms) */
        val keptMs: Long = 0,
        /** 原始音频时长(ms) */
        val totalMs: Long = 0
    )

    /**
     * @param srcUri  源音频（本地文件用 file://，SAF/分享用 content://）
     * @param srcFile 若源是本地文件则传入（WAV 走直读更稳）；否则 null
     * @param srcName 源文件显示名，用于生成 _VAD 文件名
     * @param dayKey  产物归入哪一天的目录（一般是源文件的 dayKey）
     * @param progress 0..100 进度回调（在调用线程同步触发）
     */
    fun process(
        context: Context,
        srcUri: Uri,
        srcFile: File?,
        srcName: String,
        dayKey: String,
        progress: (Int) -> Unit = {}
    ): Result {
        val app = context.applicationContext
        val cfg = Prefs.loadConfig(app) ?: RecordingConfig()

        val srcExt = AudioTypes.extOf(srcName)
        val outExt = AudioTypes.outputExt(srcExt)
        val outFormat = AudioTypes.outputFormat(outExt)

        val day = dayKey.takeIf { it.length == 8 && it.all { c -> c.isDigit() } }
            ?: dayFmt.format(Date())
        val destDir = File(PartRecovery.outputRoot(app), day)

        // 工作区放 cache，产物成功后再移入录音目录，避免半成品被列表扫到
        val workDir = File(app.cacheDir, "vad_work/${System.currentTimeMillis()}")
        val tmpOut = File(workDir, "out.$outExt")
        var encoder: AudioEncoder? = null
        var reader: PcmReader? = null
        var vad: SmartVad? = null

        return try {
            if (!workDir.mkdirs() && !workDir.isDirectory) {
                return Result(false, "无法创建临时工作目录")
            }
            if (srcFile == null && srcUri.scheme.isNullOrEmpty()) {
                return Result(false, "源文件地址无效")
            }

            // 统一先拿到「本地文件」再解码：
            //  1) WAV 走 RIFF 直读（MediaExtractor 普遍不支持纯 PCM WAV）；
            //  2) SAF / 分享的 content:// 读权限只在本次处理期间有效，
            //     落到本地后长耗时解码不受权限回收影响。
            val localSrc: File = if (srcFile != null && srcFile.isFile) {
                srcFile
            } else {
                val cache = File(workDir, "src.$srcExt")
                val input = app.contentResolver.openInputStream(srcUri)
                    ?: return Result(false, "无法读取源文件（可能已被删除或无访问权限）")
                input.use { i -> cache.outputStream().use { o -> i.copyTo(o, 64 * 1024) } }
                if (cache.length() <= 0L) return Result(false, "源文件为空")
                cache
            }

            reader = PcmReader.open(app, android.net.Uri.fromFile(localSrc), localSrc, srcName)
            val rate = reader.sampleRate.coerceIn(8000, 48000)
            val frameSamples = RecordingConfig.frameSamples(rate).coerceAtLeast(1)

            val totalMs = AudioProbe.durationMs(app, localSrc, null)
            val totalFrames = if (totalMs > 0) (totalMs * rate / 1000L / frameSamples).toInt() else 0

            val detector = SileroVad(
                app,
                cfg.vadDecimation.coerceIn(
                    RecordingConfig.VAD_DECIMATION_MIN,
                    RecordingConfig.VAD_DECIMATION_MAX
                )
            )
            vad = SmartVad(
                sourceRate = rate,
                detector = detector,
                threshold = cfg.vadThreshold,
                minSpeechMs = cfg.vadMinSpeechMs,
                hangoverMs = cfg.vadHangoverMs,
                preRollMs = cfg.vadPreRollMs
            )

            encoder = Encoders.create(outFormat)
            encoder.start(
                tmpOut,
                EncoderParams(rate, 1, cfg.bitRateKbps, frameSamples, NO_CHECKPOINT_MS)
            )

            val frame = ShortArray(frameSamples)
            var writtenSamples = 0L
            var readFrames = 0
            while (true) {
                val n = reader.readFrame(frame, frameSamples)
                if (n <= 0) break
                val chunks = vad.process(frame, n)
                for (chunk in chunks) {
                    encoder.write(chunk, chunk.size)
                    writtenSamples += chunk.size
                }
                readFrames++
                if (totalFrames > 0 && readFrames % 16 == 0) {
                    progress((readFrames * 100L / totalFrames).toInt().coerceIn(0, 99))
                }
            }
            // SmartVad 的所有应写帧都在 process() 中即时返回（flush 恒为空列表），
            // 未确认的候选段按设计本就不落盘，这里直接收尾编码器即可。
            encoder.close()
            encoder = null

            val keptMs = writtenSamples * 1000L / rate
            if (writtenSamples == 0L || !tmpOut.isFile || tmpOut.length() <= 0L) {
                return Result(false, "未检测到人声，未生成文件", totalMs = totalMs)
            }

            if (!destDir.exists() && !destDir.mkdirs()) {
                return Result(false, "无法创建录音目录", totalMs = totalMs)
            }
            val base = AudioTypes.vadBaseName(srcName)
            val finalFile = uniqueTarget(destDir, base, outExt)
            // 先放到非音频扩展名的暂存名，写完再改名，杜绝列表扫到半截文件
            val staging = File(destDir, "." + finalFile.name + ".tmp")
            tmpOut.copyTo(staging, overwrite = true)
            if (!staging.renameTo(finalFile)) {
                staging.copyTo(finalFile, overwrite = true)
                staging.delete()
            }

            progress(100)
            // 与录音收尾一致：进入自定义保存位置 + IMA 上传队列
            CompletedPublisher.publish(app, finalFile, day, finalFile.name, keptMs)

            val savedSec = keptMs / 1000
            Result(
                success = true,
                message = "已生成 ${finalFile.name}（保留语音 ${savedSec}s / 原 ${totalMs / 1000}s）",
                outputFile = finalFile,
                outputName = finalFile.name,
                keptMs = keptMs,
                totalMs = totalMs
            )
        } catch (e: Exception) {
            Log.e(TAG, "离线 VAD 处理失败：${e.javaClass.simpleName}: ${e.message}", e)
            val why = when (e) {
                is IllegalArgumentException -> e.message ?: "不支持的音频格式"
                else -> e.message?.take(120) ?: e.javaClass.simpleName
            }
            Result(false, "处理失败：$why")
        } finally {
            runCatching { encoder?.close() }
            runCatching { vad?.close() }
            runCatching { reader?.close() }
            runCatching { workDir.deleteRecursively() }
        }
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
}
