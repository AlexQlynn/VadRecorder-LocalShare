package com.vadrecorder.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 桌面快捷方式的落点：透明、无界面，进来只做一件事 ——
 * **正在录音就停止，没在录音就开始**，然后立即退出。
 * 用户全程看不到 App 界面，实现「一键开始 / 一键停止」。
 *
 * 权限缺失时不能录音，此时跳转主界面引导授权。
 */
class ShortcutToggleActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!hasMicPermission()) {
            Toast.makeText(this, "请先在 App 内授权麦克风权限，再使用一键录音", Toast.LENGTH_LONG).show()
            startActivity(
                Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            )
            finish()
            return
        }

        if (RecordingState.state.value.recording) {
            val intent = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_STOP
            }
            startService(intent)
            Toast.makeText(this, "已停止录音", Toast.LENGTH_SHORT).show()
        } else {
            val cfg = Prefs.loadConfig(this) ?: RecordingConfig()
            Prefs.saveConfig(this, cfg)
            val intent = Intent(this, RecordingService::class.java).apply {
                action = RecordingService.ACTION_START
                putExtra(RecordingConfig.EXTRA_CONFIG, cfg)
            }
            // 前台服务必须用 startForegroundService 启动（Android 8+）
            startForegroundService(intent)
            Toast.makeText(this, "已开始录音", Toast.LENGTH_SHORT).show()
        }

        // 稍延迟再退出，保证服务启动指令在前台窗口期内派发完成
        window.decorView.postDelayed({ finish() }, 400)
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
}
