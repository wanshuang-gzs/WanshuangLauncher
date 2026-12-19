package com.movtery.zalithlauncher.bridge;

import android.content.Context;

/**
 * Pojav 式图形桥：签名与 libpojavexec.so / libpojavexec_awt.so 的 JNI 导出严格对应。
 */
public final class ZLBridge {
    public static final int EVENT_TYPE_CHAR = 1000;
    public static final int EVENT_TYPE_CURSOR_POS = 1003;
    public static final int EVENT_TYPE_KEY = 1005;
    public static final int EVENT_TYPE_MOUSE_BUTTON = 1006;

    /** 分步显式加载，便于在崩溃前留下检查点日志。 */
    public static void loadNative() {
        com.wanshuang.launcher.Core.log("[图形桥] loadLibrary pojavexec ...");
        System.loadLibrary("pojavexec");
        com.wanshuang.launcher.Core.log("[图形桥] loadLibrary pojavexec 完成");
        com.wanshuang.launcher.Core.log("[图形桥] loadLibrary pojavexec_awt ...");
        System.loadLibrary("pojavexec_awt");
        com.wanshuang.launcher.Core.log("[图形桥] loadLibrary pojavexec_awt 完成");
    }

    public static native int chdir(String str);
    public static native void clipboardReceived(String str, String str2);
    public static native boolean dlopen(String str);
    public static native long getJavaVMPointer();
    public static native void initializeGameExitHook();
    public static native String jObjectToString(Object obj);
    public static native void moveWindow(int i, int i2);
    public static native void releaseBridgeWindow();
    public static native int[] renderAWTScreenFrame();
    public static native void sendInputData(int i, int i2, int i3, int i4, int i5);
    public static native void setLdLibraryPath(String str);
    public static native void setupBridgeWindow(Object obj);
    public static native void setupExitMethod(Context context);

    public static void sendChar(char c) {
        sendInputData(EVENT_TYPE_CHAR, c, 0, 0, 0);
    }

    public static void sendKey(char c, int keycode) {
        sendInputData(EVENT_TYPE_KEY, c, keycode, 1, 0);
        sendInputData(EVENT_TYPE_KEY, c, keycode, 0, 0);
    }

    public static void sendKey(char c, int keycode, int action) {
        sendInputData(EVENT_TYPE_KEY, c, keycode, action, 0);
    }

    public static void sendMousePos(int x, int y) {
        sendInputData(EVENT_TYPE_CURSOR_POS, x, y, 0, 0);
    }

    public static void sendMousePress(int button) {
        sendMousePress(button, true);
        sendMousePress(button, false);
    }

    public static void sendMousePress(int button, boolean down) {
        sendInputData(EVENT_TYPE_MOUSE_BUTTON, button, down ? 1 : 0, 0, 0);
    }
}