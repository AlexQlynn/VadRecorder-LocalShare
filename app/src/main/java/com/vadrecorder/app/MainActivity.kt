package com.vadrecorder.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.PopupWindow
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.vadrecorder.app.ima.ImaUploader
import com.google.android.material.switchmaterial.SwitchMaterial
import com.vadrecorder.app.storage.RecentRecordings
import com.vadrecorder.app.util.FormatUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 主界面：只保留状态、实时分贝、两个时长与一个大录音按钮。
 * 所有复杂参数都收进 SettingsActivity，配置由 Prefs 统一读写。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvConfigSummary: TextView
    private lateinit var btnMenu: ImageButton
    /** 本次进入是否已检过异常停止事件，避免 onResume 多次触发重复弹窗 */
    private var stopEventChecked = false
    private lateinit var viewIndicator: View
    private lateinit var tvStatus: TextView
    private lateinit var tvMessage: TextView
    private lateinit var tvSmartStatus: TextView
    /** 状态行右端的「静音 Ns」徽标：独立控件、不参与省略，保证任何屏宽都可见 */
    private lateinit var tvSilentSec: TextView
    private lateinit var swVad: SwitchMaterial
    private lateinit var spinnerFreq: Spinner
    private lateinit var spinnerScene: Spinner
    private lateinit var tvDb: TextView
    private lateinit var tvDbHint: TextView
    private lateinit var pbLevel: ProgressBar
    private lateinit var tvWallTime: TextView
    /** 总计卡第二行：显示会话开始时刻「从 yyyyMMdd_HHmm 开始录制」 */
    private lateinit var tvTotalSince: TextView
    /** 本段卡第二行：显示当前分段起点时刻 */
    private lateinit var tvSegmentSince: TextView
    private lateinit var tvWallCurrent: TextView
    private lateinit var tvWrittenTime: TextView
    private lateinit var tvWrittenCurrent: TextView
    private lateinit var tvSaved: TextView
    private lateinit var tvSavedCurrent: TextView
    private lateinit var btnRecord: FrameLayout
    private lateinit var recordInner: LinearLayout
    private lateinit var ivRecordIcon: ImageView
    private lateinit var tvRecordLabel: TextView
    private lateinit var tvRecordSub: TextView
    private lateinit var tvTotalCount: TextView
    private lateinit var tvSegmentFile: TextView
    /** v1.16.3：累计麦克风挂起（漏录）时长提示，仅挂起过时显示 */
    private lateinit var tvMuteLost: TextView
    private lateinit var tvMuteLostCurrent: TextView
    private lateinit var llRecentRows: LinearLayout
    private lateinit var tvRecentEmpty: TextView
    private lateinit var tvRecentAll: TextView

    /** 当前「人声检测」开关状态；关闭即普通录音（与保存的配置保持一致） */
    private var vadOn = true

    /**
     * 主界面两个档位下拉的选项。
     * 频率：0=智能，1/2/3=标准/省电/极限省电（索引即 vadDecimation，与设置页一致）。
     * 场景：0=智能（自动），1..9=九套成熟预设，10=自定义（保留用户手调的四个参数）。
     */
    private val freqLabels = listOf(
        "智能（充电全速）", "标准", "省电 1/2", "极限省电 1/3"
    )
    private val sceneLabels: List<String> = listOf("智能（自动）") +
            VadPreset.PRESETS.map { it.name } + listOf("自定义")

    /** 程序化 setSelection 回填时抑制回调，避免把「回填」误当成「用户改档」 */
    private var spinnersGuard = false

    /** 「最近录音」预建的 3 行视图（inflate 自 file_list_item.xml），刷新时只重绑不重建 */
    private val recentRowViews = ArrayList<View>()
    private var recentItems: List<RecordingItem> = emptyList()
    /** 共享行控制器：与文件列表同款的行样式 / 云朵 / 长按菜单，只作用于单文件 */
    private lateinit var recentFileRow: RecentFileRow
    /** 上次渲染时是否在录音：用于检测「停止录音」下降沿，刷新一次最近文件 */
    private var wasRecording = false

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val denied = result.filter { !it.value }.keys
            if (denied.isNotEmpty()) {
                Toast.makeText(
                    this,
                    "未授予权限：${denied.joinToString { it.removePrefix("android.permission.") }}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 仍然按已保存的外观模式渲染（仅移除切换按钮，不再手动切换）
        Prefs.applyThemeMode(Prefs.theme(this))
        setContentView(R.layout.activity_main)
        bindViews()
        setupSpinners()
        setupRecentRows()
        setupButtons()
        observeState()
        ensurePermissions()
        // v1.16：恢复「永久隐藏多任务卡片」状态。新建一个 task（重新打开 App）时会
        // 在这里重新应用排除标记，这是「永久隐藏」相对旧版一次性移除的关键。
        window?.decorView?.post { RecentsHelper.apply(this) }
    }

    override fun onResume() {
        super.onResume()
        // v1.16：每次回到前台都按持久开关重新应用一次，确保「永久隐藏」在
        // 新 task 建立后仍生效（onCreate 里那次可能早于 task 注册）。
        RecentsHelper.apply(this)
        val cfg = Prefs.loadConfig(this) ?: RecordingConfig()
        tvConfigSummary.text = buildSummary(cfg)
        vadOn = cfg.vadEnabled
        swVad.isChecked = cfg.vadEnabled
        // 设置页可能改过档位，回前台时重新回填两个下拉，保证两处显示一致
        syncSpinnersFromConfig(cfg)
        updateVadSpinnersEnabled()
        // 回前台刷新一次「最近录音」（删除 / 导入 / VAD 处理后从列表返回也会走到这里）
        loadRecent()
        // 回到界面时立刻刷新一次上传状态（队列补传由 Application 的轮询持续负责）
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { ImaUploader.runOnce(this@MainActivity, force = false) }
        }
        // 刷新一次状态条（不录音时也要显示当前设定的场景 / 检测频率）。
        // 用 post 等下拉回填 setSelection 落地后再读选中项，保证所见即所选。
        spinnerScene.post { renderVadStatus(RecordingState.state.value) }
        // v1.15：告知上次录音的非正常停止（时间/原因/是否已恢复）。
        // 每个前台周期只查一次；确认后事件被清除，不会重复打扰。
        if (!stopEventChecked) {
            stopEventChecked = true
            checkStopEvent()
        }
    }

    override fun onPause() {
        super.onPause()
        // 界面不可见时释放就地播放（与文件列表页 onPause 行为一致），不占用音频、不耗电
        if (::recentFileRow.isInitialized) recentFileRow.release()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::recentFileRow.isInitialized) {
            recentFileRow.release()
            recentFileRow.dismissDialogs()
        }
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    private fun bindViews() {
        tvConfigSummary = findViewById(R.id.tvConfigSummary)
        btnMenu = findViewById(R.id.btnMenu)
        viewIndicator = findViewById(R.id.viewIndicator)
        tvStatus = findViewById(R.id.tvStatus)
        tvMessage = findViewById(R.id.tvMessage)
        tvSmartStatus = findViewById(R.id.tvSmartStatus)
        tvSilentSec = findViewById(R.id.tvSilentSec)
        swVad = findViewById(R.id.swVad)
        spinnerFreq = findViewById(R.id.spinnerFreq)
        spinnerScene = findViewById(R.id.spinnerScene)
        tvDb = findViewById(R.id.tvDb)
        tvDbHint = findViewById(R.id.tvDbHint)
        pbLevel = findViewById(R.id.pbLevel)
        tvWallTime = findViewById(R.id.tvWallTime)
        tvTotalSince = findViewById(R.id.tvTotalSince)
        tvSegmentSince = findViewById(R.id.tvSegmentSince)
        tvWallCurrent = findViewById(R.id.tvWallCurrent)
        tvWrittenTime = findViewById(R.id.tvWrittenTime)
        tvWrittenCurrent = findViewById(R.id.tvWrittenCurrent)
        tvSaved = findViewById(R.id.tvSaved)
        tvSavedCurrent = findViewById(R.id.tvSavedCurrent)
        btnRecord = findViewById(R.id.btnRecord)
        recordInner = findViewById(R.id.recordInner)
        ivRecordIcon = findViewById(R.id.ivRecordIcon)
        tvRecordLabel = findViewById(R.id.tvRecordLabel)
        tvRecordSub = findViewById(R.id.tvRecordSub)
        tvTotalCount = findViewById(R.id.tvTotalCount)
        tvSegmentFile = findViewById(R.id.tvSegmentFile)
        tvMuteLost = findViewById(R.id.tvMuteLost)
        tvMuteLostCurrent = findViewById(R.id.tvMuteLostCurrent)
        llRecentRows = findViewById(R.id.llRecentRows)
        tvRecentEmpty = findViewById(R.id.tvRecentEmpty)
        tvRecentAll = findViewById(R.id.tvRecentAll)
    }

    private fun setupButtons() {
        btnRecord.setOnClickListener {
            if (RecordingState.state.value.recording) stopRecording() else startRecording()
        }
        // 长按大录音按钮 = 添加「一键录音」桌面快捷方式
        btnRecord.setOnLongClickListener {
            ShortcutHelper.pinToggleShortcut(this)
            true
        }
        // 右上角唯一菜单键：展开「设置 / 帮助 / 赞赏」
        btnMenu.setOnClickListener { showMainMenu(it) }
        // 「最近录音」分区头的「全部文件」胶囊按钮：进入文件列表的唯一入口
        tvRecentAll.setOnClickListener {
            startActivity(Intent(this, FileListActivity::class.java))
        }
        // 人声检测真开关：点击切换并立即持久化；关闭后即为普通录音（静音也照常写入）
        swVad.setOnCheckedChangeListener { _, checked ->
            vadOn = checked
            val cfg = (Prefs.loadConfig(this) ?: RecordingConfig())
                .copy(vadEnabled = checked)
            Prefs.saveConfig(this, cfg)
            tvConfigSummary.text = buildSummary(cfg)
            updateVadSpinnersEnabled()
            render(RecordingState.state.value)
        }
    }

    /**
     * 状态条：**所有情况都显示当前生效的「场景」与「检测频率」**。
     * 配色上「只保留场景和检测为蓝色字体」（第 1 点）：整行默认用主文字色，
     * 仅「场景」「检测」两个标识词染品牌蓝并加粗，值、冒号、分隔点都不再用蓝色，
     * 于是蓝色成为标识专属色，一行小字里两段的边界一眼可辨。
     *  - 场景：智能档显示运行时自动判定的场景名（识别中则占位），手动档显示所选预设/自定义；
     *  - 检测频率：智能档显示实时降频档（充电全速 / 省电 1/2 / 省电 1/3 / 睡眠 / 全速），
     *    手动档显示固定档（标准 / 省电 1/2 / 极限省电 1/3）；
     *  - VAD 关闭：两档均为「—」，并注明全量录制。
     *
     * 「静音 Ns」是底噪下是否正常降频的直观诊断（秒数稳定增长、档位阶梯下降即说明
     * 不再被噪声尖峰锁死全速），旧版把它拼在整行末尾，单行ellipsize 会先把它截掉。
     * 现在改为行尾独立徽标 [tvSilentSec]，不参与省略；同时精简状态描述、字号由 11sp
     * 降到 10sp 并随宽度自适应缩小，保证小屏 / 大字体下秒数也完整可见。
     * 手动档与「未录音」时没有运行时状态，直接读两个下拉的当前选中项，保证所见即所选。
     */
    private fun renderVadStatus(s: RecordingState.Snapshot) {
        val sceneLabel: String
        val freqLabel: String
        /** null = 不显示秒数徽标（未录音 / VAD 关闭 / 手动档），非 null = 当前连续静音秒数 */
        val silentSec: Int?
        if (!vadOn) {
            sceneLabel = "—"
            freqLabel = "—"
            silentSec = null
        } else {
            val scenePos = spinnerScene.selectedItemPosition
            val freqPos = spinnerFreq.selectedItemPosition
            sceneLabel = when {
                scenePos == 0 -> if (s.recording && s.smartSceneEnabled) {
                    // 全角引号 + 括号都太占宽度：改半角间隔点，仍标明是运行时自动判定
                    if (s.smartSceneName.isNotEmpty()) "智能·${s.smartSceneName}" else "识别中"
                } else "智能"
                scenePos in sceneLabels.indices -> sceneLabels[scenePos]
                else -> "自定义"
            }
            val smart = freqPos == 0 && s.recording && s.smartFreqEnabled
            freqLabel = when {
                smart -> when {
                    s.charging -> "充电全速"
                    s.smartFreqLevel == 2 -> "省电 1/2"
                    s.smartFreqLevel == 3 -> "省电 1/3"
                    // 睡眠档：连续静音够久，LSTM 完全不推理，只留电平哨兵守字头。
                    // 「(不推理)」是解释性文字，秒数徽标已能说明静音多久，这里只留档位名。
                    s.smartFreqLevel == 4 -> "睡眠"
                    // 异响只触发 200ms 临时观察窗：确实全速推理，但并没有写盘。
                    s.smartFreqObserving && !s.speaking -> "观察"
                    s.speaking -> "人声"
                    else -> "全速"
                }
                freqPos == 0 -> "智能省电"
                freqPos in freqLabels.indices -> freqLabels[freqPos]
                else -> "标准"
            }
            silentSec = if (smart) s.smartSilentSec else null
        }

        val blue = ContextCompat.getColor(this, R.color.primary)
        val dim = ContextCompat.getColor(this, R.color.text_secondary)
        val sb = SpannableStringBuilder()
        /** 只有标识词本身是蓝色 + 加粗；冒号与值沿用整行默认色 */
        fun tag(word: String) {
            val start = sb.length
            sb.append(word)
            sb.setSpan(
                ForegroundColorSpan(blue), start, sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            sb.setSpan(
                StyleSpan(Typeface.BOLD), start, sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        tag("场景")
        sb.append("：")
        sb.append(sceneLabel)
        sb.append(" ")
        val sepStart = sb.length
        // 全角竖线「│」+ 两侧空格改为半角间隔点，进一步压缩这一行的字数
        sb.append("·")
        sb.setSpan(
            ForegroundColorSpan(dim), sepStart, sb.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        sb.append(" ")
        tag("检测")
        sb.append("：")
        sb.append(freqLabel)
        if (!vadOn) sb.append(" · 全量录制")

        if (tvSmartStatus.text.toString() != sb.toString()) tvSmartStatus.text = sb

        // 秒数独立渲染：只有智能检测频率且正在录音时显示，其余情况收起让左侧占满整行
        if (silentSec == null) {
            if (tvSilentSec.visibility != View.GONE) tvSilentSec.visibility = View.GONE
        } else {
            val text = "静音 ${silentSec}s"
            if (tvSilentSec.text.toString() != text) tvSilentSec.text = text
            if (tvSilentSec.visibility != View.VISIBLE) tvSilentSec.visibility = View.VISIBLE
        }
    }

    private fun buildSummary(c: RecordingConfig): String {
        val split = when {
            c.splitByDuration && c.splitBySize ->
                "每 ${c.splitMinutes} 分钟 / ${c.splitSizeMB} MB 先到先切"
            c.splitByDuration -> "每 ${c.splitMinutes} 分钟"
            c.splitBySize -> "每 ${c.splitSizeMB} MB"
            else -> "不切割"
        }
        val smart = if (c.smartSplitEnabled && c.vadEnabled && c.splitEnabled)
            " · 静音点切" else ""
        val auto = if (c.vadEnabled && (c.vadSmartFreq || c.vadSmartScene)) " · 智能" else ""
        return "${c.format.name} · ${c.sampleRate / 1000} kHz · $split$smart · " +
                if (c.vadEnabled) "VAD 开$auto" else "全量录制"
    }

    // ------------------------------------------------------------------
    // 最近录音：固定 3 行，点击整行/播放按钮就地播放（与文件列表页同款交互）
    // ------------------------------------------------------------------

    /**
     * 预建 3 行：直接 inflate 文件列表同款行布局 [R.layout.file_list_item]，
     * 交给共享控制器 [RecentFileRow] 绑定样式 / 云朵 / 长按菜单 / 就地播放。固定 3 行，
     * 刷新时只重绑不重建，卡片高度恒定不破坏「一屏」。
     */
    private fun setupRecentRows() {
        recentFileRow = RecentFileRow(
            activity = this,
            onChanged = { loadRecent() }
        )
        repeat(3) {
            val row = recentFileRow.createRow(llRecentRows)
            row.visibility = View.GONE
            recentRowViews += row
            llRecentRows.addView(row)
        }
    }

    /** 只在 onResume 与「停止录音」后各跑一次；绝不轮询、不挂 150ms 状态流 */
    private fun loadRecent() {
        lifecycleScope.launch(Dispatchers.IO) {
            val items = runCatching { RecentRecordings.load(this@MainActivity, 3) }
                .getOrDefault(emptyList())
            withContext(Dispatchers.Main) { renderRecent(items) }
        }
    }

    private fun renderRecent(items: List<RecordingItem>) {
        recentItems = items
        recentRowViews.forEachIndexed { idx, row ->
            val item = items.getOrNull(idx)
            if (item == null) {
                row.visibility = View.GONE
            } else {
                row.visibility = View.VISIBLE
                recentFileRow.bind(row, item)
            }
        }
        tvRecentEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        // 正在播放的文件若已被删除 / 改名，立刻停止播放并复位行 UI
        recentFileRow.onItemsChanged(items)
    }

    // ------------------------------------------------------------------
    // 主界面档位下拉：检测频率 / 场景（与设置页共用 Prefs，双向同步）
    // ------------------------------------------------------------------

    private fun setupSpinners() {
        spinnersGuard = true
        spinnerFreq.adapter =
            ArrayAdapter(this, R.layout.spinner_item_compact, freqLabels).apply {
                setDropDownViewResource(R.layout.spinner_dropdown_item_compact)
            }
        spinnerScene.adapter =
            ArrayAdapter(this, R.layout.spinner_item_compact, sceneLabels).apply {
                setDropDownViewResource(R.layout.spinner_dropdown_item_compact)
            }

        val listener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) = onVadSpinnerChanged()

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        spinnerFreq.onItemSelectedListener = listener
        spinnerScene.onItemSelectedListener = listener

        // 用持久化配置回填初始选中项；回填触发的回调由 spinnersGuard 挡住
        val cfg = Prefs.loadConfig(this) ?: RecordingConfig()
        vadOn = cfg.vadEnabled
        syncSpinnersFromConfig(cfg)
        updateVadSpinnersEnabled()
    }

    /** 由配置反推两个下拉的位置并回填，不写盘、不下发 */
    private fun syncSpinnersFromConfig(cfg: RecordingConfig) {
        spinnersGuard = true
        spinnerFreq.setSelection(
            if (cfg.vadSmartFreq) 0 else cfg.vadDecimation.coerceIn(
                RecordingConfig.VAD_DECIMATION_MIN, RecordingConfig.VAD_DECIMATION_MAX
            )
        )
        val scenePos = if (cfg.vadSmartScene) {
            0
        } else {
            val id = VadPreset.matchId(
                cfg.vadThreshold, cfg.vadMinSpeechMs, cfg.vadHangoverMs, cfg.vadPreRollMs
            )
            val idx = VadPreset.PRESETS.indexOfFirst { it.id == id }
            if (idx >= 0) idx + 1 else sceneLabels.lastIndex  // 反查不到 = 自定义
        }
        spinnerScene.setSelection(scenePos)
        // onItemSelected 是 post 到主线程队列的，延后解除守卫以覆盖本次回填
        spinnerScene.post { spinnersGuard = false }
    }

    /** 下拉变化：构造新配置写 Prefs；录音中即时下发（频率即时、场景排队到安全点） */
    private fun onVadSpinnerChanged() {
        if (spinnersGuard) return
        // Spinner 初始化 / 数据集变化期间可能返回 INVALID_POSITION(-1)，
        // 直接跳过，避免把 -1 当成档位写进配置。
        if (spinnerFreq.selectedItemPosition !in freqLabels.indices ||
            spinnerScene.selectedItemPosition !in sceneLabels.indices
        ) return
        val cur = Prefs.loadConfig(this) ?: RecordingConfig()
        val next = configFromSpinners(cur)
        if (next == cur) return   // 幂等：重复选中同档 / 回填不写盘不下发
        commitVadConfig(next)
    }

    /** 提交新配置：写盘 + 刷新摘要 + 录音中即时下发。下拉改档共用 */
    private fun commitVadConfig(next: RecordingConfig) {
        Prefs.saveConfig(this, next)
        tvConfigSummary.text = buildSummary(next)
        // 手动档/待机时没有 150ms 运行时状态流，改档后立即刷新状态条，保证所见即所选
        spinnerScene.post { renderVadStatus(RecordingState.state.value) }
        if (RecordingState.state.value.recording) sendRuntimeVadMode(next)
    }

    /** 依据两个下拉的当前位置，在 base 之上生成新配置 */
    private fun configFromSpinners(base: RecordingConfig): RecordingConfig {
        val freqPos = spinnerFreq.selectedItemPosition
        val scenePos = spinnerScene.selectedItemPosition
        var c = base.copy(
            vadSmartFreq = freqPos == 0,
            // 智能档保留上次固定档作语义备份（与设置页 saveConfig 一致）
            vadDecimation = if (freqPos == 0) base.vadDecimation
            else freqPos.coerceIn(
                RecordingConfig.VAD_DECIMATION_MIN, RecordingConfig.VAD_DECIMATION_MAX
            )
        )
        c = when {
            scenePos == 0 -> c.copy(vadSmartScene = true)
            scenePos in 1..VadPreset.PRESETS.size -> {
                val p = VadPreset.PRESETS[scenePos - 1]
                c.copy(
                    vadSmartScene = false,
                    vadThreshold = p.threshold,
                    vadMinSpeechMs = p.minSpeechMs,
                    vadHangoverMs = p.hangoverMs,
                    vadPreRollMs = p.preRollMs
                )
            }
            else -> c.copy(vadSmartScene = false)  // 自定义：保留用户手调的四个参数
        }
        return c
    }

    /** 录音进行中把新档位下发给服务：即时生效且不切断语音 */
    private fun sendRuntimeVadMode(cfg: RecordingConfig) {
        val i = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_SET_VAD_MODE
            putExtra(RecordingService.EXTRA_SMART_FREQ_NEW, cfg.vadSmartFreq)
            putExtra(RecordingService.EXTRA_FIXED_DECIMATION, cfg.vadDecimation)
            putExtra(RecordingService.EXTRA_SMART_SCENE_NEW, cfg.vadSmartScene)
            putExtra(RecordingService.EXTRA_VAD_THRESHOLD, cfg.vadThreshold)
            putExtra(RecordingService.EXTRA_VAD_MIN_SPEECH, cfg.vadMinSpeechMs)
            putExtra(RecordingService.EXTRA_VAD_HANGOVER, cfg.vadHangoverMs)
            putExtra(RecordingService.EXTRA_VAD_PREROLL, cfg.vadPreRollMs)
        }
        startService(i)
        Toast.makeText(this, "已即时生效（场景在静音处切换，不切断语音）", Toast.LENGTH_SHORT)
            .show()
    }

    /** VAD 关闭时两个档位无意义，置灰避免误操作；开启时恢复 */
    private fun updateVadSpinnersEnabled() {
        spinnerFreq.isEnabled = vadOn
        spinnerScene.isEnabled = vadOn
        spinnerFreq.alpha = if (vadOn) 1f else 0.45f
        spinnerScene.alpha = if (vadOn) 1f else 0.45f
    }

    // ------------------------------------------------------------------
    // 操作
    // ------------------------------------------------------------------

    private fun startRecording() {
        if (!hasPermissions()) {
            permissionLauncher.launch(requiredPermissions())
            return
        }
        maybeSuggestBatteryOptimization()
        val cfg = Prefs.loadConfig(this) ?: RecordingConfig()
        Prefs.saveConfig(this, cfg)
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_START
            putExtra(RecordingConfig.EXTRA_CONFIG, cfg)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun stopRecording() {
        val intent = Intent(this, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        }
        startService(intent)
    }

    // ------------------------------------------------------------------
    // 权限与状态
    // ------------------------------------------------------------------

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        return list.toTypedArray()
    }

    private fun hasPermissions() = requiredPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun ensurePermissions() {
        if (!hasPermissions()) permissionLauncher.launch(requiredPermissions())
    }

    /**
     * v1.15：下次打开 App 时告知「上次录音为何停了」。
     *
     * 事件来源（均落盘于 StopEventStore）：异常停止即时落盘、被划掉、覆盖安装等；
     * 进程被强杀来不及落盘的，用「录音意图仍在但心跳早已超时」兜底判定为进程被结束。
     * 弹窗分两句独立说清两件事（v1.15.1）：
     *  - 上次录音的数据**最后保存到几点**（[Prefs.lastSavedWall]，已保存分段不丢）；
     *  - 此刻**是否已开始录音 / 未在录音**（例如被抢占后已自动续录）。
     * 旧版「当前未恢复录音」把两者混成一句，用户分不清是上次文件丢了还是没点开始。
     * 用户点「知道了」后清除事件，避免反复打扰。
     */
    private fun checkStopEvent() {
        var event = StopEventStore.peek(this)
        // 强杀兜底：意图标记还在、但心跳已明显超时（远超宽限期）且当前没在录音，
        // 说明上次进程被结束且没有自动恢复。仅在没有更新/划掉等更明确原因时补记。
        if (event == null && Prefs.wasRecording(this) && !Prefs.isAlive(this) &&
            !RecordingState.state.value.recording
        ) {
            val age = Prefs.heartbeatAgeMs(this)
            if (age > Prefs.STALE_AFTER_MS) {
                StopEventStore.note(
                    this, StopEventStore.Reason.PROCESS_KILLED,
                    "进程被系统结束或强制停止，录音未在后台恢复"
                )
                event = StopEventStore.peek(this)
            }
        }
        event ?: return

        // v1.15.1：把「上次录音的数据有没有保存、保存到几点」与「当前是否在录音」
        // 拆成两句独立陈述。旧版一句「当前未恢复录音」把两件事混在一起，用户无法
        // 判断是上次的文件丢了，还是此刻还没点开始录音。
        val savedWall = Prefs.lastSavedWall(this)
        val savedText = if (savedWall > 0L) {
            "上次录音最后保存至：${StopEventStore.formatTime(savedWall)}\n（已保存的分段不会丢失）"
        } else {
            "上次录音未产生已保存的分段（未录到人声，或刚启动便中断）"
        }
        // 只以界面同一数据源（StateFlow）为准，保证弹窗文案与录音按钮永远一致。
        // 不能再掺入 Prefs.isAlive()：覆盖安装 / 强杀后残留的陈旧心跳会让 isAlive
        // 误报「已开始录音」，而按钮实际显示「开始录音」（v1.15.2 用户反馈的矛盾）。
        val recordingNow = RecordingState.state.value.recording
        val currentText = if (recordingNow) {
            "当前状态：已开始录音，正在继续。"
        } else {
            "当前状态：未在录音。如需继续，请点「开始录音」。"
        }
        val detail = if (event.detail.isNotBlank()) "\n详情：${event.detail}" else ""
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("上次录音中断提醒")
                .setMessage(
                    "停止时间：${StopEventStore.formatTime(event.atMs)}\n" +
                        "原因：${event.reason.label}$detail\n\n" +
                        "$savedText\n\n$currentText"
                )
                .setPositiveButton("知道了") { _, _ -> StopEventStore.clear(this) }
                .setCancelable(false)
                .show()
        }
    }

    /**
     * 右上角唯一菜单键：展开「设置 / 帮助 / 赞赏」。
     * 用自定义 PopupWindow（与文件列表长按菜单同一套样式），保证深浅主题下都清晰。
     */
    private fun showMainMenu(anchor: View) {
        val view = LayoutInflater.from(this).inflate(R.layout.popup_main_menu, null)
        val iconColor = ContextCompat.getColor(this, R.color.text_primary)
        listOf(R.id.ivMenuSettings, R.id.ivMenuHelp, R.id.ivMenuDonate).forEach { id ->
            view.findViewById<ImageView>(id)?.drawable?.mutate()?.setTint(iconColor)
        }
        val popup = PopupWindow(
            view,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        )
        popup.elevation = 14f
        popup.isOutsideTouchable = true
        popup.animationStyle = R.style.PopupMenuAnim
        view.findViewById<View>(R.id.miSettings).setOnClickListener {
            popup.dismiss()
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        view.findViewById<View>(R.id.miHelp).setOnClickListener {
            popup.dismiss()
            startActivity(Intent(this, HelpActivity::class.java))
        }
        view.findViewById<View>(R.id.miDonate).setOnClickListener {
            popup.dismiss()
            startActivity(Intent(this, DonateActivity::class.java))
        }
        // 锚点在顶栏右侧：弹窗右对齐到按钮右缘、显示在按钮下方
        popup.showAsDropDown(anchor, 0, 6)
    }

    /**
     * 保活引导：原生 Doze 与国产 ROM 的后台管控会在息屏一段时间后冻结甚至杀死
     * 前台服务，「忽略电池优化」是用户侧最有效、且不需要任何敏感权限的设置。
     * 只提示一次，并跳系统设置**列表页**（而非 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
     * 直接弹窗），避免应用市场政策与各厂商 ROM 的兼容问题。
     */
    private fun maybeSuggestBatteryOptimization() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (Prefs.batteryHintShown(this)) return
        val pm = getSystemService(PowerManager::class.java) ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        Prefs.setBatteryHintShown(this)
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("建议允许后台运行")
                .setMessage(
                    "长时间录音可能被系统的电池优化在后台结束。建议把本应用设为" +
                        "「不受电池优化限制」，可显著降低录音意外中断的概率。"
                )
                .setPositiveButton("去设置") { _, _ ->
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        )
                    }
                }
                .setNegativeButton("暂不", null)
                .show()
        }
    }

    private fun observeState() {
        // 界面不可见（息屏 / 切后台 / 被其它页面盖住）时自动暂停收集，
        // 回到 STARTED 再恢复并立即拿到最新状态。避免 7×24 录音期间
        // 后台仍每 150ms 全量刷新一遍根本看不见的界面。
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RecordingState.state.collect { render(it) }
            }
        }
    }

    /**
     * 卡片底部的「丢弃静音 / 节省」单行文案，总计卡与本段卡共用同一套算法，
     * 只是传入的墙钟 / 保存时长范围不同。关闭人声检测时不做差值统计。
     */
    private fun savedLine(vadOn: Boolean, wallMs: Long, writtenMs: Long): String {
        if (!vadOn) return "全量录制 · 保留全部声音"
        val saved = (wallMs - writtenMs).coerceAtLeast(0)
        val percent = if (wallMs > 0) saved * 100 / wallMs else 0
        return "丢弃静音 ${FormatUtil.duration(saved)} · 节省 $percent%"
    }

    private fun render(s: RecordingState.Snapshot) {
        // 停止录音的下降沿：服务收尾 / 重命名是异步的，稍等后刷新一次「最近录音」。
        // 只在「刚停下来」触发一次，不随 150ms 状态流反复扫描目录。
        if (wasRecording && !s.recording) {
            lifecycleScope.launch {
                delay(1200)
                loadRecent()
            }
        }
        wasRecording = s.recording

        // ---- 状态 ----
        tvStatus.text = if (s.recording) "录音中" else "待机"
        tvStatus.setTextColor(
            ContextCompat.getColor(
                this, if (s.recording) R.color.recording_red else R.color.text_primary
            )
        )
        viewIndicator.setBackgroundResource(
            if (s.recording) R.drawable.bg_indicator_active else R.drawable.bg_indicator_idle
        )
        tvMessage.text = when {
            s.recording -> s.message
            s.recoveredFiles > 0 -> "已恢复 ${s.recoveredFiles} 个上次未保存完的录音（数据未丢失）"
            else -> "点击下方按钮开始录音"
        }

        // ---- 场景 / 检测频率状态条：所有情况都显示当前生效值，纯展示不可点击 ----
        renderVadStatus(s)

        // ---- 实时分贝 ----
        if (s.recording) {
            val db = s.currentDb.toInt().coerceIn(-60, 0)
            tvDb.text = if (s.currentDb <= -59.5f) "-60" else db.toString()
            pbLevel.progress = (s.currentDb + 60).toInt().coerceIn(0, 60)
            val color = when {
                db >= -10 -> R.color.level_high
                db >= -25 -> R.color.level_mid
                else -> R.color.level_low
            }
            pbLevel.progressTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, color))
            tvDbHint.text = when {
                db >= -10 -> "音量偏大"
                db >= -25 -> "正常"
                db >= -45 -> "轻声"
                else -> "静音"
            }
        } else {
            tvDb.text = "—"
            pbLevel.progress = 0
            tvDbHint.text = "待机"
        }

        // ---- 左「总计」/ 右「本段」：两张卡片各自都给「录制 / 保存」两个值 ----
        // 总计 = 从开始录制算起（含前面已分割保存的全部分段）；
        // 本段 = 仅当前分段，从最后一个文件算起，前面已保存的分段不计入。
        tvWallTime.text = FormatUtil.duration(s.wallDurationMs)
        tvWrittenTime.text = FormatUtil.duration(s.writtenDurationMs)
        tvWallCurrent.text = FormatUtil.duration(s.currentFileWallDurationMs)
        tvWrittenCurrent.text = FormatUtil.duration(s.currentFileWrittenDurationMs)

        // 两行副标题：录音中把「从 xx 算起」换成具体起始时刻（与文件名同格式），
        // 待机（起始墙钟为 0）时保留原文案，避免显示 1970 或空白。
        val sinceFmt = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US)
        tvTotalSince.text = if (s.totalStartWall > 0L) {
            "从${sinceFmt.format(Date(s.totalStartWall))}开始录制"
        } else "从开始录制算起"
        tvSegmentSince.text = if (s.segmentStartWall > 0L) {
            "从${sinceFmt.format(Date(s.segmentStartWall))}开始录制"
        } else "从最后一个文件算起"
        tvSaved.text = savedLine(vadOn, s.wallDurationMs, s.writtenDurationMs)
        tvSavedCurrent.text = savedLine(
            vadOn, s.currentFileWallDurationMs, s.currentFileWrittenDurationMs
        )

        // ---- 主按钮 ----
        if (s.recording) {
            recordInner.setBackgroundResource(R.drawable.bg_record_stop)
            ivRecordIcon.setImageResource(R.drawable.ic_stop)
            tvRecordLabel.text = "停止录音"
        } else {
            recordInner.setBackgroundResource(R.drawable.bg_record_start)
            ivRecordIcon.setImageResource(R.drawable.ic_mic)
            tvRecordLabel.text = "开始录音"
        }
        // 原按钮下方一整行长提示精简为 4 字副标签，内嵌进按钮内：
        // 无论待机 / 录音都显示当前录制模式，信息更持久、界面更干净。
        tvRecordSub.text = if (vadOn) "只录人声" else "全量录制" 

        // ---- 文件信息：已拆入「总计 / 本段」两张时长卡 ----
        // 保存目录与 IMA 上传状态不再在主界面展示（设置页仍可配置与查看）。
        // 累计分段数 → 总计卡；当前文件名 + 大小 → 本段卡，语义各自对应。
        val noActiveFile = s.currentFileName == "—"
        tvTotalCount.text = "共 ${s.fileCount} 段"
        tvSegmentFile.text = when {
            noActiveFile && s.lastFileName.isNotEmpty() -> "上一段：${s.lastFileName}"
            noActiveFile -> "尚未生成文件"
            else -> "${s.currentFileName} · ${FormatUtil.size(s.currentFileBytes)}"
        }

        // ---- v1.16.3：累计麦克风挂起（漏录）时长：本次会话挂起过时显眼提示 ----
        // 与「总计 / 本段」两卡都显示同一个会话累计值（挂起不分段归属），
        // 保持两卡行数一致、高度相等。挂起中为红色，恢复后转普通次要色但仍可见。
        val lostText = "⚠ 已挂起 ${FormatUtil.duration(s.suspendedDurationMs)} 未录"
        val showLost = s.recording && s.suspendedDurationMs > 0L
        tvMuteLost.text = lostText
        tvMuteLostCurrent.text = lostText
        tvMuteLost.visibility = if (showLost) View.VISIBLE else View.GONE
        tvMuteLostCurrent.visibility = if (showLost) View.VISIBLE else View.GONE
        val lostColor = ContextCompat.getColor(
            this, if (s.longMuteActive) R.color.recording_red else R.color.text_secondary
        )
        tvMuteLost.setTextColor(lostColor)
        tvMuteLostCurrent.setTextColor(lostColor)
    }
}
