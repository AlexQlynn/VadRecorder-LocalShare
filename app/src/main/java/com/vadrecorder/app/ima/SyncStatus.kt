package com.vadrecorder.app.ima

import android.os.Handler
import android.os.Looper

/**
 * IMA 同步状态的**进程内**总线：把「待同步 / 正在同步 + 进度」实时送到文件列表。
 *
 * 为什么需要它：上传由 [ImaUploader] 在 IO 协程里跑，文件列表是另一个界面，两者没有
 * 直接引用；而 [UploadQueue] 是持久化队列，只回答「在不在队列里 / 传没传过」，不表达
 * 「这一刻正在传第几个字节」。这里补上这层运行时状态。
 *
 * 并发约定：写全在 IO 线程、读全在主线程，用「每次写都构造一份不可变快照 + @Volatile
 * 发布」实现，读侧永远遍历不到被并发修改的 Map，无需加锁、不会卡主线程。
 *
 * 生命周期：状态只在本次进程内有效。进程被杀后重启，[UploadQueue] 里的项仍会由文件
 * 列表按「待同步」显示（见 UploadQueue.queuedKeys），不会丢任务、也不会留下假进度。
 */
object SyncStatus {

    enum class State { QUEUED, UPLOADING }

    /** [token] 用于让「转满一圈后的延迟清除」不会误清掉同一文件的新一轮上传 */
    data class Entry(val state: State, val progress: Int = 0, val token: Long = 0L)

    @Volatile
    private var current: Map<String, Entry> = emptyMap()

    private val lock = Any()
    private val live = LinkedHashMap<String, Entry>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 主线程读：不可变快照 */
    fun snapshot(): Map<String, Entry> = current

    fun entry(key: String): Entry? = current[key]

    fun isUploading(key: String): Boolean = current[key]?.state == State.UPLOADING

    fun activeKeys(): Set<String> = current.keys

    private fun publish() {
        current = HashMap(live)
    }

    /**
     * 批量入队：点了「上传到 IMA」后立刻标「待同步」，先给点击一个即时反馈，
     * 真正跑到 [begin] 才切进度圆环。已是 UPLOADING 的项不覆盖。
     */
    fun markQueued(keys: Collection<String>) {
        if (keys.isEmpty()) return
        synchronized(lock) {
            var changed = false
            keys.forEach {
                if (!live.containsKey(it)) {
                    live[it] = Entry(State.QUEUED)
                    changed = true
                }
            }
            if (changed) publish()
        }
    }

    /** 开始真正上传：切到进度圆环，进度归零 */
    fun begin(key: String) {
        synchronized(lock) {
            live[key] = Entry(State.UPLOADING, 0)
            publish()
        }
    }

    /** 上传链路回调，0..100；只在 UPLOADING 态生效，进度没变就不发新快照 */
    fun progress(key: String, pct: Int) {
        synchronized(lock) {
            val e = live[key] ?: return
            if (e.state != State.UPLOADING) return
            val p = pct.coerceIn(0, 100)
            if (e.progress == p) return
            live[key] = e.copy(progress = p)
            publish()
        }
    }

    /**
     * 上传成功：把圆环补到 100（转满一圈），停留 600ms 再移除，
     * 让「转满一圈 = 完成」在视觉上真的发生；移除后 UI 落到绿云「已同步」。
     */
    fun finish(key: String) {
        val token = System.nanoTime()
        synchronized(lock) {
            live[key] = Entry(State.UPLOADING, 100, token)
            publish()
        }
        mainHandler.postDelayed({
            synchronized(lock) {
                if (live[key]?.token == token) {
                    live.remove(key)
                    publish()
                }
            }
        }, 600L)
    }

    /** 失败 / 跳过 / 源文件消失：移除运行时状态，UI 回落到队列的已同步/未同步判定 */
    fun clear(key: String) {
        synchronized(lock) {
            if (live.remove(key) != null) publish()
        }
    }

    /** 兜底：清空残留（例如进程启动自愈） */
    fun clearAll() {
        synchronized(lock) {
            if (live.isNotEmpty()) {
                live.clear()
                publish()
            }
        }
    }
}
