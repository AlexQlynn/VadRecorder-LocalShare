package com.vadrecorder.app

import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.TimePicker
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.lifecycle.lifecycleScope
import com.vadrecorder.app.ima.ImaApi
import com.vadrecorder.app.ima.ImaConfig
import com.vadrecorder.app.ima.ImaPicker
import com.vadrecorder.app.ima.ImaUploader
import com.vadrecorder.app.storage.ExternalStore
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 高级设置页：主界面只留核心信息，所有参数集中在这里。
 * 任一改动即时写入 Prefs，下次「开始录音」时用新配置；外观切换立即生效。
 * IMA 上传是独立配置块，改动即时生效，无需重启录音。
 */
class SettingsActivity : AppCompatActivity() {

    private lateinit var btnBack: ImageButton
    private lateinit var rgTheme: RadioGroup
    private lateinit var spinnerFormat: Spinner
    private lateinit var spinnerSampleRate: Spinner
    private lateinit var spinnerBitRate: Spinner
    private lateinit var switchSplitDuration: SwitchCompat
    private lateinit var etSplitMinutes: EditText
    private lateinit var switchSplitSize: SwitchCompat
    private lateinit var etSplitSizeMB: EditText
    private lateinit var switchSmartSplit: SwitchCompat
    private lateinit var seekSplitWindow: SeekBar
    private lateinit var tvSplitWindow: TextView
    private lateinit var switchVad: SwitchCompat
    private lateinit var spinnerVadFreq: Spinner
    private lateinit var seekThreshold: SeekBar

    /** 场景 chip 当前是否选中「智能」：由 chip 点击 / 滑块微调 / 配置回填共同维护 */
    private var smartSceneSelected = true
    /** 用户最近一次选择的固定降频档，选中「智能」时保留，供保存与语义回退使用 */
    private var lastFixedDecimation = RecordingConfig.VAD_DECIMATION_DEFAULT
    private lateinit var seekMinSpeech: SeekBar
    private lateinit var seekHangover: SeekBar
    private lateinit var seekPreroll: SeekBar
    private lateinit var tvThreshold: TextView
    private lateinit var tvMinSpeech: TextView
    private lateinit var tvHangover: TextView
    private lateinit var tvPreroll: TextView
    private lateinit var chipVadPreset: ChipGroup
    private lateinit var switchAwake: SwitchCompat
    private lateinit var btnDone: MaterialButton

    // ---- 后台与隐藏 ----
    private lateinit var switchHideRecents: SwitchCompat
    private lateinit var btnHideNow: MaterialButton
    private lateinit var btnBatterySettings: MaterialButton

    // ---- 保存位置 / 数据安全 ----
    private lateinit var tvSaveDir: TextView
    private lateinit var btnPickSaveDir: MaterialButton
    private lateinit var btnResetSaveDir: MaterialButton
    private lateinit var btnAddShortcut: MaterialButton
    private lateinit var etCheckpointMinutes: EditText

    // ---- 输出方式 ----
    private lateinit var rgOutputMode: RadioGroup

    // ---- IMA 自动上传 ----
    private lateinit var switchImaEnabled: SwitchCompat
    private lateinit var etImaClientId: EditText
    private lateinit var etImaApiKey: EditText
    private lateinit var btnPickKb: MaterialButton
    private lateinit var btnTestIma: MaterialButton
    private lateinit var tvImaKb: TextView
    private lateinit var etImaKbId: EditText
    private lateinit var btnPickFolder: MaterialButton
    private lateinit var tvImaFolder: TextView
    private lateinit var etImaFolderId: EditText
    private lateinit var switchImaWifiOnly: SwitchCompat
    private lateinit var switchImaChargingOnly: SwitchCompat
    private lateinit var switchImaSkipOversize: SwitchCompat
    private lateinit var switchImaDelete: SwitchCompat
    private lateinit var btnSyncNow: MaterialButton
    private lateinit var tvImaStatus: TextView
    private lateinit var switchImaKeepDateFolder: SwitchCompat
    private lateinit var switchImaStrictDateFolder: SwitchCompat

    private var kbDisplayName = ""
    private var folderDisplayName = "根目录"

    // ---- 定时开关录音 ----
    private lateinit var rowExactAlarm: LinearLayout
    private lateinit var btnExactAlarm: MaterialButton
    private lateinit var tvScheduleConflict: TextView
    private lateinit var containerRules: LinearLayout
    private lateinit var tvNoRules: TextView
    private lateinit var btnAddRule: MaterialButton
    private lateinit var tvNextSchedule: TextView

    // ---- 时间播报 ----
    private lateinit var switchAnnounce: SwitchCompat
    private lateinit var etAnnounceSilence: EditText
    /** 回填 UI 时抑制播报配置的写回，避免半初始化值覆盖存档 */
    private var announceUiGuard = false
    private val dateFmt = SimpleDateFormat("yyyyMMdd", Locale.US)
    private val dateDisplayFmt = SimpleDateFormat("yyyy/MM/dd", Locale.US)

    /**
     * 程序化回填配置期间抑制 saveConfig：applyConfigToUi 的 setSelection/setText
     * 会触发各监听器，若不拦住，会用「半回填」的旧 UI 值把主界面刚改的档位覆盖回去。
     */
    private var suppressSave = false

    /** 系统文件夹选择器：拿到 tree Uri 后申请可持久化读写权限 */
    private val pickTreeLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: return@registerForActivityResult
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                contentResolver.takePersistableUriPermission(uri, flags)
                Prefs.saveOutputTreeUri(this, uri.toString())
                tvSaveDir.text = ExternalStore.description(this)
                toast("保存位置已更新，之后完成的分段会复制过去")
            }.onFailure {
                toast("无法获取该目录的持久权限：${it.message}")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        bindViews()
        setupHintToggles()
        setupAdapters()
        applyConfigToUi(Prefs.loadConfig(this) ?: RecordingConfig())
        applyImaToUi(Prefs.loadImaConfig(this))
        applyOutputModeUi()
        setupListeners()
        setupImaListeners()
        setupOutputModeListener()
        updateDependentUi()
        updateSplitUi()
        updateVadUi()
        setupVadPresets()
        setupButtons()
        setupScheduleUi()
        setupAnnounceUi()
        updateSaveDirUi()
        updateImaStatus()
    }

    override fun onResume() {
        super.onResume()
        updateSaveDirUi()
        // 从系统「闹钟和提醒」设置页返回时，权限状态可能已改变，即时刷新提示行
        refreshExactAlarmRow()
        // 主界面两个下拉只会改 VAD 档位相关字段，回设置页时精准回填这一块即可，
        // 不动主题/格式/输入框，避免 rgTheme.check 触发 setDefaultNightMode 重建。
        reapplyVadFromPrefs()
    }

    /** 只回填 VAD 档位区块（主界面下拉会改的部分），其余控件保持现状 */
    private fun reapplyVadFromPrefs() {
        val c = Prefs.loadConfig(this) ?: RecordingConfig()
        // setSelection / setProgress 会触发监听器，抑制其 saveConfig，避免回写覆盖。
        // onItemSelected 是 post 的，守卫同样用 post 延后解除以覆盖异步回调。
        suppressSave = true
        switchVad.isChecked = c.vadEnabled
        smartSceneSelected = c.vadSmartScene
        lastFixedDecimation = c.vadDecimation.coerceIn(
            RecordingConfig.VAD_DECIMATION_MIN, RecordingConfig.VAD_DECIMATION_MAX
        )
        spinnerVadFreq.setSelection(if (c.vadSmartFreq) 0 else lastFixedDecimation)
        seekThreshold.progress = RecordingConfig.progressFromThreshold(c.vadThreshold)
        seekMinSpeech.progress = c.vadMinSpeechMs.coerceIn(0, 1000)
        seekHangover.progress = c.vadHangoverMs.coerceIn(0, 1500)
        seekPreroll.progress = c.vadPreRollMs.coerceIn(0, 500)
        refreshVadLabels()
        setupVadPresets()
        updateVadUi()
        updateSmartSplitUi()
        spinnerVadFreq.post { suppressSave = false }
    }

    override fun onPause() {
        super.onPause()
        saveConfig()
        saveImaConfig()
        saveOutputMode()
    }

    // ------------------------------------------------------------------
    // 说明文字：默认隐藏，点区块标题右侧的 ⓘ 展开 / 收起
    // ------------------------------------------------------------------

    /**
     * 布局约定：根容器 [R.id.settingsRoot] 的直接子节点按
     * 「标题行(含 tag=hintToggle 的 ⓘ) → 卡片(内含 tag=hint 的说明)」成对出现；
     * 底部的全局提示行把 ⓘ 与说明放在同一个容器里，单独处理。
     * 用 tag 而非逐个 id，以后新增说明只要在 XML 里打上 tag 就自动生效。
     */
    private fun setupHintToggles() {
        val root = findViewById<ViewGroup>(R.id.settingsRoot)
        var pendingToggle: View? = null
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            val toggles = mutableListOf<View>()
            val hints = mutableListOf<View>()
            collectTagged(child, "hintToggle", toggles)
            collectTagged(child, "hint", hints)
            val ownToggle = toggles.firstOrNull()
            when {
                // 底部全局提示：ⓘ 与说明同处一个容器
                ownToggle != null && hints.isNotEmpty() -> bindHintToggle(ownToggle, hints)
                // 区块标题行：先记下 ⓘ，等紧随其后的卡片
                ownToggle != null -> pendingToggle = ownToggle
                // 卡片：把上一个 ⓘ 绑定到本卡片内全部说明
                hints.isNotEmpty() && pendingToggle != null -> {
                    bindHintToggle(pendingToggle, hints)
                    pendingToggle = null
                }
            }
        }
    }

    private fun collectTagged(v: View, tag: String, out: MutableList<View>) {
        if (v.tag == tag) out += v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) collectTagged(v.getChildAt(i), tag, out)
        }
    }

    private fun bindHintToggle(toggle: View, hints: List<View>) {
        // 布局里已设 gone，这里再兜一次，保证「默认不显示」
        hints.forEach { it.visibility = View.GONE }
        toggle.alpha = 0.65f
        toggle.setOnClickListener {
            val show = hints[0].visibility != View.VISIBLE
            hints.forEach { it.visibility = if (show) View.VISIBLE else View.GONE }
            toggle.alpha = if (show) 1f else 0.65f
            toggle.contentDescription = if (show) "收起说明" else "查看说明"
        }
    }

    // ------------------------------------------------------------------
    // 初始化
    // ------------------------------------------------------------------

    private fun bindViews() {
        btnBack = findViewById(R.id.btnBack)
        rgTheme = findViewById(R.id.rgTheme)
        spinnerFormat = findViewById(R.id.spinnerFormat)
        spinnerSampleRate = findViewById(R.id.spinnerSampleRate)
        spinnerBitRate = findViewById(R.id.spinnerBitRate)
        switchSplitDuration = findViewById(R.id.switchSplitDuration)
        etSplitMinutes = findViewById(R.id.etSplitMinutes)
        switchSplitSize = findViewById(R.id.switchSplitSize)
        etSplitSizeMB = findViewById(R.id.etSplitSizeMB)
        switchSmartSplit = findViewById(R.id.switchSmartSplit)
        seekSplitWindow = findViewById(R.id.seekSplitWindow)
        tvSplitWindow = findViewById(R.id.tvSplitWindow)
        switchVad = findViewById(R.id.switchVad)
        spinnerVadFreq = findViewById(R.id.spinnerVadFreq)
        seekThreshold = findViewById(R.id.seekThreshold)
        seekMinSpeech = findViewById(R.id.seekMinSpeech)
        seekHangover = findViewById(R.id.seekHangover)
        seekPreroll = findViewById(R.id.seekPreroll)
        tvThreshold = findViewById(R.id.tvThreshold)
        tvMinSpeech = findViewById(R.id.tvMinSpeech)
        tvHangover = findViewById(R.id.tvHangover)
        tvPreroll = findViewById(R.id.tvPreroll)
        chipVadPreset = findViewById(R.id.chipVadPreset)
        switchAwake = findViewById(R.id.switchAwake)
        btnDone = findViewById(R.id.btnDone)

        switchHideRecents = findViewById(R.id.switchHideRecents)
        btnHideNow = findViewById(R.id.btnHideNow)
        btnBatterySettings = findViewById(R.id.btnBatterySettings)

        tvSaveDir = findViewById(R.id.tvSaveDir)
        btnPickSaveDir = findViewById(R.id.btnPickSaveDir)
        btnResetSaveDir = findViewById(R.id.btnResetSaveDir)
        btnAddShortcut = findViewById(R.id.btnAddShortcut)
        etCheckpointMinutes = findViewById(R.id.etCheckpointMinutes)

        rgOutputMode = findViewById(R.id.rgOutputMode)

        switchImaEnabled = findViewById(R.id.switchImaEnabled)
        etImaClientId = findViewById(R.id.etImaClientId)
        etImaApiKey = findViewById(R.id.etImaApiKey)
        btnPickKb = findViewById(R.id.btnPickKb)
        btnTestIma = findViewById(R.id.btnTestIma)
        tvImaKb = findViewById(R.id.tvImaKb)
        etImaKbId = findViewById(R.id.etImaKbId)
        btnPickFolder = findViewById(R.id.btnPickFolder)
        tvImaFolder = findViewById(R.id.tvImaFolder)
        etImaFolderId = findViewById(R.id.etImaFolderId)
        switchImaWifiOnly = findViewById(R.id.switchImaWifiOnly)
        switchImaChargingOnly = findViewById(R.id.switchImaChargingOnly)
        switchImaSkipOversize = findViewById(R.id.switchImaSkipOversize)
        switchImaDelete = findViewById(R.id.switchImaDelete)
        btnSyncNow = findViewById(R.id.btnSyncNow)
        tvImaStatus = findViewById(R.id.tvImaStatus)
        switchImaKeepDateFolder = findViewById(R.id.switchImaKeepDateFolder)
        switchImaStrictDateFolder = findViewById(R.id.switchImaStrictDateFolder)

        rowExactAlarm = findViewById(R.id.rowExactAlarm)
        btnExactAlarm = findViewById(R.id.btnExactAlarm)
        tvScheduleConflict = findViewById(R.id.tvScheduleConflict)
        containerRules = findViewById(R.id.containerRules)
        tvNoRules = findViewById(R.id.tvNoRules)
        btnAddRule = findViewById(R.id.btnAddRule)
        tvNextSchedule = findViewById(R.id.tvNextSchedule)

        switchAnnounce = findViewById(R.id.switchAnnounce)
        etAnnounceSilence = findViewById(R.id.etAnnounceSilence)
    }

    private fun setupAdapters() {
        spinnerFormat.adapter = adapterOf(OutputFormat.values().map { it.label })
        spinnerSampleRate.adapter = adapterOf(RecordingConfig.SAMPLE_RATES.map { "$it Hz" })
        spinnerBitRate.adapter = adapterOf(RecordingConfig.BIT_RATES.map { "$it kbps" })
        spinnerVadFreq.adapter = adapterOf(
            listOf(
                "智能（静音自动省电，有人声即恢复）",
                "标准（最准，每 32 ms 推理）",
                "省电（约省一半推理）",
                "极限省电（约省 2/3 推理）"
            )
        )
    }

    /** 自定义 item 布局，保证深色模式下文字与下拉背景都清晰可读 */
    private fun adapterOf(items: List<String>) =
        ArrayAdapter(this, R.layout.spinner_item, items).apply {
            setDropDownViewResource(R.layout.spinner_dropdown_item)
        }

    private fun applyConfigToUi(c: RecordingConfig) {
        spinnerFormat.setSelection(c.format.ordinal)
        RecordingConfig.SAMPLE_RATES.indexOf(c.sampleRate)
            .takeIf { it >= 0 }?.let { spinnerSampleRate.setSelection(it) }
        RecordingConfig.BIT_RATES.indexOf(c.bitRateKbps)
            .takeIf { it >= 0 }?.let { spinnerBitRate.setSelection(it) }
        switchSplitDuration.isChecked = c.splitByDuration
        switchSplitSize.isChecked = c.splitBySize
        etSplitMinutes.setText(c.splitMinutes.coerceAtLeast(1).toString())
        etSplitSizeMB.setText(c.splitSizeMB.coerceAtLeast(1).toString())
        switchSmartSplit.isChecked = c.smartSplitEnabled
        seekSplitWindow.progress = c.splitSearchWindowSec.coerceIn(
            RecordingConfig.SPLIT_WINDOW_MIN_SEC,
            RecordingConfig.SPLIT_WINDOW_MAX_SEC
        )
        switchVad.isChecked = c.vadEnabled
        smartSceneSelected = c.vadSmartScene
        lastFixedDecimation = c.vadDecimation.coerceIn(
            RecordingConfig.VAD_DECIMATION_MIN,
            RecordingConfig.VAD_DECIMATION_MAX
        )
        // 下拉索引：0=智能；1/2/3=标准/省电/极限省电（恰好对应降频档 1/2/3）
        spinnerVadFreq.setSelection(if (c.vadSmartFreq) 0 else lastFixedDecimation)
        seekThreshold.progress = RecordingConfig.progressFromThreshold(c.vadThreshold)
        seekMinSpeech.progress = c.vadMinSpeechMs.coerceIn(0, 1000)
        seekHangover.progress = c.vadHangoverMs.coerceIn(0, 1500)
        seekPreroll.progress = c.vadPreRollMs.coerceIn(0, 500)
        switchAwake.isChecked = c.keepAwake
        etCheckpointMinutes.setText(
            c.checkpointMinutes.coerceIn(
                RecordingConfig.CHECKPOINT_MIN_MIN,
                RecordingConfig.CHECKPOINT_MAX_MIN
            ).toString()
        )

        rgTheme.check(
            when (Prefs.theme(this)) {
                Prefs.THEME_LIGHT -> R.id.rbThemeLight
                Prefs.THEME_DARK -> R.id.rbThemeDark
                else -> R.id.rbThemeSystem
            }
        )
    }

    private fun setupListeners() {
        // ---- 后台与隐藏 ----
        switchHideRecents.isChecked = Prefs.hideFromRecents(this)
        switchHideRecents.setOnCheckedChangeListener { _, checked ->
            Prefs.setHideFromRecents(this, checked)
            RecentsHelper.apply(this, checked)
            toast(
                if (checked) "已开启永久隐藏，卡片不再出现在最近任务" else "已关闭，卡片将重新显示"
            )
        }
        btnHideNow.setOnClickListener {
            Prefs.setBatteryHintShown(this)
            if (!Prefs.hideFromRecents(this)) Prefs.setHideFromRecents(this, true)
            RecentsHelper.apply(this, true)
            switchHideRecents.isChecked = true
            toast("已隐藏到后台，录音继续")
            // 推迟到焦点回到 Activity 之后，避免部分 ROM 上 moveTaskToBack 被丢弃
            val action = Runnable { runCatching { moveTaskToBack(true) } }
            val decor = window?.decorView
            if (decor != null) decor.post(action) else runCatching { action.run() }
        }
        btnBatterySettings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }

        spinnerFormat.onItemSelectedListener = onSelected { updateDependentUi(); saveConfig() }
        spinnerSampleRate.onItemSelectedListener = onSelected { saveConfig() }
        spinnerBitRate.onItemSelectedListener = onSelected { saveConfig() }
        spinnerVadFreq.onItemSelectedListener = onSelected {
            // 记住最近一次手动固定档，供切回「智能」时保留语义
            val pos = spinnerVadFreq.selectedItemPosition
            if (pos >= 1) lastFixedDecimation = pos.coerceIn(
                RecordingConfig.VAD_DECIMATION_MIN,
                RecordingConfig.VAD_DECIMATION_MAX
            )
            updateVadUi()
            saveConfig()
        }

        switchSplitDuration.setOnCheckedChangeListener { _, _ ->
            updateSplitUi(); saveConfig()
        }
        switchSplitSize.setOnCheckedChangeListener { _, _ ->
            updateSplitUi(); saveConfig()
        }
        switchSmartSplit.setOnCheckedChangeListener { _, _ ->
            updateSmartSplitUi(); saveConfig()
        }
        switchVad.setOnCheckedChangeListener { _, _ ->
            updateVadUi(); updateSmartSplitUi(); saveConfig()
        }
        switchAwake.setOnCheckedChangeListener { _, _ -> saveConfig() }

        listOf(etSplitMinutes, etSplitSizeMB, etCheckpointMinutes).forEach { et ->
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) = saveConfig()
            })
        }

        bindSeek(seekSplitWindow, tvSplitWindow) {
            "提前寻找静音点：${
                it.coerceIn(
                    RecordingConfig.SPLIT_WINDOW_MIN_SEC,
                    RecordingConfig.SPLIT_WINDOW_MAX_SEC
                )
            } 秒"
        }
        bindSeek(seekThreshold, tvThreshold) {
            "判定阈值：%.2f（越小越灵敏）".format(
                RecordingConfig.thresholdFromProgress(it)
            )
        }
        bindSeek(seekMinSpeech, tvMinSpeech) { "最短对话段：$it ms" }
        bindSeek(seekHangover, tvHangover) { "句间停顿 / 字尾保留：$it ms" }
        bindSeek(seekPreroll, tvPreroll) { "字头补录：$it ms" }

        rgTheme.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                R.id.rbThemeLight -> Prefs.THEME_LIGHT
                R.id.rbThemeDark -> Prefs.THEME_DARK
                else -> Prefs.THEME_SYSTEM
            }
            Prefs.saveTheme(this, mode)
            Prefs.applyThemeMode(mode)
        }
    }

    private fun onSelected(block: () -> Unit) =
        object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: AdapterView<*>?, view: View?, position: Int, id: Long
            ) = block()

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

    private fun bindSeek(seek: SeekBar, label: TextView, text: (Int) -> String) {
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, progress: Int, fromUser: Boolean) {
                label.text = text(progress)
                if (fromUser) {
                    saveConfig()
                    markVadCustom()
                }
            }

            override fun onStartTrackingTouch(s: SeekBar?) = Unit
            override fun onStopTrackingTouch(s: SeekBar?) = Unit
        })
        label.text = text(seek.progress)
    }

    // ------------------------------------------------------------------
    // 人声检测一键预设方案
    // ------------------------------------------------------------------

    /** 构建 VAD 预设 chips（含「智能」「自定义」），并按当前状态反选匹配的方案 */
    private fun setupVadPresets() {
        chipVadPreset.removeAllViews()
        // 「智能」档放在最前，作为默认方案
        val smart = Chip(this).apply {
            text = "智能（自动）"
            id = View.generateViewId()
            isCheckable = true
            isClickable = true
            tag = VadPreset.SMART
            setOnClickListener { applySmartScene() }
        }
        chipVadPreset.addView(smart)
        for (p in VadPreset.PRESETS) {
            val chip = Chip(this).apply {
                text = p.name
                id = View.generateViewId()
                isCheckable = true
                isClickable = true
                tag = p.id
                setOnClickListener { applyVadPreset(p) }
            }
            chipVadPreset.addView(chip)
        }
        val custom = Chip(this).apply {
            text = "自定义"
            id = View.generateViewId()
            isCheckable = true
            isClickable = true
            tag = VadPreset.CUSTOM
            setOnClickListener { applyCustomScene() }
        }
        chipVadPreset.addView(custom)
        // 用当前滑块值反查：智能档优先高亮「智能」，否则落到匹配预设/自定义
        if (smartSceneSelected) {
            selectVadPreset(VadPreset.SMART)
        } else {
            val t = RecordingConfig.thresholdFromProgress(seekThreshold.progress)
            selectVadPreset(
                VadPreset.matchId(t, seekMinSpeech.progress, seekHangover.progress, seekPreroll.progress)
            )
        }
        updateVadUi()
    }

    /** 点「智能」：开启智能场景，参数由系统接管，下方滑块自动置灰 */
    private fun applySmartScene() {
        smartSceneSelected = true
        if (!switchVad.isChecked) {
            switchVad.isChecked = true
            updateSmartSplitUi()
        }
        selectVadPreset(VadPreset.SMART)
        updateVadUi()
        saveConfig()
    }

    /** 点「自定义」：退出智能场景，恢复手动可调 */
    private fun applyCustomScene() {
        smartSceneSelected = false
        selectVadPreset(VadPreset.CUSTOM)
        updateVadUi()
        saveConfig()
    }

    /** 点选固定预设：填充四个滑块、刷新文案、高亮并保存；同时退出智能场景 */
    private fun applyVadPreset(p: VadPreset) {
        smartSceneSelected = false
        if (!switchVad.isChecked) {
            switchVad.isChecked = true
            updateSmartSplitUi()
        }
        seekThreshold.progress = RecordingConfig.progressFromThreshold(p.threshold)
        seekMinSpeech.progress = p.minSpeechMs.coerceIn(0, 1000)
        seekHangover.progress = p.hangoverMs.coerceIn(0, 1500)
        seekPreroll.progress = p.preRollMs.coerceIn(0, 500)
        refreshVadLabels()
        selectVadPreset(p.id)
        updateVadUi()
        saveConfig()
    }

    /** 按预设 id 选中对应 chip（找不到则保持现状） */
    private fun selectVadPreset(id: String) {
        for (i in 0 until chipVadPreset.childCount) {
            val c = chipVadPreset.getChildAt(i) as? Chip ?: continue
            if (c.tag == id) {
                chipVadPreset.check(c.id)
                return
            }
        }
    }

    /** 用户手动拖动任一滑块 → 退出智能场景并归为「自定义」 */
    private fun markVadCustom() {
        smartSceneSelected = false
        selectVadPreset(VadPreset.CUSTOM)
        updateVadUi()
    }

    /** 代码改了滑块 progress 不会触发监听器，手动同步文案 */
    private fun refreshVadLabels() {
        tvThreshold.text = "判定阈值：%.2f（越小越灵敏）".format(
            RecordingConfig.thresholdFromProgress(seekThreshold.progress)
        )
        tvMinSpeech.text = "最短对话段：${seekMinSpeech.progress} ms"
        tvHangover.text = "句间停顿 / 字尾保留：${seekHangover.progress} ms"
        tvPreroll.text = "字头补录：${seekPreroll.progress} ms"
    }

    /** 未启用的切割条件，其数值输入框置灰；两个都关 = 不切割 */
    private fun updateSplitUi() {
        etSplitMinutes.isEnabled = switchSplitDuration.isChecked
        etSplitSizeMB.isEnabled = switchSplitSize.isChecked
        updateSmartSplitUi()
    }

    /** 两个切割条件都关 / VAD 关闭时没有「无人声片段」可找，智能切割控件置灰 */
    private fun updateSmartSplitUi() {
        val usable = (switchSplitDuration.isChecked || switchSplitSize.isChecked) &&
                switchVad.isChecked
        switchSmartSplit.isEnabled = usable
        val sliderEnabled = usable && switchSmartSplit.isChecked
        seekSplitWindow.isEnabled = sliderEnabled
        tvSplitWindow.isEnabled = sliderEnabled
    }

    private fun updateDependentUi() {
        val format = OutputFormat.values()[spinnerFormat.selectedItemPosition]
        spinnerBitRate.isEnabled = format != OutputFormat.WAV
    }

    private fun updateVadUi() {
        val enabled = switchVad.isChecked
        // 频率下拉与 chips 始终可选：用户随时能一键回退到固定档 / 固定方案
        spinnerVadFreq.isEnabled = enabled
        // 智能场景接管参数时，四个滑块置灰（拖滑块会由 markVadCustom 自动退回手动）
        val manualParams = enabled && !smartSceneSelected
        seekThreshold.isEnabled = manualParams
        seekMinSpeech.isEnabled = manualParams
        seekHangover.isEnabled = manualParams
        seekPreroll.isEnabled = manualParams
        tvThreshold.isEnabled = manualParams
        tvMinSpeech.isEnabled = manualParams
        tvHangover.isEnabled = manualParams
        tvPreroll.isEnabled = manualParams
    }

    // ------------------------------------------------------------------
    // 输出方式（ima / share / off）
    // ------------------------------------------------------------------

    /** 从 Prefs 回填单选；suppressSave 防止回填时的 onCheckedChanged 误写回 */
    private fun applyOutputModeUi() {
        suppressSave = true
        rgOutputMode.check(
            when (Prefs.loadOutputMode(this)) {
                Prefs.OUTPUT_SHARE -> R.id.rbOutputShare
                Prefs.OUTPUT_OFF -> R.id.rbOutputOff
                else -> R.id.rbOutputIma
            }
        )
        rgOutputMode.post { suppressSave = false }
    }

    private fun setupOutputModeListener() {
        rgOutputMode.setOnCheckedChangeListener { _, checkedId ->
            if (suppressSave) return@setOnCheckedChangeListener
            val mode = when (checkedId) {
                R.id.rbOutputShare -> Prefs.OUTPUT_SHARE
                R.id.rbOutputOff -> Prefs.OUTPUT_OFF
                else -> Prefs.OUTPUT_IMA
            }
            val changed = mode != Prefs.loadOutputMode(this)
            Prefs.saveOutputMode(this, mode)
            // 离开 share 模式（或切进来）都清掉残留的待分享列表，避免新旧模式串数据
            if (changed) {
                ShareOutput.clear(this)
                ShareOutput.cancelNotification(this)
            }
        }
    }

    private fun currentOutputMode(): String = when (rgOutputMode.checkedRadioButtonId) {
        R.id.rbOutputShare -> Prefs.OUTPUT_SHARE
        R.id.rbOutputOff -> Prefs.OUTPUT_OFF
        else -> Prefs.OUTPUT_IMA
    }

    private fun saveOutputMode() {
        if (!suppressSave) Prefs.saveOutputMode(this, currentOutputMode())
    }

    // IMA 自动上传配置
    // ------------------------------------------------------------------

    private fun applyImaToUi(c: ImaConfig) {
        switchImaEnabled.isChecked = c.enabled
        etImaClientId.setText(c.clientId)
        etImaApiKey.setText(c.apiKey)
        etImaKbId.setText(c.knowledgeBaseId)
        etImaFolderId.setText(c.folderId)
        switchImaWifiOnly.isChecked = c.wifiOnly
        switchImaChargingOnly.isChecked = c.chargingOnly
        switchImaSkipOversize.isChecked = c.skipOversize
        switchImaDelete.isChecked = c.deleteAfterUpload
        switchImaKeepDateFolder.isChecked = c.keepDateFolder
        switchImaStrictDateFolder.isChecked = c.strictDateFolder
        kbDisplayName = c.knowledgeBaseName
        folderDisplayName = c.folderName
        tvImaKb.text = if (c.knowledgeBaseId.isBlank()) "知识库：未选择"
        else "知识库：${kbDisplayName.ifBlank { c.knowledgeBaseId }}"
        tvImaFolder.text = "目标文件夹：$folderDisplayName"
    }

    private fun currentImaConfig(): ImaConfig = ImaConfig(
        enabled = switchImaEnabled.isChecked,
        clientId = etImaClientId.text.toString().trim(),
        apiKey = etImaApiKey.text.toString().trim(),
        knowledgeBaseId = etImaKbId.text.toString().trim(),
        knowledgeBaseName = kbDisplayName,
        folderId = etImaFolderId.text.toString().trim(),
        folderName = folderDisplayName,
        wifiOnly = switchImaWifiOnly.isChecked,
        chargingOnly = switchImaChargingOnly.isChecked,
        skipOversize = switchImaSkipOversize.isChecked,
        deleteAfterUpload = switchImaDelete.isChecked,
        keepDateFolder = switchImaKeepDateFolder.isChecked,
        strictDateFolder = switchImaStrictDateFolder.isChecked
    )

    private fun saveImaConfig() {
        Prefs.saveImaConfig(this, currentImaConfig())
        // 目标知识库 / 文件夹可能变了，清掉日期文件夹 ID 缓存
        ImaApi.clearFolderCache()
    }

    private fun setupImaListeners() {
        listOf(
            etImaClientId, etImaApiKey, etImaKbId, etImaFolderId
        ).forEach { et ->
            et.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    saveImaConfig()
                    updateImaStatus()
                }
            })
        }
        listOf(
            switchImaEnabled, switchImaWifiOnly, switchImaChargingOnly,
            switchImaSkipOversize, switchImaDelete,
            switchImaKeepDateFolder, switchImaStrictDateFolder
        ).forEach { sw ->
            sw.setOnCheckedChangeListener { _, _ ->
                saveImaConfig()
                updateImaStatus()
            }
        }

        btnPickKb.setOnClickListener {
            val cfg = currentImaConfig()
            if (cfg.clientId.isBlank() || cfg.apiKey.isBlank()) {
                toast("请先填写 Client ID 和 API Key")
                return@setOnClickListener
            }
            ImaPicker.pickKnowledgeBase(this, cfg) { picked ->
                kbDisplayName = picked.name
                etImaKbId.setText(picked.id)
                tvImaKb.text = "知识库：${picked.name}"
                saveImaConfig()
                updateImaStatus()
            }
        }

        btnPickFolder.setOnClickListener {
            val cfg = currentImaConfig()
            if (cfg.clientId.isBlank() || cfg.apiKey.isBlank() || cfg.knowledgeBaseId.isBlank()) {
                toast("请先填写凭证并选择知识库")
                return@setOnClickListener
            }
            ImaPicker.pickFolder(this, cfg) { id, name ->
                folderDisplayName = name
                etImaFolderId.setText(id)
                tvImaFolder.text = "目标文件夹：$name"
                saveImaConfig()
            }
        }

        btnTestIma.setOnClickListener {
            val cfg = currentImaConfig()
            if (cfg.clientId.isBlank() || cfg.apiKey.isBlank()) {
                toast("请先填写 Client ID 和 API Key")
                return@setOnClickListener
            }
            lifecycleScope.launch {
                tvImaStatus.text = "正在测试连接…"
                val result = withContext(Dispatchers.IO) {
                    runCatching { ImaApi.testConnection(cfg) }
                }
                val msg = result.fold(
                    onSuccess = { "连接成功 · 可写入的知识库 $it 个" },
                    onFailure = { "连接失败：${it.message}" }
                )
                tvImaStatus.text = msg
                toast(msg)
            }
        }

        btnSyncNow.setOnClickListener {
            saveImaConfig()
            val cfg = currentImaConfig()
            if (!cfg.isReady()) {
                toast("请先启用并填写完整凭证、选择知识库")
                return@setOnClickListener
            }
            lifecycleScope.launch {
                tvImaStatus.text = "正在同步…"
                val msg = withContext(Dispatchers.IO) {
                    // 手动同步：把之前跳过 / 放弃的项重新激活，并忽略 WiFi / 充电限制
                    ImaUploader.retryAll(this@SettingsActivity)
                    ImaUploader.runOnce(this@SettingsActivity, force = true)
                }
                tvImaStatus.text = msg
                toast(msg)
            }
        }
    }

    private fun updateImaStatus() {
        val cfg = currentImaConfig()
        tvImaStatus.text = when {
            !cfg.enabled -> "自动上传未开启（开启后录音分段会自动同步）"
            !cfg.isReady() -> {
                val missing = mutableListOf<String>()
                if (cfg.clientId.isBlank()) missing += "Client ID"
                if (cfg.apiKey.isBlank()) missing += "API Key"
                if (cfg.knowledgeBaseId.isBlank()) missing += "知识库 ID"
                "还缺：${missing.joinToString("、")}"
            }
            else -> {
                val s = RecordingState.state.value
                "待传 ${s.uploadPending} · 已上传 ${s.uploadDone} · 跳过 ${s.uploadSkipped}｜${s.uploadMessage}"
            }
        }
    }

    private fun toast(text: String) {
        if (!isFinishing && !isDestroyed) {
            Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------
    // 保存
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // 定时开关录音
    // ------------------------------------------------------------------

    private fun setupScheduleUi() {
        btnAddRule.setOnClickListener { showRuleDialog() }
        btnExactAlarm.setOnClickListener {
            ScheduleManager.requestExactAlarmPermission(this)
        }
        renderScheduleRules()
    }

    /** 「闹钟和提醒」权限未开启时显示提示行；API 31 以下恒为已授权 */
    private fun refreshExactAlarmRow() {
        rowExactAlarm.visibility =
            if (ScheduleManager.canScheduleExactAlarms(this)) View.GONE else View.VISIBLE
    }

    /** 用 ScheduleStore 的最新数据重绘任务列表、冲突提示与「下次触发」 */
    private fun renderScheduleRules() {
        refreshExactAlarmRow()
        // 列表按设定时间从早到晚显示（secondOfDay 已精确到秒）；
        // sortedBy 是稳定排序，同一秒的多条任务仍保持原有添加顺序，
        // 只调整显示次序，不改存储顺序、不影响闹钟调度与冲突消解。
        val rules = ScheduleStore.load(this).sortedBy { it.secondOfDay }
        containerRules.removeAllViews()

        rules.forEach { rule ->
            val row = layoutInflater.inflate(R.layout.item_schedule, containerRules, false)
            val tvTime = row.findViewById<TextView>(R.id.tvRuleTime)
            val tvAction = row.findViewById<TextView>(R.id.tvRuleAction)
            val tvRepeat = row.findViewById<TextView>(R.id.tvRuleRepeat)
            val sw = row.findViewById<SwitchCompat>(R.id.switchRule)
            val del = row.findViewById<ImageButton>(R.id.btnDeleteRule)

            // 点击整行进入编辑；开关与删除按钮各自消费事件，不会误触行点击
            row.setOnClickListener { showRuleDialog(rule) }

            tvTime.text = rule.timeText
            tvAction.text = rule.action.label
            tvRepeat.text = rule.repeatText() + if (rule.enabled) "" else " · 已停用"
            val dim = if (rule.enabled) 1f else 0.45f
            tvTime.alpha = dim
            tvAction.alpha = dim
            tvRepeat.alpha = dim

            sw.isChecked = rule.enabled
            sw.setOnCheckedChangeListener { _, checked ->
                ScheduleStore.save(
                    this,
                    ScheduleStore.load(this).map {
                        if (it.id == rule.id) it.copy(enabled = checked) else it
                    }
                )
                ScheduleManager.reschedule(this)
                renderScheduleRules()
            }
            del.setOnClickListener {
                ScheduleStore.remove(this, rule.id)
                ScheduleManager.reschedule(this)
                renderScheduleRules()
                toast("已删除定时任务")
            }
            containerRules.addView(row)
        }

        tvNoRules.visibility = if (rules.isEmpty()) View.VISIBLE else View.GONE
        tvScheduleConflict.visibility =
            if (ScheduleStore.conflictSeconds(this).isEmpty()) View.GONE else View.VISIBLE
        val hint = ScheduleStore.nextHint(this)
        tvNextSchedule.text = if (hint.isEmpty()) "" else "● $hint（关机期间错过的不补）"
    }

    /**
     * 任务对话框：时间点 + 动作 + 重复规则（周几多选 / 仅一次指定日期）。
     * [editing] 为 null 时是「添加」；传入已有任务时是「编辑」，预填其全部字段，
     * 保存时按原 id 整条替换，从而保留启用状态与身份。
     */
    private fun showRuleDialog(editing: ScheduleRule? = null) {
        val view = layoutInflater.inflate(R.layout.dialog_schedule, null)
        val tp = view.findViewById<TimePicker>(R.id.dialogTimePicker)
        val secondPicker = view.findViewById<NumberPicker>(R.id.dialogSecondPicker)
        secondPicker.minValue = 0
        secondPicker.maxValue = 59
        secondPicker.value = editing?.second ?: 0
        val actionGroup = view.findViewById<RadioGroup>(R.id.dialogActionGroup)
        val repeatGroup = view.findViewById<RadioGroup>(R.id.dialogRepeatGroup)
        val weekRow = view.findViewById<LinearLayout>(R.id.dialogWeekRow)
        val dateBtn = view.findViewById<MaterialButton>(R.id.dialogDateBtn)
        val dayBoxes = arrayOf(
            view.findViewById<CheckBox>(R.id.cbDay1),
            view.findViewById(R.id.cbDay2), view.findViewById(R.id.cbDay3),
            view.findViewById(R.id.cbDay4), view.findViewById(R.id.cbDay5),
            view.findViewById(R.id.cbDay6), view.findViewById(R.id.cbDay7)
        )
        tp.setIs24HourView(true)
        val now = Calendar.getInstance()
        // 编辑时预填原时间；新增时给一个「当前时刻」的友好初值
        tp.hour = editing?.hour ?: now.get(Calendar.HOUR_OF_DAY)
        tp.minute = editing?.minute ?: now.get(Calendar.MINUTE)

        var pickedDate = editing?.date?.takeIf { it.length == 8 } ?: dateFmt.format(now.time)
        fun refreshDateBtn() {
            val d = runCatching { dateFmt.parse(pickedDate) }.getOrNull()
            dateBtn.text = if (d != null) "日期：${dateDisplayFmt.format(d)}" else "选择日期"
        }
        refreshDateBtn()

        // 编辑时预填动作 / 重复规则 / 周几勾选
        if (editing != null) {
            val actionId = when (editing.action) {
                ScheduleAction.START -> R.id.rbActionStart
                ScheduleAction.SPLIT -> R.id.rbActionSplit
                ScheduleAction.STOP -> R.id.rbActionStop
            }
            actionGroup.check(actionId)
            repeatGroup.check(
                if (editing.repeat == RepeatMode.ONCE) R.id.rbRepeatOnce else R.id.rbRepeatWeekly
            )
            dayBoxes.forEachIndexed { i, cb ->
                cb.isChecked = editing.weekDays and (1 shl i) != 0
            }
        }

        repeatGroup.setOnCheckedChangeListener { _, checkedId ->
            val weekly = checkedId == R.id.rbRepeatWeekly
            weekRow.visibility = if (weekly) View.VISIBLE else View.GONE
            dateBtn.visibility = if (weekly) View.GONE else View.VISIBLE
        }
        dateBtn.setOnClickListener {
            val c = Calendar.getInstance().apply {
                runCatching { time = dateFmt.parse(pickedDate) ?: time }
            }
            DatePickerDialog(
                this,
                { _, y, m, d ->
                    pickedDate = "%04d%02d%02d".format(Locale.US, y, m + 1, d)
                    refreshDateBtn()
                },
                c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)
            ).show()
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (editing == null) "添加定时任务" else "修改定时任务")
            .setView(view)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null) // 下面覆写，校验不通过时不关闭
            .show()

        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val action = when (actionGroup.checkedRadioButtonId) {
                R.id.rbActionStop -> ScheduleAction.STOP
                R.id.rbActionSplit -> ScheduleAction.SPLIT
                else -> ScheduleAction.START
            }
            val once = repeatGroup.checkedRadioButtonId == R.id.rbRepeatOnce

            // 周几多选位掩码：cbDay1=周日(bit0) … cbDay7=周六(bit6)
            var mask = 0
            dayBoxes.forEachIndexed { i, cb ->
                if (cb.isChecked) mask = mask or (1 shl i)
            }
            if (!once && mask == 0) {
                toast("请至少选择一个重复日")
                return@setOnClickListener
            }
            val rule = ScheduleRule(
                // 编辑保留原 id 与 enabled，确保是「修改」而非新建一条
                id = editing?.id ?: System.nanoTime().toString(),
                hour = tp.hour,
                minute = tp.minute,
                second = secondPicker.value,
                action = action,
                repeat = if (once) RepeatMode.ONCE else RepeatMode.WEEKLY,
                weekDays = if (once) 0 else mask,
                date = if (once) pickedDate else "",
                enabled = editing?.enabled ?: true
            )
            // 仅一次且时间点已过：直接拒绝，避免创建永远不会触发的任务
            if (once && rule.nextTriggerMs(System.currentTimeMillis()) == null) {
                toast("该时间点已过，请选择未来的日期")
                return@setOnClickListener
            }
            if (editing == null) ScheduleStore.add(this, rule) else ScheduleStore.update(this, rule)
            ScheduleManager.reschedule(this)
            renderScheduleRules()
            dlg.dismiss()
            toast("已${if (editing == null) "添加" else "修改"}：${rule.describe()}")
        }
    }

    // ------------------------------------------------------------------
    // 时间播报
    // ------------------------------------------------------------------

    private fun setupAnnounceUi() {
        val cfg = AnnounceSettings.load(this)
        announceUiGuard = true
        switchAnnounce.isChecked = cfg.enabled
        etAnnounceSilence.setText(cfg.silenceMinutes.toString())
        announceUiGuard = false

        switchAnnounce.setOnCheckedChangeListener { _, _ -> saveAnnounce() }
        etAnnounceSilence.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: Editable?) = saveAnnounce()
        })
    }

    private fun saveAnnounce() {
        if (announceUiGuard) return
        val min = etAnnounceSilence.text.toString().toIntOrNull()
            ?.coerceIn(AnnounceConfig.MIN_SILENCE_MIN, AnnounceConfig.MAX_SILENCE_MIN)
            ?: AnnounceConfig.DEFAULT_SILENCE_MIN
        AnnounceSettings.save(
            this,
            AnnounceConfig(enabled = switchAnnounce.isChecked, silenceMinutes = min)
        )
    }

    private fun setupButtons() {
        btnBack.setOnClickListener { finish() }
        btnDone.setOnClickListener {
            saveConfig()
            saveImaConfig()
            finish()
        }
        btnPickSaveDir.setOnClickListener { pickSaveDir() }
        btnResetSaveDir.setOnClickListener { resetSaveDir() }
        btnAddShortcut.setOnClickListener { ShortcutHelper.pinToggleShortcut(this) }
    }

    private fun updateSaveDirUi() {
        tvSaveDir.text = ExternalStore.description(this)
    }

    private fun pickSaveDir() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        runCatching { pickTreeLauncher.launch(intent) }
            .onFailure { toast("无法打开文件选择器：${it.message}") }
    }

    private fun resetSaveDir() {
        val raw = Prefs.outputTreeUri(this)
        if (raw.isNotEmpty()) {
            runCatching {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                contentResolver.releasePersistableUriPermission(Uri.parse(raw), flags)
            }
        }
        Prefs.clearOutputTreeUri(this)
        updateSaveDirUi()
        toast("已恢复为应用专属目录；之前复制到自定义目录的文件不会被删除")
    }

    private fun saveConfig() {
        if (suppressSave) return
        val cfg = RecordingConfig(
            format = OutputFormat.values()[
                spinnerFormat.selectedItemPosition.coerceIn(0, OutputFormat.values().size - 1)
            ],
            sampleRate = RecordingConfig.SAMPLE_RATES[
                spinnerSampleRate.selectedItemPosition.coerceIn(
                    0, RecordingConfig.SAMPLE_RATES.size - 1
                )
            ],
            bitRateKbps = RecordingConfig.BIT_RATES[
                spinnerBitRate.selectedItemPosition.coerceIn(
                    0, RecordingConfig.BIT_RATES.size - 1
                )
            ],
            splitByDuration = switchSplitDuration.isChecked,
            splitBySize = switchSplitSize.isChecked,
            splitMinutes = etSplitMinutes.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 60,
            splitSizeMB = etSplitSizeMB.text.toString().toIntOrNull()?.coerceAtLeast(1) ?: 100,
            smartSplitEnabled = switchSmartSplit.isChecked,
            splitSearchWindowSec = seekSplitWindow.progress.coerceIn(
                RecordingConfig.SPLIT_WINDOW_MIN_SEC,
                RecordingConfig.SPLIT_WINDOW_MAX_SEC
            ),
            vadEnabled = switchVad.isChecked,
            // 下拉 0=智能；1/2/3=固定档（索引即降频档 1/2/3）。智能开启时
            // vadDecimation 保留最近一次固定档值，仅作「改回手动」时的语义备份。
            vadSmartFreq = spinnerVadFreq.selectedItemPosition == 0,
            vadDecimation = if (spinnerVadFreq.selectedItemPosition == 0) {
                lastFixedDecimation
            } else {
                spinnerVadFreq.selectedItemPosition.coerceIn(
                    RecordingConfig.VAD_DECIMATION_MIN,
                    RecordingConfig.VAD_DECIMATION_MAX
                )
            },
            vadSmartScene = smartSceneSelected,
            vadThreshold = RecordingConfig.thresholdFromProgress(seekThreshold.progress),
            vadMinSpeechMs = seekMinSpeech.progress,
            vadHangoverMs = seekHangover.progress,
            vadPreRollMs = seekPreroll.progress,
            keepAwake = switchAwake.isChecked,
            checkpointMinutes = etCheckpointMinutes.text.toString().toIntOrNull()
                ?.coerceIn(
                    RecordingConfig.CHECKPOINT_MIN_MIN,
                    RecordingConfig.CHECKPOINT_MAX_MIN
                ) ?: RecordingConfig.CHECKPOINT_DEFAULT_MIN
        )
        Prefs.saveConfig(this, cfg)
    }
}
