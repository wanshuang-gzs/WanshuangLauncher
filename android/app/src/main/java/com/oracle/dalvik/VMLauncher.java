package com.oracle.dalvik;

/** 进程内 JVM 启动入口（由 libpojavexec.so 实现）。args[0] 为 java 可执行文件路径。 */
public final class VMLauncher {
    private VMLauncher() {}

    public static native int launchJVM(String[] args);
}