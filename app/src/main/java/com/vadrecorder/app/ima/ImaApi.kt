package com.vadrecorder.app.ima

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * IMA 知识库 OpenAPI 客户端（零第三方依赖）。
 *
 * Base URL: https://ima.qq.com/openapi/wiki/v1
 * 认证 Header: ima-openapi-clientid / ima-openapi-apikey
 *
 * 上传一个音频文件的完整链路：
 *   create_media  -> 拿到 media_id + COS 临时凭证
 *   COS PUT       -> 用 COS V5 签名（HMAC-SHA1，手写，见 [putToCos]）把字节流传上去
 *   add_knowledge -> media_type=15（录音），带 folder_id 落到指定知识库的指定文件夹
 *
 * IMA 侧对录音会自动做转写并生成纪要。音频限制：单文件 100 MB / 2 小时。
 * 参考：IMA 知识库 OpenAPI 文档、腾讯云 COS 请求签名文档。
 */
object ImaApi {

    private const val TAG = "ImaApi"
    private const val BASE = "https://ima.qq.com/openapi/wiki/v1"
    private const val MEDIA_TYPE_RECORDING = 15
    /** get_knowledge_list 把文件夹作为特殊知识条目返回，media_type=99 */
    private const val MEDIA_TYPE_FOLDER = 99
    private const val CONNECT_TIMEOUT_MS = 20_000
    private const val READ_TIMEOUT_MS = 60_000
    private const val UPLOAD_READ_TIMEOUT_MS = 5 * 60 * 1000

    data class Named(val id: String, val name: String)

    class ImaException(message: String) : Exception(message)

    /** [upload] 的返回值：云端 media_id + 实际落到的文件夹 id（供后续删除验证用） */
    data class UploadResult(val mediaId: String, val folderId: String)

    /** create_media 返回的 COS 临时上传凭证 */
    private data class Credential(
        val token: String,
        val secretId: String,
        val secretKey: String,
        val startTime: Long,
        val expiredTime: Long,
        val appid: String,
        val bucketName: String,
        val region: String,
        val customDomain: String,
        val cosKey: String
    ) {
        companion object {
            fun from(o: JSONObject): Credential {
                fun s(vararg keys: String): String {
                    for (k in keys) {
                        val v = o.optString(k, "")
                        if (v.isNotEmpty()) return v
                    }
                    return ""
                }
                return Credential(
                    token = s("token", "session_token"),
                    secretId = s("secret_id", "tmp_secret_id"),
                    secretKey = s("secret_key", "tmp_secret_key"),
                    startTime = o.optLong("start_time", 0L),
                    expiredTime = o.optLong("expired_time", 0L),
                    appid = s("appid"),
                    bucketName = s("bucket_name", "bucket"),
                    region = s("region"),
                    customDomain = s("custom_domain"),
                    cosKey = s("cos_key")
                )
            }
        }
    }

    // -----------------------------------------------------------------
    // OpenAPI
    // -----------------------------------------------------------------

    /** 拉取当前账号「有权限添加内容」的知识库列表（分页） */
    fun listKnowledgeBases(cfg: ImaConfig): List<Named> {
        val result = ArrayList<Named>()
        var cursor = ""
        repeat(20) {
            val body = JSONObject().put("cursor", cursor).put("limit", 50)
            val p = post(cfg, "get_addable_knowledge_base_list", body)
            val arr = p.optJSONArray("addable_knowledge_base_list") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "")
                if (id.isNotEmpty()) result += Named(id, o.optString("name", id))
            }
            val next = p.optString("next_cursor", "")
            if (p.optBoolean("is_end", true) || next.isEmpty()) return result
            cursor = next
        }
        return result
    }

    /**
     * 列出指定层级下的文件夹；parentFolderId 为空表示根目录（此时不传 folder_id 参数）。
     *
     * IMA 的 get_knowledge_list 把「文件夹」当作一种特殊知识条目，与普通文件混在同一个
     * knowledge_list 里，常见的两种形态（不同版本/接口返回其一或并存）：
     *   A) media_type = 99 的文件夹条目：ID 在 media_id（通常带 folder_ 前缀），名称在 title
     *   B) 文档里的 FolderInfo：显式 folder_id + name（可能单独放在 folder_list / folders）
     * 早期实现只认形态 B 的 folder_id，导致根目录明明有文件夹却被全部过滤，显示「没有子文件夹」。
     * 这里把多个候选数组合并、按 ID 去重，两种形态都能识别。
     */
    fun listFolders(cfg: ImaConfig, parentFolderId: String = ""): List<Named> {
        val found = LinkedHashMap<String, Named>()
        var cursor = ""
        repeat(20) {
            val body = JSONObject()
                .put("cursor", cursor)
                .put("limit", 50)
                .put("knowledge_base_id", cfg.knowledgeBaseId)
            if (parentFolderId.isNotEmpty()) body.put("folder_id", parentFolderId)
            val p = post(cfg, "get_knowledge_list", body)

            // 不能写成 a ?: b ?: c —— 若某个数组存在但为空，会挡住后面真正有数据的数组
            for (key in arrayOf("folder_list", "folders", "knowledge_list", "list", "items")) {
                val arr = p.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    collectFolder(o, found)
                    // 少数版本把 FolderInfo 嵌在子对象里
                    o.optJSONObject("folder_info")?.let { collectFolder(it, found) }
                }
            }
            if (cursor.isEmpty()) {
                Log.d(TAG, "get_knowledge_list 首页：响应 ${p.length()} 个字段，识别到 ${found.size} 个文件夹")
            }
            val next = p.optString("next_cursor", "")
            if (p.optBoolean("is_end", true) || next.isEmpty()) return found.values.toList()
            cursor = next
        }
        return found.values.toList()
    }

    private fun collectFolder(o: JSONObject, out: MutableMap<String, Named>) {
        val id = folderIdOf(o)
        if (id.isEmpty() || out.containsKey(id)) return
        val name = o.optString("name", "").ifEmpty {
            o.optString("title", "").ifEmpty { id }
        }
        out[id] = Named(id, name)
    }

    /** 识别文件夹条目并取出它的 ID；普通文件返回空字符串 */
    private fun folderIdOf(o: JSONObject): String {
        val mediaType = o.optInt("media_type", -1)
        // 已知普通文件类型（PDF/Word/录音…）：即便带 folder_id 也只是「所属文件夹」，不是文件夹本身
        if (mediaType in 1..16 && mediaType != MEDIA_TYPE_FOLDER) return ""
        val flagged = mediaType == MEDIA_TYPE_FOLDER ||
                o.optBoolean("is_folder", false) ||
                o.optString("type", "") == "folder" ||
                o.optInt("type", -1) == MEDIA_TYPE_FOLDER
        val explicit = o.optString("folder_id", "")
        if (explicit.isNotEmpty()) {
            // 形态 A 的文件夹同时有 media_id 与 folder_id 时以 folder_id 为准；
            // 若条目带 media_id 却没有任何文件夹标志，folder_id 多半是父级 ID，跳过
            if (o.optString("media_id", "").isNotEmpty() && !flagged) return ""
            return explicit
        }
        if (!flagged) return ""
        return o.optString("media_id", o.optString("id", ""))
    }

    /** 仅用于「测试连接」：成功返回知识库数量 */
    fun testConnection(cfg: ImaConfig): Int = listKnowledgeBases(cfg).size

    /** 日期文件夹 ID 缓存：knowledgeBaseId | 父文件夹 | yyyyMMdd -> folder_id */
    private val dateFolderCache = ConcurrentHashMap<String, String>()

    /**
     * 解析本次上传应该落到哪个文件夹。
     *
     * 本地是 Recordings/yyyyMMdd/，IMA 侧也按「目标文件夹/yyyyMMdd/」组织。
     * IMA OpenAPI 只提供 get_knowledge_list / search_knowledge 来**定位**文件夹，
     * **没有创建文件夹接口**，所以日期文件夹必须已存在：
     *  - 找到 -> 用它的 ID，层级与本地一致；
     *  - 没找到且非严格模式 -> 降级传到用户选的目标文件夹（同步不中断）；
     *  - 没找到且严格模式 -> 抛错，任务留在队列里退避重试，用户建好后自动成功。
     */
    private fun targetFolderFor(cfg: ImaConfig, dayKey: String): String {
        if (!cfg.keepDateFolder || dayKey.isEmpty()) return cfg.folderId
        val key = "${cfg.knowledgeBaseId}|${cfg.folderId}|$dayKey"
        dateFolderCache[key]?.let { return it }
        val folders = listFolders(cfg, cfg.folderId)
        val hit = folders.firstOrNull { it.name == dayKey }
        if (hit != null) {
            dateFolderCache[key] = hit.id
            return hit.id
        }
        if (cfg.strictDateFolder) {
            throw ImaException(
                "IMA 里没有 $dayKey 日期文件夹，请先在 IMA 客户端创建（OpenAPI 不支持自动新建文件夹）；创建后会自动重试上传"
            )
        }
        Log.w(TAG, "未找到 $dayKey 日期文件夹，本次降级上传到目标文件夹")
        return cfg.folderId
    }

    /** 手动改了知识库/目标文件夹后清缓存，避免用错旧 ID */
    fun clearFolderCache() = dateFolderCache.clear()

    /** 上传一个已收尾（重命名完成、编码器已 close）的音频文件，返回云端 media_id 与落到的文件夹 id */
    fun upload(
        cfg: ImaConfig,
        file: File,
        dayKey: String = "",
        onProgress: (Int) -> Unit = {}
    ): UploadResult {
        require(file.isFile) { "文件不存在：${file.name}" }
        val ext = file.extension.lowercase(java.util.Locale.US)
        val contentType = ImaConfig.contentTypeOf(ext)
        require(contentType != "application/octet-stream") { "不支持的音频格式：$ext" }
        // 真实进度分三段：解析文件夹 + create_media 占 1~3%，COS 字节流占 3~92%，
        // add_knowledge 占 92~96%，最后 100% 由 ImaUploader 在写回「已同步」后补上。
        onProgress(1)
        // 先解析目标日期文件夹：严格模式下若不存在，直接失败，避免白传一遍 COS
        val folderId = targetFolderFor(cfg, dayKey)

        val created = post(cfg, "create_media", JSONObject()
            .put("file_name", file.name)
            .put("file_size", file.length())
            .put("content_type", contentType)
            .put("knowledge_base_id", cfg.knowledgeBaseId)
            .put("file_ext", ext))
        val mediaId = created.optString("media_id", "")
        val credObj = created.optJSONObject("cos_credential")
            ?: created.optJSONObject("credential")
            ?: throw ImaException("create_media 未返回 COS 上传凭证")
        val cred = Credential.from(credObj)
        if (cred.secretId.isEmpty() || cred.cosKey.isEmpty()) {
            throw ImaException("COS 凭证字段不完整")
        }
        onProgress(3)

        putToCos(cred, file, contentType, onProgress)
        onProgress(94)

        val add = JSONObject().apply {
            put("media_type", MEDIA_TYPE_RECORDING)
            put("media_id", mediaId)
            // 文件上传时 title 必须与 file_name（含扩展名）一致
            put("title", file.name)
            put("knowledge_base_id", cfg.knowledgeBaseId)
            if (folderId.isNotEmpty()) put("folder_id", folderId)
            put("file_info", JSONObject()
                .put("cos_key", cred.cosKey)
                .put("file_size", file.length())
                .put("last_modify_time", file.lastModified() / 1000L)
                .put("file_name", file.name))
        }
        post(cfg, "add_knowledge", add)
        onProgress(96)
        return UploadResult(mediaId, folderId)
    }

    // -----------------------------------------------------------------
    // 删除（隐藏接口 + 验证）
    // -----------------------------------------------------------------

    /**
     * 从知识库删除一个已上传条目，返回 true = **验证过**云端已查不到该条目。
     *
     * ⚠️ 现实：IMA OpenAPI **官方从未开放删除接口**。社区反复实测确认
     * delete_knowledge / remove_knowledge / delete_media 等端点要么后端不识别
     * （返回成功但根本没删），要么只把文件挪进回收站——「返回成功 ≠ 真删除」。
     * 因此本方法只做「最大努力尝试 + 权威验证」：
     *  1. 遍历社区探测过的多个候选删除端点（多路径 × 多参数风格，主端点再补一次 HTTP DELETE）；
     *  2. 全部尝试完后，用「按文件夹枚举 get_knowledge_list + 标题搜索」双重验证条目是否真不可见；
     *  3. 只有验证通过才返回 true，其余一律 false，绝不「假成功」。
     * 调用方拿到 false 应当如实告知用户，并引导其到 IMA 客户端手动删除。
     */
    fun deleteKnowledge(cfg: ImaConfig, mediaId: String, title: String, folderId: String = ""): Boolean {
        if (mediaId.isEmpty()) return false
        val kb = cfg.knowledgeBaseId
        // 多种参数风格：单 id（带文件夹）/ 数组 / 带标题——覆盖社区实测过的几种形态
        val bodies = listOf(
            JSONObject().put("knowledge_base_id", kb).put("media_id", mediaId).put("folder_id", folderId),
            JSONObject().put("knowledge_base_id", kb).put("media_ids", JSONArray().put(mediaId)),
            if (title.isNotEmpty())
                JSONObject().put("knowledge_base_id", kb).put("media_id", mediaId).put("title", title)
            else
                JSONObject().put("knowledge_base_id", kb).put("id", mediaId)
        )
        // 社区探测过的候选删除端点（按出现频率排序，取最可能被后端识别的几个）
        val endpoints = listOf("delete_knowledge", "remove_knowledge", "delete_media")
        for (ep in endpoints) {
            for (body in bodies) {
                runCatching { request(cfg, ep, body, "POST") }
            }
            // 主端点额外试一次 HTTP DELETE（部分网关只认 DELETE 语义）
            if (ep == endpoints.first()) {
                for (body in bodies) runCatching { request(cfg, ep, body, "DELETE") }
            }
            // 端点之间稍作停顿，避免触发 IMA 限频（429）把后面的验证请求也打挂
            runCatching { Thread.sleep(150) }
        }
        return !entryVisible(cfg, mediaId, title, folderId)
    }

    /**
     * 按标题在知识库里找同名条目的 media_id；找不到返回空串。
     * 用于兼容旧版本上传、未记录 media_id 的已同步条目。
     */
    fun findMediaId(cfg: ImaConfig, title: String): String {
        if (title.isEmpty()) return ""
        return runCatching {
            var cursor = ""
            repeat(5) {
                val p = post(cfg, "search_knowledge", JSONObject()
                    .put("query", title)
                    .put("knowledge_base_id", cfg.knowledgeBaseId)
                    .put("cursor", cursor))
                val arr = p.optJSONArray("info_list") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("title", "") == title) {
                        return@runCatching o.optString("media_id", "")
                    }
                }
                val next = p.optString("next_cursor", "")
                if (p.optBoolean("is_end", true) || next.isEmpty()) return@runCatching ""
                cursor = next
            }
            ""
        }.getOrDefault("")
    }

    /**
     * 条目在知识库里是否仍可见。用两种独立手段交叉验证，避免单一手段的偏差：
     *  1) 按文件夹（知道的话）或整个知识库**直接枚举** get_knowledge_list，看 media_id 是否还在
     *     ——这是最权威的判断，不依赖搜索索引（索引有时延、且模糊匹配会漏）；
     *  2) 兜底再用 search_knowledge 按标题精确比对 media_id。
     * 三态返回：CONFIRMED_VISIBLE（确认还在）/ CONFIRMED_GONE（确认已不在）/ UNKNOWN（验证失败，
     * 多半是限频/网络异常，这时**保守当作还在**，绝不允许「假删除」）。
     */
    private enum class Visibility { CONFIRMED_VISIBLE, CONFIRMED_GONE, UNKNOWN }

    private fun entryVisible(cfg: ImaConfig, mediaId: String, title: String, folderId: String): Boolean {
        return when (checkVisibility(cfg, mediaId, title, folderId)) {
            Visibility.CONFIRMED_VISIBLE -> true
            Visibility.CONFIRMED_GONE -> false
            Visibility.UNKNOWN -> true // 验证不可靠时保守：视为仍在，避免假删除
        }
    }

    private fun checkVisibility(cfg: ImaConfig, mediaId: String, title: String, folderId: String): Visibility {
        val byList = enumerateContains(cfg, mediaId, folderId)
        if (byList == Visibility.CONFIRMED_VISIBLE) return Visibility.CONFIRMED_VISIBLE
        // 列表没找到：若已知标题，再用搜索二次确认；否则依赖列表结论
        if (title.isNotEmpty()) {
            val bySearch = searchContains(cfg, mediaId, title)
            if (bySearch == Visibility.CONFIRMED_VISIBLE) return Visibility.CONFIRMED_VISIBLE
            if (byList == Visibility.CONFIRMED_GONE && bySearch == Visibility.CONFIRMED_GONE) {
                return Visibility.CONFIRMED_GONE
            }
            return Visibility.UNKNOWN
        }
        return byList
    }

    /** 直接列举知识库（指定文件夹优先）条目，三态判断 media_id 是否还在 */
    private fun enumerateContains(cfg: ImaConfig, mediaId: String, folderId: String): Visibility {
        var cursor = ""
        var finished = false
        // 最多翻 40 页（~2000 条）；普通录音知识库远小于此，命中即返回
        repeat(40) {
            val body = JSONObject()
                .put("knowledge_base_id", cfg.knowledgeBaseId)
                .put("cursor", cursor)
                .put("limit", 50)
            if (folderId.isNotEmpty()) body.put("folder_id", folderId)
            val p = runCatching { post(cfg, "get_knowledge_list", body) }.getOrNull() ?: return Visibility.UNKNOWN
            for (key in arrayOf("knowledge_list", "list", "items", "folder_list")) {
                val arr = p.optJSONArray(key) ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optInt("media_type", -1) == MEDIA_TYPE_FOLDER) continue // 跳过文件夹本身
                    if (o.optString("media_id", "") == mediaId) return Visibility.CONFIRMED_VISIBLE
                }
            }
            val next = p.optString("next_cursor", "")
            if (p.optBoolean("is_end", true) || next.isEmpty()) { finished = true; return@repeat }
            cursor = next
        }
        // 正常翻完所有页都没找到 = 确认已不在；中途异常 = 无法确认
        return if (finished) Visibility.CONFIRMED_GONE else Visibility.UNKNOWN
    }

    /** 按标题在知识库里精确搜索 media_id，三态返回（索引式，仅作二次确认） */
    private fun searchContains(cfg: ImaConfig, mediaId: String, title: String): Visibility {
        var cursor = ""
        var finished = false
        repeat(5) {
            val p = runCatching {
                post(cfg, "search_knowledge", JSONObject()
                    .put("query", title)
                    .put("knowledge_base_id", cfg.knowledgeBaseId)
                    .put("cursor", cursor))
            }.getOrNull() ?: return Visibility.UNKNOWN
            val arr = p.optJSONArray("info_list") ?: return Visibility.UNKNOWN
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("media_id", "") == mediaId) return Visibility.CONFIRMED_VISIBLE
            }
            val next = p.optString("next_cursor", "")
            if (p.optBoolean("is_end", true) || next.isEmpty()) { finished = true; return@repeat }
            cursor = next
        }
        return if (finished) Visibility.CONFIRMED_GONE else Visibility.UNKNOWN
    }

    private fun post(cfg: ImaConfig, path: String, body: JSONObject): JSONObject =
        request(cfg, path, body, "POST")

    /**
     * 网络层失败（Broken pipe / 连接被重置 / 超时等 IOException）自动换新连接重试一次；
     * 业务错误（retcode != 0 / HTTP 4xx）不重试，直接抛出。
     */
    private fun request(cfg: ImaConfig, path: String, body: JSONObject, method: String): JSONObject {
        var lastErr: IOException? = null
        repeat(2) { attempt ->
            try {
                return requestOnce(cfg, path, body, method)
            } catch (e: IOException) {
                lastErr = e
                Log.w(TAG, "$path 网络异常（第 ${attempt + 1} 次）：${e.message}")
            }
        }
        throw ImaException(friendlyNetError(lastErr!!))
    }

    private fun requestOnce(cfg: ImaConfig, path: String, body: JSONObject, method: String): JSONObject {
        val conn = (URL("$BASE/$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            doOutput = true
            useCaches = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            // 不复用连接，避免服务端已半关的 keep-alive 连接导致写请求体时 Broken pipe
            setRequestProperty("Connection", "close")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("ima-openapi-clientid", cfg.clientId.trim())
            setRequestProperty("ima-openapi-apikey", cfg.apiKey.trim())
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val http = conn.responseCode
            val text = readBody(conn, http)
            if (http !in 200..299) throw ImaException("HTTP ${http}：${text.take(200)}")
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw ImaException("响应不是 JSON：$path -> ${text.take(160)}")
            }
            // IMA 统一响应是 { "retcode":0, "errmsg":"", "data":{...} }；
            // 早期只检查 code，失败响应会被当成成功并静默返回空列表。
            val retcode = json.optInt("retcode", json.optInt("code", 0))
            if (retcode != 0) {
                var err = json.optString("errmsg", "")
                if (err.isEmpty()) err = json.optString("message", json.optString("msg", ""))
                throw ImaException("$path 返回 retcode=$retcode $err".trim())
            }
            // 不同接口可能把业务字段放在 data 子对象里，也可能平铺在根上；
            // 统一把 data 的键合并到根，调用方只需读一层。
            val merged = JSONObject(json.toString())
            json.optJSONObject("data")?.let { d ->
                val keys = d.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (!merged.has(k)) merged.put(k, d.opt(k))
                }
            }
            return merged
        } finally {
            conn.disconnect()
        }
    }

    private fun readBody(conn: HttpURLConnection, http: Int): String = runCatching {
        val stream = if (http in 200..299) conn.inputStream else conn.errorStream
        stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
    }.getOrDefault("")

    // -----------------------------------------------------------------
    // COS V5 签名 + PUT
    // -----------------------------------------------------------------

    /**
     * 腾讯云 COS 请求签名（q-sign-algorithm=sha1）：
     *   SignKey      = HMAC-SHA1(SecretKey, KeyTime)                    -> hex 小写
     *   HttpString   = put\n/<cos_key>\n\ncontent-length=<len>&host=<host>\n
     *   StringToSign = sha1\n<KeyTime>\nSHA1(HttpString)\n
     *   Signature    = HMAC-SHA1(SignKey【字符串形式】, StringToSign)  -> hex 小写
     * 临时密钥的 sessionToken 通过 x-cos-security-token 头传递，不参与签名。
     *
     * q-header-list 覆盖 content-length + host（与 IMA 官方 skill 上传脚本一致）；
     * host 优先用标准 COS 域名：custom_domain 多为加速/下载域名，CDN 层常拒收
     * PUT 签名请求（HTTP 403），仅作备选。
     */
    private fun putToCos(
        cred: Credential,
        file: File,
        contentType: String,
        onProgress: (Int) -> Unit
    ) {
        val hosts = cosHostCandidates(cred)
        var lastErr: Exception? = null
        for (host in hosts) {
            // 每个 host：网络异常（Broken pipe 等）同 host 重试一次，HTTP 错误直接换 host
            var httpFailed = false
            repeat(2) { attempt ->
                if (httpFailed) return@repeat
                try {
                    putToCosOnce(cred, host, file, contentType, onProgress)
                    Log.i(TAG, "COS 上传成功：${file.name} (${file.length()} B) via $host")
                    return
                } catch (e: ImaException) {
                    lastErr = e
                    httpFailed = true
                    Log.w(TAG, "COS 上传 HTTP 失败 host=$host：${e.message}")
                } catch (e: IOException) {
                    lastErr = e
                    Log.w(TAG, "COS 上传网络异常 host=$host（第 ${attempt + 1} 次）：${e.message}")
                }
            }
        }
        throw ImaException(
            (lastErr as? ImaException)?.message
                ?: "COS 上传失败：${friendlyNetError(lastErr ?: IOException("未知错误"))}"
        )
    }

    /** 上传 host 候选：标准 COS 域名在前（可靠），custom_domain 兜底 */
    private fun cosHostCandidates(cred: Credential): List<String> {
        val result = LinkedHashSet<String>()
        val bucket = if (cred.appid.isNotEmpty() && !cred.bucketName.endsWith("-${cred.appid}")) {
            "${cred.bucketName}-${cred.appid}"
        } else cred.bucketName
        if (bucket.isNotEmpty() && cred.region.isNotEmpty()) {
            result += "$bucket.cos.${cred.region}.myqcloud.com"
        }
        if (cred.customDomain.isNotBlank()) {
            result += cred.customDomain
                .removePrefix("https://").removePrefix("http://")
                .trimEnd('/')
        }
        return result.toList().filter { it.isNotBlank() }
    }

    private fun putToCosOnce(
        cred: Credential,
        host: String,
        file: File,
        contentType: String,
        onProgress: (Int) -> Unit
    ) {
        val path = "/" + encodePath(cred.cosKey.trimStart('/'))
        val keyTime = "${cred.startTime};${cred.expiredTime}"
        val signKey = hmacSha1Hex(cred.secretKey.trim(), keyTime)
        val len = file.length()
        val httpHeaders =
            "content-length=${encodePath(len.toString())}&host=${encodePath(host)}"
        val httpString = "put\n$path\n\n$httpHeaders\n"
        val stringToSign = "sha1\n$keyTime\n${sha1Hex(httpString)}\n"
        val signature = hmacSha1Hex(signKey, stringToSign)
        val authorization =
            "q-sign-algorithm=sha1&q-ak=${cred.secretId.trim()}" +
                    "&q-sign-time=$keyTime&q-key-time=$keyTime" +
                    "&q-header-list=content-length;host&q-url-param-list=&q-signature=$signature"

        val conn = (URL("https://$host$path").openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            useCaches = false
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = UPLOAD_READ_TIMEOUT_MS
            setFixedLengthStreamingMode(len)
            setRequestProperty("Connection", "close")
            setRequestProperty("Authorization", authorization)
            setRequestProperty("x-cos-security-token", cred.token.trim())
            setRequestProperty("Content-Type", contentType)
        }
        try {
            conn.outputStream.use { out ->
                file.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    val total = len.coerceAtLeast(1L)
                    var sent = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        sent += n
                        // 只按真实写入字节推进，映射到 3..92；同一百分比不重复回调。
                        // setFixedLengthStreamingMode(len) 要求总写入字节严格等于 len，
                        // 这里只是把原来的 copyTo 拆成手写循环，字节数完全一致。
                        val pct = 3 + (sent * 89L / total).toInt().coerceIn(0, 89)
                        if (pct != lastPct) {
                            onProgress(pct)
                            lastPct = pct
                        }
                    }
                }
            }
            val http = conn.responseCode
            if (http !in 200..299) {
                val body = readBody(conn, http)
                // 403 多为签名/host/凭证不匹配；把关键上下文打全，便于真机诊断
                Log.e(TAG, "COS HTTP $http host=$host keyTime=$keyTime " +
                        "bucket=${cred.bucketName} appid=${cred.appid} " +
                        "cosKey=${cred.cosKey} body=${body.take(500)}")
                throw ImaException(
                    "COS 上传失败 HTTP ${http}：" +
                            body.take(200).ifEmpty { "（服务端未返回详情，多为签名或域名不匹配）" }
                )
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 保留 / 与 URL 安全字符，其余按 UTF-8 字节百分号编码 */
    private fun encodePath(key: String): String {
        val sb = StringBuilder()
        for (ch in key) {
            if (ch == '/' || ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
                ch == '-' || ch == '_' || ch == '.' || ch == '~'
            ) {
                sb.append(ch)
            } else {
                for (b in ch.toString().toByteArray(Charsets.UTF_8)) {
                    sb.append('%').append("%02X".format(b.toInt() and 0xFF))
                }
            }
        }
        return sb.toString()
    }

    private fun sha1Hex(s: String): String {
        val d = MessageDigest.getInstance("SHA-1").digest(s.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }
    }

    /** 把常见网络异常翻译成用户可读的中文提示（Broken pipe 等原始文案太晦涩） */
    private fun friendlyNetError(e: Exception): String {
        val m = e.message ?: e.javaClass.simpleName
        return when {
            m.contains("Broken pipe", true) || m.contains("Connection reset", true) ->
                "网络连接中断（Broken pipe），请检查网络后重试"
            m.contains("timeout", true) -> "网络超时，请稍后重试"
            m.contains("resolve", true) || m.contains("UnknownHost", true) ->
                "无法连接服务器，请检查网络"
            else -> "网络错误：$m"
        }
    }

    private fun hmacSha1Hex(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA1"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
