package com.vadrecorder.app.audio

/**
 * 与 app/src/main/cpp/lame_jni.c 一一对应的 JNI 声明。
 *
 * 这里刻意用 object 的【实例】 external 方法（不加 @JvmStatic），
 * 这样任何一次调用都必然先触发 init 块加载 liblame_jni.so，
 * 同时避开个别 Kotlin 版本对 @JvmStatic + external 的限制。
 * C 侧签名写 jclass，在 C 中 jclass 就是 jobject 的 typedef，二者兼容。
 */
object Lame {

    init {
        System.loadLibrary("lame_jni")
    }

    /** 返回 lame_t 指针（0 表示失败） */
    external fun nativeInit(sampleRate: Int, channels: Int, bitRateKbps: Int, quality: Int): Long

    /** 返回写入 out 的 MP3 字节数；out 需 >= 1.25*numSamples + 7200 */
    external fun nativeEncode(handle: Long, pcm: ShortArray, numSamples: Int, out: ByteArray): Int

    /** 冲刷尾帧；out 需 >= 7200 */
    external fun nativeFlush(handle: Long, out: ByteArray): Int

    external fun nativeClose(handle: Long)
}
