package org.lwjgl.glfw;

/**
 * 输入桥：native 实现在 libpojavexec.so 中（JNI_OnLoad 以 RegisterNatives 绑定到本类）。
 * 该类的全限定名由 native 层固定，不可更改。
 *
 * 游戏进程中的 LWJGL 使用同名的另一个类（来自 lwjgl-glfw-classes.jar），
 * 两个类属于不同 ClassLoader，但共享同一份 native 事件队列。
 */
public final class CallbackBridge {
    private CallbackBridge() {}

    public static final int EVENT_TYPE_CHAR = 1000;
    public static final int EVENT_TYPE_CHAR_MODS = 1001;
    public static final int EVENT_TYPE_CURSOR_ENTER = 1002;
    public static final int EVENT_TYPE_CURSOR_POS = 1003;
    public static final int EVENT_TYPE_FRAMEBUFFER_SIZE = 1004;
    public static final int EVENT_TYPE_KEY = 1005;
    public static final int EVENT_TYPE_MOUSE_BUTTON = 1006;
    public static final int EVENT_TYPE_SCROLL = 1007;
    public static final int EVENT_TYPE_WINDOW_SIZE = 1008;

    public static native void nativeSetUseInputStackQueue(boolean useStackQueue);

    public static native boolean nativeSendChar(char codepoint);

    public static native boolean nativeSendCharMods(char codepoint, int mods);

    public static native void nativeSendKey(int key, int scancode, int action, int mods);

    public static native void nativeSendCursorPos(float x, float y);

    public static native void nativeSendMouseButton(int button, int action, int mods);

    public static native void nativeSendScroll(double xoffset, double yoffset);

    public static native void nativeSendScreenSize(int width, int height);

    public static native boolean nativeSetInputReady(boolean ready);

    public static native void nativeSetGrabbing(boolean grabbing);

    /** 同步 GLFW 窗口属性（GLFW_VISIBLE / GLFW_HOVERED），切换前后台时需要。 */
    public static native void nativeSetWindowAttrib(int attrib, int value);

    public static native String nativeClipboard(int action, byte[] copy);

    // 以下静态方法由 native 层通过 GetStaticMethodID 反射调用，签名不可修改

    public interface GrabListener {
        void onGrabState(boolean grabbing);
    }

    public static volatile GrabListener grabListener;

    /** 剪贴板回调：action=0 读取，1 写入。 */
    public static String accessAndroidClipboard(int action, String copyDst) {
        return null;
    }

    /** 游戏是否锁定鼠标（进入第一人称视角模式）。 */
    public static void onGrabStateChanged(boolean grabbing) {
        GrabListener listener = grabListener;
        if (listener != null) listener.onGrabState(grabbing);
    }

    public static void onDirectInputEnable() {
    }
}
