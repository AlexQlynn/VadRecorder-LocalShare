package com.vadrecorder.app

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.widget.Toast

/**
 * 桌面快捷方式（一键开始 / 停止录音）。
 *
 * 用 [ShortcutManager.requestPinShortcut]（Android 8.0+，本项目 minSdk 26 全覆盖）
 * 把一个指向 [ShortcutToggleActivity] 的快捷方式钉到桌面；
 * 之后用户点快捷方式即可直接开/关录音，不需要打开 App 界面。
 */
object ShortcutHelper {

    private const val SHORTCUT_ID = "toggle_record"

    /** 请求把「一键录音」快捷方式添加到桌面。 */
    fun pinToggleShortcut(activity: Activity) {
        val sm = activity.getSystemService(ShortcutManager::class.java)
        if (sm == null || !sm.isRequestPinShortcutSupported) {
            Toast.makeText(activity, "当前桌面不支持添加快捷方式", Toast.LENGTH_LONG).show()
            return
        }

        val intent = Intent(activity, ShortcutToggleActivity::class.java).apply {
            action = Intent.ACTION_VIEW
        }
        val shortcut = ShortcutInfo.Builder(activity, SHORTCUT_ID)
            .setShortLabel("一键录音")
            .setLongLabel("一键开始 / 停止录音")
            .setIcon(Icon.createWithResource(activity, R.drawable.ic_shortcut_record))
            .setIntent(intent)
            .build()

        val callback = PendingIntent.getBroadcast(
            activity, 0, Intent(), PendingIntent.FLAG_IMMUTABLE
        )
        val accepted = sm.requestPinShortcut(shortcut, callback.intentSender)
        Toast.makeText(
            activity,
            if (accepted) "已请求添加快捷方式，请在桌面确认" else "添加快捷方式失败，请重试",
            Toast.LENGTH_LONG
        ).show()
    }
}
