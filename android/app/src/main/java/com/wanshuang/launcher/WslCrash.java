package com.wanshuang.launcher;

import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 晚霜启动器自有崩溃记录：先落一份带版本号和进程名的 wsl-crash.log。
 * 接管后直接打开自有崩溃 Activity，不再调用底包的 FatalErrorActivity。
 */
final class WslCrash {

    private WslCrash() {}

    static File file() {
        return new File(new File(Shell.externalRoot(), "logs"), "wsl-crash.log");
    }

    static void install() {
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
                public void uncaughtException(Thread t, Throwable e) {
                    write(t, e);
                    if (!openOwnCrash(t, e) && prev != null) {
                        prev.uncaughtException(t, e);
                    }
                }
            });
        } catch (Throwable ignored) {}
    }

    private static boolean openOwnCrash(Thread t, Throwable e) {
        try {
            Context c = Core.appContext();
            if (c == null) return false;
            Intent intent = new Intent(c, WslCrashActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
            intent.putExtra("thread", t.getName());
            c.startActivity(intent);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static void write(Thread t, Throwable e) {
        FileWriter writer = null;
        try {
            File f = file();
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            writer = new FileWriter(f, false);
            PrintWriter out = new PrintWriter(writer);
            out.println("WanshuangLauncher crash report");
            out.println("version: " + Core.VERSION_NAME);
            out.println("time: " + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()));
            out.println("process: " + currentProcessName());
            out.println("thread: " + (t == null ? "?" : t.getName()));
            out.println("---");
            e.printStackTrace(out);
            out.flush();
        } catch (Throwable ignored) {
        } finally {
            if (writer != null) try { writer.close(); } catch (Throwable ignored) {}
        }
    }

    static String currentProcessName() {
        try {
            int pid = android.os.Process.myPid();
            String name = "";
            for (android.app.ActivityManager.RunningAppProcessInfo info :
                    Core.appContext().getSystemService(android.app.ActivityManager.class).getRunningAppProcesses()) {
                if (info.pid == pid) { name = info.processName; break; }
            }
            return name;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    static void logLastCrash() {
        try {
            File f = file();
            if (f.exists()) Core.log("上次崩溃日志已保留: " + f.getAbsolutePath());
        } catch (Throwable ignored) {}
    }
}
