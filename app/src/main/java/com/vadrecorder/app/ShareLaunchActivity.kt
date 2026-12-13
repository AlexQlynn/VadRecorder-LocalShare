package com.vadrecorder.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import java.io.File

/**
 * 无界面中转页：由「录音分享提醒」通知的 PendingIntent 拉起。
 *
 * 存在的唯一理由是拿到「用户主动点击」这个前台身份——Android 不允许后台服务
 * 直接弹分享面板，但用户点了通知之后，本页处于前台，可以合法 startActivity(createChooser)。
 * 构造完分享面板立即 finish，用户看到的就是系统原生的分享面板。
 *
 * 分享面板成功弹出后清空待分享列表并移除通知（与项目里文件列表的分享行为一致：
 * 只负责把系统分享面板拉起来，不追踪用户最终选了哪个应用）。
 */
class ShareLaunchActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val uris = ShareOutput.read(this).mapNotNull { item ->
            if (item.isUri) {
                runCatching { Uri.parse(item.path) }.getOrNull()
            } else {
                runCatching {
                    FileProvider.getUriForFile(
                        this,
                        "$packageName.fileprovider",
                        File(item.path)
                    )
                }.getOrNull()
            }
        }

        if (uris.isEmpty()) {
            Toast.makeText(this, "没有可分享的录音文件", Toast.LENGTH_SHORT).show()
            ShareOutput.clear(this)
            ShareOutput.cancelNotification(this)
            finish()
            return
        }

        val share = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris[0]) }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
        share.type = "audio/*"
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

        // 用户点通知=用户主动发起，本页处于前台，此时弹分享面板符合系统规则
        runCatching {
            startActivity(Intent.createChooser(share, "分享录音"))
            ShareOutput.clear(this)
            ShareOutput.cancelNotification(this)
        }.onFailure {
            Toast.makeText(this, "无法分享：${it.message}", Toast.LENGTH_SHORT).show()
        }
        finish()
    }
}
