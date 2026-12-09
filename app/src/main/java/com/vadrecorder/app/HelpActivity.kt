package com.vadrecorder.app

import android.os.Bundle
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 帮助与指南：分条介绍全部功能，并给出典型场景的设置建议。
 * 内容用代码构建，方便随版本增补而不必大改布局。
 */
class HelpActivity : AppCompatActivity() {

    private data class Item(val title: String, val body: String)
    private data class Section(val heading: String, val items: List<Item>)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_help)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        val container = findViewById<LinearLayout>(R.id.helpContainer)
        val dp = resources.displayMetrics.density
        sections().forEach { section ->
            container.addView(headingView(section.heading, dp))
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (8 * dp).toInt(); bottomMargin = (14 * dp).toInt() }
                background = ContextCompat.getDrawable(this@HelpActivity, R.drawable.bg_popup_menu)
                setPadding((16 * dp).toInt(), (6 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
            }
            section.items.forEachIndexed { index, item ->
                card.addView(itemView(item, dp))
                if (index != section.items.lastIndex) {
                    card.addView(dividerView())
                }
            }
            container.addView(card)
        }
    }

    private fun headingView(text: String, dp: Float): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(ContextCompat.getColor(this@HelpActivity, R.color.primary))
        typeface = android.graphics.Typeface.DEFAULT_BOLD
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (12 * dp).toInt(); bottomMargin = (2 * dp).toInt() }
    }

    private fun itemView(item: Item, dp: Float): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (11 * dp).toInt(), 0, (11 * dp).toInt())
        }
        box.addView(TextView(this).apply {
            this.text = item.title
            textSize = 13.5f
            setTextColor(ContextCompat.getColor(this@HelpActivity, R.color.text_primary))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            this.text = item.body
            textSize = 12.5f
            setLineSpacing(4f, 1f)
            setTextColor(ContextCompat.getColor(this@HelpActivity, R.color.text_secondary))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (5 * dp).toInt() }
        })
        return box
    }

    private fun dividerView(): android.view.View = android.view.View(this).apply {
        setBackgroundColor(ContextCompat.getColor(this@HelpActivity, R.color.divider))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 1
        )
    }

    private fun sections(): List<Section> = listOf(
        Section("快速上手", listOf(
            Item("开始 / 停止录音",
                "打开 App，点中间的大圆按钮开始，再点一次停止并保存。录音时通知栏常驻，可下拉状态栏看时长；长按大按钮可把「一键录音」加到桌面，以后不用打开 App，点桌面图标即可开 / 停。"),
            Item("它录的是什么",
                "默认开启「人声检测（VAD）」：只有检测到有人在说话时才写进文件，静音、风扇、电视、键盘声会被自动丢掉，文件更小、回放不用快进。想要「环境原样全录」（如录音乐、会议全程），在设置里关掉人声检测即可。"),
            Item("文件在哪",
                "主界面「全部文件」进入列表，可播放、重命名、分享、删除。默认按日期分文件夹存在 App 专属目录；也可在设置 →「保存位置」改成你用文件管理器选的文件夹。")
        )),
        Section("核心功能", listOf(
            Item("人声检测（VAD）",
                "手机本地运行一个小模型判断有没有人说话，不联网、不上传。设置里可选频率：智能档最省电（安静时降频、一有动静立刻恢复），标准档最准，省电 / 极限省电更省电但可能漏掉很短的「嗯」「啊」。阈值、最短对话段、句间停顿、字头补录都可微调，也有「智能场景」一键预设。"),
            Item("自动分段",
                "可按「时长」或「文件大小」切割（可同时设，哪个先到切哪个）。到点后会等当前这句话说完、出现安静空档才切，不切断语音。每段独立成文件，用起止时间命名。"),
            Item("时间播报",
                "开启后，第一次录到人声前会在文件里插入一句「现在 X 点 Y 分」；安静超过设定时长后再有人说话会再报一次。这句话只写进录音文件，不会从喇叭放出、也不会被麦克风重复录入。"),
            Item("定时开关录音",
                "可添加多条定时任务：几点几分几秒「开始 / 切段 / 停止」，可指定每天、某几天或某一天。切段和停止会等人声说完再动手；同一秒多条时按「停止 > 切段 > 开始」执行。需在「闹钟和提醒」里允许精确提醒才会准点。"),
            Item("快捷磁贴",
                "下拉状态栏，点「VAD 录音」磁贴即可开始 / 停止；长按磁贴打开 App。"),
            Item("导入外部音频",
                "在文件管理器里把音频「分享」到本 App，会自动做一次离线的 VAD 处理（去静音）后存入文件列表，原文件不受影响。")
        )),
        Section("后台与保活", listOf(
            Item("长时间后台录音",
                "录音运行在前台服务里，通知栏常驻。锁屏或切到别的 App 都会继续录。为防国产 ROM 杀后台，建议：在「最近任务」里锁定本 App，并把本 App 加入「忽略电池优化」白名单。设置 →「后台与隐藏」里有入口。"),
            Item("永久隐藏多任务卡片",
                "设置 →「后台与隐藏」打开「永久隐藏多任务卡片」后，本 App 不再出现在「最近任务」列表，重新打开也不会恢复，录音不受影响；关闭即恢复显示。隐藏界面按钮只把界面退到后台，录音继续。"),
            Item("麦克风被占用 / 掐断",
                "来电、录像等占用麦克风，或被系统暂时掐断时，App 会自动挂起、不写无效数据，等麦克风归还后自动续录，挂起时长不计入录音。若长时间（超过 1 分钟）不可用，通知、磁贴和主界面会明确显示「麦克风异常 · 已挂起 X 未录」并落盘提醒，同时自动分段，避免几小时的空白挤进一个文件。"),
            Item("息屏保持 CPU（省电权衡）",
                "设置 →「人声检测」里的「息屏保持 CPU 运行」适合 7×24 常录，能显著降低被系统冻结的概率，但更耗电。一般间断使用可不开。")
        )),
        Section("数据安全", listOf(
            Item("防意外丢失",
                "录音过程中每隔几秒就固化一次，M4A 还会按设定周期（默认 2 分钟）存成完整小分片。被强杀、从后台划掉、系统重启后，下次打开 App 会自动找回并拼好，按起止时间命名、该上传的排上队。"),
            Item("文件格式",
                "支持 M4A（推荐，体积小）、MP3（兼容性好）、WAV（无损但很大）。采样率、码率可调；选别的采样率也没关系，VAD 判断时会自动转成 16 kHz。")
        )),
        Section("进阶：IMA 自动上传", listOf(
            Item("做什么",
                "一段录完后自动传到你指定的 IMA 知识库和文件夹，IMA 接着把语音转成文字、生成纪要。传输加密，账号凭证只存本机。"),
            Item("怎么配",
                "设置 →「IMA 知识库自动上传」：打开开关，填入 Client ID 和 API Key（在 ima.qq.com/agent-interface 登录后生成，Key 只显示一次），选知识库，可再选文件夹，点「测试连接」通过后即可。可限制「仅 WiFi / 非计费网络」「仅充电时」上传，也可设「上传后删除本地文件」。"),
            Item("注意事项",
                "IMA 单个文件上限 100 MB / 2 小时，超限自动跳过（M4A/MP3 录 1 小时约 29 MB 没问题，WAV 容易超）。IMA 不支持用接口新建文件夹，想要每天分一层请提前在 IMA 里建好日期文件夹（如 20261209）。")
        )),
        Section("设置指南：按场景选", listOf(
            Item("会议 / 采访记录",
                "格式 M4A；人声检测开、频率「智能」；按时长切 30–60 分钟；时间播报开（回放能定位到几点几分）；需要文字纪要就配好 IMA 自动上传。"),
            Item("7×24 长时间值守",
                "格式 M4A；VAD 开 +「智能」频率 +「息屏保持 CPU」开；按时长 / 大小切割；锁定后台 + 忽略电池优化；需要隐蔽就开「永久隐藏多任务卡片」；定时开始 / 停止可设成每天固定时段。"),
            Item("录音乐 / 要原声全录",
                "关掉「人声检测」；格式选 M4A 高码率或 WAV；否则静止也会全程写入，注意体积和切割周期。"),
            Item("想省空间 / 省电",
                "格式 M4A、16 kHz、较低码率；VAD 开 +「极限省电」频率；智能切割别把文件留太大；不常录可不开「息屏保持 CPU」。")
        ))
    )
}
