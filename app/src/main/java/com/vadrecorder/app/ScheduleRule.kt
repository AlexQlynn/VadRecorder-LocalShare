package com.vadrecorder.app

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 定时任务的目标动作。每条任务只表达一个动作。
 * - START：开始一段新录音（仅在未录音时生效）；
 * - STOP：在静音安全点停止当前录音（不切断正在说的话）；
 * - SPLIT：在静音安全点把当前录音切成两个文件，录音本身不中断（未录音时忽略）。
 */
enum class ScheduleAction(val label: String) {
    START("开始录音"),
    SPLIT("切段(存文件继续录)"),
    STOP("停止录音(静音点)");

    companion object {
        fun from(v: String?) = values().firstOrNull { it.name == v } ?: START

        /**
         * 同一时刻多条任务的消解优先级：**STOP > SPLIT > START**。
         * 数值越大越优先，用于 [ScheduleManager.onAlarmFired] 选最终动作。
         */
        fun priority(a: ScheduleAction) = when (a) {
            START -> 1
            SPLIT -> 2
            STOP -> 3
        }
    }
}

/** 重复规则：按周重复，或仅一次（指定日期）。 */
enum class RepeatMode {
    WEEKLY, ONCE;

    companion object {
        fun from(v: String?) = values().firstOrNull { it.name == v } ?: WEEKLY
    }
}

/**
 * 一条定时任务 = 单个动作 + 精确到秒的时间点 + 重复规则。
 *
 * 刻意独立成 JSON 存储，**不塞进 [RecordingConfig]**：后者是 Java Serializable
 * （serialVersionUID=8），新增字段反序列化旧存档会拿到 JVM 默认值（Int 变 0），
 * 旧配置会读出无效阈值。这里用 org.json 逐字段 optXxx 读取，天然向后兼容
 * —— 新增的 [second] 字段用 `optInt("second", 0)`，v1.13 的旧任务读出来仍是整分钟。
 */
data class ScheduleRule(
    val id: String = System.nanoTime().toString(),
    val hour: Int = 8,
    val minute: Int = 0,
    /** 秒（0..59）。v1.13 旧任务无此字段，反序列化得 0，行为不变 */
    val second: Int = 0,
    val action: ScheduleAction = ScheduleAction.START,
    val repeat: RepeatMode = RepeatMode.WEEKLY,
    /** 位掩码：bit0=周日(Calendar.SUNDAY) … bit6=周六(Calendar.SATURDAY) */
    val weekDays: Int = ALL_DAYS,
    /** 仅一次时的日期 yyyyMMdd；WEEKLY 时忽略 */
    val date: String = "",
    val enabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("hour", hour)
        put("minute", minute)
        put("second", second)
        put("action", action.name)
        put("repeat", repeat.name)
        put("weekDays", weekDays)
        put("date", date)
        put("enabled", enabled)
    }

    val timeText: String get() = "%02d:%02d:%02d".format(Locale.US, hour, minute, second)

    /** 一天内的秒数，用于同刻冲突检测（精确到秒） */
    val secondOfDay: Int get() = (hour * 60 + minute) * 60 + second

    fun repeatText(): String = when (repeat) {
        RepeatMode.ONCE -> if (date.length == 8) {
            "仅一次 ${date.substring(0, 4)}/${date.substring(4, 6)}/${date.substring(6, 8)}"
        } else "仅一次"
        RepeatMode.WEEKLY -> when (weekDays) {
            ALL_DAYS -> "每天"
            WEEKDAYS -> "工作日"
            WEEKEND -> "周末"
            0 -> "未选重复日"
            else -> (Calendar.SUNDAY..Calendar.SATURDAY)
                .filter { weekDays and bitFor(it) != 0 }
                .joinToString("、") { dayName(it) }
        }
    }

    fun describe(): String = "$timeText · ${repeatText()} · ${action.label}"

    /**
     * 该任务在 [after] 之后的下一次触发时刻（严格大于 after）。
     * - ONCE：关机 / 错过的一律跳过，返回 null，开机后只重建未来的闹钟；
     * - WEEKLY：从 after 起最多扫未来 8 天，命中重复日且时间点已过则顺延到下一次。
     */
    fun nextTriggerMs(after: Long): Long? {
        if (!enabled) return null
        return when (repeat) {
            RepeatMode.ONCE -> {
                if (date.length != 8) return null
                val t = runCatching {
                    SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
                        .parse(date + "%02d%02d%02d".format(Locale.US, hour, minute, second))?.time
                }.getOrNull() ?: return null
                t.takeIf { it > after }
            }
            RepeatMode.WEEKLY -> {
                if (weekDays == 0) return null
                val c = Calendar.getInstance().apply { timeInMillis = after }
                for (i in 0..7) {
                    if (weekDays and bitFor(c.get(Calendar.DAY_OF_WEEK)) != 0) {
                        val cand = (c.clone() as Calendar).apply {
                            set(Calendar.HOUR_OF_DAY, hour)
                            set(Calendar.MINUTE, minute)
                            set(Calendar.SECOND, second)
                            set(Calendar.MILLISECOND, 0)
                        }.timeInMillis
                        if (cand > after) return cand
                    }
                    c.add(Calendar.DAY_OF_YEAR, 1)
                }
                null
            }
        }
    }

    companion object {
        const val ALL_DAYS = 0b1111111
        /** 周一~周五：bit1..bit5 */
        const val WEEKDAYS = 0b0111110
        /** 周日 + 周六：bit0 + bit6 */
        const val WEEKEND = 0b1000001

        /** Calendar.DAY_OF_WEEK(1..7) -> 位掩码 bit */
        fun bitFor(calendarDay: Int) = 1 shl (calendarDay - 1)

        fun dayName(calendarDay: Int) = when (calendarDay) {
            Calendar.SUNDAY -> "周日"
            Calendar.MONDAY -> "周一"
            Calendar.TUESDAY -> "周二"
            Calendar.WEDNESDAY -> "周三"
            Calendar.THURSDAY -> "周四"
            Calendar.FRIDAY -> "周五"
            Calendar.SATURDAY -> "周六"
            else -> ""
        }

        fun fromJson(o: JSONObject): ScheduleRule? = runCatching {
            ScheduleRule(
                id = o.getString("id"),
                hour = o.optInt("hour", 8).coerceIn(0, 23),
                minute = o.optInt("minute", 0).coerceIn(0, 59),
                // 旧任务无 second 字段 → 0，仍按整分钟触发
                second = o.optInt("second", 0).coerceIn(0, 59),
                action = ScheduleAction.from(o.optString("action")),
                repeat = RepeatMode.from(o.optString("repeat")),
                weekDays = o.optInt("weekDays", ALL_DAYS),
                date = o.optString("date", ""),
                enabled = o.optBoolean("enabled", true)
            )
        }.getOrNull()
    }
}
