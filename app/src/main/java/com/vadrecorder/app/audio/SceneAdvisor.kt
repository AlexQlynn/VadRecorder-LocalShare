package com.vadrecorder.app.audio

import com.vadrecorder.app.VadPreset

/**
 * 智能场景顾问（提高识别率）——**只在句子边界重估参数**。
 *
 * 能力边界（如实说明）：这里没有、也不引入"声学场景分类模型"。所谓"自动判断
 * 当前所处的情况"，只用录音主循环本就有的、零额外成本的几个**可测声学维度**：
 *   1) 静音底噪 `levelDb`（无人声、低概率帧）→ 判安静 / 嘈杂；
 *   2) 人声段电平与二者的差值（近似信噪比）→ 判近场清晰 / 远场 / 轻声；
 *   3) 人声帧占比 → 判对话密度；
 *   4) 连续人声段平均长度 → 判单人长讲 / 多人轮流。
 * 据此把当前环境映射到 [VadPreset.PRESETS] 里最合适的一套成熟参数。这已经是
 * "不额外耗电、不加模型"前提下能做到的实在上限，不是听得出"咖啡厅还是会议室"。
 *
 * 为什么是"段级重估"而不是"随时改参数"（与用户确认过的方案）：
 *   - 这 4 个参数是 SmartVad 状态机正在用的水位，半句话中间改会直接切句/丢字；
 *   - 判定依据读的又是 VAD 自己的输出，随时改会形成自激反馈回路；
 *   - 环境在临界点波动时参数来回跳，比不智能更糟；
 *   - 出问题无法复盘（一个文件里参数换了好几次）。
 * 因此：**观测每帧做（O(1)、零分配），但只在 [poll] 被调用方确认处于
 * `SmartVad.isSafeSplitPoint`（确认静音、不会切断一句话）时才提交切换**。
 *
 * 防抖三件套：
 *   - 预热：累计足够观测帧之前不给结论，保持用户当前参数；
 *   - 稳定确认：同一结论连续 [STABLE_HITS] 次评估一致才成为可提交候选；
 *   - 冷却：每次切换后 [COOLDOWN_MS] 内不再切换。
 *
 * 约定：只在录音线程调用。
 */
class SceneAdvisor(private val frameMs: Int) {

    // ---- 每帧滚动统计（EMA，O(1) 无分配）----
    private var noiseEma = -55f
    private var speechEma = -30f
    private var speechRatio = 0f
    private var avgRunMs = 0f
    private var runMs = 0f
    private var totalFrames = 0
    private var noiseSamples = 0
    private var speechSamples = 0

    // ---- 评估 / 决策状态 ----
    private var lastEvalFrame = 0
    private var candidate = ""
    private var candidateHits = 0
    private var stableId = ""
    private var appliedId = ""
    private var lastSwitchMs = -COOLDOWN_MS

    /** 最近一次已应用的场景名，供界面显示；空串表示尚未判定/未启用 */
    var currentSceneName: String = ""
        private set

    /**
     * 每帧喂一次观测值。
     * @param levelDb 平滑后的输入电平 dBFS
     * @param prob 本帧 Silero 输出的人声概率
     * @param speaking 是否处于「已确认的人声对话段」
     * @param nowMs 单调时钟（elapsedRealtime），用于冷却
     */
    fun observe(levelDb: Float, prob: Float, speaking: Boolean, nowMs: Long) {
        totalFrames++
        if (speaking) {
            speechSamples++
            speechEma = 0.05f * levelDb + 0.95f * speechEma
            speechRatio += (1f - speechRatio) * 0.01f
            runMs += frameMs
        } else {
            speechRatio += (0f - speechRatio) * 0.01f
            // 只把「确实安静」的帧算进底噪，避免把漏检的人声抬高噪声基线
            if (prob < 0.25f) {
                noiseSamples++
                noiseEma = 0.02f * levelDb + 0.98f * noiseEma
            }
            if (runMs > 0f) {
                avgRunMs = if (avgRunMs == 0f) runMs else 0.25f * runMs + 0.75f * avgRunMs
                runMs = 0f
            }
        }

        if (totalFrames - lastEvalFrame >= EVAL_FRAMES) {
            lastEvalFrame = totalFrames
            evaluate(nowMs)
        }
    }

    private fun evaluate(nowMs: Long) {
        // 样本不足：不下任何结论，保持用户当前参数
        if (totalFrames < WARMUP_FRAMES || noiseSamples < MIN_NOISE_SAMPLES) {
            candidate = ""
            candidateHits = 0
            stableId = ""
            return
        }
        val id = classify()
        if (id == candidate) candidateHits++ else {
            candidate = id
            candidateHits = 1
        }
        stableId = if (candidateHits >= STABLE_HITS) candidate else ""
        // 冷却期内即便稳定也不提交（poll 会再拦一次）
        if (nowMs - lastSwitchMs < COOLDOWN_MS) stableId = ""
    }

    /**
     * 启发式映射：可测声学维度 -> 最合适的成熟预设 id。
     * 规则按「信号强 -> 弱」排序，尽量只在证据明确时偏离默认均衡。
     */
    private fun classify(): String {
        val noise = noiseEma
        val speech = speechEma
        val snr = speech - noise
        val ratio = speechRatio
        val run = if (avgRunMs > 0f) avgRunMs else runMs

        return when {
            // 1) 底噪很高：嘈杂环境。人声密集以抗噪为主，人声稀疏则严格降噪
            noise >= NOISE_LOUD ->
                if (ratio >= 0.35f || speechSamples >= MIN_SPEECH_SAMPLES) "noisy" else "strict"

            // 2) 人声相对底噪很弱、且人声电平本身偏低：远场 / 轻声耳语
            snr < SNR_FAR && speech < SPEECH_LOW ->
                if (noise <= NOISE_QUIET) "whisper" else "farfield"

            // 3) 底噪很低：安静环境（干净近场）或轻声
            noise <= NOISE_QUIET ->
                if (speech < SPEECH_LOW) "whisper" else "quiet"

            // 4) 段很长且人声密集：单人长讲 / 课堂讲座
            run >= LECTURE_RUN_MS && ratio >= 0.50f -> "lecture"

            // 5) 人声密集、轮流发言：会议讨论
            ratio >= 0.45f -> "meeting"

            // 6) 中等密度、段较长、声音清晰：采访访谈
            ratio >= 0.25f && run >= INTERVIEW_RUN_MS -> "interview"

            // 7) 人声电平偏低：远场拾音
            speech < SPEECH_LOW -> "farfield"

            else -> "balanced"
        }
    }

    /**
     * 运行期从「固定方案 / 手动」切回「智能」时调用：清空**决策状态**（候选、
     * 已应用 id、冷却、场景名），但**保留已收敛的声学观测**（底噪/电平/占比/
     * 段长 EMA），这样不必重新预热 15 秒，约一个稳定确认周期就能给出结论，
     * 也不会因为 `appliedId` 还停留在旧场景而拒绝把参数重新接管回来。
     * 由录音线程在调用 [observe] / [poll] 之前执行。
     */
    fun reset() {
        candidate = ""
        candidateHits = 0
        stableId = ""
        appliedId = ""
        lastSwitchMs = -COOLDOWN_MS
        currentSceneName = ""
    }

    /**
     * 由录音循环在**安全点**调用：`smartVad.isSafeSplitPoint == true` 时才传 true。
     * @return 需要应用的新预设；null = 本次不切换
     */
    fun poll(safeSplit: Boolean, nowMs: Long): VadPreset? {
        if (!safeSplit) return null
        if (nowMs - lastSwitchMs < COOLDOWN_MS) return null
        val id = stableId
        if (id.isEmpty() || id == appliedId) return null
        val preset = VadPreset.get(id) ?: return null
        appliedId = id
        currentSceneName = preset.name
        lastSwitchMs = nowMs
        candidateHits = 0
        return preset
    }

    private companion object {
        /** 评估周期：150 帧 × 20 ms = 3 秒 */
        const val EVAL_FRAMES = 150
        /** 预热：约 15 秒观测之后才给结论 */
        const val WARMUP_FRAMES = 750
        /** 至少采到这么多静音样本，底噪才可信 */
        const val MIN_NOISE_SAMPLES = 100
        const val MIN_SPEECH_SAMPLES = 60
        /** 连续 2 次评估（约 6 秒）一致才提交，避免临界抖动 */
        const val STABLE_HITS = 2
        /** 切换后冷却 45 秒 */
        const val COOLDOWN_MS = 45_000L

        // dBFS 经验分档（手机麦克风 AGC 会有差异，故分档取宽、只作辅助）
        const val NOISE_LOUD = -38f
        const val NOISE_QUIET = -50f
        const val SPEECH_LOW = -34f
        const val SNR_FAR = 14f
        const val LECTURE_RUN_MS = 3_500f
        const val INTERVIEW_RUN_MS = 1_200f
    }
}
