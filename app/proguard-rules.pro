# JNI 方法名不能被混淆/裁剪，否则 MP3 编码会抛 UnsatisfiedLinkError
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.example.vadrecorder.audio.Lame { *; }
