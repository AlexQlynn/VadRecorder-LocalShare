package com.vadrecorder.app

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「录音非正常停止」事件的落盘记录（v1.15）。
 *
 * 背景：录音可能因进程被杀、覆盖安装、被系统掐断麦克风等原因中断，而这些时刻
 * 进程往往即将死亡，内存 [RecordingState] 来不及送达界面，用户毫不知情。这里把
 * 一次异常停止的**原因、时刻、是否已恢复**写进 SharedPreferences，供：
 *  - 进程还活着时：立刻发一条通知（见 [StopEventStore.note]）；
 *  - 进程已死无法通知：下次打开 App 时由 MainActivity 读出并弹窗告知。
 *
 * 只保留**最近一条未确认**事件（用户确认后 [StopEventStore.clear]）。原因用枚举
 * 的 name 存字符串，新增原因天然向后兼容；时间格式固定，展示层自行本地化。
 */
object StopEventStore {
    private const val NAME = "vad_recorder"
    private const val KEY_EVENT = "stop_event"

    /** 停止原因。detail 保存补充信息（如 read 返回码、异常摘要）。 */
    enum class Reason(val label: String) {
        PROCESS_KILLED("应用进程被结束"),
        APP_REPLACED("应用被覆盖安装或更新"),
        TASK_REMOVED("应用被从后台划掉"),
        MIC_MUTED("麦克风在后台被暂停"),
        MIC_PREEMPTED("麦克风被其它应用占用（通话/录像等）"),
        /** 麦克风长时间不可用（v1.16.3）：挂起超过阈值，期间未录到声音 */
        MIC_LONG_MUTE("麦克风长时间不可用，期间未录到声音"),
        MIC_ERROR("麦克风采集异常"),
        STORAGE_FULL("存储空间不足或目录不可用"),
        EXCEPTION("录音过程发生异常"),
        UNKNOWN("未知原因");

        companion object {
            fun from(v: String?) = values().firstOrNull { it.name == v } ?: UNKNOWN
        }
    }

    data class Event(
        val reason: Reason,
        val atMs: Long,
        val detail: String = ""
    ) {
        fun toJson() = JSONObject().apply {
            put("reason", reason.name)
            put("atMs", atMs)
            put("detail", detail)
        }.toString()

        companion object {
            fun from(s: String?): Event? = runCatching {
                if (s.isNullOrBlank()) return null
                val o = JSONObject(s)
                Event(
                    Reason.from(o.optString("reason")),
                    o.optLong("atMs", 0L),
                    o.optString("detail", "")
                )
            }.getOrNull()
        }
    }

    private fun sp(c: Context) = c.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    /**
     * 落盘一次异常停止。同步 commit：异常后进程随时可能死亡，apply 的异步写盘
     * 可能来不及，导致下次启动读不到。用覆盖式保存，只留最近一次，避免堆积。
     */
    fun note(c: Context, reason: Reason, detail: String = "") {
        sp(c).edit()
            .putString(KEY_EVENT, Event(reason, System.currentTimeMillis(), detail).toJson())
            .commit()
    }

    fun peek(c: Context): Event? = Event.from(sp(c).getString(KEY_EVENT, null))

    /** 用户在弹窗里确认后清除，避免下次打开重复弹。 */
    fun clear(c: Context) {
        sp(c).edit().remove(KEY_EVENT).apply()
    }

    /** 供弹窗展示：yyyy-MM-dd HH:mm:ss */
    fun formatTime(atMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(atMs))
}
