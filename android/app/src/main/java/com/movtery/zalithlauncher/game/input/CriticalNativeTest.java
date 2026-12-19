package com.movtery.zalithlauncher.game.input;

import dalvik.annotation.optimization.CriticalNative;

/** libpojavexec 探测 CriticalNative 优化是否可用时的占位类。 */
public class CriticalNativeTest {
    public static void invokeTest() {
        // 故意留空：不触发 native 调用，仅让 JNI_OnLoad 的探测流程正常返回
    }

    @CriticalNative
    public static native void testCriticalNative(int i, int i2);
}