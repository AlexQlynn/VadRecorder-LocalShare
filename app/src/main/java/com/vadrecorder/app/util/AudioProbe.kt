package com.vadrecorder.app.util

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import java.io.File

/** 读音频头拿真实时长（ms）。导入 / 分享进来的文件名不一定符合 yyyyMMdd_HHmm-HHmm，
 *  无法靠文件名估算，用元数据兜底；读不出返回 0，由调用方决定如何显示 / 上传判断。 */
object AudioProbe {

    fun durationMs(context: Context, file: File?, uri: Uri?): Long = runCatching {
        val r = MediaMetadataRetriever()
        try {
            when {
                file != null && file.isFile -> r.setDataSource(file.absolutePath)
                uri != null -> r.setDataSource(context, uri)
                else -> return 0L
            }
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } finally {
            runCatching { r.release() }
        }
    }.getOrDefault(0L)
}
