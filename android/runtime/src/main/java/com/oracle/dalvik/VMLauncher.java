package com.oracle.dalvik;

import java.util.Arrays;
import java.util.jar.JarFile;
import java.util.jar.Manifest;

/**
 * JVM 启动入口。native 实现在自研 libwslcore.so：通过 JNI_CreateJavaVM 拉起内置 JRE 的
 * libjvm.so 并调用主类 main(String[])。
 * 该类的全限定名由 native 层固定，不可更改。
 */
public final class VMLauncher {
    private VMLauncher() {}

    /**
     * 阻塞执行 JVM，直到游戏进程退出，返回退出码。必须在独立线程调用。
     * 参数与 java 命令行一致：argv[0] 固定为 "java"。
     */
    public static int launchJVM(String[] args) {
        return launchJVM0(expandJar(args));
    }

    /** JNI 宿主只认 -cp/主类，这里把 `-jar x.jar` 展开成 `-cp x.jar Main-Class`。 */
    private static String[] expandJar(String[] args) {
        if (args == null) return null;
        int jarIdx = -1;
        for (int i = 1; i < args.length; i++) {
            if ("-jar".equals(args[i])) {
                jarIdx = i;
                break;
            }
        }
        if (jarIdx < 0 || jarIdx + 1 >= args.length) return args;
        String jarPath = args[jarIdx + 1];
        String mainClass = null;
        try (JarFile jf = new JarFile(jarPath)) {
            Manifest mf = jf.getManifest();
            if (mf != null) mainClass = mf.getMainAttributes().getValue("Main-Class");
        } catch (Throwable ignored) {}
        if (mainClass == null || mainClass.trim().isEmpty()) return args;
        String[] out = new String[args.length + 2];
        int k = 0;
        for (int i = 0; i < jarIdx; i++) out[k++] = args[i];
        out[k++] = "-cp";
        out[k++] = jarPath;
        out[k++] = mainClass.trim();
        for (int i = jarIdx + 2; i < args.length; i++) out[k++] = args[i];
        return Arrays.copyOf(out, k);
    }

    private static native int launchJVM0(String[] args);

    static {
        System.loadLibrary("wslcore");
    }
}
