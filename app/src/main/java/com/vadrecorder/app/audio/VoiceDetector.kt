package com.vadrecorder.app.audio

/**
 * 人声判定器抽象。
 *
 * 实现方接收 **16 kHz 单声道 16-bit PCM**，返回当前时刻「有人声」的概率 0..1。
 * 调用方（[SmartVad]）按 20 ms 帧驱动，实现方可自行累积到模型所需的窗口
 * （Silero VAD v4 为 512 样本 / 32 ms）后再推理，并回灌循环网络状态。
 *
 * 这样把「判定算法」与「对话段状态机」解耦：换 VAD 只需替换实现，
 * 静音丢弃、字头补录、句间停顿等逻辑完全不用改。
 *
 * 线程约束：只在录音线程内调用。
 */
interface VoiceDetector : AutoCloseable {
    fun process(pcm16k: ShortArray, length: Int): Float
}
