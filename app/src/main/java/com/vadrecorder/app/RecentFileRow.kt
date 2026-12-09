package com.vadrecorder.app

import android.app.AlertDialog
import android.content.Intent
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.vadrecorder.app.audio.OfflineVadProcessor
import com.vadrecorder.app.ima.ImaUploader
import com.vadrecorder.app.ima.UploadQueue
import com.vadrecorder.app.util.FormatUtil
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 主界面「最近录音」的行控制器：让主界面这几行与文件列表页 [FileListActivity] 的行
 * **视觉、长按行为、播放交互完全一致**，区别只是数据源只有最近几条。
 *
 * 一致性来源（刻意复用同一份资源，而不是复制样式）：
 *  - 行布局直接 inflate [R.layout.file_list_item]（卡片 / 对号占位 / 文件名 / 进度条 /
 *    元信息 / 云同步 / 播放按钮，与列表页逐像素相同）；
 *  - 元信息同为「大小 · 时长」，共享 [RecordingItem] 数据模型；
 *  - 长按菜单直接 inflate [R.layout.popup_item_menu]，同样的图标染色、标题与弹出动画；
 *  - 单文件动作（重命名 / VAD 处理 / 分享 / 删除）与云朵同步 / 云端删除 / 去 IMA，
 *    语义与列表页单选时一致；
 *  - 播放：点击整行 / 播放按钮 **就在主界面播放**，MediaPlayer 行为、250ms 进度轮询、
 *    播放/暂停图标、当前/总时长文案、SeekBar 相对拖动与点击跳转，全部与列表页同款。
 *
 * 差异（主界面只有 3 行，不做多选 / RecyclerView）：
 *  - 对号恒占位（与列表页「未选中」状态一致）；
 *  - 「取消选择」保留同款菜单项，但主界面无多选态，点击即关闭菜单；
 *  - 播放器仅在播放期间存在，界面不可见时由宿主调用 [release] 释放，7×24 无常驻开销。
 *
 * [onChanged] 在任何会改变文件集合 / 云同步状态的动作完成后回调，宿主据此刷新列表。
 */
class RecentFileRow(
    private val activity: AppCompatActivity,
    private val onChanged: () -> Unit
) {
    private val syncing = LinkedHashSet<String>()
    private var vadDialog: AlertDialog? = null
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    /** 已绑定数据的行视图（固定最多 3 个），供播放状态刷新时逐行重绘 */
    private val boundRows = LinkedHashMap<View, RecordingItem>()

    // ---- 就地播放状态：与 FileListActivity 的播放控制一一对应 ----
    private var player: MediaPlayer? = null
    private var activeKey: String? = null
    private var activePosMs = 0L
    private var activeDurMs = 0L
    /** 用户正在拖动进度条时置 true，避免进度刷新与拖动打架 */
    private var seeking = false
    /** 相对拖动：记录按下时手指 x 与当时进度，拖动时保持「手指-圆点」相对距离不变 */
    private var seekDownX = 0f
    private var seekDownProgress = 0
    private var seekMoved = false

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
                    refreshPlaybackUi()
                }
                handler.postDelayed(this, 250)
            }
        }
    }

    private val fpAuthority get() = "${activity.packageName}.fileprovider"

    /**
     * 供宿主预建行：直接 inflate 文件列表同款行布局，但清掉它在列表页用的左右 16dp
     * 外边距（主界面本身已有 16dp padding，避免卡片缩进过多 / 变窄），保留微小上间距。
     */
    fun createRow(container: LinearLayout): View {
        val row = LayoutInflater.from(activity)
            .inflate(R.layout.file_list_item, container, false)
        (row.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.leftMargin = 0
            lp.rightMargin = 0
            lp.topMargin = (7 * activity.resources.displayMetrics.density).toInt()
            row.layoutParams = lp
        }
        return row
    }

    /** 把一行（inflate 自 file_list_item.xml）绑定到 [item]。可重复调用刷新，不累积监听。 */
    fun bind(root: View, item: RecordingItem) {
        val tvName: TextView = root.findViewById(R.id.tvName)
        val pbProgress: SeekBar = root.findViewById(R.id.pbProgress)
        val btnPlay: ImageButton = root.findViewById(R.id.btnPlay)
        val btnSync: ImageButton = root.findViewById(R.id.btnSync)
        val pbSync: View = root.findViewById(R.id.pbSync)
        val ivCheck: ImageView = root.findViewById(R.id.ivCheck)

        boundRows[root] = item
        tvName.text = item.file?.name ?: item.name
        ivCheck.visibility = View.INVISIBLE       // 对号占位，与列表页未选中一致

        // 云朵：转圈 / 已同步(绿) / 未同步(红)，与列表页同色同语义
        if (syncing.contains(item.key)) {
            btnSync.visibility = View.GONE
            pbSync.visibility = View.VISIBLE
        } else {
            pbSync.visibility = View.GONE
            btnSync.visibility = View.VISIBLE
            val uploaded = UploadQueue.get(activity).isUploaded(item.key)
            btnSync.setColorFilter(
                ContextCompat.getColor(
                    activity,
                    if (uploaded) R.color.level_low else R.color.recording_red
                )
            )
            btnSync.contentDescription =
                if (uploaded) "已同步，点击从云端删除" else "立即同步"
            btnSync.setOnClickListener {
                if (uploaded) confirmRemoveFromCloud(root, item) else syncNow(item)
            }
        }

        // 点击 = 就地播放 / 暂停（与文件列表页同款行为，不再跳转）
        root.setOnClickListener { togglePlay(item) }
        btnPlay.setOnClickListener { togglePlay(item) }

        // 进度条交互（自定义触摸处理，接管默认行为），与 FileListActivity.ItemHolder 同款算法：
        //  · 点击 = 跳到手指按下的位置
        //  · 拖动 = 相对拖动（圆点与手指保持按下时的距离，不会瞬移到手指处）
        pbProgress.setOnTouchListener { v, event ->
            val sb = v as SeekBar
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
                        updateSeekText(root, np)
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
                        updateSeekText(root, np)
                    }
                    player?.let { p -> runCatching { p.seekTo(activePosMs.toInt()) } }
                    true
                }
                else -> false
            }
        }

        // 长按 = 同款菜单；记录手指位置把菜单弹在触点附近
        root.setOnTouchListener { _, e ->
            if (e.action == MotionEvent.ACTION_DOWN) {
                lastTouchX = e.rawX
                lastTouchY = e.rawY
            }
            false
        }
        root.setOnLongClickListener {
            showMenu(root, item)
            true
        }

        // 最后按当前播放状态渲染：播放/暂停图标、进度条显隐、元信息
        renderPlayback(root, item)
    }

    /** Activity 销毁时清理进度框，避免窗口泄漏 */
    fun dismissDialogs() {
        runCatching { vadDialog?.dismiss() }
        vadDialog = null
    }

    // ------------------------------------------------------------------
    // 就地播放：与 FileListActivity.togglePlay / progressRunnable 同款语义
    // ------------------------------------------------------------------

    private fun togglePlay(item: RecordingItem) {
        val key = item.key
        val p = player
        if (activeKey == key && p != null) {
            if (p.isPlaying) p.pause() else p.start()
            refreshPlaybackUi()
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
            refreshPlaybackUi()
            startProgress()
        }
        mp.setOnCompletionListener {
            releasePlayer()
            refreshPlaybackUi()
        }
        mp.setOnErrorListener { _, _, _ ->
            releasePlayer()
            refreshPlaybackUi()
            Toast.makeText(activity, "该文件无法播放", Toast.LENGTH_SHORT).show()
            true
        }
        try {
            if (item.uri != null) mp.setDataSource(activity, item.uri)
            else mp.setDataSource(item.file!!.absolutePath)
            mp.prepareAsync()
            refreshPlaybackUi()   // 立即刷新出「缓冲中…」
        } catch (e: Exception) {
            releasePlayer()
            refreshPlaybackUi()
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

    /** 宿主 onPause / onDestroy 调用：释放播放器并把所有行复位，界面不可见时不占用音频 */
    fun release() {
        releasePlayer()
        activePosMs = 0
        activeDurMs = 0
        seeking = false
        refreshPlaybackUi()
    }

    /** 最近录音列表变化后调用：正在播放的文件若已被删/改名，立即停止播放 */
    fun onItemsChanged(items: List<RecordingItem>) {
        val key = activeKey ?: return
        if (items.none { it.key == key }) {
            releasePlayer()
            refreshPlaybackUi()
        }
    }

    private fun refreshPlaybackUi() {
        boundRows.forEach { (root, item) -> renderPlayback(root, item) }
    }

    /** 只更新播放相关 UI，不重建其它监听器，250ms 轮询时也不会造成抖动 */
    private fun renderPlayback(root: View, item: RecordingItem) {
        val pbProgress: SeekBar = root.findViewById(R.id.pbProgress)
        val btnPlay: ImageButton = root.findViewById(R.id.btnPlay)
        val tvMeta: TextView = root.findViewById(R.id.tvMeta)

        val isActive = activeKey == item.key
        val playingNow = isActive && player?.isPlaying == true
        btnPlay.setImageResource(if (playingNow) R.drawable.ic_pause else R.drawable.ic_play)
        btnPlay.contentDescription = if (playingNow) "暂停" else "播放"

        if (isActive) {
            pbProgress.visibility = View.VISIBLE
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
            pbProgress.visibility = View.GONE
            pbProgress.progress = 0
            tvMeta.text = "${FormatUtil.size(item.sizeBytes)} · ${FormatUtil.duration(item.durationMs)}"
        }
    }

    /** 拖动 / 点击进度条时，就地刷新「已播放 / 总时长」文案 */
    private fun updateSeekText(root: View, progress: Int) {
        val dur = activeDurMs
        if (dur > 0) {
            activePosMs = progress * dur / 1000
            root.findViewById<TextView>(R.id.tvMeta).text =
                "${FormatUtil.duration(activePosMs)} / ${FormatUtil.duration(dur)}"
        }
    }

    // ------------------------------------------------------------------
    // 长按菜单（与 FileListActivity.showItemMenu 同款布局 / 同款文案 / 同款动画）
    // ------------------------------------------------------------------

    private fun showMenu(anchor: View, item: RecordingItem) {
        val view = LayoutInflater.from(activity).inflate(R.layout.popup_item_menu, null)

        val iconColor = ContextCompat.getColor(activity, R.color.text_primary)
        listOf(
            R.id.ivMenuRename, R.id.ivMenuVad, R.id.ivMenuShare,
            R.id.ivMenuDelete, R.id.ivMenuCancel
        ).forEach { id ->
            view.findViewById<ImageView>(id)?.drawable?.mutate()?.setTint(iconColor)
        }

        // 单文件：标题不带数量后缀，重命名项可用
        view.findViewById<TextView>(R.id.tvMenuVad).text = "VAD 处理（去静音）"
        view.findViewById<TextView>(R.id.tvMenuShare).text = "分享"
        view.findViewById<TextView>(R.id.tvMenuDelete).text = "删除"

        val popup = PopupWindow(
            view,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            elevation = 14f
            isOutsideTouchable = true
            animationStyle = R.style.PopupMenuAnim
        }

        view.findViewById<View>(R.id.miRename).setOnClickListener {
            popup.dismiss(); renameItem(item)
        }
        view.findViewById<View>(R.id.miVad).setOnClickListener {
            popup.dismiss(); vadProcess(item)
        }
        view.findViewById<View>(R.id.miShare).setOnClickListener {
            popup.dismiss(); shareItem(item)
        }
        view.findViewById<View>(R.id.miDelete).setOnClickListener {
            popup.dismiss(); confirmDelete(item)
        }
        view.findViewById<View>(R.id.miCancel).setOnClickListener {
            popup.dismiss()   // 主界面无多选态，等同「取消本次操作」
        }

        // 以手指按下的位置为基准弹出：优先出现在手指右上方，越界自动收进屏幕
        view.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val popupW = view.measuredWidth
        val popupH = view.measuredHeight
        val dm = activity.resources.displayMetrics
        val margin = (8 * dm.density).toInt()

        var x = (lastTouchX - popupW / 3f).toInt()
        x = x.coerceIn(margin, (dm.widthPixels - popupW - margin).coerceAtLeast(margin))
        var y = (lastTouchY - popupH - margin).toInt()
        if (y < margin) y = (lastTouchY + margin).toInt()
        y = y.coerceIn(margin, (dm.heightPixels - popupH - margin).coerceAtLeast(margin))

        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
    }

    // ------------------------------------------------------------------
    // 单文件动作（语义与 FileListActivity 单选时一致）
    // ------------------------------------------------------------------

    private fun shareableUri(item: RecordingItem): Uri? {
        if (item.uri != null) return item.uri
        val f = item.file ?: return null
        return runCatching { FileProvider.getUriForFile(activity, fpAuthority, f) }.getOrNull()
    }

    private fun shareItem(item: RecordingItem) {
        val u = shareableUri(item)
        if (u == null) {
            Toast.makeText(activity, "没有可分享的文件", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_SEND).apply { putExtra(Intent.EXTRA_STREAM, u) }
        intent.type = "audio/*"
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        activity.startActivity(Intent.createChooser(intent, "分享录音"))
    }

    private fun renameItem(item: RecordingItem) {
        val dot = item.name.lastIndexOf('.')
        val base = if (dot > 0) item.name.substring(0, dot) else item.name
        val ext = if (dot > 0) item.name.substring(dot) else ""
        val edit = EditText(activity).apply {
            setText(base)
            setSelection(base.length)
        }
        AlertDialog.Builder(activity)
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
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val ok = if (item.file != null) {
                val target = File(item.file.parentFile, newName)
                if (target.exists()) false else item.file.renameTo(target)
            } else {
                val uri = item.uri ?: return@launch
                runCatching {
                    DocumentsContract.renameDocument(activity.contentResolver, uri, newName) != null
                }.getOrDefault(false)
            }
            withContext(Dispatchers.Main) {
                if (ok) {
                    UploadQueue.get(activity).prune()
                    onChanged()
                } else {
                    Toast.makeText(activity, "重命名失败（可能已存在同名文件）", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun confirmDelete(item: RecordingItem) {
        AlertDialog.Builder(activity)
            .setTitle("删除该录音？")
            .setMessage(item.name)
            .setPositiveButton("删除") { _, _ -> deleteItem(item) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun deleteItem(item: RecordingItem) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val ok = if (item.file != null) {
                runCatching { item.file.delete() }.getOrDefault(false)
            } else {
                runCatching {
                    item.uri?.let { u ->
                        DocumentsContract.deleteDocument(activity.contentResolver, u)
                    } ?: false
                }.getOrDefault(false)
            }
            withContext(Dispatchers.Main) {
                UploadQueue.get(activity).prune()
                onChanged()
                Toast.makeText(
                    activity,
                    if (ok) "已删除" else "删除失败",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun vadProcess(item: RecordingItem) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle("VAD 处理")
            .setMessage("准备中…")
            .setCancelable(false)
            .show()
        vadDialog = dialog
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val label = item.file?.name ?: item.name
            withContext(Dispatchers.Main) {
                dialog.setMessage("$label\n正在检测人声…")
            }
            val srcUri = item.uri
                ?: item.file?.let { Uri.fromFile(it) }
                ?: Uri.EMPTY
            val res = OfflineVadProcessor.process(
                context = activity.applicationContext,
                srcUri = srcUri,
                srcFile = item.file,
                srcName = label,
                dayKey = item.dayKey
            ) { p ->
                activity.runOnUiThread {
                    if (!activity.isFinishing && !activity.isDestroyed && dialog.isShowing) {
                        dialog.setMessage("$label\n进度 $p%")
                    }
                }
            }
            withContext(Dispatchers.Main) {
                dialog.dismiss()
                vadDialog = null
                onChanged()
                Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
            }
        }
    }

    // ------------------------------------------------------------------
    // 云朵：单文件同步 / 云端删除 / 去 IMA 手动删除
    // ------------------------------------------------------------------

    private fun syncNow(item: RecordingItem) {
        val cfg = Prefs.loadImaConfig(activity)
        if (!cfg.hasCredentials()) {
            Toast.makeText(
                activity,
                "请先在设置页填写 IMA 凭证（Client ID / API Key / 知识库）",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        syncing.add(item.key)
        onChanged()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val msg = when {
                item.file != null -> ImaUploader.syncFile(
                    activity, item.file, item.durationMs
                )
                item.uri != null -> ImaUploader.syncFileUri(
                    activity, item.uri, item.name, item.sizeBytes, item.durationMs
                )
                else -> ""
            }
            withContext(Dispatchers.Main) {
                syncing.remove(item.key)
                onChanged()
                if (msg.isNotBlank()) {
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun confirmRemoveFromCloud(anchor: View, item: RecordingItem) {
        val name = item.file?.name ?: item.name
        AlertDialog.Builder(activity)
            .setTitle("从 IMA 云端删除？")
            .setMessage(
                "将尝试删除 IMA 知识库里「$name」的云端副本，本地文件不受影响。\n\n" +
                    "注意：IMA OpenAPI 官方未开放删除接口，若本次删除未生效（绿云朵不变），" +
                    "可点提示里的「去 IMA 删除」到客户端手动删除。"
            )
            .setPositiveButton("尝试删除") { _, _ -> removeFromCloud(anchor, item) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun removeFromCloud(anchor: View, item: RecordingItem) {
        val key = item.key
        val title = item.file?.name ?: item.name
        syncing.add(key)
        onChanged()
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val res = ImaUploader.deleteRemoteFile(activity, key, title)
            withContext(Dispatchers.Main) {
                syncing.remove(key)
                onChanged()
                when {
                    res.deleted -> Toast.makeText(activity, res.message, Toast.LENGTH_SHORT).show()
                    res.manual -> Snackbar.make(anchor, res.message, Snackbar.LENGTH_LONG)
                        .setAction("去 IMA 删除") { openImaManual(item) }
                        .setDuration(6000)
                        .show()
                    else -> Toast.makeText(activity, res.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /** IMA 未开放可靠删除时，直接按包名拉起 IMA App 本体（未安装才退回浏览器） */
    private fun openImaManual(item: RecordingItem) {
        val cfg = Prefs.loadImaConfig(activity)
        val title = item.file?.name ?: item.name
        val folderId = UploadQueue.get(activity).remoteFolderOf(item.key)
            .ifEmpty { cfg.folderId }
        val url = buildString {
            append("https://ima.qq.com/wiki?knowledgeBaseId=")
            append(Uri.encode(cfg.knowledgeBaseId))
            if (folderId.isNotEmpty()) append("&folderId=").append(Uri.encode(folderId))
        }
        val uri = Uri.parse(url)
        val imaLaunch = findImaLaunchIntent()
        try {
            if (imaLaunch != null) {
                imaLaunch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                activity.startActivity(imaLaunch)
            } else {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            }
        } catch (e: Exception) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, uri))
            } catch (e2: Exception) {
                Toast.makeText(
                    activity,
                    "请打开 IMA 客户端，在「${cfg.knowledgeBaseName}」中搜索「$title」后手动删除",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun findImaLaunchIntent(): Intent? {
        val pm = activity.packageManager
        val candidates = listOf(
            "com.tencent.ima", "com.tencent.imai", "com.tencent.ima.huawei",
            "com.tencent.ima.xiaomi", "com.tencent.ima.nearme", "com.tencent.ima.meizu"
        )
        for (pkg in candidates) {
            runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()?.let { return it }
        }
        val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        for (ri in pm.queryIntentActivities(main, 0)) {
            val pkg = ri.activityInfo.packageName
            if (pkg == activity.packageName) continue
            val label = runCatching { ri.loadLabel(pm).toString() }.getOrDefault("")
            if (label.contains("ima", ignoreCase = true) || pkg.contains("ima", ignoreCase = true)) {
                runCatching { pm.getLaunchIntentForPackage(pkg) }.getOrNull()?.let { return it }
            }
        }
        return null
    }
}
