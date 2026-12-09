package com.vadrecorder.app

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.activity.OnBackPressedCallback
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.material.snackbar.Snackbar
import androidx.documentfile.provider.DocumentFile
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.vadrecorder.app.audio.AudioTypes
import com.vadrecorder.app.audio.OfflineVadProcessor
import com.vadrecorder.app.ima.ImaUploader
import com.vadrecorder.app.ima.SyncStatus
import com.vadrecorder.app.ima.UploadQueue
import com.vadrecorder.app.storage.FileImporter
import com.vadrecorder.app.storage.PartRecovery
import com.vadrecorder.app.util.AudioProbe
import com.vadrecorder.app.util.FormatUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.LinkedHashSet
import java.util.Locale

/** 局部刷新 payload：只重画同步标识，不打断播放进度条 / 拖动 */
private const val PAYLOAD_SYNC = "sync_payload"

/**
 * 录音文件浏览器：按日期分组列出所有已完成的录音片段，支持原地播放、删除、分享、重命名，
 * 并显示 / 触发每条文件在 IMA 知识库里的同步。
 *
 * 打开本页时会先运行 [PartRecovery.recover] —— 把上次「强制退出 / 被系统杀掉」残留的
 * 临时文件修成正常可播放的音频。
 *
 * 顶栏：
 *  - 文件夹图标 = 打开录音所在目录（自定义位置用系统文件管理器打开；默认位置给出路径并可打开最新录音）
 *  - 刷新图标 = 重新扫描目录（含自定义位置的镜像），并提示文件数
 *
 * 列表项：
 *  - 单击 = 播放 / 暂停
 *  - 长按 = 进入多选，并弹出「重命名 / 分享 / 删除 / 取消选择」菜单（作用于全部选中项）
 *  - 多选模式下单击 = 勾选 / 取消；摘要行追加显示「已选中 N 个」（列表不位移）
 *  - 同步：红色云朵＝未同步（点击即传），转圈＝同步中，绿色云朵＝已同步
 */
class FileListActivity : AppCompatActivity() {

    private lateinit var recycler: RecyclerView
    private lateinit var tvSummary: TextView
    private lateinit var tvEmpty: TextView

    private val flatList = ArrayList<Row>()
    private lateinit var adapter: ListAdapter

    /** 正在播放的条目 key（本地=绝对路径，SAF=uri 字符串）；null = 没有在播放 */
    private var player: MediaPlayer? = null
    private var activeKey: String? = null
    private var activePosMs: Long = 0L
    private var activeDurMs: Long = 0L
    /** 用户正在拖动进度条时置 true，避免进度刷新回调与用户拖动打架 */
    private var seeking = false
    /** 进度条相对拖动：记录按下时手指 x 与当时进度，拖动时保持「手指-圆点」相对距离不变 */
    private var seekDownX = 0f
    private var seekDownProgress = 0
    private var seekMoved = false
    /** 当前正在播放的列表项 Holder，拖动时用来就地刷新时间文案 */
    private var activeHolder: ListAdapter.ItemHolder? = null
    private val handler = Handler(Looper.getMainLooper())
    private val progressRunnable = object : Runnable {
            override fun run() {
            val p = player
            if (p != null && activeKey != null) {
                if (!seeking) {
                    runCatching {
                        activePosMs = p.currentPosition.toLong()
                        activeDurMs = p.duration.toLong()
                    }
                    adapter.notifyDataSetChanged()
                }
                handler.postDelayed(this, 250)
            }
        }
    }

    /**
     * 同步状态看门狗：每 120ms 读一次 [SyncStatus] 快照与队列快照，
     * 只对发生变化的行做 payload 局部刷新（不整表重绘，播放进度条和拖动不受影响）。
     */
    private val syncRunnable = object : Runnable {
        override fun run() {
            val snap = SyncStatus.snapshot()
            val newQueued = UploadQueue.get(this@FileListActivity).queuedKeys()
            val changed = LinkedHashSet<String>()
            if (newQueued != queuedKeysSnapshot) {
                changed += queuedKeysSnapshot
                changed += newQueued
                queuedKeysSnapshot = newQueued
            }
            changed += snap.keys
            changed += lastSyncKeys
            lastSyncKeys = snap.keys.toSet()
            changed.forEach { notifySyncRow(it) }

            val pending = RecordingState.state.value.uploadPending
            if (pending != lastUploadPending) {
                lastUploadPending = pending
                updateSummary(flatList.count { it is ItemRow })
            }
            handler.postDelayed(this, 120L)
        }
    }

    /** 只重画某一行的同步标识 */
    private fun notifySyncRow(key: String) {
        val pos = flatList.indexOfFirst { it is ItemRow && it.item.key == key }
        if (pos >= 0) adapter.notifyItemChanged(pos, PAYLOAD_SYNC)
    }

    private fun startSyncWatch() {
        handler.removeCallbacks(syncRunnable)
        handler.post(syncRunnable)
    }

    private fun stopSyncWatch() {
        handler.removeCallbacks(syncRunnable)
    }

    /** 多选状态 */
    private val selected = LinkedHashSet<String>()
    private var inSelection = false

    /**
     * 「从 IMA 云端删除」等短事务处理中的条目 key（沿用无限转圈）。
     * 上传进度不用它 —— 那由 [SyncStatus] 驱动确定性圆环。
     */
    private val syncing = LinkedHashSet<String>()

    /** 队列里等待上传的 key 快照，供 bindSync 判定「待同步」 */
    private var queuedKeysSnapshot: Set<String> = emptySet()
    /** 上一帧观察到的 SyncStatus key，用于只刷新发生变化的行 */
    private var lastSyncKeys: Set<String> = emptySet()
    private var lastUploadPending = -1

    /** 最近一次手指按下坐标，用于把长按菜单弹在手指处 */
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private var recoveredCount = 0

    private val fpAuthority get() = "$packageName.fileprovider"

    /** 系统文件选择器：一次可导入多个音频文件 */
    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importPicked(uris)
        }

    /** VAD 处理进行中的提示框（不可点外部取消，避免处理到一半界面错乱） */
    private var vadDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_file_list)
        recycler = findViewById(R.id.recycler)
        tvSummary = findViewById(R.id.tvSummary)
        tvEmpty = findViewById(R.id.tvEmpty)

        adapter = ListAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnRefresh).setOnClickListener { loadList(showToast = true) }
        findViewById<View>(R.id.btnOpenExternal).setOnClickListener { openContainingDir() }
        findViewById<View>(R.id.btnImport).setOnClickListener { launchImport() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (inSelection) exitSelection() else finish()
            }
        })

        loadList()
    }

    override fun onResume() {
        super.onResume()
        // 从设置页 / 上传中返回时立刻同步一次状态，再交给看门狗持续刷新
        queuedKeysSnapshot = UploadQueue.get(this).queuedKeys()
        startSyncWatch()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopSyncWatch()
        stopProgress()
        releasePlayer()
        runCatching { vadDialog?.dismiss() }
        vadDialog = null
    }

    override fun onPause() {
        super.onPause()
        stopSyncWatch()
        stopProgress()
        releasePlayer()
        adapter.notifyDataSetChanged()
    }

    // ------------------------------------------------------------------
    // 数据加载（默认目录 + 自定义 SAF 目录合并，去重）
    // ------------------------------------------------------------------

    private fun loadList(showToast: Boolean = false) {
        lifecycleScope.launch(Dispatchers.IO) {
            // v1.16.2 修复：录音进行中绝不能跑 PartRecovery。
            //
            // PartRecovery 仅靠「文件 mtime 在 1.5s 内没变」判断是不是上次崩溃残留，
            // 但 VAD 静音期不写盘、WAV 每 5s 才回写一次头，活跃文件 mtime 会停更数秒。
            // 此刻点进「全部文件」就会把「正在写的文件」误判成残留 → 对它 rename，
            // 或把 M4A 的 .parts 分片合并后 deleteRecursively 删掉。录音服务仍持有旧
            // 路径继续写：分片目录已删 / 文件已改名，写盘或收尾抛异常冒泡到 recordLoop
            // 的 catch，直接停掉整段录音 —— 即「查看全部文件导致当前录音结束」。
            // 只有恰好在静音间隙点进来才触发，故表现为「有时发生、不稳定复现」。
            //
            // 残留恢复已由 RecorderApp（进程启动）与 recordLoop（服务启动）两处覆盖，
            // 录音中跳过这里不会漏恢复；Prefs.isAlive 基于心跳，是「此刻真在录音」的
            // 权威信号（磁贴/自愈同用），比内存 RecordingState 在跨页时更可靠。
            val recovered = if (Prefs.isAlive(this@FileListActivity)) {
                android.util.Log.i(
                    "FileListActivity",
                    "录音进行中，跳过 PartRecovery，避免误伤正在写入的活跃录音文件"
                )
                0
            } else {
                runCatching { PartRecovery.recover(this@FileListActivity) }.getOrDefault(0)
            }
            val root = PartRecovery.outputRoot(this@FileListActivity)

            val local = scanLocal(root)
            val map = LinkedHashMap<String, RecordingItem>()
            local.forEach { map[it.dayKey + "/" + it.name] = it } // 本地优先

            val treeRaw = Prefs.outputTreeUri(this@FileListActivity)
            if (treeRaw.isNotEmpty()) {
                listSafRecordings(Uri.parse(treeRaw)).forEach { saf ->
                    map.putIfAbsent(saf.dayKey + "/" + saf.name, saf) // 仅补充本地没有的
                }
            }

            val items = map.values.toList()
            val flat = buildFlat(items)
            val queued = UploadQueue.get(this@FileListActivity).queuedKeys()
            withContext(Dispatchers.Main) {
                recoveredCount = recovered
                queuedKeysSnapshot = queued
                flatList.clear()
                flatList.addAll(flat)
                adapter.notifyDataSetChanged()
                updateSummary(items.size)
                tvEmpty.visibility = if (flat.isEmpty()) View.VISIBLE else View.GONE
                if (showToast) {
                    Toast.makeText(
                        this@FileListActivity,
                        if (flat.isEmpty()) "已刷新：暂无录音文件" else "已刷新 · 共 ${items.size} 个文件",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun scanLocal(root: File): List<RecordingItem> {
        val out = ArrayList<RecordingItem>()
        root.listFiles()
            ?.filter { it.isDirectory && it.name.length == 8 && it.name.all { c -> c.isDigit() } }
            ?.forEach { dayDir ->
                dayDir.listFiles()?.forEach { f ->
                    val ext = f.extension.lowercase(Locale.US)
                    val okExt = ext in AudioTypes.SUPPORTED
                    if (okExt && f.isFile && !f.isHidden &&
                        !f.name.endsWith(".part") && !f.name.contains(".orphan")
                    ) {
                        val dur = resolveDuration(f.name, f, null)
                        out += RecordingItem(
                            key = f.absolutePath,
                            file = f,
                            uri = null,
                            name = f.name,
                            dayKey = dayDir.name,
                            sizeBytes = f.length(),
                            durationMs = dur
                        )
                    }
                }
            }
        return out
    }

    private fun listSafRecordings(treeUri: Uri): List<RecordingItem> {
        val out = ArrayList<RecordingItem>()
        val root = DocumentFile.fromTreeUri(this, treeUri) ?: return out
        for (dayDir in root.listFiles()) {
            if (!dayDir.isDirectory) continue
            val day = dayDir.name ?: continue
            if (day.length != 8 || !day.all { c -> c.isDigit() }) continue
            for (f in dayDir.listFiles()) {
                if (!f.isFile) continue
                val n = f.name ?: continue
                val ext = n.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in AudioTypes.SUPPORTED) continue
                if (n.endsWith(".part") || n.contains(".orphan")) continue
                val dur = resolveDuration(n, null, f.uri)
                out += RecordingItem(
                    key = f.uri.toString(),
                    file = null,
                    uri = f.uri,
                    name = n,
                    dayKey = day,
                    sizeBytes = f.length(),
                    durationMs = dur
                )
            }
        }
        return out
    }

    private fun buildFlat(items: List<RecordingItem>): List<Row> {
        val out = ArrayList<Row>()
        items.groupBy { it.dayKey }
            .toSortedMap(reverseOrder())
            .forEach { (day, list) ->
                val sorted = list.sortedByDescending { it.name }
                out += HeaderRow(day, sorted.size)
                sorted.forEach { out += ItemRow(it) }
            }
        return out
    }

    private fun updateSummary(total: Int) {
        val days = flatList.count { it is HeaderRow }
        val ima = RecordingState.state.value
        val imaText = if (ima.uploadEnabled) {
            " · IMA 待传 ${ima.uploadPending} / 已传 ${ima.uploadDone}" +
                if (ima.uploadSkipped > 0) " / 跳过 ${ima.uploadSkipped}" else ""
        } else ""
        val selText = if (inSelection) " · 已选中 ${selected.size} 个" else ""
        val rec = if (recoveredCount > 0) "（已自动恢复 $recoveredCount 个上次未保存完的录音）" else ""
        tvSummary.text = "共 $total 个文件 · $days 天$imaText$selText $rec"
    }

    // ------------------------------------------------------------------
    // 播放控制
    // ------------------------------------------------------------------

    private fun togglePlay(item: RecordingItem) {
        val key = item.key
        val p = player
        if (activeKey == key && p != null) {
            if (p.isPlaying) p.pause() else p.start()
            adapter.notifyDataSetChanged()
            if (p.isPlaying) startProgress() else stopProgress()
            return
        }
        stopProgress()
        releasePlayer()
        val mp = MediaPlayer()
        player = mp
        activeKey = key
        activePosMs = 0
        activeDurMs = 0
        mp.setOnPreparedListener {
            runCatching { it.start() }
            adapter.notifyDataSetChanged()
            startProgress()
        }
        mp.setOnCompletionListener {
            releasePlayer()
            adapter.notifyDataSetChanged()
        }
        mp.setOnErrorListener { _, _, _ ->
            releasePlayer()
            adapter.notifyDataSetChanged()
            Toast.makeText(this, "该文件无法播放", Toast.LENGTH_SHORT).show()
            true
        }
        try {
            if (item.uri != null) mp.setDataSource(this, item.uri)
            else mp.setDataSource(item.file!!.absolutePath)
            mp.prepareAsync()
            adapter.notifyDataSetChanged() // 立即刷新出「缓冲中」
        } catch (e: Exception) {
            releasePlayer()
            adapter.notifyDataSetChanged()
        }
    }

    private fun startProgress() {
        stopProgress()
        handler.post(progressRunnable)
    }

    private fun stopProgress() {
        handler.removeCallbacks(progressRunnable)
    }

    private fun releasePlayer() {
        stopProgress()
        runCatching { player?.release() }
        player = null
        activeKey = null
    }

    // ------------------------------------------------------------------
    // IMA 单文件同步
    // ------------------------------------------------------------------

    private fun syncNow(item: RecordingItem) {
        val cfg = Prefs.loadImaConfig(this)
        if (!cfg.hasCredentials()) {
            Toast.makeText(this, "请先在设置页填写 IMA 凭证（Client ID / API Key / 知识库）", Toast.LENGTH_LONG).show()
            return
        }
        // 先标「待同步」给点击即时反馈；ImaUploader 真正跑到这一项时会切成进度圆环
        SyncStatus.markQueued(listOf(item.key))
        notifySyncRow(item.key)
        lifecycleScope.launch(Dispatchers.IO) {
            val msg = when {
                item.file != null -> ImaUploader.syncFile(
                    this@FileListActivity, item.file, item.durationMs
                )
                item.uri != null -> ImaUploader.syncFileUri(
                    this@FileListActivity, item.uri, item.name, item.sizeBytes, item.durationMs
                )
                else -> ""
            }
            withContext(Dispatchers.Main) {
                loadList()
                if (msg.isNotBlank()) {
                    Toast.makeText(this@FileListActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 文件导入
    // ------------------------------------------------------------------

    private fun launchImport() {
        runCatching {
            importLauncher.launch(
                arrayOf(
                    "audio/*",
                    "application/octet-stream",
                    "video/mp4"          // 少数文件管理器把 .m4a 报成 video/mp4
                )
            )
        }.onFailure {
            Toast.makeText(this, "无法打开文件选择器：${it.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun importPicked(uris: List<Uri>) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("正在导入")
            .setMessage("共 ${uris.size} 个文件，请稍候…")
            .setCancelable(false)
            .show()
        lifecycleScope.launch(Dispatchers.IO) {
            var ok = 0
            var lastMsg = ""
            uris.forEachIndexed { i, u ->
                withContext(Dispatchers.Main) {
                    dialog.setMessage("正在导入 ${i + 1}/${uris.size}…")
                }
                val name = runCatching { FileImporter.displayNameOf(this@FileListActivity, u) }
                    .getOrNull()
                val res = FileImporter.import(this@FileListActivity, u, name)
                if (res.success) ok++ else lastMsg = res.message
            }
            withContext(Dispatchers.Main) {
                dialog.dismiss()
                loadList()
                Toast.makeText(
                    this@FileListActivity,
                    when {
                        ok == uris.size -> "已导入 $ok 个文件"
                        ok > 0 -> "已导入 $ok 个，${uris.size - ok} 个失败：$lastMsg"
                        else -> "导入失败：$lastMsg"
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // ------------------------------------------------------------------
    // 离线 VAD 处理（长按菜单）：裁剪无人声片段，生成 _VAD 文件
    // ------------------------------------------------------------------

    private fun vadProcessItems(items: List<RecordingItem>) {
        if (items.isEmpty()) return
        val dialog = AlertDialog.Builder(this)
            .setTitle("VAD 处理")
            .setMessage("准备中…")
            .setCancelable(false)
            .show()
        vadDialog = dialog
        lifecycleScope.launch(Dispatchers.IO) {
            var ok = 0
            var noVoice = 0
            var lastMsg = ""
            items.forEachIndexed { i, item ->
                val label = item.file?.name ?: item.name
                withContext(Dispatchers.Main) {
                    dialog.setMessage("${i + 1}/${items.size}：$label\n正在检测人声…")
                }
                val srcUri = item.uri
                    ?: item.file?.let { Uri.fromFile(it) }
                    ?: Uri.EMPTY
                val res = OfflineVadProcessor.process(
                    context = this@FileListActivity.applicationContext,
                    srcUri = srcUri,
                    srcFile = item.file,
                    srcName = label,
                    dayKey = item.dayKey
                ) { p ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && dialog.isShowing) {
                            dialog.setMessage("${i + 1}/${items.size}：$label\n进度 $p%")
                        }
                    }
                }
                if (res.success) ok++
                else if (res.message.contains("未检测到人声")) noVoice++
                lastMsg = res.message
            }
            withContext(Dispatchers.Main) {
                dialog.dismiss()
                vadDialog = null
                exitSelection()
                loadList()
                val msg = when {
                    ok == items.size -> "已生成 $ok 个 _VAD 文件"
                    ok > 0 -> "完成 $ok 个，${items.size - ok} 个未成功（静音或失败）"
                    noVoice > 0 -> "所选文件均未检测到人声，未生成文件"
                    else -> "处理失败：$lastMsg"
                }
                Toast.makeText(this@FileListActivity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------------
    // 分享 / 重命名 / 删除
    // ------------------------------------------------------------------

    private fun shareableUri(item: RecordingItem): Uri? {
        if (item.uri != null) return item.uri
        val f = item.file ?: return null
        return runCatching { FileProvider.getUriForFile(this, fpAuthority, f) }.getOrNull()
    }

    private fun shareItems(items: List<RecordingItem>) {
        val uris = items.mapNotNull { shareableUri(it) }
        if (uris.isEmpty()) {
            Toast.makeText(this, "没有可分享的文件", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, uris[0]) }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
        }
        intent.type = "audio/*"
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "分享录音"))
    }

    private fun renameItem(item: RecordingItem) {
        val dot = item.name.lastIndexOf('.')
        val base = if (dot > 0) item.name.substring(0, dot) else item.name
        val ext = if (dot > 0) item.name.substring(dot) else ""
        val edit = EditText(this)
        edit.setText(base)
        edit.setSelection(base.length)
        AlertDialog.Builder(this)
            .setTitle("重命名")
            .setView(edit)
            .setPositiveButton("确定") { _, _ ->
                val newBase = edit.text.toString().trim()
                if (newBase.isNotEmpty()) doRename(item, newBase + ext)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun doRename(item: RecordingItem, newName: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val ok = if (item.file != null) {
                val target = File(item.file.parentFile, newName)
                if (target.exists()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@FileListActivity, "已存在同名文件", Toast.LENGTH_SHORT).show()
                    }
                    false
                } else item.file.renameTo(target)
            } else {
                val uri = item.uri ?: return@launch
                runCatching { DocumentsContract.renameDocument(contentResolver, uri, newName) != null }
                    .getOrDefault(false)
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    UploadQueue.get(this@FileListActivity).prune()
                    exitSelection()
                    loadList()
                } else {
                    Toast.makeText(this@FileListActivity, "重命名失败", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun confirmDelete(items: List<RecordingItem>) {
        val n = items.size
        AlertDialog.Builder(this)
            .setTitle(if (n > 1) "删除这 $n 个录音？" else "删除该录音？")
            .setMessage(if (n == 1) items[0].name else "将删除选中的 $n 个文件，无法恢复")
            .setPositiveButton("删除") { _, _ -> deleteItems(items) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteItems(items: List<RecordingItem>) {
        lifecycleScope.launch(Dispatchers.IO) {
            var done = 0
            items.forEach { it2 ->
                val ok = if (it2.file != null) {
                    runCatching { it2.file.delete() }.getOrDefault(false)
                } else {
                    runCatching { it2.uri?.let { u -> DocumentsContract.deleteDocument(contentResolver, u) } ?: false }
                        .getOrDefault(false)
                }
                if (ok) done++
            }
            withContext(Dispatchers.Main) {
                UploadQueue.get(this@FileListActivity).prune()
                exitSelection()
                if (activeKey != null) releasePlayer()
                loadList()
                Toast.makeText(this@FileListActivity, "已删除 $done 个文件", Toast.LENGTH_SHORT).show()
            }
        }
    }

    // ------------------------------------------------------------------
    // 多选
    // ------------------------------------------------------------------

    private fun selectedItems(): List<RecordingItem> =
        flatList.mapNotNull { (it as? ItemRow)?.item }.filter { selected.contains(it.key) }

    private fun enterSelection(item: RecordingItem) {
        inSelection = true
        selected.add(item.key)
        updateSummary(flatList.count { it is ItemRow })
        adapter.notifyDataSetChanged()
    }

    private fun toggleSelection(key: String) {
        if (selected.contains(key)) selected.remove(key) else selected.add(key)
        if (selected.isEmpty()) exitSelection() else updateSummary(flatList.count { it is ItemRow })
        adapter.notifyDataSetChanged()
    }

    private fun exitSelection() {
        inSelection = false
        selected.clear()
        updateSummary(flatList.count { it is ItemRow })
        adapter.notifyDataSetChanged()
    }

    /**
     * 日期标题行「全选本日」：把该 header 到下一个 header 之间的全部文件加入/移出选中。
     * 已经是全选时再点一次 = 取消这一天的选中；未进入多选时自动进入多选模式。
     */
    private fun selectDay(dayKey: String) {
        val keys = ArrayList<String>()
        var collecting = false
        for (row in flatList) {
            when (row) {
                is HeaderRow -> collecting = row.dayKey == dayKey
                is ItemRow -> if (collecting) keys += row.item.key
            }
        }
        if (keys.isEmpty()) return
        val allSelected = keys.all { selected.contains(it) }
        if (allSelected) selected.removeAll(keys.toSet()) else selected.addAll(keys)
        if (selected.isEmpty()) {
            exitSelection()
            return
        }
        inSelection = true
        updateSummary(flatList.count { it is ItemRow })
        adapter.notifyDataSetChanged()
    }

    /**
     * 多选后「上传到 IMA」：仅把**未同步**的选中项入队并激活，已同步的自动跳过。
     * 入队后交给 ImaUploader.syncBatch 串行上传；进度由 SyncStatus 看门狗实时刷新。
     */
    private fun batchUpload(targets: List<RecordingItem>) {
        val cfg = Prefs.loadImaConfig(this)
        if (!cfg.hasCredentials()) {
            Toast.makeText(
                this, "请先在设置页填写 IMA 凭证（Client ID / API Key / 知识库）",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val q = UploadQueue.get(this)
        val todo = targets.filter { !q.isUploaded(it.key) }
        val skippedSynced = targets.size - todo.size
        if (todo.isEmpty()) {
            Toast.makeText(this, "所选文件都已同步，无需上传", Toast.LENGTH_SHORT).show()
            exitSelection()
            return
        }
        todo.forEach { item ->
            when {
                item.file != null -> {
                    q.enqueue(item.file, item.durationMs)
                    q.activate(item.file.absolutePath)
                }
                item.uri != null -> {
                    q.enqueueUri(item.uri, item.name, item.sizeBytes, item.durationMs)
                    q.activate(item.uri.toString())
                }
            }
        }
        SyncStatus.markQueued(todo.map { it.key })
        queuedKeysSnapshot = q.queuedKeys()
        exitSelection()
        val skippedText = if (skippedSynced > 0) " · 已跳过 $skippedSynced 个已同步" else ""
        Toast.makeText(this, "已加入上传队列：${todo.size} 个$skippedText", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch(Dispatchers.IO) {
            val msg = ImaUploader.syncBatch(this@FileListActivity)
            withContext(Dispatchers.Main) {
                loadList()
                if (msg.isNotBlank()) {
                    Toast.makeText(this@FileListActivity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun onLongPress(item: RecordingItem, anchor: View) {
        if (!inSelection) {
            enterSelection(item)
        } else if (!selected.contains(item.key)) {
            selected.add(item.key)
            updateSummary(flatList.count { it is ItemRow })
            adapter.notifyDataSetChanged()
        }
        showItemMenu(anchor, item)
    }

    /**
     * 长按菜单。菜单作用于**当前全部选中项**（长按进入多选后可继续点选更多，再长按呼出菜单批量操作）：
     *  - 重命名：仅选中 1 个时显示
     *  - 分享 / 删除：作用于所有选中项，标题带数量
     *  - 取消选择：退出多选模式
     */
    private fun showItemMenu(anchor: View, item: RecordingItem) {
        val view = LayoutInflater.from(this).inflate(R.layout.popup_item_menu, null)
        val targets = selectedItems().ifEmpty { listOf(item) }
        val n = targets.size

        // 图标染成与字体相同的颜色（深色模式下纯黑图标会看不见）
        val iconColor = ContextCompat.getColor(this, R.color.text_primary)
        listOf(
            R.id.ivMenuRename, R.id.ivMenuVad, R.id.ivMenuShare,
            R.id.ivMenuUpload, R.id.ivMenuDelete, R.id.ivMenuCancel
        ).forEach { id ->
            view.findViewById<ImageView>(id)?.drawable?.mutate()?.setTint(iconColor)
        }

        // 标题带数量；重命名仅单选可用
        view.findViewById<TextView>(R.id.tvMenuVad)?.text =
            if (n > 1) "VAD 处理（$n）" else "VAD 处理（去静音）"
        view.findViewById<TextView>(R.id.tvMenuShare)?.text = if (n > 1) "分享（$n）" else "分享"
        view.findViewById<TextView>(R.id.tvMenuUpload)?.text =
            if (n > 1) "上传到 IMA（$n）" else "上传到 IMA"
        view.findViewById<TextView>(R.id.tvMenuDelete)?.text = if (n > 1) "删除（$n）" else "删除"
        val renameRow = view.findViewById<View>(R.id.miRename)
        val renameDivider = view.findViewById<View>(R.id.divRename)
        if (n != 1) {
            renameRow?.visibility = View.GONE
            renameDivider?.visibility = View.GONE
        }

        val popup = PopupWindow(
            view,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.elevation = 14f
        popup.isOutsideTouchable = true
        // 进出场动画：淡入上浮 / 淡出下沉，避免菜单突兀弹出
        popup.animationStyle = R.style.PopupMenuAnim

        view.findViewById<View>(R.id.miRename).setOnClickListener {
            popup.dismiss()
            renameItem(targets[0])
        }
        view.findViewById<View>(R.id.miVad).setOnClickListener {
            popup.dismiss()
            vadProcessItems(targets)
        }
        view.findViewById<View>(R.id.miShare).setOnClickListener {
            popup.dismiss()
            shareItems(targets)
        }
        view.findViewById<View>(R.id.miUpload).setOnClickListener {
            popup.dismiss()
            batchUpload(targets)
        }
        view.findViewById<View>(R.id.miDelete).setOnClickListener {
            popup.dismiss()
            confirmDelete(targets)
        }
        view.findViewById<View>(R.id.miCancel).setOnClickListener {
            popup.dismiss()
            exitSelection()
        }

        // 以手指按下的位置为基准弹出：优先出现在手指右上方，越界则自动收进屏幕内
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val popupW = view.measuredWidth
        val popupH = view.measuredHeight
        val dm = resources.displayMetrics
        val margin = (8 * dm.density).toInt()

        var x = (lastTouchX - popupW / 3f).toInt()
        x = x.coerceIn(margin, (dm.widthPixels - popupW - margin).coerceAtLeast(margin))

        var y = (lastTouchY - popupH - margin).toInt()
        if (y < margin) y = (lastTouchY + margin).toInt()   // 上方放不下就弹到手指下方
        y = y.coerceIn(margin, (dm.heightPixels - popupH - margin).coerceAtLeast(margin))

        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
    }

    // ------------------------------------------------------------------
    // 打开所在目录
    // ------------------------------------------------------------------

    private fun openContainingDir() {
        val treeRaw = Prefs.outputTreeUri(this)
        if (treeRaw.isNotEmpty()) {
            val launched = runCatching {
                val treeUri = Uri.parse(treeRaw)
                val docUri = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, DocumentsContract.getTreeDocumentId(treeUri)
                )
                val intent = Intent(Intent.ACTION_VIEW, docUri)
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(intent)
                true
            }.getOrDefault(false)
            if (launched) return
        }
        // 默认位置（应用私有目录）：文件管理器通常无法直接浏览，给出路径并支持打开最新录音
        val root = PartRecovery.outputRoot(this)
        val latest = findLatestLocalFile(root)
        AlertDialog.Builder(this)
            .setTitle("录音所在目录")
            .setMessage("应用私有目录，系统文件管理器通常无法直接浏览：\n${root.absolutePath}")
            .setPositiveButton("复制路径") { _, _ ->
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("录音目录", root.absolutePath))
                Toast.makeText(this, "路径已复制到剪贴板", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(if (latest != null) "打开最新录音" else "知道了") { _, _ ->
                latest?.let { openFileWithChooser(it) }
            }
            .show()
    }

    private fun findLatestLocalFile(root: File): File? {
        var best: File? = null
        var bestT = 0L
        root.listFiles()
            ?.filter { it.isDirectory && it.name.length == 8 && it.name.all { c -> c.isDigit() } }
            ?.forEach { dayDir ->
                dayDir.listFiles()?.forEach { f ->
                    val ext = f.extension.lowercase(Locale.US)
                    if (ext in AudioTypes.SUPPORTED && f.isFile &&
                        !f.name.endsWith(".part") && f.lastModified() > bestT
                    ) {
                        best = f
                        bestT = f.lastModified()
                    }
                }
            }
        return best
    }

    private fun openFileWithChooser(file: File) {
        val uri = runCatching { FileProvider.getUriForFile(this, fpAuthority, file) }.getOrNull()
            ?: return
        val intent = Intent(Intent.ACTION_VIEW)
        intent.setDataAndType(uri, "audio/*")
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        runCatching { startActivity(Intent.createChooser(intent, "打开录音")) }
            .onFailure { Toast.makeText(this, "没有可打开音频的应用", Toast.LENGTH_SHORT).show() }
    }

    // ------------------------------------------------------------------
    // 时长解析（来自文件名 yyyyMMdd_HHmm-HHmm）
    // ------------------------------------------------------------------

    /**
     * 列表显示 / 上传限制用的时长：
     *  - 带 _VAD 的文件音频被裁剪过，文件名里的墙钟跨度远大于实际语音时长，
     *    必须读音频头实测，否则会误判成超过 IMA 2 小时限制；
     *  - 导入 / 分享进来的文件名不一定带时间戳，解析不出也回退实测；
     *  - 普通全量录音沿用文件名解析（零开销、足够准）。
     */
    private fun resolveDuration(name: String, file: File?, uri: Uri?): Long {
        if (name.contains(RecordingConfig.VAD_NAME_SUFFIX)) {
            AudioProbe.durationMs(this, file, uri).takeIf { it > 0 }?.let { return it }
        }
        return parseDurationMs(name).takeIf { it > 0L }
            ?: AudioProbe.durationMs(this, file, uri)
    }

    private fun parseDurationMs(name: String): Long {
        val base = name.substringBeforeLast('.')
        val segs = base.split('_')
        if (segs.size < 2) return 0
        val range = segs[1].split('-')
        if (range.size != 2) return 0
        val s = hhmmToMin(range[0])
        val e = hhmmToMin(range[1])
        if (s < 0 || e < 0) return 0
        var mins = e - s
        // 仅在结束早于开始时才视为跨零点；起止 HHmm 相同是同一分钟内的边界片段
        //（真实时长 < 1 分钟）。旧逻辑把 0 分钟也 +1440，误判成 24 小时，
        // 导致「立即同步」被当成超过 2 小时超限而跳过上传。
        if (mins < 0) mins += 1440
        return mins * 60_000L
    }

    private fun hhmmToMin(s: String): Int {
        if (s.length != 4) return -1
        val h = s.take(2).toIntOrNull() ?: return -1
        val m = s.takeLast(2).toIntOrNull() ?: return -1
        if (h > 23 || m > 59) return -1
        return h * 60 + m
    }

    // ------------------------------------------------------------------
    // 数据模型 + 适配器
    // ------------------------------------------------------------------

    private sealed class Row
    private data class HeaderRow(val dayKey: String, val count: Int) : Row()
    private data class ItemRow(val item: RecordingItem) : Row()

    // RecordingItem 已提升为同包顶层共享模型（RecordingItem.kt）：
    // 主界面「最近录音」与这里共用同一数据结构，保证样式 / 云同步 key / 长按动作一致。

    private inner class ListAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val VIEW_HEADER = 0
        private val VIEW_ITEM = 1

        override fun getItemViewType(position: Int) =
            if (flatList[position] is HeaderRow) VIEW_HEADER else VIEW_ITEM

        override fun getItemCount() = flatList.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == VIEW_HEADER) {
                HeaderHolder(inflater.inflate(R.layout.file_list_header, parent, false))
            } else {
                ItemHolder(inflater.inflate(R.layout.file_list_item, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = flatList[position]) {
                is HeaderRow -> (holder as HeaderHolder).bind(row)
                is ItemRow -> (holder as ItemHolder).bind(row.item)
            }
        }

        /** 进度刷新走 payload：只重画同步标识，不重设播放 SeekBar、不打断拖动 */
        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>
        ) {
            val row = flatList.getOrNull(position)
            if (payloads.contains(PAYLOAD_SYNC) && holder is ItemHolder && row is ItemRow) {
                holder.bindSync(row.item)
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        private inner class HeaderHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val tvDay: TextView = view.findViewById(R.id.tvDay)
            private val tvCount: TextView = view.findViewById(R.id.tvCount)
            private val btnSelectDay: TextView = view.findViewById(R.id.btnSelectDay)
            fun bind(row: HeaderRow) {
                tvDay.text = row.dayKey
                tvCount.text = "${row.count} 个文件"
                btnSelectDay.setOnClickListener { selectDay(row.dayKey) }
                btnSelectDay.contentDescription = "全选 ${row.dayKey} 的全部文件"
            }
        }

        inner class ItemHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val root: View = view
            private val ivCheck: ImageView = view.findViewById(R.id.ivCheck)
            private val tvName: TextView = view.findViewById(R.id.tvName)
            private val tvMeta: TextView = view.findViewById(R.id.tvMeta)
            private val pbProgress: android.widget.SeekBar = view.findViewById(R.id.pbProgress)
            private val btnPlay: ImageButton = view.findViewById(R.id.btnPlay)
            private val btnSync: ImageButton = view.findViewById(R.id.btnSync)
            private val pbSync: android.widget.ProgressBar = view.findViewById(R.id.pbSync)
            private val pbSyncSpin: android.widget.ProgressBar = view.findViewById(R.id.pbSyncSpin)

            /** 根据进度（0~1000）更新已播放字节位置与时间文案（拖动 / 点击时即时反馈） */
            private fun updateSeekText(progress: Int) {
                val dur = activeDurMs
                if (dur > 0) {
                    activePosMs = progress * dur / 1000
                    tvMeta.text = "${FormatUtil.duration(activePosMs)} / ${FormatUtil.duration(dur)}"
                }
            }

            fun bind(item: RecordingItem) {
                val isActive = activeKey == item.key
                val isSelected = inSelection && selected.contains(item.key)
                tvName.text = item.file?.name ?: item.name

                val durText = FormatUtil.duration(item.durationMs)
                val sizeText = FormatUtil.size(item.sizeBytes)

                // 选择框：始终占位（invisible 不占布局位移），选中才显示对号
                ivCheck.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE

                // 选中高亮：主色描边 2dp + 浅底，足够醒目
                (root as? com.google.android.material.card.MaterialCardView)?.let { card ->
                    if (isSelected) {
                        card.setCardBackgroundColor(
                            ContextCompat.getColor(this@FileListActivity, R.color.surface_alt)
                        )
                        card.strokeColor =
                            ContextCompat.getColor(this@FileListActivity, R.color.primary)
                        card.strokeWidth = (2 * resources.displayMetrics.density).toInt()
                    } else {
                        card.setCardBackgroundColor(
                            ContextCompat.getColor(this@FileListActivity, R.color.surface)
                        )
                        card.strokeColor =
                            ContextCompat.getColor(this@FileListActivity, R.color.divider)
                        card.strokeWidth = (1 * resources.displayMetrics.density).toInt()
                    }
                }

                // 播放按钮图标
                val playingNow = isActive && player?.isPlaying == true
                btnPlay.setImageResource(if (playingNow) R.drawable.ic_pause else R.drawable.ic_play)

                // 进度 / 时长（仅活跃项显示进度，并用「当前/总」覆盖元信息）
                if (isActive) {
                    activeHolder = this
                    pbProgress.visibility = View.VISIBLE
                    // 仅在非用户拖动时同步进度，避免覆盖用户正在拖动的 thumb
                    if (!seeking) {
                        val prog = if (activeDurMs > 0) (activePosMs * 1000 / activeDurMs).toInt() else 0
                        pbProgress.progress = prog.coerceIn(0, 1000)
                    }
                    tvMeta.text = when {
                        player == null -> "缓冲中…"
                        activeDurMs > 0 -> "${FormatUtil.duration(activePosMs)} / ${FormatUtil.duration(activeDurMs)}"
                        else -> FormatUtil.duration(activePosMs)
                    }
                } else {
                    if (activeHolder === this) activeHolder = null
                    pbProgress.visibility = View.GONE
                    pbProgress.progress = 0
                    tvMeta.text = "$sizeText · $durText"
                }

                // 进度条交互（自定义触摸处理，接管默认行为）：
                //  · 点击 = 跳到手指按下的位置
                //  · 拖动 = 相对拖动（圆点与手指保持按下时的距离，跟随手指左右滑动，不会瞬移到手指处）
                pbProgress.setOnTouchListener { v, event ->
                    val sb = v as android.widget.SeekBar
                    val w = sb.width - sb.paddingLeft - sb.paddingRight
                    if (w <= 0) return@setOnTouchListener false
                    when (event.action) {
                        MotionEvent.ACTION_DOWN -> {
                            seeking = true
                            seekDownX = event.x
                            seekDownProgress = sb.progress
                            seekMoved = false
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.x - seekDownX
                            if (!seekMoved && (dx > 8 || dx < -8)) seekMoved = true
                            if (seekMoved) {
                                val delta = (dx / w * 1000).toInt()
                                val np = (seekDownProgress + delta).coerceIn(0, 1000)
                                sb.progress = np
                                updateSeekText(np)
                            }
                            true
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                            seeking = false
                            if (!seekMoved) {
                                // 视为点击：跳到手指按下的位置
                                val np = ((event.x - sb.paddingLeft) / w * 1000)
                                    .toInt().coerceIn(0, 1000)
                                sb.progress = np
                                updateSeekText(np)
                            }
                            val p = player
                            if (p != null) runCatching { p.seekTo(activePosMs.toInt()) }
                            true
                        }
                        else -> false
                    }
                }

                // IMA 同步控件（红/绿云朵图标；SAF 镜像项同样支持）
                bindSync(item)

                // 单击 / 长按
                root.setOnClickListener {
                    if (inSelection) toggleSelection(item.key)
                    else togglePlay(item)
                }
                root.setOnTouchListener { _, event ->
                    lastTouchX = event.rawX
                    lastTouchY = event.rawY
                    false
                }
                root.setOnLongClickListener {
                    onLongPress(item, root)
                    true
                }
                btnPlay.setOnClickListener {
                    if (inSelection) toggleSelection(item.key) else togglePlay(item)
                }
                ivCheck.setOnClickListener { toggleSelection(item.key) }
            }

            /**
             * 四态同步标识：
             *  - 未同步：红云，点击立即同步
             *  - 待同步：橙色上传图标（点了、在队列里排队）
             *  - 正在同步：确定性圆环，按真实上传字节 0→100，转满一圈=该文件传完
             *  - 已同步：绿云，点击从云端删除
             * 另有「云端删除中」的无限转圈，优先级最高，与上传圆环互斥。
             */
            fun bindSync(item: RecordingItem) {
                val key = item.key
                pbSyncSpin.visibility = if (syncing.contains(key)) View.VISIBLE else View.GONE
                if (syncing.contains(key)) {
                    btnSync.visibility = View.GONE
                    pbSync.visibility = View.GONE
                    return
                }

                val status = SyncStatus.entry(key)
                if (status?.state == SyncStatus.State.UPLOADING) {
                    btnSync.visibility = View.GONE
                    pbSync.visibility = View.VISIBLE
                    pbSync.progress = status.progress.coerceIn(0, 100)
                    pbSync.contentDescription = "正在同步 ${status.progress}%"
                    return
                }

                pbSync.visibility = View.GONE
                btnSync.visibility = View.VISIBLE
                val q = UploadQueue.get(this@FileListActivity)
                when {
                    q.isUploaded(key) -> {
                        btnSync.setImageResource(R.drawable.ic_cloud)
                        btnSync.setColorFilter(
                            ContextCompat.getColor(this@FileListActivity, R.color.level_low)
                        )
                        btnSync.setOnClickListener { confirmRemoveFromCloud(item) }
                        btnSync.contentDescription = "已同步，点击从云端删除"
                    }
                    key in queuedKeysSnapshot ||
                        status?.state == SyncStatus.State.QUEUED -> {
                        btnSync.setImageResource(R.drawable.ic_cloud_upload)
                        btnSync.setColorFilter(
                            ContextCompat.getColor(this@FileListActivity, R.color.level_mid)
                        )
                        btnSync.setOnClickListener {
                            Toast.makeText(
                                this@FileListActivity, "已排队，正在等待上传",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        btnSync.contentDescription = "待同步（排队中）"
                    }
                    else -> {
                        btnSync.setImageResource(R.drawable.ic_cloud)
                        btnSync.setColorFilter(
                            ContextCompat.getColor(this@FileListActivity, R.color.recording_red)
                        )
                        btnSync.setOnClickListener { syncNow(item) }
                        btnSync.contentDescription = "立即同步"
                    }
                }
            }

            /** 绿色云朵点击：确认后从 IMA 云端删除该文件副本，本地不受影响 */
            private fun confirmRemoveFromCloud(item: RecordingItem) {
                val name = item.file?.name ?: item.name
                AlertDialog.Builder(this@FileListActivity)
                    .setTitle("从 IMA 云端删除？")
                    .setMessage(
                        "将尝试删除 IMA 知识库里「$name」的云端副本，本地文件不受影响。\n\n" +
                            "注意：IMA OpenAPI 官方未开放删除接口，若本次删除未生效（绿云朵不变），" +
                            "可点提示里的「去 IMA 删除」到客户端手动删除。"
                    )
                    .setPositiveButton("尝试删除") { _, _ -> removeFromCloud(item) }
                    .setNegativeButton("取消", null)
                    .show()
            }

            private fun removeFromCloud(item: RecordingItem) {
                val key = item.key
                val title = item.file?.name ?: item.name
                syncing.add(key) // 复用转圈进度表示「处理中」
                adapter.notifyDataSetChanged()
                lifecycleScope.launch(Dispatchers.IO) {
                    val res = ImaUploader.deleteRemoteFile(this@FileListActivity, key, title)
                    withContext(Dispatchers.Main) {
                        syncing.remove(key)
                        loadList()
                        val anchor = recycler
                        if (res.deleted) {
                            Toast.makeText(this@FileListActivity, res.message, Toast.LENGTH_SHORT).show()
                        } else if (res.manual) {
                            // API 无法可靠删除：明确告知，并提供「去 IMA 手动删除」入口
                            Snackbar.make(anchor, res.message, Snackbar.LENGTH_LONG)
                                .setAction("去 IMA 删除") { openImaManual(item) }
                                .setDuration(6000)
                                .show()
                        } else {
                            Toast.makeText(this@FileListActivity, res.message, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }

            /**
             * API 删除不可靠时，拉起 IMA 让用户手动删除。
             *
             * 关键点：IMA App 并未注册 `ima.qq.com` 这个 https 链接的 App Links（或未通过域名
             * 校验），所以 `ACTION_VIEW + https URL` 弹出的选择器里只有浏览器、不会出现 IMA，
             * 导致「列表里没有 IMA、无法跳转」。这里改为**直接用包名拉起 IMA App 本体**（只要已
             * 安装就一定能打开），由用户进到对应知识库 / 搜索文件名后删除；仅在 IMA 未安装时
             * 才退回浏览器打开网页。
             *
             * 说明：IMA 未开放「按文件夹深链」的可靠接口，目前只能把用户带进 App，精确定位到
             * 文件夹这一步仍需在 App 内手动完成（提示里已附带文件名方便搜索）。
             */
            private fun openImaManual(item: RecordingItem) {
                val cfg = Prefs.loadImaConfig(this@FileListActivity)
                val title = item.file?.name ?: item.name
                val kbId = cfg.knowledgeBaseId
                val folderId = UploadQueue.get(this@FileListActivity)
                    .remoteFolderOf(item.key)
                    .ifEmpty { cfg.folderId }
                val url = buildString {
                    append("https://ima.qq.com/wiki?knowledgeBaseId=")
                    append(Uri.encode(kbId))
                    if (folderId.isNotEmpty()) append("&folderId=").append(Uri.encode(folderId))
                }
                val uri = Uri.parse(url)
                // 直接拉起 IMA App 本体。IMA 在不同渠道（华为 / 小米 / 应用宝…）包名可能是变体，
                // 单一包名查不到就遍历已装应用按名称 / 包名匹配，确保一定能进到 IMA。
                val imaLaunch = findImaLaunchIntent()
                try {
                    if (imaLaunch != null) {
                        imaLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(imaLaunch)
                    } else {
                        // 实在没装 IMA：退而在浏览器打开知识库网页
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    }
                } catch (e: android.content.ActivityNotFoundException) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (e2: android.content.ActivityNotFoundException) {
                        Toast.makeText(
                            this@FileListActivity,
                            "请打开 IMA 客户端，在「${cfg.knowledgeBaseName}」中搜索「$title」后手动删除",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }

            /** 查找 IMA App 的启动 Intent：先试常见包名，再兜底按名称 / 包名匹配已装应用 */
            private fun findImaLaunchIntent(): Intent? {
                val pm = packageManager
                val candidates = listOf(
                    "com.tencent.ima", "com.tencent.imai", "com.tencent.ima.huawei",
                    "com.tencent.ima.xiaomi", "com.tencent.ima.nearme", "com.tencent.ima.meizu"
                )
                for (pkg in candidates) {
                    runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()?.let { return it }
                }
                // 兜底：遍历所有带 LAUNCHER 的应用，按名称或包名包含 "ima"（不区分大小写）匹配，
                // 排除自身，取第一个命中项。
                val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                for (ri in pm.queryIntentActivities(main, 0)) {
                    val pkg = ri.activityInfo.packageName
                    if (pkg == packageName) continue
                    val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault("")
                    if (label.contains("ima", ignoreCase = true) || pkg.contains("ima", ignoreCase = true)) {
                        runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()?.let { return it }
                    }
                }
                return null
            }
        }
    }
}
