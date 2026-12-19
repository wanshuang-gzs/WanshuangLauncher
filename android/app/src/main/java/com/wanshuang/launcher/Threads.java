package com.wanshuang.launcher;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 线程池：网络/安装类任务并发执行，避免占用 UI 线程。 */
final class Threads {
    private static ExecutorService io;

    static synchronized ExecutorService io() {
        if (io == null) io = Executors.newFixedThreadPool(16);
        return io;
    }

    /** 资源下载用小并发，避免把镜像打挂。 */
    static synchronized ExecutorService downloads() {
        return io();
    }
}