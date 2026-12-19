package com.movtery.zalithlauncher.bridge;

/** JVM 日志桥（由 libpojavexec 调用） */
public final class LoggerBridge {
    public interface EventLogListener {
        void onEventLogged(String str);
    }

    static {
        System.loadLibrary("pojavexec");
    }

    public static native void append(String str);
    public static native void setListener(EventLogListener listener);
    public static native void start(String path);

    public static void appendInfo(String str) {
        append("▷ " + str);
    }

    public static void appendTitle(String str) {
        append("==================== " + str + " ====================");
    }
}