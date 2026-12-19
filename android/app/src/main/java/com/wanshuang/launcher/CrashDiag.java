package com.wanshuang.launcher;

/**
 * 进程内 JVM 崩溃诊断：libwsldiag.so 是自研的极小 aarch64 ELF（零 DT_NEEDED、纯系统调用），
 * 安装 SIGABRT/SIGSEGV/SIGBUS/SIGILL/SIGFPE/SIGTRAP 的原生信号处理器到独立信号栈，
 * 崩溃时把信号号、si_code、si_addr、ucontext 寄存器现场追加写入 wsl-launcher.log，
 * 等待约 2 秒让原生日志管道（LoggerBridge）把 HotSpot fatal 报告刷出来后再退出进程。
 */
public final class CrashDiag {
    private CrashDiag() {}

    static {
        System.loadLibrary("wsldiag");
    }

    /**
     * @param logPath 日志文件绝对路径（追加写入）
     */
    public static native void install(String logPath);

    /**
     * 把最近一次 install() 覆盖前保存的原信号处理器恢复回去。
     * libpojavexec 会重置 1..64 号信号；看门狗窗口结束后必须恢复，否则会覆盖 HotSpot 自己装的 SIGSEGV 处理器。
     */
    public static native void restore();

    /** 把当前线程 x29 帧链上的返回地址按 8 字节小端追加写入 path（用于定位是谁调了 exit）。 */
    public static native void dumpFrames(String path);
}