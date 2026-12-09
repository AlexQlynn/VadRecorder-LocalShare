cmake_minimum_required(VERSION 3.22.1)
project("vadrecorder" LANGUAGES C)

# ---------------------------------------------------------------------------
# 内嵌 LAME 3.100 (LGPL) 的编码核心 —— 仅用于 MP3 输出
#
# 人声检测已改为端侧 Silero VAD 神经网络（ONNX Runtime Mobile，Kotlin 层），
# 因此这里不再编译任何 VAD 的 C 源码；APK 内的原生库只有 liblame_jni.so
# 与 ONNX Runtime AAR 自带的 libonnxruntime*.so。
#
# 关键：LAME 默认由 autotools 生成 config.h；这里刻意【不定义】 HAVE_CONFIG_H，
# 让源码走 "in case this is used without configure" 的标量回退路径，
# 从而无需 configure、无需 NEON/SSE 汇编，直接用 NDK 的 Clang 编译。
# 同理不定义 HAVE_NASM / HAVE_XMMINTRIN_H / MIN_ARCH_SSE / HAVE_MPGLIB，
# fft 与量化会自动使用纯 C 的 fht() / init_xrpow_core_c() 实现。
# ---------------------------------------------------------------------------
set(LAME_DIR ${CMAKE_CURRENT_SOURCE_DIR}/lame)

file(GLOB LAME_SOURCES "${LAME_DIR}/libmp3lame/*.c")

add_library(lame STATIC ${LAME_SOURCES})

target_include_directories(lame PRIVATE
        ${LAME_DIR}/include
        ${LAME_DIR}/libmp3lame
)

target_compile_definitions(lame PRIVATE
        STDC_HEADERS
        HAVE_INTTYPES_H
        HAVE_ERRNO_H
        HAVE_FCNTL_H
        # util.h 无条件声明了 ieee754_float32_t，该 typedef 平时由 autotools
        # 生成的 config.h 提供；绕开 config.h 时直接映射到 float（IEEE754 单精度）。
        ieee754_float32_t=float
)

# LAME 是老代码，警告较多；-O2 保证 7*24 长时间录音下的编码性能。
# 静态库最终要被链接进 liblame_jni.so，必须开 PIC（NDK 默认开启，这里显式保证）。
set_target_properties(lame PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_options(lame PRIVATE -O2 -w -fPIC)

find_library(log-lib log)

# ---------------------------------------------------------------------------
# JNI 桥接层：把 PCM(short[]) 流式喂给 LAME，产出 MP3 字节流
# ---------------------------------------------------------------------------
add_library(lame_jni SHARED lame_jni.c)

target_include_directories(lame_jni PRIVATE ${LAME_DIR}/include)

target_link_libraries(lame_jni
        lame
        ${log-lib}
)
