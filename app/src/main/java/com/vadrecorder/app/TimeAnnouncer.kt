package com.vadrecorder.app

import android.content.Context
import java.util.Calendar
import kotlin.math.min

/**
 * 离线中文报时合成器：把随包内置的 15 个短语音片段拼成「现在 X 点 Y 分」。
 *
 * 片段由 edge-tts 预生成、ffmpeg 转成 16kHz/16bit/单声道裸 PCM（little-endian），
 * 放在 assets/tts 目录下的 .pcm 文件里。**运行时不联网、不依赖设备中文 TTS
 * 引擎、不合成音频**，只是查表 + 拼接 + 线性重采样，息屏后台下也稳定、毫秒级完成。
 *
 * 生成的 PCM 由调用方写进 [com.vadrecorder.app.audio.AudioEncoder]，
 * 紧跟在下一段人声之前 —— 不外放、不会被麦克风二次录入、不打断被录的人。
 */
object TimeAnnouncer {

    private const val DIR = "tts"
    private const val SRC_RATE = 16_000
    /** 片段之间的短停顿，避免字与字粘连 */
    private const val GAP_MS = 60
    /** 整句前后各留 200ms 静音，与人声隔开 */
    private const val EDGE_MS = 200
    /** 播报音量压低约 6dB，避免比人声刺耳 */
    private const val GAIN = 0.5f

    private val DIGITS = arrayOf(
        "ling", "yi", "er", "san", "si", "wu", "liu", "qi", "ba", "jiu"
    )

    /** 按目标采样率缓存「片段名 -> 重采样后的 PCM」，避免每次报时都读 assets + 插值 */
    @Volatile
    private var cachedRate = -1
    @Volatile
    private var cachedBank: Map<String, ShortArray> = emptyMap()

    /**
     * 构造「现在 X 点 Y 分」的 PCM，采样率与当前录音一致。
     * 任何异常（缺资源、assets 损坏）都返回 null，调用方据此静默跳过播报，
     * **绝不因播报失败影响录音主流程**。
     */
    fun build(context: Context, sampleRate: Int, hour: Int, minute: Int): ShortArray? =
        runCatching {
            val names = phrase(hour, minute)
            val bank = loadBank(context, sampleRate)
            if (bank.isEmpty()) return null
            val chunks = names.mapNotNull { bank[it] }
            if (chunks.size != names.size) return null

            val gap = ShortArray(sampleRate * GAP_MS / 1000)
            val edge = ShortArray(sampleRate * EDGE_MS / 1000)
            val bodyLen = chunks.sumOf { it.size } + gap.size * (chunks.size - 1)
            val out = ShortArray(edge.size * 2 + bodyLen)

            var pos = edge.size
            chunks.forEachIndexed { i, c ->
                if (i > 0) {
                    System.arraycopy(gap, 0, out, pos, gap.size)
                    pos += gap.size
                }
                // 逐样本施加增益后写入；源片段保持不变，可被后续报时复用
                for (j in c.indices) {
                    out[pos + j] = (c[j] * GAIN).toInt().toShort()
                }
                pos += c.size
            }
            out
        }.getOrNull()

    /** 用当前系统时间生成报时（插入瞬间取值，24 小时制，不带日期/上午下午） */
    fun buildNow(context: Context, sampleRate: Int): ShortArray? {
        val c = Calendar.getInstance()
        return build(context, sampleRate, c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    }

    /**
     * 启动录音时在主线程预热：把 15 个片段读入内存并重采样到目标采样率。
     * 这样 URGENT_AUDIO 录音线程里触发播报时只做纯内存拼接，
     * **绝不在采集线程上做 assets 磁盘 IO**，避免阻塞采集导致丢帧。
     */
    fun preload(context: Context, sampleRate: Int) {
        runCatching { loadBank(context, sampleRate) }
    }

    /** 预加载 + 重采样到目标采样率；失败返回空 Map，调用方跳过播报 */
    @Synchronized
    private fun loadBank(context: Context, rate: Int): Map<String, ShortArray> {
        if (cachedRate == rate && cachedBank.isNotEmpty()) return cachedBank
        val names = listOf("xianzai", "dian", "fen", "zheng", "shi") + DIGITS
        val bank = HashMap<String, ShortArray>(names.size)
        for (n in names) {
            val pcm = readPcm(context, n) ?: continue
            bank[n] = resample(pcm, SRC_RATE, rate)
        }
        cachedRate = rate
        cachedBank = bank
        return bank
    }

    private fun readPcm(context: Context, name: String): ShortArray? = runCatching {
        val bytes = context.assets.open("$DIR/$name.pcm").use { it.readBytes() }
        val n = bytes.size / 2
        ShortArray(n) { i ->
            val lo = bytes[i * 2].toInt() and 0xFF
            val hi = bytes[i * 2 + 1].toInt() shl 8
            (lo or hi).toShort()
        }
    }.getOrNull()

    /** 线性插值重采样；源与目标相同则直接复用，避免无谓拷贝 */
    private fun resample(src: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to || src.isEmpty()) return src
        val outLen = (src.size.toLong() * to / from).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        val ratio = from.toDouble() / to
        for (i in 0 until outLen) {
            val p = i * ratio
            val i0 = p.toInt()
            val i1 = min(i0 + 1, src.size - 1)
            val f = (p - i0).toFloat()
            out[i] = (src[i0] + (src[i1] - src[i0]) * f).toInt().toShort()
        }
        return out
    }

    /**
     * 「现在 X 点 Y 分」的片段序列。
     *  - 小时：0=零 / 1~9=一…九 / 10=十 / 11~19=十X / 20=二十 / 21~23=二十X
     *  - 分钟：0=整（「十四点整」）/ 1~9=零X分 / 10=十分 / 11~19=十X分 /
     *          20~59=X十[零头]分
     */
    private fun phrase(hour: Int, minute: Int): List<String> {
        val h = hour.coerceIn(0, 23)
        val m = minute.coerceIn(0, 59)
        val out = ArrayList<String>(12)
        out += "xianzai"
        out += hourWords(h)
        out += "dian"
        out += minuteWords(m)
        return out
    }

    private fun hourWords(h: Int): List<String> = when {
        h < 10 -> listOf(DIGITS[h])
        h == 10 -> listOf("shi")
        h < 20 -> listOf("shi", DIGITS[h - 10])
        h == 20 -> listOf("er", "shi")
        else -> listOf("er", "shi", DIGITS[h - 20])
    }

    private fun minuteWords(m: Int): List<String> = when {
        m == 0 -> listOf("zheng")
        m < 10 -> listOf("ling", DIGITS[m], "fen")
        m == 10 -> listOf("shi", "fen")
        m < 20 -> listOf("shi", DIGITS[m - 10], "fen")
        else -> {
            val tens = m / 10
            val ones = m % 10
            val l = ArrayList<String>(4)
            l += DIGITS[tens]
            l += "shi"
            if (ones > 0) l += DIGITS[ones]
            l += "fen"
            l
        }
    }
}
