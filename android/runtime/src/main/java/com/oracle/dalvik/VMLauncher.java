package com.oracle.dalvik;

/**
 * JVM 启动入口。native 实现在 libpojavexec.so（LGPL/GPL 运行层）。
 * 该类的全限定名由 native 层固定，不可更改。
 */
public final class VMLauncher {
    private VMLauncher() {}

    /** 阻塞执行 JVM，直到游戏进程退出，返回退出码。必须在独立线程调用。 */
    public static native int launchJVM(String[] args);

    static {
        System.loadLibrary("pojavexec");
    }
}
