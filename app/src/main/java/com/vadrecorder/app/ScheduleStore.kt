package com.vadrecorder.app

import android.content.Context
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 定时任务的**独立持久化**：单独一份 SharedPreferences + 一条 JSON 数组。
 *
 * 刻意不复用 [RecordingConfig]（Java Serializable、serialVersionUID=8）：
 * 那个结构一旦增删字段，旧存档反序列化会拿到 JVM 默认值（Int 变 0），
 * 旧配置会读出无效阈值。这里用 org.json 逐字段 optXxx 读取，天然向后兼容。
 * 同理，时间播报设置也走独立键值，不碰 Serializable。
 */
object ScheduleStore {
    private const val SP = "vad_schedules"
    private const val KEY = "rules"

    private fun sp(c: Context) = c.getSharedPreferences(SP, Context.MODE_PRIVATE)

    fun load(c: Context): List<ScheduleRule> = runCatching {
        val raw = sp(c).getString(KEY, null) ?: return emptyList()
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            ScheduleRule.fromJson(arr.optJSONObject(i) ?: return@mapNotNull null)
        }
    }.getOrDefault(emptyList())

    /** 同步 commit：任务增删改后立刻要重算闹钟，不能让异步写盘造成链断 */
    fun save(c: Context, rules: List<ScheduleRule>) {
        val arr = JSONArray()
        rules.forEach { arr.put(it.toJson()) }
        sp(c).edit().putString(KEY, arr.toString()).commit()
    }

    fun add(c: Context, rule: ScheduleRule) = save(c, load(c) + rule)

    /** 按 id 替换整条任务；id 不存在时无副作用。编辑任务时保留原 id 与 enabled。 */
    fun update(c: Context, rule: ScheduleRule) = save(
        c, load(c).map { if (it.id == rule.id) rule else it }
    )

    fun remove(c: Context, id: String) = save(c, load(c).filterNot { it.id == id })

    /** 「仅一次」任务执行完置为停用，列表里保留可查，但不再触发 */
    fun markOnceDone(c: Context, ids: Set<String>) = save(
        c, load(c).map {
            if (it.id in ids && it.repeat == RepeatMode.ONCE) it.copy(enabled = false) else it
        }
    )

    fun hasAnyEnabled(c: Context) = load(c).any { it.enabled }

    /**
     * 计算 [after] 之后最近的一次触发，返回 (时刻, 该时刻全部启用任务)。
     * 同一时刻的多条任务合并返回，交由执行侧按「停止优先」消解冲突。
     * 无未来任务返回 null。
     */
    fun nextTrigger(
        c: Context,
        after: Long = System.currentTimeMillis()
    ): Pair<Long, List<ScheduleRule>>? {
        val grouped = load(c).asSequence()
            .mapNotNull { r -> r.nextTriggerMs(after)?.let { t -> t to r } }
            .groupBy({ it.first }, { it.second })
        val best = grouped.minByOrNull { it.key } ?: return null
        return best.key to best.value
    }

    /**
     * 常驻通知用的「下次 …」提示；无未来任务或任何异常都返回空串。
     * 通知刷新在录音循环里高频调用，这里必须自我兜底：辅助信息失败
     * 只该少显示一行提示，绝不能把异常冒泡上去终止整段录音。
     */
    fun nextHint(c: Context): String = runCatching {
        val next = nextTrigger(c) ?: return@runCatching ""
        val hms = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(next.first))
        val action = when {
            next.second.any { it.action == ScheduleAction.STOP } -> "停止"
            next.second.any { it.action == ScheduleAction.SPLIT } -> "切段"
            else -> "开始"
        }
        "下次 $hms 自动$action"
    }.getOrDefault("")

    /** 同一秒是否有多条启用任务（供设置页标红提示冲突；精确到秒） */
    fun conflictSeconds(c: Context): Set<Int> = load(c)
        .filter { it.enabled }
        .groupBy { it.secondOfDay }
        .filter { (_, list) -> list.size > 1 }
        .keys
}
