package com.bytedance.android.bytehook;

/**
 * ByteHook 的 Java 侧桥接类：libbytehook.so 的 JNI_OnLoad 会 FindClass 本类并 RegisterNatives。
 * 方法签名必须与字节码里注册的 10 个 native 方法完全一致，否则 JNI_OnLoad 返回 JNI_ERR。
 */
public class ByteHook {
    public static native String nativeGetVersion();
    public static native int nativeInit(int mode, boolean debug);
    public static native int nativeAddIgnore(String name);
    public static native int nativeGetMode();
    public static native boolean nativeGetDebug();
    public static native void nativeSetDebug(boolean debug);
    public static native boolean nativeGetRecordable();
    public static native void nativeSetRecordable(boolean recordable);
    public static native String nativeGetRecords(int limit);
    public static native String nativeGetArch();
}