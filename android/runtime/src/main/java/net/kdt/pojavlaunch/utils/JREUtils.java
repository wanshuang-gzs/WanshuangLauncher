package net.kdt.pojavlaunch.utils;

import android.content.Context;

/**
 * 运行层 JNI 入口。native 实现在 libpojavexec.so / libexithook.so（开源运行层）。
 * 类名与方法签名由 native 符号固定，不可更改。
 */
public final class JREUtils {
    private JREUtils() {}

    public static native int chdir(String path);

    public static native boolean dlopen(String libPath);

    public static native void setLdLibraryPath(String ldLibraryPath);

    /** 绑定 Android Surface 到运行层（ANativeWindow）。 */
    public static native void setupBridgeWindow(Object surface);

    public static native void releaseBridgeWindow();

    /** 安装 exit / chmod 钩子，必须在启动 JVM 前调用。 */
    public static native void initializeHooks();

    /** 注册退出回调（native 会查找 net.kdt.pojavlaunch.ExitActivity）。 */
    public static native void setupExitMethod(Context context);

    public static native int[] renderAWTScreenFrame();

    public static native void setupBridgeSurfaceAWT(long surface);

    public static native int executeBinary(String[] argv);

    public static native int executeForkedBinary(String[] argv);

    static {
        // 调试：暂不加载 exithook（其依赖的 bytehook 1.0.9 在 Android 16 上可能触发指针标签截断崩溃）
        System.loadLibrary("pojavexec");
        // 注：libpojavexec_awt 仅用于上游的 AWT/Java-GUI 模式，其 JNI_OnLoad 会查找
        // net.kdt.pojavlaunch.MainActivity。本启动器走直接 Surface + GLFW 通道，无需加载。
    }
}
