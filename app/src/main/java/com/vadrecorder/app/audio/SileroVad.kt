package com.vadrecorder.app.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs

/**
 * Silero VAD v4（16 kHz 分支，ONNX）—— 端侧 LSTM 神经网络人声检测。
 *
 * 与「音量阈值」和「GMM 浅层模型」的本质区别：模型在 6000+ 语种的大规模
 * 语料上训练，直接输出 P(speech)，对音乐、电视背景声、远场混响、非平稳
 * 噪声的误判远低于传统方法，且完全本地推理、不联网、不上传任何音频。
 *
 * 模型签名（sherpa-onnx 导出的 v4 16k 单分支版，仅 629 KB）：
 *   输入  x      float32 [1, 512]     32 ms @ 16 kHz，归一化到 [-1, 1]
 *         h, c   float32 [2, 1, 64]  LSTM 隐状态 / 细胞状态
 *   输出  prob   float32 [1, 1]      人声概率
 *         new_h, new_c               下一时刻的状态，必须回灌
 *
 * 调用方按 20 ms / 320 样本喂入，本类内部累积到 512 样本推理一次；
 * 不足一个窗口时沿用上一次概率，因此判定延迟最多约 32 ms。
 *
 * 省电降频（[decimation]）：默认每攒满一个 512 窗口就推理一次；设为 N>1 时，
 * 每 N 个窗口才真正跑了一次 LSTM，其余窗口直接复用上一次概率。推理次数降到
 * 1/N，是「保留 VAD 功能前提下」唯一有效的省电手段；代价是检测粒度变粗、
 * 漏掉极短语音的风险略增，且 LSTM 状态在跳过的窗口不更新（对端侧短窗模型影响很小）。
 *
 * 输入张量复用（本次省电修复）：旧实现每攒满一个窗口就新建 3 个 OnnxTensor
 * （x/h/c）+ 3 个 FloatBuffer.wrap + 一个 Map，推理后再逐个 close —— 7×24
 * 下约 31 次/秒、每天 270 万次 JNI 分配与回收，是持续的 GC 抖动源。
 * ONNX Runtime 支持让张量直接引用一块 direct buffer，并原地更新内容反复推理
 * （见 OnnxTensor.getBufferRef 的官方注释），这里据此把 3 个输入张量做成常驻对象：
 *   - 每次推理把 window / h / c 写进常驻 direct buffer（绝对位置 put，不改
 *     position/limit，张量视图恒定）；session.run 复用同一个 Map；
 *   - 输出 new_h/new_c 仍照常回灌到 h/c 数组，状态机语义完全不变。
 * [setupReusableInputs] 建立后会用 [verifyReusable] 做一次「同输入双路径对拍」，
 * 只有概率一致才启用；任何异常或不一致都永久回退到「每次新建张量」的原路径，
 * 保证 VAD 判定结果绝不被优化改变。
 *
 * 资源释放：常驻张量在 close() 时统一释放；每次 run 的 Result 用 use{} 关闭。
 * 推理固定单线程，降低常驻 CPU 占用。
 */
class SileroVad(context: Context, decimation: Int = 1) : VoiceDetector {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession

    /** 512 样本的累积窗口，复用同一个数组避免每帧分配 */
    private val window = FloatArray(WINDOW_SAMPLES)
    private var filled = 0
    /** 已攒满的窗口计数，用于实现降频：每 [decimationLevel] 个窗口才真正推理一次 */
    private var windowCount = 0

    /**
     * 当前降频档位（1=标准 / 2 / 3）。改为运行时可变，供智能频率控制器在录音线程
     * 动态调整；@Volatile 保证跨线程可见。构造参数 decimation 只是初始值。
     */
    @Volatile
    private var decimationLevel: Int = decimation.coerceAtLeast(1)

    /**
     * 睡眠档：完全不跑 LSTM。由 [AdaptiveDecimation] 在连续静音且电平平稳时置 true，
     * 电平哨兵一发现能量抬升立即置 false。
     *
     * 关键不变量：睡眠期间 [process] 必须把 [probability] 归零。若沿用上次推理的高概率，
     * [SmartVad] 会一直判为人声、持续往文件写盘 —— 那比多跑几次推理糟得多。归零后
     * 状态机稳定停在 SILENCE，pre-roll 环形缓冲仍每帧保存字头，唤醒后照常补录。
     */
    @Volatile
    private var sleeping = false

    /**
     * 智能频率：切换推理节拍。重置 windowCount 让新节拍从「下一次攒满窗口就推理」
     * 开始 —— 尤其从降频切回全频时，能立刻重新推理以捕捉刚出现的人声，不漏字头。
     */
    fun setDecimation(n: Int) {
        val d = n.coerceAtLeast(1)
        if (d != decimationLevel) {
            decimationLevel = d
            windowCount = 0
        }
    }

    /** 切入 / 退出睡眠档。退出时重置窗口计数，保证唤醒后第一个满窗口就立即推理。 */
    fun setSleeping(v: Boolean) {
        if (sleeping == v) return
        sleeping = v
        if (v) probability = 0f else windowCount = 0
    }

    /** LSTM 状态，复用数组并在每次推理后原地更新 */
    private val h = FloatArray(STATE_SIZE)
    private val c = FloatArray(STATE_SIZE)

    @Volatile
    private var probability = 0f
    private var closed = false

    // ---- 常驻输入张量（复用路径）；任一环节不支持则 reusable=false 走原路径 ----
    private var reusable = false
    private var xTensor: OnnxTensor? = null
    private var hTensor: OnnxTensor? = null
    private var cTensor: OnnxTensor? = null
    private var xBuffer: FloatBuffer? = null
    private var hBuffer: FloatBuffer? = null
    private var cBuffer: FloatBuffer? = null
    private val reusableInputs = HashMap<String, OnnxTensor>(3)

    init {
        val model = context.assets.open(MODEL_ASSET).use { it.readBytes() }
        val options = OrtSession.SessionOptions().apply {
            // 模型很小，单线程足够；避免长时间录音时多常驻线程抢占 CPU
            setIntraOpNumThreads(1)
            setInterOpNumThreads(1)
        }
        session = try {
            env.createSession(model, options)
        } finally {
            options.close()
        }
        setupReusableInputs()
    }

    /** 建立常驻张量；direct buffer 会被 ORT 零拷贝引用，之后可原地反复写入 */
    private fun setupReusableInputs() {
        try {
            val xb = directFloats(WINDOW_SAMPLES)
            val hb = directFloats(STATE_SIZE)
            val cb = directFloats(STATE_SIZE)
            xBuffer = xb
            hBuffer = hb
            cBuffer = cb
            xTensor = OnnxTensor.createTensor(env, xb, X_SHAPE)
            hTensor = OnnxTensor.createTensor(env, hb, STATE_SHAPE)
            cTensor = OnnxTensor.createTensor(env, cb, STATE_SHAPE)
            reusableInputs["x"] = xTensor!!
            reusableInputs["h"] = hTensor!!
            reusableInputs["c"] = cTensor!!
            // 对拍通过才真正启用；不通过则释放并走原路径
            reusable = verifyReusable()
            if (!reusable) releaseReusable()
        } catch (e: Throwable) {
            Log.w(TAG, "ORT 输入张量复用不可用，回退到每次新建张量的原路径", e)
            releaseReusable()
        }
    }

    /**
     * 同输入、同初始状态下分别用「复用张量」与「每次新建张量」各推理一次，
     * 概率一致才认为该设备的 ORT 支持原地更新。只在初始化时跑 2 次，开销可忽略。
     */
    private fun verifyReusable(): Boolean = try {
        val probe = FloatArray(WINDOW_SAMPLES) { i -> (i % 64) / 64f - 0.5f }
        val savedH = h.copyOf()
        val savedC = c.copyOf()

        h.fill(0f); c.fill(0f)
        writeReusableBuffers(probe)
        val viaReuse = runWith(reusableInputs)

        h.fill(0f); c.fill(0f)
        val viaFresh = runFreshInputs(probe)

        // 恢复到自检前的真实状态（此时本就是初始全零，稳妥起见仍显式恢复）
        System.arraycopy(savedH, 0, h, 0, STATE_SIZE)
        System.arraycopy(savedC, 0, c, 0, STATE_SIZE)
        abs(viaReuse - viaFresh) <= 1e-4f
    } catch (e: Throwable) {
        Log.w(TAG, "复用张量自检失败，回退到原路径", e)
        false
    }

    private fun directFloats(n: Int): FloatBuffer =
        ByteBuffer.allocateDirect(n * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

    override fun process(pcm16k: ShortArray, length: Int): Float {
        if (closed || length <= 0) return probability
        if (sleeping) {
            // 睡眠：窗口照常累积（唤醒后 LSTM 看到的是连续音频流），但一次 LSTM 都不跑。
            // 概率恒为 0；SmartVad 的 pre-roll 每帧照常存，字头不丢。
            var s = 0
            while (s < length) {
                val take = minOf(WINDOW_SAMPLES - filled, length - s)
                for (k in 0 until take) window[filled + k] = pcm16k[s + k] / 32768f
                filled += take
                s += take
                if (filled == WINDOW_SAMPLES) {
                    filled = 0
                    windowCount++
                }
            }
            probability = 0f
            return 0f
        }
        val step = decimationLevel
        var src = 0
        while (src < length) {
            val take = minOf(WINDOW_SAMPLES - filled, length - src)
            for (k in 0 until take) {
                window[filled + k] = pcm16k[src + k] / 32768f
            }
            filled += take
            src += take
            if (filled == WINDOW_SAMPLES) {
                // 只有落在降频节拍上的窗口才跑 LSTM；其余复用上一次概率（不更新状态）
                if (windowCount % step == 0) probability = infer(window)
                windowCount++
                filled = 0
            }
        }
        return probability
    }

    private fun infer(x: FloatArray): Float =
        if (reusable) inferReusable(x) else runFreshInputs(x)

    /** 复用常驻张量：只把数据写进 direct buffer，不再创建/销毁任何 OnnxTensor */
    private fun inferReusable(x: FloatArray): Float {
        if (xBuffer == null || hBuffer == null || cBuffer == null) {
            releaseReusable()
            return runFreshInputs(x)
        }
        writeReusableBuffers(x)
        return try {
            runWith(reusableInputs)
        } catch (e: Throwable) {
            // 复用路径一旦异常，永久退回原路径，绝不让一次优化影响判定正确性
            Log.w(TAG, "复用张量推理失败，永久回退到原路径", e)
            releaseReusable()
            runFreshInputs(x)
        }
    }

    private fun writeReusableBuffers(x: FloatArray) {
        val xb = xBuffer!!
        val hb = hBuffer!!
        val cb = cBuffer!!
        // 绝对位置 put 不改变 position/limit，张量引用的内存视图保持恒定
        for (i in 0 until WINDOW_SAMPLES) xb.put(i, x[i])
        for (i in 0 until STATE_SIZE) {
            hb.put(i, h[i])
            cb.put(i, c[i])
        }
    }

    /** 原路径（同时也是回退）：每次新建 3 个张量并在 finally 中逐个关闭 */
    private fun runFreshInputs(x: FloatArray): Float {
        val xT = OnnxTensor.createTensor(env, FloatBuffer.wrap(x), X_SHAPE)
        val hT = OnnxTensor.createTensor(env, FloatBuffer.wrap(h), STATE_SHAPE)
        val cT = OnnxTensor.createTensor(env, FloatBuffer.wrap(c), STATE_SHAPE)
        return try {
            runWith(mapOf("x" to xT, "h" to hT, "c" to cT))
        } finally {
            // Result.close() 只负责它自己持有的输出张量，输入张量必须自行释放
            xT.close()
            hT.close()
            cT.close()
        }
    }

    /** 跑一次推理，回灌 LSTM 状态，返回人声概率。两条路径共用，保证语义一致 */
    private fun runWith(inputs: Map<String, OnnxTensor>): Float =
        session.run(inputs).use { r ->
            val p = (r.get(0) as OnnxTensor).floatBuffer.get(0)
            readInto(r.get(1) as OnnxTensor, h)
            readInto(r.get(2) as OnnxTensor, c)
            p
        }

    private fun readInto(t: OnnxTensor, dst: FloatArray) {
        val buf = t.floatBuffer.duplicate()
        buf.rewind()
        buf.get(dst)
    }

    private fun releaseReusable() {
        reusable = false
        reusableInputs.clear()
        runCatching { xTensor?.close() }
        runCatching { hTensor?.close() }
        runCatching { cTensor?.close() }
        xTensor = null
        hTensor = null
        cTensor = null
        xBuffer = null
        hBuffer = null
        cBuffer = null
    }

    override fun close() {
        if (closed) return
        closed = true
        releaseReusable()
        runCatching { session.close() }
    }

    private companion object {
        const val TAG = "SileroVad"
        const val MODEL_ASSET = "silero_vad.onnx"
        const val WINDOW_SAMPLES = 512
        const val STATE_SIZE = 2 * 1 * 64
        val X_SHAPE = longArrayOf(1L, WINDOW_SAMPLES.toLong())
        val STATE_SHAPE = longArrayOf(2L, 1L, 64L)
    }
}
