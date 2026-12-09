package com.vadrecorder.app.ima

import org.json.JSONObject
import java.util.Locale

/**
 * IMA 知识库自动上传配置。
 *
 * 用 JSON 存 SharedPreferences（见 Prefs），不走 Serializable，
 * 这样以后增减字段不会碰到反序列化版本问题。
 * 凭证由用户自己在 https://ima.qq.com/agent-interface 生成后填入，绝不硬编码。
 */
data class ImaConfig(
    val enabled: Boolean = false,
    val clientId: String = "",
    val apiKey: String = "",
    val knowledgeBaseId: String = "",
    val knowledgeBaseName: String = "",
    /** 空字符串 = 上传到知识库根目录 */
    val folderId: String = "",
    val folderName: String = "根目录",
    /** 只在非计费网络（WiFi / 以太网）上传，避免 7×24 场景偷跑流量 */
    val wifiOnly: Boolean = true,
    /** 只在充电时上传（默认关闭，否则很多手机可能长期不上传） */
    val chargingOnly: Boolean = false,
    /** 超过 IMA 限制时跳过并提示，而不是白跑一趟流量 */
    val skipOversize: Boolean = true,
    /** 上传成功后删除本地文件；默认关闭，本地永远留一份 */
    val deleteAfterUpload: Boolean = false,
    /**
     * 保持与本地一致的「每日一个文件夹」层级：上传前在目标文件夹下查找同名的
     * yyyyMMdd 子文件夹，找到就传进去。IMA OpenAPI **没有创建文件夹接口**，
     * 所以找不到时只能降级或等待人工创建，见 [strictDateFolder]。
     */
    val keepDateFolder: Boolean = true,
    /** 严格模式：找不到 yyyyMMdd 子文件夹时不降级，报错并留在队列里等人工创建后重试 */
    val strictDateFolder: Boolean = false
) {
    fun isReady(): Boolean = enabled &&
            clientId.isNotBlank() && apiKey.isNotBlank() && knowledgeBaseId.isNotBlank()

    /** 仅检查「凭证是否齐备」，不要求开启自动上传 —— 供「立即同步」单文件手动上传使用 */
    fun hasCredentials(): Boolean =
            clientId.isNotBlank() && apiKey.isNotBlank() && knowledgeBaseId.isNotBlank()

    fun toJson(): String = JSONObject().apply {
        put("enabled", enabled)
        put("client_id", clientId)
        put("api_key", apiKey)
        put("kb_id", knowledgeBaseId)
        put("kb_name", knowledgeBaseName)
        put("folder_id", folderId)
        put("folder_name", folderName)
        put("wifi_only", wifiOnly)
        put("charging_only", chargingOnly)
        put("skip_oversize", skipOversize)
        put("delete_after_upload", deleteAfterUpload)
        put("keep_date_folder", keepDateFolder)
        put("strict_date_folder", strictDateFolder)
    }.toString()

    companion object {
        /** IMA 音频：单文件 100 MB、时长 2 小时内；上传后自动转写并生成纪要 */
        const val MAX_FILE_BYTES = 100L * 1024L * 1024L
        const val MAX_DURATION_MS = 2L * 60L * 60L * 1000L

        /** create_media / add_knowledge 用的 MIME；与 media_type=15「录音」对应 */
        fun contentTypeOf(ext: String): String = when (ext.lowercase(Locale.US)) {
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/x-m4a"
            "wav" -> "audio/wav"
            "aac" -> "audio/aac"
            else -> "application/octet-stream"
        }

        fun fromJson(raw: String?): ImaConfig {
            if (raw.isNullOrBlank()) return ImaConfig()
            return runCatching {
                val o = JSONObject(raw)
                ImaConfig(
                    enabled = o.optBoolean("enabled", false),
                    clientId = o.optString("client_id", ""),
                    apiKey = o.optString("api_key", ""),
                    knowledgeBaseId = o.optString("kb_id", ""),
                    knowledgeBaseName = o.optString("kb_name", ""),
                    folderId = o.optString("folder_id", ""),
                    folderName = o.optString("folder_name", "根目录"),
                    wifiOnly = o.optBoolean("wifi_only", true),
                    chargingOnly = o.optBoolean("charging_only", false),
                    skipOversize = o.optBoolean("skip_oversize", true),
                    deleteAfterUpload = o.optBoolean("delete_after_upload", false),
                    keepDateFolder = o.optBoolean("keep_date_folder", true),
                    strictDateFolder = o.optBoolean("strict_date_folder", false)
                )
            }.getOrDefault(ImaConfig())
        }
    }
}
