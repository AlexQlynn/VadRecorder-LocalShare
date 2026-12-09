package com.vadrecorder.app

import java.io.Serializable
import kotlin.math.roundToInt

/** 输出容器格式。WAV 为无压缩 PCM，M4A 用 MediaCodec 编 AAC-LC，MP3 用内嵌 LAME 编码。 */
enum class OutputFormat(val label: String, val extension: String) {
    M4A("M4A (AAC)", "m4a"),
    MP3("MP3 (LAME)", "mp3"),
    WAV("WAV (PCM 无损)", "wav")
}

/**
 * 一次录音任务的全部参数。实现 Serializable 是为了：
 * 1) 通过 Intent 传给前台服务；
 * 2) 持久化到 SharedPreferences，服务被系统回收后（START_STICKY）可自动恢复录音。
 *
 * 切割条件改为两个独立开关，可同时启用：任一条件先达到上限即触发切割（OR 关系）。
 * 旧版用「三选一」的切割模式枚举，无法表达「100 MB 或 60 分钟，先到先切」。
 */
data class RecordingConfig(
    val format: OutputFormat = OutputFormat.M4A,
    val sampleRate: Int = 16000,
    val bitRateKbps: Int = 64,
    /** 按时长切割；基准是「实际写入文件的音频时长」，不含被 VAD 丢弃的静音 */
    val splitByDuration: Boolean = true,
    /** 按大小切割；基准是输出文件的实际字节数 */
    val splitBySize: Boolean = false,
    val splitMinutes: Int = 60,
    val splitSizeMB: Int = 100,
    val vadEnabled: Boolean = true,
    /**
     * Silero VAD 输出的人声概率阈值 0..1，超过即判为有人声。
     * 越小越灵敏（不易漏轻声，但更容易把噪声当人声），默认 0.50。
     * 这与「音量阈值」无关 —— 模型输出的是概率而非电平。
     */
    val vadThreshold: Float = VAD_THRESHOLD_DEFAULT,
    /** 最短有效语音段(ms)：短于此的突发声（敲击、咳嗽、开关门）整段不落盘。0=不过滤。 */
    val vadMinSpeechMs: Int = 120,
    /** 一句结束后的尾音 / 句间停顿保留时长，防止把连续对话切碎。 */
    val vadHangoverMs: Int = 400,
    /** 人声开始前补录的时长，防止吞掉字头；设为 0 则严格不写入任何静音。 */
    val vadPreRollMs: Int = 150,
    /**
     * VAD 神经网络推理降频档位（省电用）：1=标准（每攒满模型窗口就推理，与旧版一致），
     * 2=省电（约每 2 个窗口推理一次），3=极限省电（约每 3 个窗口一次）。
     * 降频档会复用上一次的人声概率，检测粒度变粗、漏掉极短语音的风险略增，但 LSTM
     * 推理次数降到 1/N，是「保留 VAD 功能前提下」唯一有效的省电手段。默认 1 不改变任何行为。
     */
    val vadDecimation: Int = VAD_DECIMATION_DEFAULT,
    /**
     * 智能检测频率（省电）：开启后由 [com.vadrecorder.app.audio.AdaptiveDecimation]
     * 动态决定上面的降频档位 —— 连续静音越久，推理频率逐级降到 1/2、1/3；出现
     * 能量突变或检测到人声立即恢复全频。关闭时退化为 [vadDecimation] 的固定档。
     * 不改变任何写入 / 切割逻辑，只省静音时段那一小部分 LSTM 推理。
     */
    val vadSmartFreq: Boolean = true,
    /**
     * 智能场景（提高识别率）：开启后由 [com.vadrecorder.app.audio.SceneAdvisor]
     * 根据底噪 / 人声电平 / 人声占比 / 段长等可测声学维度，自动从 [VadPreset] 里
     * 选最合适的一套参数，并且**只在每段对话结束的「安全点」**才切换，绝不切碎
     * 一句话；带预热、稳定确认与冷却防抖。关闭时固定使用下方四个手动参数。
     */
    val vadSmartScene: Boolean = true,
    /**
     * 智能切割：接近上限时不等硬到点，而是在软限之后遇到的第一个
     * 「本就要被 VAD 丢弃的无人声片段」处收尾，避免把一句话切成两半。
     * 关闭后退化为到点即切。
     */
    val smartSplitEnabled: Boolean = true,
    /** 提前进入「寻找静音切割点」的窗口（秒）：60 分钟上限 + 60 秒窗口 = 第 59 分钟起寻找。 */
    val splitSearchWindowSec: Int = SPLIT_WINDOW_DEFAULT_SEC,
    /** 持有 PARTIAL_WAKE_LOCK，保证息屏后 CPU 不休眠、录音不中断（会更耗电）。 */
    val keepAwake: Boolean = true,
    /**
     * 崩溃安全固化间隔（分钟）：录音过程中每隔这么久就把当前数据固化成一个
     * 完整可播放的分片。意外退出 / 强杀时最多只丢失最后一个间隔内的音频，
     * 其余分片会在下次启动 App 时自动合并恢复。仅 M4A 需要分片；
     * WAV/MP3 靠周期性回写文件头与 fsync 达到同样的效果。
     */
    val checkpointMinutes: Int = CHECKPOINT_DEFAULT_MIN
) : Serializable {

    /** 是否启用了任一切割条件（两个都关 = 不切割） */
    val splitEnabled: Boolean get() = splitByDuration || splitBySize

    companion object {
        /**
         * 新增智能频率 / 智能场景两个开关，提升 UID 让旧版持久化的配置直接失效
         * （Prefs 会回退到默认配置，两个智能开关取默认开）。
         * IMA 凭证走独立 JSON 存储，不受影响。
         */
        private const val serialVersionUID: Long = 8L
        const val EXTRA_CONFIG = "com.vadrecorder.app.CONFIG"

        /** 这些采样率同时被 AudioRecord / AAC / LAME 支持；VAD 会重采样到 16 kHz 判定。 */
        val SAMPLE_RATES = intArrayOf(8000, 16000, 22050, 32000, 44100, 48000)
        val BIT_RATES = intArrayOf(32, 48, 64, 96, 128)

        const val VAD_THRESHOLD_DEFAULT = 0.50f
        const val VAD_THRESHOLD_MIN = 0.30f
        const val VAD_THRESHOLD_MAX = 0.80f
        /** SeekBar 步进 0.01，30~80 共 50 档 */
        const val VAD_THRESHOLD_STEPS = 50

        /** 智能切割：提前寻找静音点的窗口，默认 60 秒（对应「60 分钟上限在第 59 分钟开找」） */
        const val SPLIT_WINDOW_DEFAULT_SEC = 60
        const val SPLIT_WINDOW_MIN_SEC = 5
        const val SPLIT_WINDOW_MAX_SEC = 300

        /** 崩溃安全固化间隔：默认 2 分钟，可设 1~30 分钟 */
        const val CHECKPOINT_DEFAULT_MIN = 2
        const val CHECKPOINT_MIN_MIN = 1
        const val CHECKPOINT_MAX_MIN = 30

        fun thresholdFromProgress(progress: Int): Float =
            (VAD_THRESHOLD_MIN +
                    progress.coerceIn(0, VAD_THRESHOLD_STEPS) / 100f)
                .coerceIn(VAD_THRESHOLD_MIN, VAD_THRESHOLD_MAX)

        // 必须用四舍五入：0.30f + 0.01f 存在浮点误差，直接 toInt() 会把 0.9999… 截成 0
        fun progressFromThreshold(threshold: Float): Int =
            ((threshold - VAD_THRESHOLD_MIN) * 100f).roundToInt()
                .coerceIn(0, VAD_THRESHOLD_STEPS)

        /** 单帧时长，VAD 与编码器都按这个粒度工作 */
        const val FRAME_MS = 20

        fun frameSamples(sampleRate: Int) = sampleRate * FRAME_MS / 1000

        /** VAD 推理降频档位：1=标准 / 2=省电 / 3=极限省电 */
        const val VAD_DECIMATION_DEFAULT = 1
        const val VAD_DECIMATION_MIN = 1
        const val VAD_DECIMATION_MAX = 3

        /**
         * 录音临时文件名里的 VAD 状态标记（放在 partSeq 与 sampleRate 之间，
         * 不影响 PartRecovery.parseStem 取末段采样率）。崩溃恢复时据此决定
         * 正式文件名是否加 "_VAD" 后缀，保证与正常收尾命名一致。
         * 升级前录制的旧残留文件没有此标记，回退为「不加后缀」，向后兼容。
         */
        const val VAD_TEMP_MARK = "VAD"
        const val RAW_TEMP_MARK = "RAW"
        /** 开启人声检测时正式文件名追加的后缀 */
        const val VAD_NAME_SUFFIX = "_VAD"
    }
}

/**
 * 人声检测（Silero VAD）一键预设方案。每个预设是一组经过实战调校的
 * (人声阈值, 最短对话段, 句间停顿, 字头补录) 组合，覆盖常见录音场景。
 * 点选预设会自动填充下方四个滑块；用户手动微调任一项即回落到「自定义」。
 */
data class VadPreset(
    val id: String,
    val name: String,
    val desc: String,
    val threshold: Float,
    val minSpeechMs: Int,
    val hangoverMs: Int,
    val preRollMs: Int
) {
    companion object {
        const val CUSTOM = "custom"
        /** 「智能场景」chip：不对应固定参数，运行时由 SceneAdvisor 自动选最合适的预设 */
        const val SMART = "smart"

        /** 成熟预设方案（id 唯一，便于反查与持久化）；SEP 间距请保持注释清晰 */
        val PRESETS = listOf(
            VadPreset("balanced", "默认均衡", "安静办公室 / 正常距离对话", 0.50f, 120, 400, 150),
            VadPreset("quiet", "安静环境", "低噪、近场清晰人声", 0.40f, 80, 300, 100),
            VadPreset("noisy", "嘈杂环境", "咖啡厅 / 街道 / 车内背景声", 0.65f, 200, 500, 200),
            VadPreset("meeting", "会议讨论", "多人轮流发言、中远场", 0.55f, 150, 600, 200),
            VadPreset("interview", "采访访谈", "两人清晰对话、远场麦", 0.50f, 250, 500, 250),
            VadPreset("lecture", "课堂讲座", "单人长讲、偶有停顿", 0.55f, 300, 800, 200),
            VadPreset("farfield", "远场拾音", "麦克风离人较远", 0.45f, 200, 500, 250),
            VadPreset("strict", "严格降噪", "只留清晰人声、去一切边界", 0.70f, 250, 300, 80),
            VadPreset("whisper", "轻声耳语", "耳语 / 电话免提 / 远小声", 0.35f, 100, 400, 150)
        )

        /** 按 4 个参数反查匹配预设；都不吻合返回 [CUSTOM] */
        fun matchId(
            threshold: Float,
            minSpeechMs: Int,
            hangoverMs: Int,
            preRollMs: Int
        ): String {
            if (!threshold.isFinite()) return CUSTOM
            return PRESETS.firstOrNull { p ->
                (kotlin.math.abs(p.threshold - threshold) < 0.001f) &&
                        p.minSpeechMs == minSpeechMs &&
                        p.hangoverMs == hangoverMs &&
                        p.preRollMs == preRollMs
            }?.id ?: CUSTOM
        }

        fun get(id: String): VadPreset? = PRESETS.firstOrNull { it.id == id }
    }
}
