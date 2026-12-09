/*
 * LAME 3.100 的 JNI 桥接层。
 * 对应 Kotlin: com.vadrecorder.app.audio.Lame
 *
 * 只做「流式 PCM -> MP3」这一件事：
 *   nativeInit   创建 lame_t 并初始化参数
 *   nativeEncode 输入 short[] PCM，输出 MP3 字节到复用的 byte[]
 *   nativeFlush  冲出编码器内部缓冲的尾帧
 *   nativeClose  释放 lame_t
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <android/log.h>
#include "lame.h"

#define LOG_TAG "VadRecorder-Lame"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static lame_t handle_to_lame(jlong h) {
    return (lame_t) (intptr_t) h;
}

JNIEXPORT jint JNICALL
JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    return JNI_VERSION_1_6;
}

JNIEXPORT jlong JNICALL
Java_com_example_vadrecorder_audio_Lame_nativeInit(
        JNIEnv *env, jobject thiz,
        jint sampleRate, jint channels, jint bitRateKbps, jint quality) {
    (void) env;
    (void) thiz;

    lame_t lame = lame_init();
    if (lame == NULL) {
        LOGE("lame_init 失败");
        return 0;
    }

    lame_set_in_samplerate(lame, sampleRate);
    lame_set_out_samplerate(lame, sampleRate);   /* 不做重采样 */
    lame_set_num_channels(lame, channels);
    lame_set_brate(lame, bitRateKbps);
    lame_set_quality(lame, quality);             /* 0=最好最慢, 9=最快, 常用 2~5 */
    lame_set_mode(lame, channels == 1 ? MONO : JOINT_STEREO);
    lame_set_VBR(lame, vbr_off);                 /* CBR：便于按大小精确切割 */
    lame_set_bWriteVbrTag(lame, 0);
    lame_set_errorf(lame, NULL);                 /* 不往 stderr 打日志 */
    lame_set_debugf(lame, NULL);
    lame_set_msgf(lame, NULL);

    if (lame_init_params(lame) < 0) {
        LOGE("lame_init_params 失败: rate=%d ch=%d br=%d",
             sampleRate, channels, bitRateKbps);
        lame_close(lame);
        return 0;
    }
    return (jlong) (intptr_t) lame;
}

/*
 * pcm: 单声道 short[] PCM；numSamples 为样本数
 * out: Kotlin 侧复用的字节缓冲，容量必须 >= 1.25*numSamples + 7200
 * 返回写入 out 的字节数，<0 表示错误
 */
JNIEXPORT jint JNICALL
Java_com_example_vadrecorder_audio_Lame_nativeEncode(
        JNIEnv *env, jobject thiz, jlong handle,
        jshortArray pcm, jint numSamples, jbyteArray out) {
    (void) thiz;
    lame_t lame = handle_to_lame(handle);
    if (lame == NULL || numSamples <= 0) return -1;

    jsize pcmLen = (*env)->GetArrayLength(env, pcm);
    jsize outLen = (*env)->GetArrayLength(env, out);
    if (numSamples > pcmLen) numSamples = pcmLen;

    /* LAME 文档给出的最坏情况上界：1.25 * nsamples + 7200 */
    int mp3Size = (int) (numSamples * 1.25) + 7200;
    if (mp3Size > outLen) {
        LOGE("输出缓冲不足: need=%d have=%d", mp3Size, outLen);
        return -1;
    }

    unsigned char *mp3buf = (unsigned char *) malloc((size_t) mp3Size);
    if (mp3buf == NULL) return -1;

    jshort *pcmBuf = (*env)->GetShortArrayElements(env, pcm, NULL);
    if (pcmBuf == NULL) {
        free(mp3buf);
        return -1;
    }

    /* mono 时把同一缓冲同时作为 L/R 传入是安全的：
       num_channels=1 的分支只读取 buffer_l，不会改写输入（见 lame.h 注释）。 */
    int encoded = lame_encode_buffer(lame,
                                     (const short int *) pcmBuf,
                                     (const short int *) pcmBuf,
                                     numSamples, mp3buf, mp3Size);

    (*env)->ReleaseShortArrayElements(env, pcm, pcmBuf, JNI_ABORT);

    if (encoded > 0) {
        if (encoded > outLen) encoded = outLen;   /* 防御性裁剪 */
        (*env)->SetByteArrayRegion(env, out, 0, encoded, (const jbyte *) mp3buf);
    }
    free(mp3buf);
    return encoded < 0 ? -1 : encoded;
}

/* out 容量必须 >= 7200，返回尾帧字节数 */
JNIEXPORT jint JNICALL
Java_com_example_vadrecorder_audio_Lame_nativeFlush(
        JNIEnv *env, jobject thiz, jlong handle, jbyteArray out) {
    (void) thiz;
    lame_t lame = handle_to_lame(handle);
    if (lame == NULL) return -1;

    jsize outLen = (*env)->GetArrayLength(env, out);
    if (outLen < 7200) {
        LOGE("flush 缓冲不足: %d < 7200", outLen);
        return -1;
    }

    unsigned char *mp3buf = (unsigned char *) malloc(7200);
    if (mp3buf == NULL) return -1;

    int encoded = lame_encode_flush(lame, mp3buf, 7200);
    if (encoded > 0) {
        if (encoded > outLen) encoded = outLen;
        (*env)->SetByteArrayRegion(env, out, 0, encoded, (const jbyte *) mp3buf);
    }
    free(mp3buf);
    return encoded < 0 ? -1 : encoded;
}

JNIEXPORT void JNICALL
Java_com_example_vadrecorder_audio_Lame_nativeClose(
        JNIEnv *env, jobject thiz, jlong handle) {
    (void) env;
    (void) thiz;
    lame_t lame = handle_to_lame(handle);
    if (lame != NULL) lame_close(lame);
}

