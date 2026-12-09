package com.vadrecorder.app

import android.content.Context
import org.json.JSONObject

/**
 * 「时间播报」设置：**独立一份 JSON**，与 [RecordingConfig] 的 Serializable 结构完全解耦。
 *
 * 这样新增/调整字段不会触发旧存档反序列化出 JVM 默认值的问题（Int 变 0 会让旧配置
 * 读出无效阈值）。逐字段 optXxx + coerceIn，任何版本/缺字段都能安全落到默认值。
 *
 * 触发条件：
 *  - A：本次录音**第一次真正有音频要落盘**时（开头一直静音就一直不播）；
 *  - B：之后连续「无写入」达到 [silenceMinutes]，下一次有人声要落盘时再播一次。
 * 播报永远紧贴下一段人声写入文件，不单独生成只含播报的文件，也不在纯静音期凭空出声。
 */
data class AnnounceConfig(
    val enabled: Boolean = false,
    /** 连续无写入多久后，下一次落盘再播报一次；分钟级，1~180，默认 10 */
    val silenceMinutes: Int = DEFAULT_SILENCE_MIN
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("silenceMinutes", silenceMinutes)
    }

    companion object {
        const val DEFAULT_SILENCE_MIN = 10
        const val MIN_SILENCE_MIN = 1
        const val MAX_SILENCE_MIN = 180

        fun fromJson(o: JSONObject?): AnnounceConfig {
            if (o == null) return AnnounceConfig()
            return AnnounceConfig(
                enabled = o.optBoolean("enabled", false),
                silenceMinutes = o.optInt("silenceMinutes", DEFAULT_SILENCE_MIN)
                    .coerceIn(MIN_SILENCE_MIN, MAX_SILENCE_MIN)
            )
        }
    }
}

object AnnounceSettings {
    private const val SP = "vad_announce"
    private const val KEY = "config"

    private fun sp(c: Context) = c.getSharedPreferences(SP, Context.MODE_PRIVATE)

    fun load(c: Context): AnnounceConfig = runCatching {
        val raw = sp(c).getString(KEY, null) ?: return AnnounceConfig()
        AnnounceConfig.fromJson(JSONObject(raw))
    }.getOrDefault(AnnounceConfig())

    fun save(c: Context, cfg: AnnounceConfig) {
        sp(c).edit().putString(KEY, cfg.toJson().toString()).apply()
    }
}
