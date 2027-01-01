package net.kdt.pojavlaunch;

/**
 * AWT 输入桥（仅 Caciocavallo/Java GUI 模式需要，保留接口以匹配 native 符号）。
 */
public final class AWTInputBridge {
    private AWTInputBridge() {}

    public static final int EVENT_TYPE_CHAR = 1000;
    public static final int EVENT_TYPE_CURSOR_POS = 1003;
    public static final int EVENT_TYPE_KEY = 1005;
    public static final int EVENT_TYPE_MOUSE_BUTTON = 1006;

    public static native void nativeSendData(int type, int i1, int i2, int i3, int i4);

    public static native void nativeClipboardReceived(String data, String mimeTypeSub);

    public static native void nativeMoveWindow(int xoff, int yoff);

    static {
        System.loadLibrary("pojavexec_awt");
    }
}
