package com.vadrecorder.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 「本机分享」输出通道。
 *
 * 设计取舍（为什么不是录完就弹分享面板）：
 *  - Android 10 起禁止后台应用直接启动 Activity。录音分段完成时服务在后台，
 *    直接 startActivity 会被系统丢弃，用户什么也看不到。
 *  - 合规入口是「通知的 PendingIntent」：用户点通知 = 用户主动触发，才允许拉起界面。
 *  - 7×24 场景每切一段就弹一次通知会把用户逼到关权限，所以这里只「登记」文件，
 *    等本次录制真正停止时汇总成一条通知，点一下把本次所有分段一起分享出去。
 *
 * 待分享列表落盘到 SharedPreferences（JSON），这样进程被强杀 / START_STICKY 恢复后
 * 已登记的文件不会丢。列表在用户点通知分享成功后清空；切离 share 模式时也清空，
 * 避免残留文件在下次切回来时被误分享。
 */
object ShareOutput {

    private const val TAG = "ShareOutput"
    private const val SP_NAME = "share_output"
    private const val KEY_PENDING = "pending_items"

    const val CHANNEL_ID = "share_ready"
    const val NOTIFICATION_ID = 1003

    /** path：本地文件绝对路径，或 SAF 文档的 content uri 字符串 */
    data class Item(val path: String, val name: String, val isUri: Boolean)

    private fun sp(context: Context) =
        context.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

    /** 登记一个分段文件（本地路径）。仅做内存/落盘记录，不弹界面、不做 IO 拷贝。 */
    fun collect(context: Context, file: File, name: String = file.name) {
        add(context, Item(file.absolutePath, name, false))
    }

    /** 登记一个 SAF 文档（自定义保存位置场景，本地副本已被删除）。 */
    fun collectUri(context: Context, uri: Uri, name: String) {
        add(context, Item(uri.toString(), name, true))
    }

    private fun add(context: Context, item: Item) {
        val list = read(context).toMutableList()
        // 同一路径重复登记时去重（例如异常恢复导致的重复收尾）
        if (list.any { it.path == item.path }) return
        list.add(item)
        write(context, list)
        Log.i(TAG, "登记待分享：${item.name}，共 ${list.size} 个")
    }

    fun read(context: Context): List<Item> {
        val raw = sp(context).getString(KEY_PENDING, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Item(
                    path = o.getString("path"),
                    name = o.optString("name", File(o.getString("path")).name),
                    isUri = o.optBoolean("isUri", false)
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun write(context: Context, items: List<Item>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(JSONObject().apply {
                put("path", item.path)
                put("name", item.name)
                put("isUri", item.isUri)
            })
        }
        sp(context).edit().putString(KEY_PENDING, arr.toString()).apply()
    }

    fun clear(context: Context) {
        sp(context).edit().remove(KEY_PENDING).apply()
    }

    /**
     * 录制停止时调用：有待分享文件才发一条汇总通知。
     * 通知由 PendingIntent 承载，用户点击后由 [ShareLaunchActivity] 拉起系统分享面板。
     */
    fun publishIfAny(context: Context) {
        val items = read(context)
        if (items.isEmpty()) return
        createChannel(context)

        val intent = Intent(context, ShareLaunchActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val immutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            PendingIntent.FLAG_IMMUTABLE
        } else 0
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or immutable
        val pi = PendingIntent.getActivity(context, 0, intent, flags)

        val title = "录音已就绪 · ${items.size} 段可分享"
        val text = "点击分享给本机其它应用（微信、网盘、笔记等）"
        val n = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_record)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOngoing(false)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        runCatching {
            (context.getSystemService(NotificationManager::class.java))
                .notify(NOTIFICATION_ID, n)
        }.onFailure { Log.w(TAG, "发分享通知失败：${it.message}") }
    }

    fun cancelNotification(context: Context) {
        runCatching {
            context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        }
    }

    private fun createChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(
            CHANNEL_ID,
            "录音分享提醒",
            NotificationManager.IMPORTANCE_HIGH
        ).apply { description = "录制停止后提醒你把录音分享给本机其它应用" }
        nm.createNotificationChannel(ch)
    }
}
