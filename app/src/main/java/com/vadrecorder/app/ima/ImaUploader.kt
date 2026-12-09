package com.vadrecorder.app.ima

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.util.Log
import com.vadrecorder.app.Prefs
import com.vadrecorder.app.RecordingState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 上传编排：被前台服务的定时轮询和设置页的「立即同步」共同调用。
 * 全部是同步阻塞调用，请放在 IO 线程 / 协程里执行，绝不能占用录音线程。
 */
object ImaUploader {

    private const val TAG = "ImaUploader"
    private val busy = AtomicBoolean(false)

    /**
     * 文件收尾入队后的「立即扫描」信号。CONFLATED 只保留最近一次，
     * trySend 非阻塞，可从录音线程直接调用。
     */
    private val scanRequests = Channel<Unit>(Channel.CONFLATED)

    /** 队列里确有到期待办、且自动上传已开启时，才值得真正跑一轮扫描 */
    fun hasWork(context: Context): Boolean {
        if (!Prefs.loadImaConfig(context).isReady()) return false
        return UploadQueue.get(context).next(System.currentTimeMillis()) != null
    }

    /** 分段文件收尾入队后调用：唤醒上传循环，无需等定时兜底 */
    fun requestScan() {
        scanRequests.trySend(Unit)
    }

    /** 事件驱动：等待入队信号；超时则作为定时兜底再扫一次 */
    suspend fun awaitScanRequest(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { scanRequests.receive() }
    }

    /** 分段文件收尾后调用：只入队 + 刷新状态，不在这里做网络 IO */
    fun onFileCompleted(context: Context, file: File, durationMs: Long) {
        val cfg = Prefs.loadImaConfig(context)
        if (!cfg.isReady()) return
        val q = UploadQueue.get(context)
        q.enqueue(file, durationMs)
        publish(cfg, q, "新增待上传：${file.name}", "")
        requestScan()
    }

    /** 自定义保存位置（SAF）的文件收尾后入队；上传时按 uri 读取内容 */
    fun onFileCompleted(context: Context, uri: Uri, name: String, size: Long, durationMs: Long) {
        val cfg = Prefs.loadImaConfig(context)
        if (!cfg.isReady()) return
        val q = UploadQueue.get(context)
        q.enqueueUri(uri, name, size, durationMs)
        publish(cfg, q, "新增待上传：$name", "")
        requestScan()
    }

    /**
     * 跑一轮上传（自动上传轮询用）。受 WiFi / 充电 / 自动上传开关约束。
     * @return 给界面显示的状态文案
     */
    fun runOnce(context: Context, force: Boolean = false): String {
        return processQueue(context, force = force, requireEnabled = true)
    }

    /**
     * 批量手动同步：调用方（文件列表）先把选中项 enqueue + activate 入队，这里跑一轮。
     * force=true 忽略 WiFi/充电限制，requireEnabled=false 不要求开启自动上传 ——
     * 用户主动点了「上传」，就该立刻传，不该被自动上传的省流条件挡住。
     */
    fun syncBatch(context: Context): String {
        requestScan()
        return processQueue(context, force = true, requireEnabled = false)
    }

    /**
     * 上传互斥：自动轮询与手动批量可能同时到达。原来拿不到锁就直接丢弃这一轮，
     * 会让「点了批量上传」看起来没反应（要等下一次 60 秒扫描）。改成最多短等 2 秒
     * 串行化；本方法只跑在 IO 线程，不会阻塞主线程或录音线程。
     */
    private fun acquireBusy(timeoutMs: Long = 2_000L): Boolean {
        val deadline = android.os.SystemClock.elapsedRealtime() + timeoutMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            if (busy.compareAndSet(false, true)) return true
            Thread.sleep(50L)
        }
        return busy.compareAndSet(false, true)
    }

    /**
     * 单文件「立即同步」：只要凭证齐备即可，不要求开启自动上传，
     * 也不受 WiFi / 充电限制（force = true）。会把该文件入队并立即上传。
     * @return 给界面显示的状态文案
     */
    fun syncFile(context: Context, file: File, durationMs: Long): String {
        val q = UploadQueue.get(context)
        q.enqueue(file, durationMs)
        q.activate(file.absolutePath)
        return processQueue(context, force = true, requireEnabled = false)
    }

    /** 单文件「立即同步」：自定义保存位置（SAF uri）的文件 */
    fun syncFileUri(context: Context, uri: Uri, name: String, size: Long, durationMs: Long): String {
        val q = UploadQueue.get(context)
        q.enqueueUri(uri, name, size, durationMs)
        q.activate(uri.toString())
        return processQueue(context, force = true, requireEnabled = false)
    }

    /**
     * 「点绿色云朵」= 从 IMA 云端删除该文件的副本（本地文件不受影响）。
     *
     * IMA 删除接口是未文档化的隐藏接口且「返回成功 ≠ 真删除」，
     * 因此以「云端验证查不到」为唯一成功判据（见 [ImaApi.deleteKnowledge]）：
     *  - 验证通过 -> 取消已同步标记，文件回到红色云朵、可重新同步；
     *  - 验证不通过 -> 保留已同步状态（绝不假成功），并提示 `manual=true`，
     *    由界面给出「去 IMA 客户端手动删除」的入口——这是当前唯一可靠的办法。
     */
    data class CloudDeleteResult(val deleted: Boolean, val message: String, val manual: Boolean)

    fun deleteRemoteFile(context: Context, key: String, title: String): CloudDeleteResult {
        val cfg = Prefs.loadImaConfig(context)
        val q = UploadQueue.get(context)
        if (!cfg.hasCredentials()) {
            return CloudDeleteResult(false, "请先在设置页填写 IMA 凭证（Client ID / API Key / 知识库）", false)
        }
        // 优先用上传时记录的 media_id；旧条目没有记录就按标题去云端查找
        val mediaId = q.remoteIdOf(key) ?: ImaApi.findMediaId(cfg, title)
        val folderId = q.remoteFolderOf(key)
        if (mediaId.isEmpty()) {
            q.markUnsynced(key)
            return CloudDeleteResult(true, "云端未找到该文件（可能已删除），已标记为未同步", false)
        }
        return runCatching {
            if (ImaApi.deleteKnowledge(cfg, mediaId, title, folderId)) {
                q.markUnsynced(key)
                CloudDeleteResult(true, "已从 IMA 云端删除，文件已变为未同步", false)
            } else {
                CloudDeleteResult(
                    false,
                    "IMA 删除接口未生效（官方未开放删除 API，删除请求被当作空操作），文件仍在云端。" +
                        if (title.isNotEmpty()) "可在 IMA 中搜索「$title」手动删除。" else "可到 IMA 客户端手动删除。",
                    true
                )
            }
        }.getOrElse {
            CloudDeleteResult(false, "删除失败：${it.message?.take(200) ?: it.javaClass.simpleName}", true)
        }
    }

    /**
     * 上传主循环。
     * @param requireEnabled true = 必须开启自动上传（[ImaConfig.isReady]）；
     *                      false = 只要求凭证齐备（[ImaConfig.hasCredentials]），供手动同步。
     * @param force true = 忽略 WiFi / 充电限制。
     */
    private fun processQueue(context: Context, force: Boolean, requireEnabled: Boolean): String {
        if (!acquireBusy()) {
            return "上传正在进行，所选文件已加入队列"
        }
        try {
            val cfg = Prefs.loadImaConfig(context)
            val q = UploadQueue.get(context)
            q.prune()

            val ready = if (requireEnabled) cfg.isReady() else cfg.hasCredentials()
            if (!ready) {
                val msg = if (!cfg.hasCredentials()) {
                    "IMA 未配置完整（需 Client ID / API Key / 知识库）"
                } else {
                    "IMA 自动上传未开启（设置页可开启，或用「立即同步」手动上传）"
                }
                publish(cfg, q, msg, "")
                return msg
            }
            if (!force) {
                val why = blockedReason(context, cfg)
                if (why != null) {
                    val msg = "等待${why}后上传 · 待传 ${q.stats().pending}"
                    publish(cfg, q, msg, "")
                    return msg
                }
            }

            var uploaded = 0
            var skippedCount = 0
            var lastError = ""
            while (true) {
                val item = q.next(System.currentTimeMillis()) ?: break
                // 从「待同步」切到「正在同步」，进度圆环从 0 开始
                SyncStatus.begin(item.path)

                // 解析上传源：本地文件直接用；自定义位置(SAF)先拷到临时文件复用上传链路
                var tempFile: File? = null
                val src: File? = if (item.isUri) {
                    copyUriToTemp(context, Uri.parse(item.path), item.name).also { tempFile = it }
                } else {
                    File(item.path).takeIf { it.isFile }
                }
                if (src == null) {
                    // 本地文件不存在 / SAF 内容已读不到：移除，避免死循环
                    q.remove(item)
                    SyncStatus.clear(item.path)
                    cleanupTemp(tempFile)
                    continue
                }
                // 防御性检查：正在录制的文件（.part / .parts）绝不在此上传
                if (!item.isUri && isInProgressRecording(src)) {
                    Log.w(TAG, "跳过仍在录制的文件：${item.name}")
                    q.remove(item)
                    SyncStatus.clear(item.path)
                    continue
                }
                // IMA 音频限制：单文件 100 MB、时长 2 小时。跳过而不是白跑流量。
                if (cfg.skipOversize) {
                    val overSize = item.size > ImaConfig.MAX_FILE_BYTES
                    // 时长以音频头实测为准；文件名估算（分钟粒度/边界片段）只作读不出时的兜底，
                    // 避免同分钟起止的短片段被误判成超限而跳过。
                    val durMs = measureDurationMs(src).takeIf { it > 0 } ?: item.durationMs
                    val overDuration = durMs > ImaConfig.MAX_DURATION_MS
                    if (overSize || overDuration) {
                        val reason = when {
                            overSize && overDuration -> "${item.name} 超过 100 MB 且超过 2 小时，已跳过"
                            overSize -> "${item.name} 超过 100 MB（${item.size / 1024 / 1024} MB），已跳过；建议用 M4A/MP3 或缩短切割时长"
                            else -> "${item.name} 音频超过 2 小时（实测），已跳过；建议缩短切割时长"
                        }
                        q.markSkipped(item)
                        SyncStatus.clear(item.path)
                        skippedCount++
                        Log.w(TAG, reason)
                        cleanupTemp(tempFile)
                        continue
                    }
                }

                try {
                    // 本地目录名/文件名前缀就是 yyyyMMdd，用它去 IMA 找同名日期文件夹
                    val dayKey = if (item.isUri) {
                        dayKeyFromName(item.name)
                    } else {
                        src.parentFile?.name?.takeIf {
                            it.length == 8 && it.all { ch -> ch.isDigit() }
                        } ?: ""
                    }
                    val res = ImaApi.upload(cfg, src, dayKey) { pct ->
                        SyncStatus.progress(item.path, pct)
                    }
                    q.markDone(item, res.mediaId, res.folderId)
                    // 圆环补到 100 转满一圈，稍作停留后由 UI 落到绿云「已同步」
                    SyncStatus.finish(item.path)
                    // 仅本地文件按「上传后删除」策略删除；SAF 原件与临时文件都不动原件
                    if (cfg.deleteAfterUpload && !item.isUri) runCatching { src.delete() }
                    uploaded++
                } catch (e: Exception) {
                    val err = e.message?.take(300) ?: e.javaClass.simpleName
                    q.markFailed(item)
                    SyncStatus.clear(item.path)
                    lastError = err
                    Log.w(TAG, "上传失败 ${item.name}: $err")
                    // 本次到此为止，剩下的等退避后下一轮
                    cleanupTemp(tempFile)
                    break
                }
                cleanupTemp(tempFile)
            }

            val st = q.stats()
            val msg = when {
                lastError.isNotEmpty() -> "上传中断：$lastError"
                uploaded > 0 && skippedCount > 0 ->
                    "已上传 $uploaded 个文件到 IMA · $skippedCount 个超限跳过"
                uploaded > 0 -> "已上传 $uploaded 个文件到 IMA · 待传 ${st.pending}"
                skippedCount > 0 -> "$skippedCount 个文件超过 IMA 限制已跳过，其余已同步"
                st.pending > 0 -> "待上传 ${st.pending} 个文件"
                st.skipped > 0 -> "已同步 · ${st.skipped} 个文件超限跳过"
                else -> "已全部同步到 IMA"
            }
            publish(cfg, q, msg, lastError)
            return msg
        } finally {
            busy.set(false)
        }
    }

    /** 手动同步前把所有跳过 / 放弃的项重新激活 */
    fun retryAll(context: Context) {
        UploadQueue.get(context).retryAll(System.currentTimeMillis())
    }

    /** null 表示条件满足；否则返回需要等待的条件名 */
    private fun blockedReason(context: Context, cfg: ImaConfig): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
        if (caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return "联网"
        }
        if (cfg.wifiOnly &&
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        ) {
            return "连接 WiFi（非计费网络）"
        }
        if (cfg.chargingOnly) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            if (bm != null && !bm.isCharging) return "接入电源"
        }
        return null
    }

    private fun publish(cfg: ImaConfig, q: UploadQueue, msg: String, error: String) {
        val st = q.stats()
        RecordingState.update {
            copy(
                uploadEnabled = cfg.enabled,
                uploadReady = cfg.isReady(),
                uploadPending = st.pending,
                uploadDone = st.done,
                uploadSkipped = st.skipped,
                uploadMessage = msg,
                lastUploadError = error
            )
        }
    }

    /**
     * 把 SAF 文档内容拷到 cache 临时文件，供 [ImaApi.upload] 复用本地文件的上传链路。
     * 临时文件名保留原扩展名（create_media 依赖 file_ext / content_type）。
     * 调用方负责上传完成后删除该临时文件。
     */
    private fun copyUriToTemp(context: Context, uri: Uri, name: String): File? = runCatching {
        val safe = name.replace('/', '_').replace('\\', '_').ifEmpty { "upload.bin" }
        val root = File(context.cacheDir, "ima_upload_tmp").apply { if (!exists()) mkdirs() }
        // 每个任务放独立子目录，文件名保持原始名（IMA 的 title 依赖 file_name，不能带前缀）
        val dir = File(root, System.currentTimeMillis().toString()).apply { mkdirs() }
        val tmp = File(dir, safe)
        val input = context.contentResolver.openInputStream(uri) ?: return null
        input.use { i ->
            tmp.outputStream().use { o -> i.copyTo(o, 64 * 1024) }
        }
        if (tmp.length() > 0) tmp else { tmp.delete(); null }
    }.getOrNull()

    /** 清理临时文件及其唯一子目录 */
    private fun cleanupTemp(f: File?) {
        f ?: return
        runCatching { f.parentFile?.deleteRecursively() ?: f.delete() }
    }

    /** 从文件名前缀取日期键 yyyyMMdd（SAF 项拿不到父目录名时的兜底） */
    private fun dayKeyFromName(name: String): String {
        val prefix = name.take(8)
        return if (prefix.length == 8 && prefix.all { it.isDigit() }) prefix else ""
    }

    /** 读音频头实测时长（ms）；读不出返回 0，由调用方回退到文件名估算 */
    private fun measureDurationMs(f: File): Long = runCatching {
        val r = android.media.MediaMetadataRetriever()
        try {
            r.setDataSource(f.absolutePath)
            r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } finally {
            runCatching { r.release() }
        }
    }.getOrDefault(0L)

    /** 命中任何一个「仍在录制中」的痕迹：临时名 / 分片目录 / 隐藏目录 */
    private fun isInProgressRecording(f: File): Boolean {
        val name = f.name
        if (name.endsWith(".part")) return true
        if (name.contains(".parts")) return true
        val parent = f.parentFile?.name ?: return false
        return parent.endsWith(".parts") || parent.startsWith(".")
    }
}
