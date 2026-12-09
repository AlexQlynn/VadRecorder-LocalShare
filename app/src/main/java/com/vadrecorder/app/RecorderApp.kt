package com.vadrecorder.app

import android.app.Application
import android.app.NotificationManager
import com.vadrecorder.app.ima.ImaUploader
import com.vadrecorder.app.storage.PartRecovery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 1) 在进程启动 earliest 阶段恢复用户选择的外观模式（含服务被拉起的场景）。
 * 2) 启动 IMA 上传循环。放在 Application 而非 RecordingService，是为了让「停止录音」
 *    之后、乃至未录音时，队列里的遗留文件仍能自动补传（进程存活期间一直有效）。
 *    改为事件驱动：未开启自动上传 / 队列无到期待办时完全跳过扫描（不 prune、
 *    不构造 Snapshot、不发射 StateFlow），文件收尾入队主动唤醒，平时只做 60s
 *    定时兜底，避免 7x24 后台空转。
 */
class RecorderApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        Prefs.applyThemeMode(Prefs.theme(this))

        // ---- 进程启动自愈：清掉「上一世」遗留的假录音状态 ----
        // 旧版本用 NotificationManager.notify() 刷新通知，那条通知丢失了
        // FLAG_FOREGROUND_SERVICE，进程被强杀后系统不会替我们移除，就变成永远
        // 留在通知栏的僵尸「录音中」。此刻服务必然还没进入前台，cancel 是安全的；
        // 若稍后被 START_STICKY 拉起，会重新 startForeground() 建一条新通知。
        runCatching {
            getSystemService(NotificationManager::class.java)
                .cancel(RecordingService.NOTIFICATION_ID)
        }
        // 请求磁贴重新绑定：onStartListening 按落盘心跳判定亮灭 ——
        // 进程已死 / 心跳超时即熄灭；服务随后恢复录音则重新点亮。
        // 这里刻意不写 Prefs.setRecording(false)：那是「用户意图」标记，
        // 清掉会阻止 START_STICKY 自动续录（与 7×24 保活相悖）。
        RecordTileService.requestUpdate(this)

        // 定时闹钟链兜底重算：进程被强杀 / 划掉后，系统里的闹钟可能已随
        // 任务执行而消耗，App 每次启动都重新挂「下一次」，防止定时链断。
        // reschedule 内部先 cancel 再 set，幂等，可与 ScheduleReceiver 重复调用。
        appScope.launch {
            runCatching { ScheduleManager.reschedule(this@RecorderApp) }
        }

        // 进程启动的第一时间抢救上次被强杀 / 划掉后残留的录音：
        // 用户「强制退出再打开」时数据就在这里回来，而不是等下次开始录音。
        appScope.launch {
            runCatching { PartRecovery.recover(this@RecorderApp) }
        }
        startUploadLoop()
    }

    private fun startUploadLoop() {
        appScope.launch {
            while (isActive) {
                // 没开启自动上传、或队列里没有到期待办：连 prune/publish 都不做
                if (ImaUploader.hasWork(this@RecorderApp)) {
                    runCatching { ImaUploader.runOnce(this@RecorderApp, force = false) }
                }
                // 事件驱动：有新文件入队立即再扫；否则最多等 60s 定时兜底
                ImaUploader.awaitScanRequest(UPLOAD_SCAN_INTERVAL_MS)
            }
        }
    }

    companion object {
        /** 定时兜底间隔；实际上传由文件收尾事件立即唤醒，失败重试由队列指数退避控制 */
        private const val UPLOAD_SCAN_INTERVAL_MS = 60_000L
    }
}
