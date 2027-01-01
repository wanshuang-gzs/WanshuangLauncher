package net.kdt.pojavlaunch;

/**
 * 运行层日志桥。native 实现在 libpojavexec.so 中，类名/方法名与 native 符号绑定。
 */
public final class Logger {
    private Logger() {}

    /** 重启日志：把 stdout/stderr 重定向到 logPath，并开始回调监听器。 */
    public static native void begin(String logPath);

    /** 追加一行日志（同时写入 latestlog 与监听器）。 */
    public static native void appendToLog(String text);

    /** 绑定日志监听器，传 null 解绑。 */
    public static native void setLogListener(eventLogListener listener);

    public interface eventLogListener {
        void onEventLogged(String text);
    }

    static {
        System.loadLibrary("pojavexec");
    }
}
