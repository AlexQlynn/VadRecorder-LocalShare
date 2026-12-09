package com.vadrecorder.app.ima

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 待上传队列：落盘持久化，进程被杀 / 重启后不丢。
 *
 * - 分段文件正常收尾（编码器 close + 重命名）后才入队，绝不会上传半个文件。
 * - 上传成功后从队列移除并记入「已上传」签名集合，避免重复入队造成知识库里出现多条。
 * - 失败按指数退避重试；超过 [MAX_ATTEMPTS] 次不再自动重试，但保留在队列里可手动同步。
 * - 超限文件标记 skipped，不再消耗流量，界面上单独计数。
 */
data class UploadItem(
    /** 唯一键：本地文件为绝对路径；自定义位置(SAF)文件为 document uri 字符串 */
    val path: String,
    val name: String,
    val size: Long,
    /** 实际写入的音频时长（ms），用于 IMA 的 2 小时限制判断 */
    val durationMs: Long,
    /** 文件指纹，防重复上传 */
    val sig: String,
    /** true 表示 path 是一个 content:// Uri（自定义保存位置的副本） */
    val isUri: Boolean = false,
    val attempts: Int = 0,
    val nextRetryAt: Long = 0L,
    val skipped: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("path", path)
        put("name", name)
        put("size", size)
        put("duration_ms", durationMs)
        put("sig", sig)
        put("is_uri", isUri)
        put("attempts", attempts)
        put("next_retry_at", nextRetryAt)
        put("skipped", skipped)
    }

    fun with(attempts: Int = this.attempts,
             nextRetryAt: Long = this.nextRetryAt,
             skipped: Boolean = this.skipped) = copy(
        attempts = attempts,
        nextRetryAt = nextRetryAt,
        skipped = skipped
    )

    companion object {
        fun from(o: JSONObject) = UploadItem(
            path = o.optString("path", ""),
            name = o.optString("name", ""),
            size = o.optLong("size", 0L),
            durationMs = o.optLong("duration_ms", 0L),
            sig = o.optString("sig", ""),
            isUri = o.optBoolean("is_uri", false),
            attempts = o.optInt("attempts", 0),
            nextRetryAt = o.optLong("next_retry_at", 0L),
            skipped = o.optBoolean("skipped", false)
        )
    }
}

data class QueueStats(val pending: Int, val done: Int, val skipped: Int)

class UploadQueue private constructor(private val store: File) {

    companion object {
        const val MAX_ATTEMPTS = 24
        private const val MAX_REMEMBERED = 5000
        private const val BACKOFF_BASE_MS = 30_000L
        private const val BACKOFF_MAX_MS = 30 * 60 * 1000L

        @Volatile
        private var instance: UploadQueue? = null

        fun get(context: Context): UploadQueue = instance ?: synchronized(this) {
            instance ?: UploadQueue(File(context.applicationContext.filesDir, "ima_upload_queue.json"))
                .also { instance = it }
        }

        fun signatureOf(f: File) = "${f.absolutePath}|${f.length()}|${f.lastModified()}"
    }

    private val lock = Any()
    private val items = LinkedHashMap<String, UploadItem>()
    private val uploaded = LinkedHashSet<String>()
    /** 已成功上传过的 key（本地路径或 SAF uri 字符串），供文件列表判断「已同步」 */
    private val uploadedKeys = LinkedHashSet<String>()
    /** 已上传条目 key -> 云端 media_id，供「从云端删除」定位条目 */
    private val remoteIds = LinkedHashMap<String, String>()
    /** 已上传条目 key -> 云端文件夹 id，供删除时按文件夹精确枚举验证（未知则为空） */
    private val remoteFolders = LinkedHashMap<String, String>()
    /** 已上传条目 key -> 上传时指纹；取消已同步时要从 [uploaded] 移除，允许重新入队 */
    private val doneSigs = LinkedHashMap<String, String>()

    init {
        synchronized(lock) { loadLocked() }
    }

    /** 只有「已收尾」的文件才调用；重复入队会被指纹去重 */
    fun enqueue(f: File, durationMs: Long) {
        synchronized(lock) {
            if (!f.isFile) return
            val sig = signatureOf(f)
            if (uploaded.contains(sig) || items.containsKey(f.absolutePath)) return
            items[f.absolutePath] = UploadItem(
                path = f.absolutePath,
                name = f.name,
                size = f.length(),
                durationMs = durationMs,
                sig = sig
            )
            saveLocked()
        }
    }

    /**
     * 自定义保存位置（SAF）的文件入队：以 document uri 字符串为键，
     * 上传时先把内容拷到临时文件再复用本地文件的上传链路。
     */
    fun enqueueUri(uri: Uri, name: String, size: Long, durationMs: Long) {
        synchronized(lock) {
            val key = uri.toString()
            val sig = "uri:$key:$size"
            if (uploaded.contains(sig) || uploadedKeys.contains(key) || items.containsKey(key)) return
            items[key] = UploadItem(
                path = key,
                name = name,
                size = size,
                durationMs = durationMs,
                sig = sig,
                isUri = true
            )
            saveLocked()
        }
    }

    /** 取一条现在该处理的任务（跳过未到重试时间、已超限、已放弃的） */
    fun next(now: Long): UploadItem? = synchronized(lock) {
        items.values.firstOrNull {
            !it.skipped && it.attempts < MAX_ATTEMPTS && it.nextRetryAt <= now
        }
    }

    fun markDone(item: UploadItem, mediaId: String = "", folderId: String = "") {
        synchronized(lock) {
            items.remove(item.path)
            uploaded.add(item.sig)
            uploadedKeys.add(item.path)
            doneSigs[item.path] = item.sig
            if (mediaId.isNotEmpty()) remoteIds[item.path] = mediaId
            if (folderId.isNotEmpty()) remoteFolders[item.path] = folderId
            while (uploaded.size > MAX_REMEMBERED) {
                val first = uploaded.firstOrNull() ?: break
                uploaded.remove(first)
            }
            while (uploadedKeys.size > MAX_REMEMBERED) {
                val first = uploadedKeys.firstOrNull() ?: break
                uploadedKeys.remove(first)
                remoteIds.remove(first)
                remoteFolders.remove(first)
                doneSigs.remove(first)
            }
            saveLocked()
        }
    }

    fun markFailed(item: UploadItem) {
        synchronized(lock) {
            val attempts = item.attempts + 1
            val shift = attempts.coerceAtMost(6)
            val backoff = (BACKOFF_BASE_MS * (1L shl shift)).coerceAtMost(BACKOFF_MAX_MS)
            items[item.path] = item.with(
                attempts = attempts,
                nextRetryAt = System.currentTimeMillis() + backoff
            )
            saveLocked()
        }
    }

    fun markSkipped(item: UploadItem) {
        synchronized(lock) {
            items[item.path] = item.with(skipped = true)
            saveLocked()
        }
    }

    fun remove(item: UploadItem) {
        synchronized(lock) {
            items.remove(item.path)
            saveLocked()
        }
    }

    /** 手动同步时把之前放弃/跳过的项重新激活 */
    fun retryAll(now: Long) {
        synchronized(lock) {
            // 先复制一份再写回，避免遍历过程中修改 map
            items.entries.toList().forEach { (k, v) ->
                items[k] = v.with(attempts = 0, nextRetryAt = now, skipped = false)
            }
            saveLocked()
        }
    }

    /**
     * 单文件「立即同步」用：把指定路径的任务重置为「现在就能上传」
     * （清零尝试次数、退避时间、跳过标记）。若队列里还没有它，先由 [enqueue] 加入。
     */
    fun activate(path: String) = synchronized(lock) {
        val it = items[path] ?: return@synchronized
        items[path] = it.with(
            attempts = 0,
            nextRetryAt = System.currentTimeMillis(),
            skipped = false
        )
        saveLocked()
    }

    /** 该条目（本地路径或 SAF uri）是否已经成功上传过 */
    fun isUploaded(key: String): Boolean = synchronized(lock) {
        uploadedKeys.contains(key)
    }

    /** 该条目上传时记录的云端 media_id；旧版本上传的条目可能没有记录（返回 null） */
    fun remoteIdOf(key: String): String? = synchronized(lock) { remoteIds[key] }

    /** 该条目上传时落到的云端文件夹 id；未知时返回空串 */
    fun remoteFolderOf(key: String): String = synchronized(lock) { remoteFolders[key] ?: "" }

    /** 取消「已同步」标记：云端副本删除后调用，让文件回到未同步状态、允许重新上传 */
    fun markUnsynced(key: String) {
        synchronized(lock) {
            uploadedKeys.remove(key)
            remoteIds.remove(key)
            remoteFolders.remove(key)
            doneSigs.remove(key)?.let { uploaded.remove(it) }
            saveLocked()
        }
    }

    /** 清理本地文件已被删除的僵尸项（SAF uri 项无法直接判断存在性，保留） */
    fun prune() {
        synchronized(lock) {
            val gone = items.values
                .filter { !it.isUri && !File(it.path).isFile }
                .map { it.path }
            if (gone.isEmpty()) return
            gone.forEach { items.remove(it) }
            saveLocked()
        }
    }

    /**
     * 仍在队列里等待上传的 key 快照，供文件列表显示「待同步」。
     * 排除超限跳过与已放弃（attempts 打满）的项 —— 那些不会被自动处理，
     * 应该显示红云「未同步」，让用户点一下强制重试。
     * 退避等待中的项仍算排队，显示「待同步」符合实际。
     */
    fun queuedKeys(): Set<String> = synchronized(lock) {
        items.values
            .filter { !it.skipped && it.attempts < MAX_ATTEMPTS }
            .mapTo(LinkedHashSet()) { it.path }
    }

    fun stats(): QueueStats = synchronized(lock) {
        QueueStats(
            pending = items.values.count { !it.skipped && it.attempts < MAX_ATTEMPTS },
            done = uploaded.size,
            skipped = items.values.count { it.skipped || it.attempts >= MAX_ATTEMPTS }
        )
    }


    // -----------------------------------------------------------------
    // 持久化
    // -----------------------------------------------------------------

    private fun loadLocked() {
        if (!store.exists()) return
        runCatching {
            val o = JSONObject(store.readText(Charsets.UTF_8))
            val arr = o.optJSONArray("queue") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val item = runCatching { UploadItem.from(arr.getJSONObject(i)) }.getOrNull()
                    ?: continue
                if (item.path.isNotEmpty()) items[item.path] = item
            }
            val done = o.optJSONArray("uploaded") ?: JSONArray()
            for (i in 0 until done.length()) {
                val s = done.optString(i, "")
                if (s.isNotEmpty()) uploaded.add(s)
            }
            val doneKeys = o.optJSONArray("uploaded_keys") ?: JSONArray()
            for (i in 0 until doneKeys.length()) {
                val s = doneKeys.optString(i, "")
                if (s.isNotEmpty()) uploadedKeys.add(s)
            }
            o.optJSONObject("remote_ids")?.let { m ->
                val ks = m.keys()
                while (ks.hasNext()) {
                    val k = ks.next()
                    remoteIds[k] = m.optString(k, "")
                }
            }
            o.optJSONObject("done_sigs")?.let { m ->
                val ks = m.keys()
                while (ks.hasNext()) {
                    val k = ks.next()
                    doneSigs[k] = m.optString(k, "")
                }
            }
            o.optJSONObject("remote_folders")?.let { m ->
                val ks = m.keys()
                while (ks.hasNext()) {
                    val k = ks.next()
                    remoteFolders[k] = m.optString(k, "")
                }
            }
        }
    }

    private fun saveLocked() {
        runCatching {
            val root = JSONObject()
            root.put("queue", JSONArray().apply { items.values.forEach { put(it.toJson()) } })
            root.put("uploaded", JSONArray().apply { uploaded.forEach { put(it) } })
            root.put("uploaded_keys", JSONArray().apply { uploadedKeys.forEach { put(it) } })
            root.put("remote_ids", JSONObject().apply { remoteIds.forEach { (k, v) -> put(k, v) } })
            root.put("done_sigs", JSONObject().apply { doneSigs.forEach { (k, v) -> put(k, v) } })
            root.put("remote_folders", JSONObject().apply { remoteFolders.forEach { (k, v) -> put(k, v) } })
            val tmp = File(store.absolutePath + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(store)) {
                store.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
