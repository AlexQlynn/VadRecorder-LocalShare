package com.vadrecorder.app

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import com.vadrecorder.app.util.FormatUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 快捷设置（下拉控制栏）磁贴：**点一次开始录音，再点一次结束录音**。
 *
 * 用法：下拉通知栏 → 编辑磁贴 → 把「VAD 录音」拖进已启用磁贴即可。
 * 本项目 minSdk 26，TileService（API 24+）在所有受支持机型上都可用。
 *
 * 关键设计：
 *  - 点击后复用 [ShortcutToggleActivity]（桌面快捷方式已有的透明开关页）：
 *    它统一处理麦克风权限检查、配置加载、startForegroundService 与提示，
 *    避免在 TileService 里再抄一份启停逻辑。更重要的是，由**前台 Activity**
 *    发起前台服务，可绕开 Android 12(API 31)+ 的「后台启动前台服务」限制
 *    （直接从 TileService 调 startForegroundService 可能被系统拒绝）。
 *  - **长按磁贴 = 打开应用**：系统默认行为是跳「应用信息」，这里不覆写任何
 *    TileService 回调（平台没有长按回调），而是在 AndroidManifest 给
 *    MainActivity 声明 ACTION_QS_TILE_PREFERENCES 过滤器，由系统直接拉起主界面。
 *  - **录音中亮起 / 没录熄灭**：磁贴图标的**颜色**由系统按 ACTIVE / INACTIVE
 *    着色，App 无法指定红或灰，所以用**图形**区分 —— 录音中用实心填充麦克风
 *    [R.drawable.ic_qs_tile_record]（点亮），待机用空心描边麦克风
 *    [R.drawable.ic_qs_tile_idle]（熄灭）；再叠加系统状态着色，亮/灭一眼可辨，
 *    且不受厂商 ROM 与深浅主题影响。
 *
 * **为什么亮灭不能只看内存状态（本轮重点）**
 *
 * `tile.state / icon / label` 是由 **SystemUI 进程缓存**的，App 进程被强杀或用户
 * 划掉任务后不会自动复位，会一直停留在上一次写入的 ACTIVE。而 [RecordingState]
 * 是内存 StateFlow，进程一死就没了。因此这里以 [Prefs.isAlive] 的**落盘心跳**
 * 为唯一依据：录音循环每 5 秒打一次，进程死亡后超过 [Prefs.STALE_AFTER_MS]
 * 即判定僵死；磁贴可见期间每秒重判一次，即使没收到 [requestUpdate] 也会自动熄灭。
 * 活着时仍订阅内存 StateFlow，保证启停切换跟手。
 */
@RequiresApi(24)
class RecordTileService : TileService() {

    /** 每次进入「监听」新建作用域，退出即取消，避免 7×24 常驻协程泄漏 */
    private var listeningScope: CoroutineScope? = null

    /** 上次真正写入 SystemUI 的状态键（亮灭+挂起分钟）；用于避免每秒重复跨进程 updateTile */
    private var lastRendered: String? = null

    override fun onStartListening() {
        super.onStartListening()
        // 重新绑定时强制重绘一次：SystemUI 可能在 App 进程死亡期间换过 Tile 对象
        lastRendered = null
        refresh()
        listeningScope?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listeningScope = scope
        scope.launch {
            // 进程存活时，服务的启停按内存状态即时反映（不依赖 1 秒轮询节拍）
            RecordingState.state.collect { refresh() }
        }
        scope.launch {
            // 进程被强杀后心跳停止、SystemUI 仍缓存着 ACTIVE：定时按落盘心跳重判，
            // 超时即熄灭。状态没变时 refresh() 内部会跳过 updateTile，开销可忽略。
            while (isActive) {
                delay(TILE_RECHECK_MS)
                refresh()
            }
        }
    }

    override fun onStopListening() {
        listeningScope?.cancel()
        listeningScope = null
        super.onStopListening()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        lastRendered = null
        refresh()
    }

    override fun onClick() {
        super.onClick()
        // 官方文档：API 28+ 由 TileService 启动 Activity 时，PendingIntent 内必须自带
        // FLAG_ACTIVITY_NEW_TASK（API 34 用不可变 PendingIntent，系统不会再帮忙补），
        // 否则部分机型单击磁贴会静默失败。这里显式带上，兼容所有受支持版本。
        val toggle = Intent(this, ShortcutToggleActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // API 34 起 Intent 版本弃用，改用 PendingIntent 版本
            val pi = PendingIntent.getActivity(
                this, REQ_TOGGLE, toggle,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(toggle)
        }
    }

    /**
     * 以落盘心跳判定亮灭；v1.16.3 起叠加「长时间麦克风挂起」异常态：
     * 挂起时磁贴虽仍 ACTIVE（服务活着、心跳在打），但副标题明确显示
     * 「⚠ 麦克风异常·已挂起 Xh 未录」，杜绝「磁贴恒亮在录、实际没录到声音」的误导。
     * 与上次状态键一致就不跨进程刷新 SystemUI。
     */
    private fun refresh() {
        val alive = Prefs.isAlive(this)
        val mute = Prefs.longMute(this) // 心跳超时自动返回 null，进程死了不会残留异常态
        // 挂起时长取整到分钟做去重键：既实时（每分钟），又不至于每秒跨进程刷新
        val muteMinutes = mute?.let { (it.lostMs / 60_000L).toInt() } ?: -1
        val key = "$alive|$muteMinutes"
        if (key == lastRendered) return
        // qsTile 可能还没绑定好，此时不能记成「已渲染」，否则下次重绘会被跳过
        val tile = qsTile ?: return
        lastRendered = key
        tile.state = if (alive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (alive) "停止录音" else "开始录音"
        // 录音中 = 实心「点亮」，待机 = 空心「熄灭」。图标颜色仍由系统按
        // ACTIVE / INACTIVE 着色，图形差异保证任何 ROM / 深浅主题下都看得出来。
        tile.icon = Icon.createWithResource(
            this,
            if (alive) R.drawable.ic_qs_tile_record else R.drawable.ic_qs_tile_idle
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when {
                mute != null -> "⚠ 麦克风异常 · 已挂起 ${FormatUtil.duration(mute.lostMs)} 未录"
                alive -> "正在录音"
                else -> "VAD 录音机"
            }
        }
        tile.updateTile()
    }

    companion object {
        private const val REQ_TOGGLE = 7
        private const val TILE_RECHECK_MS = 1_000L

        /**
         * 服务侧录音状态变化时，主动请求系统重新绑定磁贴（回调 onStartListening）。
         * ACTIVE_TILE 模式下系统默认只在点击时绑定，若不主动请求，从通知、
         * 桌面快捷方式或主界面启停录音时，磁贴图标可能停留在上一次的亮/灭状态。
         * 磁贴尚未被用户添加时系统会直接忽略该请求，不会抛异常。
         */
        fun requestUpdate(context: Context) {
            runCatching {
                TileService.requestListeningState(
                    context,
                    ComponentName(context, RecordTileService::class.java)
                )
            }
        }
    }
}
