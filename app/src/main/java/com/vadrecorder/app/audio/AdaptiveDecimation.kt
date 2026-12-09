package com.vadrecorder.app.audio

/**
 * 智能检测频率（省电）：**静音阶梯降频 + 疑似信号临时全频观察窗**。
 *
 * 背景：Silero VAD 的 LSTM 是静音时段唯一「可以省掉」的活。持续确认无人声越久，
 * 越没必要以 32 ms 的节拍反复推理，于是按阶梯把降频档从 1 逐级提到 2、3
 * （推理次数降到 1/2、1/3）。有人声立即回到全频。
 *
 * 关键难点：降频期间 LSTM 不推理，`probability` 停在旧值，**无法靠 VAD 概率发现
 * 人声起始**（这正是"长时间静音后突然说话"最容易漏字头的场景）。解决办法是
 * 电平哨兵 —— 每帧仍看一眼录音循环本就算好的电平，一旦出现明显能量抬升就
 * 临时回全频、让下一个模型窗口马上重新推理；再配合 SmartVad 的字头补录，
 * 人声 onset 不会被吞掉。
 *
 * ── 核心不变量：静音计时只在「确凿人声」时清零 ──
 *
 * 「确凿人声」= [SmartVad.isSpeaking]，即状态机已确认进入对话段、**本帧真的在
 * 往文件里写**。它与界面上的「实际保存时长是否增长」是同一个信号。
 *
 * 其余一切「疑似」信号都**只开一段 200ms 临时全频观察窗，`silentMs` 照常累计、
 * 绝不清零**：
 *   - 电平哨兵：平滑电平高出稳态底噪 10 dB 且连续 3 帧，先削掉单帧毛刺；
 *   - 概率抬升：模型给出 ≥0.35 且相对上一帧抬升（边沿触发，避免降频期间复用
 *     的旧概率被反复当作新字头）。
 * 观察窗走完即进入 1s 冷却且**不续期**，所以持续异响最多造成约 17% 占空比的
 * 短暂全速，不会把已累计的静音抹掉、把阶梯档锁死在 1。
 *
 * 上一轮已把「能量哨兵」从「清零计时」解耦出来，却漏了「概率唤醒」这一条：
 * [PROB_VOICE] = 0.35 低于绝大多数场景阈值（默认 0.50、嘈杂 0.65、严格 0.70），
 * 于是键盘 / 关门 / 杯子等异响只要让 Silero 给出 0.35~阈值的概率，状态机一个
 * 字节没写，静音计时却被清零 → 频繁异响下永远攒不到 5s / 20s → 智能档长期
 * 全速、省电失效，界面还会出现「全速但时长不涨」。本轮把清零口收紧为唯一
 * 信号，并把概率唤醒改成「边沿 + 观察窗」。
 *
 * 冷却对概率唤醒同样生效，但不会漏字头：降频档仍按 1/2、1/3 节拍推理，
 * pre-roll 环形缓冲也每帧照常存；真有人声时状态机会在约 120ms 内确认，
 * 走第 1 步无条件立即全速，不受冷却影响。
 *
 * 充电时不缺电，智能档一律保持全速（识别度最高）；静音计时仍照常累计，这样
 * 拔掉充电的瞬间能立刻回落到与「已静音多久」相称的阶梯档。仅作用于智能档：
 * 用户手动选的固定省电档不经过本方法，仍严格尊重其显式选择。
 *
 * [observing] 供界面区分「临时观察窗全速」与「真·人声全速」，避免用户看到
 * 「没在录、时长不涨，检测却是全速」时误以为误触发。
 *
 * 约定：只在录音线程调用，O(1)、零分配。
 */
class AdaptiveDecimation(private val frameMs: Int) {

    private var silentMs = 0

    /** 稳态底噪估计（平滑电平的对称慢 EMA）；NaN = 尚未建立基线 */
    private var noiseFloorDb = Float.NaN

    /** 连续「电平高出底噪 + 阈值」的帧数，用于削掉单帧毛刺 */
    private var burstRun = 0

    /** 临时全频观察窗剩余时长：>0 时强制全频推理，让 LSTM 抓可能的字头 */
    private var observeMs = 0

    /** 观察窗结束后的冷却：期间忽略疑似信号（防止底噪连续尖峰无限续期） */
    private var cooldownMs = 0

    /** 上一帧概率：把「概率疑似」做成边沿触发，降频期间复用的恒定旧值不反复唤醒 */
    private var lastProb = 0f

    /** 本帧是否因疑似信号处于临时全频观察窗，供界面区分观察窗全速与人声全速 */
    var observing: Boolean = false
        private set

    /** 最近一次 [next] 给出的档位，供界面显示当前推理节拍 */
    var currentLevel: Int = 1
        private set

    /**
     * @param levelDb 平滑后的电平 dBFS（服务侧 smoothedDb 快攻慢放，已削掉单帧毛刺）
     * @param prob 本帧 Silero 人声概率 0..1（降频时为复用的上次推理值）
     * @param isSpeaking 是否处于「已确认的人声对话段」，即真的在写盘
     * @param charging 设备是否正在充电。充电时智能档不降频，一律保持全速
     * @return 1=标准 / 2=省电 / 3=极限省电 / [LEVEL_SLEEP]=睡眠（完全不推理）
     */
    fun next(levelDb: Float, prob: Float, isSpeaking: Boolean, charging: Boolean = false): Int {
        // 概率抬升做成边沿：降频档下 SileroVad 复用上次概率，恒定值不应被反复当作新字头。
        val probRising = prob >= PROB_VOICE && prob > lastProb + PROB_RISE_EPS
        lastProb = prob

        // ---- 1) 确凿人声：状态机已确认（真的在写盘）→ 唯一清零静音计时的入口 ----
        // 放在最前面，保证降频/冷却/观察窗任何状态下，只要确认人声就立刻全速，
        // 不漏字头。噪声底在此不更新，避免被语音电平抬高。
        if (isSpeaking) {
            silentMs = 0
            burstRun = 0
            observeMs = 0
            cooldownMs = 0
            observing = false
            currentLevel = 1
            return 1
        }

        // ---- 2) 稳态底噪：仅在「确认静音」帧做对称慢 EMA；首帧直接采样初始化 ----
        // 用均值而非低包络：底噪围绕均值小幅波动时 levelDb-noiseFloor≈0，不会误判为抬升。
        if (prob < PROB_NOISE) {
            noiseFloorDb = if (noiseFloorDb.isNaN()) {
                levelDb
            } else {
                noiseFloorDb + NOISE_ADAPT * (levelDb - noiseFloorDb)
            }
        }

        // ---- 3) 疑似信号：能量抬升需连续 N 帧确认，NaN 基线时永不触发 ----
        val elevated = !noiseFloorDb.isNaN() && levelDb > noiseFloorDb + WAKE_DELTA_DB
        burstRun = if (elevated) burstRun + 1 else 0

        if (cooldownMs > 0) cooldownMs -= frameMs

        // ---- 4) 观察窗内：强制全频（保字头），静音计时「照常累计、不清零」 ----
        // 观察窗不续期：期间即便疑似信号持续，也只走完既定的 200ms，随后强制冷却。
        if (observeMs > 0) {
            observeMs -= frameMs
            if (observeMs <= 0) cooldownMs = OBSERVE_COOLDOWN_MS
            silentMs = tickSilent()
            observing = true
            currentLevel = 1
            return 1
        }

        // ---- 5) 疑似信号 + 不在冷却 → 开一个观察窗，本帧即回全频 ----
        // 与旧实现最本质的区别：疑似信号只造成一段短暂全频，绝不抹掉已累计的静音。
        if ((burstRun >= BURST_CONFIRM_FRAMES || probRising) && cooldownMs <= 0) {
            observeMs = OBSERVE_MS
            burstRun = 0
            silentMs = tickSilent()
            observing = true
            currentLevel = 1
            return 1
        }

        // ---- 6) 稳定静音：阶梯降频 → 睡眠（充电时不降，但计时仍累计，便于拔电即接续）----
        // 睡眠档（[LEVEL_SLEEP]）：连续静音足够久、且电平平稳时，让 SileroVad 完全不跑
        // LSTM，只靠每帧本就算好的电平哨兵守着。第 5 步的疑似信号会抢先 return 1 唤醒，
        // 这里再要求 burstRun==0 && !probRising，确保「刚有抬升苗头」就先退回 1/3 推理、
        // 绝不带着未确认的字头入睡。睡眠不是降频倍率，调用方据此切 setSleeping(true)。
        silentMs = tickSilent()
        observing = false
        currentLevel = when {
            charging -> 1
            silentMs >= SLEEP_MS && burstRun == 0 && !probRising && cooldownMs <= 0 ->
                LEVEL_SLEEP
            silentMs >= LEVEL2_MS -> 3
            silentMs >= LEVEL1_MS -> 2
            else -> 1
        }
        return currentLevel
    }

    /** 当前「连续无确凿人声」时长（秒），供界面/诊断展示 */
    val silentSeconds: Int get() = silentMs / 1000

    /** 静音计时统一入口，加上限防止 7×24 长跑把 Int 累加溢出 */
    private fun tickSilent(): Int = (silentMs + frameMs).coerceAtMost(SILENT_CAP_MS)

    companion object {
        /** 连续静音 5 秒后降到 1/2 推理 */
        const val LEVEL1_MS = 5_000
        /** 连续静音 20 秒后降到 1/3 推理 */
        const val LEVEL2_MS = 20_000
        /** 连续静音 30 秒后进入睡眠：完全不推理，只留电平哨兵守字头 */
        const val SLEEP_MS = 30_000
        /** 睡眠档返回值。不是降频倍率，调用方据此切 SileroVad.setSleeping(true) */
        const val LEVEL_SLEEP = 4
        /** 静音计时上限：1 小时，足够覆盖所有阶梯判定，又不会让 Int 溢出 */
        const val SILENT_CAP_MS = 3_600_000

        /** 噪声底对称 EMA 系数：时间常数约 2 s（100 帧 @20ms），能跟随 AGC 缓慢漂移 */
        const val NOISE_ADAPT = 0.01f
        /** 平滑电平高出稳态底噪 10 dB 视为「可能有字头」；相对均值而非低包络，抗底噪波动 */
        const val WAKE_DELTA_DB = 10f
        /** 连续 3 帧（60ms）确认，削掉单帧/双帧毛刺；真语音 onset 是持续抬升，稳过 */
        const val BURST_CONFIRM_FRAMES = 3
        /** 临时全频观察窗 200ms（覆盖 ≥6 个 LSTM 窗口，足够让新概率出来） */
        const val OBSERVE_MS = 200
        /** 观察窗后冷却 1000ms：底噪持续尖峰的占空比被压到 ~17%，省电效果明确 */
        const val OBSERVE_COOLDOWN_MS = 1_000

        /**
         * 概率 ≥ 此值且相对上一帧抬升，视为「疑似人声」→ 只开观察窗，**不清零计时**。
         * 低于绝大多数预设阈值（0.40~0.70），用于在状态机确认前提前回全频保字头。
         */
        const val PROB_VOICE = 0.35f
        /** 概率抬升的最小步长，滤掉浮点抖动；降频期复用的恒定旧值不会触发 */
        const val PROB_RISE_EPS = 0.02f
        /** 概率 < 此值视为「确认静音」，才允许更新噪声底 */
        const val PROB_NOISE = 0.15f
    }
}
