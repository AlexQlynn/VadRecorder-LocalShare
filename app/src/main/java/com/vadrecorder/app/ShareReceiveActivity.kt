package com.vadrecorder.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.vadrecorder.app.audio.OfflineVadProcessor
import com.vadrecorder.app.storage.FileImporter
import com.vadrecorder.app.util.AudioProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 接收「其它 App 分享音频到本 App」（ACTION_SEND / ACTION_SEND_MULTIPLE）。
 *
 * 处理方式：把每个分享来的音频**导入到文件列表**，紧接着对它做**离线 VAD 处理**，
 * 于是列表里会同时出现「原文件」与「原文件名_VAD」两个条目，二者都能播放、同步 IMA。
 *
 * 处理在 IO 线程串行执行，界面显示当前进度；全部完成后跳转到文件列表并结束本页。
 * 分享进来的 content:// Uri 只在本次处理期间可读，因此先落地成本地文件再处理。
 */
class ShareReceiveActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.US)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_share_receive)
        tvStatus = findViewById(R.id.tvShareStatus)

        val uris = extractUris(intent)
        if (uris.isEmpty()) {
            Toast.makeText(this, "没有收到可处理的音频", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        processAll(uris)
    }

    @Suppress("DEPRECATION") // 带 Class 参数的重载需 API 33，本项目 minSdk 26，用全版本可用的旧泛型 API
    private fun extractUris(src: Intent?): List<Uri> {
        if (src == null) return emptyList()
        val out = LinkedHashSet<Uri>()
        when (src.action) {
            Intent.ACTION_SEND_MULTIPLE -> {
                val list = runCatching {
                    src.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
                }.getOrNull()
                list?.forEach { out += it }
            }
            else -> {
                runCatching { src.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) }
                    .getOrNull()?.let { out += it }
            }
        }
        // 部分 App 只把 Uri 放在 clipData 里
        if (out.isEmpty()) {
            val clip = src.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i).uri?.let { out += it }
                }
            }
        }
        return out.toList()
    }

    private fun processAll(uris: List<Uri>) {
        lifecycleScope.launch(Dispatchers.IO) {
            val app = applicationContext
            val day = dayFmt.format(Date())
            var ok = 0
            var vadOk = 0
            var lastMsg = ""

            for ((index, uri) in uris.withIndex()) {
                val name = FileImporter.displayNameOf(app, uri)
                setStatus("正在导入 ${index + 1}/${uris.size}：$name")
                // 先落地，不立即入库：后面用本地文件做 VAD，再统一发布原文件
                val imported = FileImporter.import(app, uri, name, publishNow = false)
                val file: File? = imported.file
                if (file == null) {
                    lastMsg = imported.message
                    continue
                }
                ok++

                // 先做 VAD：publish 在配置自定义保存位置时会把本地文件移走，
                // 因此必须趁本地文件还在时完成解码处理（源时长也在此刻读取）。
                val dur = AudioProbe.durationMs(app, file, null)
                setStatus("正在 VAD 处理 ${index + 1}/${uris.size}：$name")
                val res = OfflineVadProcessor.process(
                    context = app,
                    srcUri = Uri.fromFile(file),
                    srcFile = file,
                    srcName = file.name,
                    dayKey = day
                ) { p ->
                    setStatus("正在 VAD 处理 ${index + 1}/${uris.size}：${p}%")
                }
                if (res.success) {
                    vadOk++
                    lastMsg = res.message
                }

                // 再把原文件入库（自定义保存位置 / IMA 队列）。若本地副本已被 publish
                // 移走也无妨：离线 VAD 已经处理完，产物由 process 自行入库。
                if (file.isFile) {
                    com.vadrecorder.app.storage.CompletedPublisher.publish(
                        app, file, day, file.name, dur
                    )
                }
            }

            withContext(Dispatchers.Main) {
                val msg = when {
                    ok == 0 -> lastMsg.ifEmpty { "导入失败" }
                    vadOk > 0 -> "已导入 $ok 个文件，VAD 处理完成 $vadOk 个"
                    else -> "已导入 $ok 个文件（未检测到人声或处理跳过）"
                }
                Toast.makeText(this@ShareReceiveActivity, msg, Toast.LENGTH_LONG).show()
                val i = Intent(this@ShareReceiveActivity, FileListActivity::class.java)
                i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                startActivity(i)
                finish()
            }
        }
    }

    private fun setStatus(text: String) {
        handler.post { tvStatus.text = text }
    }
}
