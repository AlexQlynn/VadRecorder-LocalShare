package com.vadrecorder.app.storage

import android.content.Context
import com.vadrecorder.app.ima.ImaUploader
import java.io.File

/**
 * 「一个已完整收尾的音频文件」的统一入库逻辑：
 *  1) 若配置了自定义保存位置(SAF)，复制到 <根>/yyyyMMdd/ 并删除本地副本，
 *     保持「只在设置的位置保存、不双份占用空间」；复制失败则保留本地（绝不丢数据）。
 *  2) 加入 IMA 上传队列（仅当 IMA 配置就绪时 onFileCompleted 才会真正入队），
 *     之后自动上传或列表里点红云朵手动同步都能覆盖它。
 *
 * 录音收尾(RecordingService.closeCurrent) 有更复杂的多分片命名逻辑，保持原样；
 * 本类供「文件导入」与「离线 VAD 产物」这类新增来源复用，避免收尾规则分叉。
 */
object CompletedPublisher {

    fun publish(
        context: Context,
        file: File,
        dayKey: String,
        name: String,
        durationMs: Long
    ) {
        val uri = if (ExternalStore.isConfigured(context)) {
            ExternalStore.copyCompleted(context, file, dayKey)
        } else null

        if (uri != null) {
            val size = file.length()
            runCatching {
                ImaUploader.onFileCompleted(context, uri, name, size, durationMs)
            }
            runCatching { file.delete() }
        } else {
            runCatching { ImaUploader.onFileCompleted(context, file, durationMs) }
        }
    }
}
