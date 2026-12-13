package com.vadrecorder.app

import android.content.Context
import android.util.Base64
import androidx.appcompat.app.AppCompatDelegate
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import com.vadrecorder.app.ima.ImaConfig

/**
 * 保存「上一次的录音配置」「是否正在录音」以及「外观模式」。
 * 前台服务被系统杀掉后由 START_STICKY 拉起时，用配置恢复 7*24 录音。
 *
 * **跨进程录音活性（本轮重点）**
 *
 * 进程被强杀 / 用户从最近任务划掉时，`onDestroy()` / `finish()` 常常来不及执行，
 * 而 [RecordingState] 是内存 StateFlow（随进程消失）、磁贴状态由 SystemUI 缓存
 * （不会随 App 进程死亡复位）、前台服务通知若不保持 FGS 关联也会变成僵尸常驻通知。
 * 三者各说各话，就会出现「录音早停了，通知和磁贴却还显示正在录音」。
 *
 * 这里用一份**落盘的心跳时间戳**作为「是否真的有录音在跑」的唯一真相源：
 * 录音期间由 [beat] 周期性刷新；进程一旦死亡心跳即停止，超过 [STALE_AFTER_MS]
 * 就判定为僵死会话。磁贴、进程启动自愈都据此判断亮灭，而 START_STICKY 恢复录音时
 * 会立刻重新打心跳，所以正常的系统回收重启不会被误判。
 *
 * [KEY_RECORDING] 表达的是「用户意图 / 待恢复标记」：即使心跳超时也保留，
 * 供服务重启后继续录音（保活）；[isAlive] 才表达「此刻确实在录」。
 */
object Prefs {
    private const val NAME = "vad_recorder"
    private const val KEY_CONFIG = "config"
    private const val KEY_RECORDING = "recording"
    private const val KEY_THEME = "theme"
    private const val KEY_IMA = "ima_config"
    /** 分段完成后的输出方式：ima=上传知识库 / share=本机分享 / off=仅本地保存 */
    private const val KEY_OUTPUT_MODE = "output_mode"
    /** 录音循环最后一次打心跳的 wall clock（毫秒） */
    private const val KEY_HEARTBEAT = "heartbeat_ms"
    /** 最近一次录音文件成功封口写盘的墙钟时间（毫秒），供「上次录音最后保存到」提示 */
    private const val KEY_LAST_SAVED_WALL = "last_saved_wall_ms"
    /** 电池优化引导是否已提示过，避免每次开始录音都弹窗 */
    private const val KEY_BATTERY_HINT = "battery_hint_shown"
    /**
     * 用户主动点「隐藏」的时间戳（v1.15.2 兼容保留）：早期版本随后 finishAndRemoveTask
     * 把本任务从最近任务移除，系统回调 RecordingService.onTaskRemoved。这次移除是「隐身」
     * 不是「划掉」，录音必须继续，故用此标记让 onTaskRemoved 跳过收尾。带时间窗，避免
     * 陈旧标记误伤真实划掉；消费即清除。v1.16 起改用 setExcludeFromRecents 不再移除 task，
     * 本标记仅作兼容兜底。
     */
    private const val KEY_INTENTIONAL_HIDE = "intentional_hide_ms"
    /** 主动隐藏标记的有效窗口：onTaskRemoved 通常在任务移除后立刻到达 */
    private const val INTENTIONAL_HIDE_WINDOW_MS = 10_000L
    /**
     * 是否「永久隐藏多任务卡片」：开启后本应用所有 task 都排除出最近任务列表，
     * 且每次启动 / 回前台都重新应用，因此重新打开 App 新建的 task 也不会恢复卡片。
     * 用户可随时关闭以恢复显示。v1.16 取代旧版一次性的 finishAndRemoveTask。
     */
    private const val KEY_HIDE_FROM_RECENTS = "hide_from_recents"
    /** 用户通过 SAF 选择的自定义保存根目录（tree Uri 字符串）；空 = 应用专属目录 */
    private const val KEY_OUTPUT_TREE = "output_tree_uri"
    /**
     * 当前「长时间麦克风挂起」的开始墙钟（毫秒）。>0 表示正处于长时挂起，
     * 由录音服务在挂起超过阈值时写入，恢复采集时清除。磁贴 / 通知 / 主界面据此
     * 显示异常态，避免「磁贴恒亮在录、实际几小时没数据」的误导（v1.16.3）。
     */
    private const val KEY_LONG_MUTE_SINCE = "long_mute_since"
    /** 长时挂起期间累计丢失的墙钟时长（毫秒），挂起中随心跳刷新 */
    private const val KEY_LONG_MUTE_LOST = "long_mute_lost_ms"
    /** 长时挂起原因的枚举名（对应 StopEventStore.Reason） */
    private const val KEY_LONG_MUTE_REASON = "long_mute_reason"

    /** 录音循环写心跳的间隔 */
    const val HEARTBEAT_INTERVAL_MS = 5_000L
    /** 心跳超过这么久没刷新即判定录音进程已死（3 个心跳周期的余量） */
    const val STALE_AFTER_MS = 15_000L

    /** 0=跟随系统 1=浅色 2=深色 */
    const val THEME_SYSTEM = 0
    const val THEME_LIGHT = 1
    const val THEME_DARK = 2

    /** 分段完成后的输出方式（默认 ima，兼容老用户：升级后行为不变） */
    const val OUTPUT_IMA = "ima"
    const val OUTPUT_SHARE = "share"
    const val OUTPUT_OFF = "off"

    private fun sp(context: Context) =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun saveConfig(context: Context, config: RecordingConfig) {
        runCatching {
            val bytes = ByteArrayOutputStream().use { bos ->
                ObjectOutputStream(bos).use { it.writeObject(config) }
                bos.toByteArray()
            }
            sp(context).edit()
                .putString(KEY_CONFIG, Base64.encodeToString(bytes, Base64.NO_WRAP))
                .apply()
        }
    }

    fun loadConfig(context: Context): RecordingConfig? = runCatching {
        val raw = sp(context).getString(KEY_CONFIG, null) ?: return null
        val bytes = Base64.decode(raw, Base64.NO_WRAP)
        ObjectInputStream(ByteArrayInputStream(bytes)).use { it.readObject() as RecordingConfig }
    }.getOrNull()

    /**
     * 写入录音意图标记。
     * - true：同时立刻打第一个心跳，让磁贴/自愈逻辑马上认为「在录」；
     * - false：清除心跳。
     *
     * 刻意用 `commit()` 同步落盘：`onTaskRemoved` / 停止录音之后进程随时可能被杀，
     * `apply()` 的异步写盘来不及保证「已停止」这个状态不退回 true。
     */
    fun setRecording(context: Context, recording: Boolean) {
        val e = sp(context).edit().putBoolean(KEY_RECORDING, recording)
        if (recording) e.putLong(KEY_HEARTBEAT, System.currentTimeMillis())
        else e.remove(KEY_HEARTBEAT)
        e.commit()
    }

    /** 用户意图：上一次是「开始录音」且尚未被显式停止（供 START_STICKY 恢复用） */
    fun wasRecording(context: Context) = sp(context).getBoolean(KEY_RECORDING, false)

    /**
     * 录音循环周期性打心跳。用 `apply()`：内存值立即生效（磁贴同进程读得到），
     * 磁盘写入交给后台队列，**避免在高优先级音频线程上做同步 IO 导致采集丢帧**。
     * 进程被 SIGKILL 时最多丢最后一次心跳，而 [HEARTBEAT_INTERVAL_MS] 与
     * [STALE_AFTER_MS] 之间留了 3 个周期余量，不会因此误判为僵死。
     */
    fun beat(context: Context) {
        sp(context).edit()
            .putBoolean(KEY_RECORDING, true)
            .putLong(KEY_HEARTBEAT, System.currentTimeMillis())
            .apply()
    }

    /**
     * 此刻是否真的有录音在跑：意图标记为真 **且** 心跳新鲜。
     * 这是磁贴亮灭、界面与启动自愈判断状态的唯一依据，与内存 [RecordingState]
     * 无关 —— 进程死亡后内存状态不可信，而 SystemUI 缓存的磁贴状态不会自动复位。
     */
    fun isAlive(context: Context): Boolean {
        val p = sp(context)
        if (!p.getBoolean(KEY_RECORDING, false)) return false
        val beat = p.getLong(KEY_HEARTBEAT, 0L)
        if (beat <= 0L) return false
        // 系统时间被回拨时 age 为负，此时不判死，等下一次心跳纠正；
        // 只有「明显超时」才认定进程已不在录音。
        return System.currentTimeMillis() - beat <= STALE_AFTER_MS
    }

    /** 距上次心跳的毫秒数；无心跳返回 -1，供诊断与「意外中断」提示使用 */
    fun heartbeatAgeMs(context: Context): Long {
        val beat = sp(context).getLong(KEY_HEARTBEAT, 0L)
        return if (beat <= 0L) -1L else System.currentTimeMillis() - beat
    }

    /**
     * 最近一次录音数据真正落盘的墙钟时刻（v1.15.1）。
     *
     * 每次分段封口（closeCurrent）成功后写入「本段结束的墙钟时间」；进程被强杀、
     * 覆盖安装、服务重启都可能来不及走正常的停止流程，但已落盘的分片不会丢，
     * 这个时间戳就回答了用户最关心的问题：「上次录音最后保存到几点」。
     * 用 apply() 即可：每次封口才写一次，频率极低；且即使进程随后立刻死亡，
     * SharedPreferences 的内存值也已在下一次打开时可读（系统最终会落盘）。
     */
    fun setLastSavedWall(context: Context, wallMs: Long) {
        sp(context).edit().putLong(KEY_LAST_SAVED_WALL, wallMs).apply()
    }

    /** 0 = 从未有过成功落盘的录音（本次安装后还没录过） */
    fun lastSavedWall(context: Context): Long =
        sp(context).getLong(KEY_LAST_SAVED_WALL, 0L)

    fun batteryHintShown(context: Context) =
        sp(context).getBoolean(KEY_BATTERY_HINT, false)

    fun setBatteryHintShown(context: Context) {
        sp(context).edit().putBoolean(KEY_BATTERY_HINT, true).apply()
    }

    // ---- 长时间麦克风挂起（v1.16.3）----
    // 只在「录音服务仍活着 + 处于长时挂起」期间有效；心跳超时即视为过期，
    // 避免进程被杀后磁贴 / 通知一直显示「麦克风异常」。

    /** 开启一次长时挂起：写入开始墙钟、原因；丢失时长从 0 开始 */
    fun setLongMute(context: Context, sinceMs: Long, reason: String) {
        sp(context).edit()
            .putLong(KEY_LONG_MUTE_SINCE, sinceMs)
            .putLong(KEY_LONG_MUTE_LOST, 0L)
            .putString(KEY_LONG_MUTE_REASON, reason)
            .commit()
    }

    /** 挂起中随心跳刷新累计丢失时长 */
    fun updateLongMuteLost(context: Context, lostMs: Long) {
        sp(context).edit().putLong(KEY_LONG_MUTE_LOST, lostMs).apply()
    }

    fun clearLongMute(context: Context) {
        sp(context).edit()
            .remove(KEY_LONG_MUTE_SINCE)
            .remove(KEY_LONG_MUTE_LOST)
            .remove(KEY_LONG_MUTE_REASON)
            .apply()
    }

    data class LongMute(val sinceMs: Long, val lostMs: Long, val reason: String)

    /**
     * 当前是否处于有效的长时挂起：必须有 since 标记且录音心跳仍新鲜。
     * 进程被杀后心跳超时即返回 null，磁贴/通知自动恢复常态。
     */
    fun longMute(context: Context): LongMute? {
        val p = sp(context)
        val since = p.getLong(KEY_LONG_MUTE_SINCE, 0L)
        if (since <= 0L || !isAlive(context)) return null
        return LongMute(
            since,
            p.getLong(KEY_LONG_MUTE_LOST, 0L),
            p.getString(KEY_LONG_MUTE_REASON, "") ?: ""
        )
    }

    /**
     * 标记一次「主动隐藏」（同步 commit：紧接着 finishAndRemoveTask 会杀掉界面，
     * onTaskRemoved 随即读取，apply 的异步写盘可能来不及）。
     */
    fun markIntentionalHide(context: Context) {
        sp(context).edit().putLong(KEY_INTENTIONAL_HIDE, System.currentTimeMillis()).commit()
    }

    /**
     * 消费「主动隐藏」标记：仅当标记在 [INTENTIONAL_HIDE_WINDOW_MS] 窗口内才返回 true，
     * 且无论是否命中都清除，避免陈旧标记影响之后的真实划掉。
     */
    fun consumeIntentionalHide(context: Context): Boolean {
        val p = sp(context)
        val at = p.getLong(KEY_INTENTIONAL_HIDE, 0L)
        p.edit().remove(KEY_INTENTIONAL_HIDE).apply()
        return at > 0L && System.currentTimeMillis() - at <= INTENTIONAL_HIDE_WINDOW_MS
    }

    /** 「永久隐藏多任务卡片」开关状态 */
    fun hideFromRecents(context: Context) =
        sp(context).getBoolean(KEY_HIDE_FROM_RECENTS, false)

    fun setHideFromRecents(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_HIDE_FROM_RECENTS, enabled).commit()
    }

    /** IMA 上传配置：JSON 存储，字段增减向后兼容 */
    fun saveImaConfig(context: Context, config: ImaConfig) {
        sp(context).edit().putString(KEY_IMA, config.toJson()).apply()
    }

    fun loadImaConfig(context: Context): ImaConfig =
        ImaConfig.fromJson(sp(context).getString(KEY_IMA, null))

    /** 输出方式；未设置过返回 ima，保证升级后原有上传行为不变 */
    fun loadOutputMode(context: Context): String =
        sp(context).getString(KEY_OUTPUT_MODE, OUTPUT_IMA) ?: OUTPUT_IMA

    fun saveOutputMode(context: Context, mode: String) {
        val safe = if (mode in setOf(OUTPUT_IMA, OUTPUT_SHARE, OUTPUT_OFF)) mode else OUTPUT_IMA
        sp(context).edit().putString(KEY_OUTPUT_MODE, safe).apply()
    }

    // ---- 自定义保存位置（SAF tree Uri，权限由 Activity 侧 takePersistableUriPermission 持有）----

    fun outputTreeUri(context: Context): String =
        sp(context).getString(KEY_OUTPUT_TREE, "") ?: ""

    fun saveOutputTreeUri(context: Context, uri: String) {
        sp(context).edit().putString(KEY_OUTPUT_TREE, uri).apply()
    }

    fun clearOutputTreeUri(context: Context) {
        sp(context).edit().remove(KEY_OUTPUT_TREE).apply()
    }

    fun theme(context: Context) = sp(context).getInt(KEY_THEME, THEME_SYSTEM)

    fun saveTheme(context: Context, mode: Int) {
        sp(context).edit().putInt(KEY_THEME, mode.coerceIn(0, 2)).apply()
    }

    /** 应用全局夜间模式；AppCompat 会自动重建已启动的 Activity。 */
    fun applyThemeMode(mode: Int) {
        AppCompatDelegate.setDefaultNightMode(
            when (mode) {
                THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
    }
}
