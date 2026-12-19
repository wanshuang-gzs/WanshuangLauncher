package org.lwjgl.glfw;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.util.Log;

import java.nio.ByteBuffer;

import dalvik.annotation.optimization.CriticalNative;

/**
 * ART 侧的 CallbackBridge 桩：
 * 1) libpojavexec.so 的 JNI_OnLoad 会 FindClass 本类，缓存回调方法并 RegisterNatives 下面的 native 输入方法；
 * 2) 方法名/签名/修饰符/@CriticalNative 必须与 Zalith classes3.dex 中的声明完全一致，否则 RegisterNatives
 *    会抛 NoSuchMethodError 导致 loadLibrary 失败；
 * 3) 真正跑在 HotSpot 里的 org.lwjgl.glfw.CallbackBridge 来自 lwjgl-3.4.1-merged-modules.jar，与此类无关。
 */
public class CallbackBridge {
    private static final String TAG = "WSLCallbackBridge";
    private static final int CLIPBOARD_COPY = 2000;
    private static final int CLIPBOARD_PASTE = 2001;
    private static final int CLIPBOARD_OPEN = 2002;

    // ── 原生（libpojavexec 实现）──
    public static native int getCurrentFps();
    private static native ByteBuffer nativeCreateGamepadAxisBuffer();
    private static native ByteBuffer nativeCreateGamepadButtonBuffer();

    @CriticalNative
    private static native void nativeResetInputState();

    @CriticalNative
    private static native boolean nativeSendChar(char c);

    @CriticalNative
    private static native boolean nativeSendCharMods(char c, int i);

    @CriticalNative
    private static native void nativeSendCursorPos(float x, float y);

    @CriticalNative
    private static native void nativeSendKey(int key, int scancode, int action, int mods);

    @CriticalNative
    private static native void nativeSendMouseButton(int button, int action, int mods);

    @CriticalNative
    private static native void nativeSendScreenSize(int width, int height);

    @CriticalNative
    private static native void nativeSendScroll(double x, double y);

    public static native void nativeSetGrabbing(boolean grabbed);

    @CriticalNative
    public static native void nativeSetUseInputStackQueue(boolean use);

    public static native void nativeSetWindowAttrib(int attrib, int value);

    // ── 原生调用 Java 的回调（JNI_OnLoad 用 GetMethodID 缓存）──
    public static String accessAndroidClipboard(int action, String data) {
        try {
            Context c = com.movtery.zalithlauncher.bridge.ZLNativeInvoker.appContext;
            if (c == null) return "";
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return "";
            if (action == CLIPBOARD_COPY) {
                if (data != null) cm.setPrimaryClip(ClipData.newPlainText("wsl", data));
                return null;
            }
            if (action == CLIPBOARD_PASTE) {
                if (cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) return "";
                CharSequence t = cm.getPrimaryClip().getItemAt(0).getText();
                return t == null ? "" : t.toString();
            }
            return null;
        } catch (Throwable t) {
            return "";
        }
    }

    public static void onGrabStateChanged(boolean grabbed) {
        Log.d(TAG, "onGrabStateChanged " + grabbed);
    }

    public static void onCursorShapeChanged(int shape) {
        Log.d(TAG, "onCursorShapeChanged " + shape);
    }

    public static void onGraphicOutput() {
        Log.d(TAG, "onGraphicOutput");
    }

    public static void onDirectInputEnable() {
        Log.d(TAG, "onDirectInputEnable");
    }

    public static boolean notifyLauncher(int what, int[] args) {
        return false;
    }
}