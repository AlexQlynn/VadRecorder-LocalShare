package com.vadrecorder.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.app.NotificationManager

/**
 * 定时闹钟的**兜底重算**（不在这里启动录音）。
 *
 * 开机、App 升级、系统时间/时区被改动、以及「闹钟和提醒」权限变化后，
 * 系统里挂着的闹钟可能失效或时间漂移，这里统一重新计算「下一次」并重挂。
 *
 * 注意：BOOT_COMPLETED 广播接收器**不允许**启动 microphone 类型的前台服务
 * （Android 14 起明确限制），所以这里只重挂闹钟，绝不 startForegroundService。
 * 到点后由 AlarmManager（系统组件）发 PendingIntent 拉起 [RecordingService]。
 */
class ScheduleReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        when (intent.action) {
            // v1.15：覆盖安装会强杀旧进程，录音随之中断，但 Prefs 心跳与「录音意图」
            // 还残留着 —— 15 秒宽限期内磁贴/通知仍显示「正在录音」（假亮）。这里在升级
            // 广播到达时主动清掉，并落盘「应用被更新」供下次打开 App 弹窗告知。
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                // 覆盖安装会强杀旧进程，录音随之中断。只要存在「上次在录音」的任何痕迹
                // ——意图标记未清 / 心跳仍在 / 已有未确认的停止事件——都落盘 APP_REPLACED，
                // 并覆盖旧进程倒下瞬间可能写入的临时原因（音频焦点丢失等）。
                // 旧版只在 wasRecording 为真时才写，常常被旧进程收尾清标记抢先，导致
                // 弹窗误报成「麦克风被占用」（v1.15.2 反馈）。
                val beatAge = Prefs.heartbeatAgeMs(app)
                val inSession = Prefs.wasRecording(app) ||
                        beatAge in 0L..RECENT_SESSION_MS ||
                        StopEventStore.peek(app) != null
                if (inSession) {
                    StopEventStore.note(app, StopEventStore.Reason.APP_REPLACED,
                        "更新前正在录音，更新后需重新开始")
                }
                // 清录音意图 + 心跳（setRecording(false) 会移除心跳），磁贴据此熄灭
                Prefs.setRecording(app, false)
                runCatching {
                    app.getSystemService(NotificationManager::class.java)
                        .cancel(RecordingService.NOTIFICATION_ID)
                }
                RecordTileService.requestUpdate(app)
                ScheduleManager.reschedule(app)
            }
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_LOCALE_CHANGED,
            // Android 12+ 用户在系统设置里开关「闹钟和提醒」时系统会发此广播。
            // 用字面量而非 AlarmManager 常量：后者 API 31 才有，字面量全版本安全。
            "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" ->
                ScheduleManager.reschedule(app)
        }
    }

    companion object {
        /**
         * 覆盖安装时「刚才还在录音」的心跳新鲜度判定窗口：心跳在此窗口内即认为
         * 更新打断了一次进行中的录音。取 5 分钟，远大于心跳周期(5s)与宽限期(15s)，
         * 又不至于把几分钟前早已结束的会话误判成被更新打断。
         */
        private const val RECENT_SESSION_MS = 5 * 60_000L
    }
}
