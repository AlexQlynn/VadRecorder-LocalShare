package com.vadrecorder.app.audio

/**
 * 智能 VAD：**Silero 神经网络人声检测** + 对话段状态机。
 *
 * 判定不再看这一帧有多响，而是由 [VoiceDetector]（当前实现为 [SileroVad]）
 * 输出人声概率，再与 [threshold] 比较。因此风扇、空调、键盘、纯音、音乐、
 * 电视背景声即使很响也不会被当成对话。
 *
 * 逐帧判定之上再做**对话段**决策：偶发的一两帧（敲击、咳嗽、开关门）
 * 不足以构成一段话，必须先连续累积到 [minSpeechFrames] 才确认写入；
 * 句中短暂停顿和字尾由 [hangoverFrames] 连回同一段，不会把一句话切碎。
 *
 * 输出契约：[process] 返回「本次应当写入编码器的原始采样率 PCM 帧」，
 * 可能是 0 帧（丢弃）、1 帧（正常），或多帧（确认对话时一次性补写
 * 字头 pre-roll 与候选缓冲）。调用方遍历写入即可。
 *
 * 线程约束：只在录音线程内调用。
 */
class SmartVad(
    private val sourceRate: Int,
    private val detector: VoiceDetector,
    threshold: Float,
    minSpeechMs: Int,
    hangoverMs: Int,
    preRollMs: Int
) : AutoCloseable {

    private enum class State { SILENCE, CANDIDATE, SPEECH }

    // 智能场景需要在「安全点」动态重配这四个参数，故全部改为 var（构造时仍按传入值初始化）。
    // threshold 从 private val 构造属性改为普通参数 + 可变字段，构造签名（具名参数）保持不变。
    @Volatile
    private var curThreshold: Float = threshold
    private var preRollFrames = preRollMs / FRAME_MS
    /** 最短有效语音段：0 表示「第一帧就算」，即不做瞬态噪声过滤 */
    private var minSpeechFrames = (minSpeechMs / FRAME_MS).coerceAtLeast(1)
    private var hangoverFrames = hangoverMs / FRAME_MS
    /** 候选期允许的最长断续，超过则判定为偶发噪声，整段丢弃 */
    private val maxGapFrames = (MAX_CANDIDATE_GAP_MS / FRAME_MS).coerceAtLeast(1)

    private var state = State.SILENCE
    private val candidate = ArrayList<ShortArray>()

    /**
     * pre-roll 环形缓冲：静音帧原地覆盖预分配的 ShortArray，杜绝每 20ms 一次数组分配。
     * 只有确认语音（低频）时才把缓冲里的引用交给调用方，同时清空槽位，因此 7×24 下
     * 占绝大多数的静音帧是零分配路径。
     */
    private var preRollBuf: Array<ShortArray?> = emptyArray()
    private var preRollHead = 0      // 最老帧所在槽位
    private var preRollCount = 0     // 当前有效帧数

    private fun pushPreRoll(frame: ShortArray, length: Int) {
        val cap = preRollFrames
        if (cap <= 0) return
        if (preRollBuf.size != cap) {
            preRollBuf = arrayOfNulls(cap)
            preRollHead = 0
            preRollCount = 0
        }
        val idx = (preRollHead + preRollCount) % cap
        val slot = preRollBuf[idx]
        val dst: ShortArray = if (slot == null || slot.size != length) {
            ShortArray(length).also { preRollBuf[idx] = it }
        } else slot
        System.arraycopy(frame, 0, dst, 0, length)
        if (preRollCount < cap) preRollCount++
        else preRollHead = (preRollHead + 1) % cap
    }

    /** 按时间顺序（最老→最新）取出并清空；槽位置 null，避免与调用方共用同一数组 */
    private fun drainPreRoll(): List<ShortArray> {
        val cap = preRollFrames
        if (cap <= 0 || preRollCount == 0) return emptyList()
        val out = ArrayList<ShortArray>(preRollCount)
        for (i in 0 until preRollCount) {
            val idx = (preRollHead + i) % cap
            preRollBuf[idx]?.let { out.add(it) }
            preRollBuf[idx] = null
        }
        clearPreRoll()
        return out
    }

    private fun clearPreRoll() {
        for (i in preRollBuf.indices) preRollBuf[i] = null
        preRollHead = 0
        preRollCount = 0
    }
    private var speechFrames = 0
    private var gapFrames = 0
    private var tailFrames = 0
    private var closed = false

    /** 是否处于「已确认的人声对话段」中 */
    @Volatile
    var isSpeaking: Boolean = false
        private set

    /** 最近一帧模型输出的人声概率 0..1，用于界面显示检测过程 */
    @Volatile
    var lastProbability: Float = 0f
        private set

    /** 最近一帧是否越过阈值（true=人声） */
    @Volatile
    var lastRawVoice: Boolean = false
        private set

    /**
     * 当前是否处于「已确认的静音段」：本帧无人声、不会写入文件，
     * 且前面没有尚未确认的候选语音段（CANDIDATE）或正在收尾的对话段（SPEECH）。
     *
     * 只有在这里切割文件才绝对不会把一句话拆到两个文件里 —— 智能切割点用的就是这个信号，
     * 不能用「音量低」或「单帧概率低」代替。
     */
    val isSafeSplitPoint: Boolean
        get() = !closed && state == State.SILENCE

    /**
     * 智能场景：在「安全点」重配四个参数。
     *
     * 调用方（录音循环）必须只在 [isSafeSplitPoint] 为 true 时调用；这里再做一次
     * 状态兜底，非 SILENCE 态直接忽略，确保绝不在一句话中途改阈值/水位而切碎语音。
     * 切换后会按新的 [preRollFrames] 裁剪补录队列，避免字头补录窗口长度突变。
     * 状态机其余累计量（candidate / speechFrames / tailFrames）保持原样，因为在
     * SILENCE 态它们本就不参与判定。
     */
    fun reconfigure(threshold: Float, minSpeechMs: Int, hangoverMs: Int, preRollMs: Int) {
        if (closed || state != State.SILENCE) return
        curThreshold = threshold
        minSpeechFrames = (minSpeechMs / FRAME_MS).coerceAtLeast(1)
        hangoverFrames = hangoverMs / FRAME_MS
        preRollFrames = preRollMs / FRAME_MS
        // 容量变化时丢弃旧缓冲（安全点调用，低频），下一静音帧按新容量重建
        clearPreRoll()
        preRollBuf = emptyArray()
    }

    /**
     * 处理一帧原始 PCM，返回本次应写入文件的帧列表（已拷贝，调用方可复用输入数组）。
     */
    fun process(frame: ShortArray, length: Int): List<ShortArray> {
        if (closed || length <= 0) return emptyList()

        val vadFrame = toVadFrame(frame, length)
        val prob = detector.process(vadFrame, VAD_FRAME_SAMPLES)
        lastProbability = prob
        val voice = prob >= curThreshold
        lastRawVoice = voice
        // frame 是录音循环复用的同一个数组。静音帧写进预分配环形缓冲（零分配），
        // 只有确认要写入对话段时才拷贝本帧；7×24 下静音占绝大多数帧，
        // 这样把每 20ms 一次的 ShortArray 分配彻底消除。
        return when (state) {
            State.SILENCE -> {
                if (voice) {
                    state = State.CANDIDATE
                    candidate.clear()
                    candidate.add(frame.copyOf(length))
                    speechFrames = 1
                    gapFrames = 0
                } else {
                    pushPreRoll(frame, length)
                }
                emptyList()
            }

            State.CANDIDATE -> {
                candidate.add(frame.copyOf(length))
                if (voice) {
                    speechFrames++
                    gapFrames = 0
                } else {
                    gapFrames++
                }
                when {
                    // 累积够了 → 确认是「一段对话」，补写字头 + 全部候选帧
                    speechFrames >= minSpeechFrames -> {
                        state = State.SPEECH
                        isSpeaking = true
                        tailFrames = 0
                        val out = ArrayList<ShortArray>(preRollCount + candidate.size)
                        out.addAll(drainPreRoll())
                        out.addAll(candidate)
                        candidate.clear()
                        out
                    }
                    // 只是短促噪声（敲击/爆音）→ 整段不落盘
                    gapFrames >= maxGapFrames -> {
                        state = State.SILENCE
                        candidate.clear()
                        emptyList()
                    }
                    else -> emptyList()
                }
            }

            State.SPEECH -> {
                when {
                    voice -> {
                        tailFrames = 0
                        listOf(frame.copyOf(length))
                    }
                    // 句间停顿 / 字尾：仍写入，避免把一句话切碎
                    tailFrames < hangoverFrames -> {
                        tailFrames++
                        listOf(frame.copyOf(length))
                    }
                    else -> {
                        state = State.SILENCE
                        isSpeaking = false
                        tailFrames = 0
                        clearPreRoll()
                        emptyList()
                    }
                }
            }
        }
    }

    /**
     * 停止录音时收尾。所有应写帧都已在 [process] 中即时返回，
     * 尚未确认的候选段属于「不构成对话」的噪声，按设计直接丢弃。
     */
    fun flush(): List<ShortArray> = emptyList()

    /**
     * Silero VAD 固定工作在 16 kHz。编码器仍使用用户选择的原始采样率，
     * 这里仅生成一份 16 kHz / 20 ms 副本供判定；非 16k 时做线性插值重采样。
     */
    private fun toVadFrame(src: ShortArray, n: Int): ShortArray {
        if (sourceRate == VAD_RATE && n == VAD_FRAME_SAMPLES) return src
        val out = ShortArray(VAD_FRAME_SAMPLES)
        val step = sourceRate.toDouble() / VAD_RATE
        for (i in 0 until VAD_FRAME_SAMPLES) {
            val pos = i * step
            val i0 = pos.toInt().coerceIn(0, n - 1)
            val i1 = (i0 + 1).coerceIn(0, n - 1)
            val frac = pos - i0
            out[i] = (src[i0] * (1.0 - frac) + src[i1] * frac).toInt().toShort()
        }
        return out
    }

    override fun close() {
        if (closed) return
        closed = true
        isSpeaking = false
        clearPreRoll()
        runCatching { detector.close() }
    }

    private companion object {
        const val VAD_RATE = 16000
        /** 16 kHz × 20 ms */
        const val VAD_FRAME_SAMPLES = 320
        const val FRAME_MS = 20
        const val MAX_CANDIDATE_GAP_MS = 160
    }
}
