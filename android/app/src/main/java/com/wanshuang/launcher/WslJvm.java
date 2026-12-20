package com.wanshuang.launcher;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Build;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 客户端：把安装器交给 {@link WslJvmService}（独立进程 :wsljvm）跑，
 * 自己负责盯日志、看门狗和事后取证。
 *
 * 和 {@link InstallerJvm} 的区别：不再借用底包的 JvmService/Launcher，
 * 因此不会带上 cacio AWT 参数、LWJGL 与渲染插件；一旦仍然静默死亡，
 * 这里会把 logcat crash buffer（Fatal signal + backtrace）和
 * JVM 的 hs_err 一起捞出来，直接定位到具体 so。
 */
final class WslJvm {

    static final String SERVICE = "com.wanshuang.launcher.WslJvmService";
    static final String PROCESS_SUFFIX = ":wsljvm";

    static final int ERR_NOT_STARTED = Integer.MIN_VALUE;
    static final int ERR_NO_CODE = -3;
    static final int ERR_TIMEOUT = -4;

    /** 服务起来后多久还看不到 :wsljvm 进程就报警 */
    private static final long WARN_NO_PROCESS_MS = 15_000L;
    /** 多久还看不到进程就判定服务没起来 */
    private static final long GIVE_UP_NO_PROCESS_MS = 60_000L;
    /** 安装器零输出多久提醒一次 */
    private static final long STALL_WARN_MS = 120_000L;

    interface Log { void log(String msg); }

    private WslJvm() {}

    static File logFile() {
        return new File(Shell.externalRoot(), WslJvmService.LOG_NAME);
    }

    private static File exitFile() {
        return new File(Shell.externalRoot(), "wsl_jvm_exit.txt");
    }

    private static File hsErrFile() {
        return new File(Shell.externalRoot(), "hs_err_wsl.log");
    }

    /**
     * @return 安装器退出码（>=0 或 <0 的真实退出码）；或 ERR_* 常量
     */
    static int run(String javaPath, File jar, File mcDir, String mirror, Log out, long timeoutMs) {
        long t0 = System.currentTimeMillis();
        File log = logFile();
        try { if (log.exists()) log.delete(); } catch (Throwable ignored) {}
        try { if (exitFile().exists()) exitFile().delete(); } catch (Throwable ignored) {}
        try { if (hsErrFile().exists()) hsErrFile().delete(); } catch (Throwable ignored) {}

        Intent probe = new Intent();
        probe.setClassName(Core.ctx.getPackageName(), SERVICE);
        ResolveInfo ri = null;
        try {
            ri = Core.ctx.getPackageManager().resolveService(probe, 0);
        } catch (Throwable ignored) {}
        if (ri == null) {
            log(out, "清单里没有 JVM 宿主服务，回退");
            return ERR_NOT_STARTED;
        }

        Intent it = new Intent();
        it.setClassName(Core.ctx.getPackageName(), SERVICE);
        it.putExtra(WslJvmService.EXTRA_JAVA, javaPath);
        it.putExtra(WslJvmService.EXTRA_JAR, jar.getAbsolutePath());
        it.putExtra(WslJvmService.EXTRA_MC, mcDir.getAbsolutePath());
        if (mirror != null && !mirror.trim().isEmpty()) it.putExtra(WslJvmService.EXTRA_MIRROR, mirror.trim());
        try {
            if (Build.VERSION.SDK_INT >= 26) Core.ctx.startForegroundService(it);
            else Core.ctx.startService(it);
        } catch (Throwable t) {
            log(out, "JVM 宿主服务启动失败: " + t);
            return ERR_NOT_STARTED;
        }
        log(out, "已启动独立 JVM 宿主进程（" + PROCESS_SUFFIX + "），等待安装器输出...");

        long deadline = t0 + timeoutMs;
        long pos = 0L;
        String pending = "";
        Integer code = null;
        boolean sawOutput = false;
        long lastGrowth = System.currentTimeMillis();
        long lastStallWarn = 0;
        long diedAt = 0;
        boolean warned = false;
        int lastPid = -1;

        while (System.currentTimeMillis() < deadline) {
            long[] np = new long[]{pos};
            String chunk = readNew(log, np);
            pos = np[0];
            if (!chunk.isEmpty()) {
                lastGrowth = System.currentTimeMillis();
                pending += chunk;
                String[] res = flushLines(pending, out);
                pending = res[0];
                if (res[1].equals("1")) sawOutput = true;
            }
            if (code == null) {
                Integer fc = readInt(exitFile());
                if (fc != null) code = fc;
            }
            if (code != null) break;

            long now = System.currentTimeMillis();
            int pid = pidOf(PROCESS_SUFFIX);
            if (pid > 0) lastPid = pid;
            boolean alive = pid > 0;
            if (!alive) {
                if (diedAt == 0) diedAt = now;
                if (now - diedAt > 2500L) break;
            } else {
                diedAt = 0;
                if (!sawOutput && !warned && now - t0 > WARN_NO_PROCESS_MS) {
                    warned = true;
                    log(out, "JVM 宿主进程已起来，但安装器还没有任何输出，继续等待...");
                }
            }
            if (!sawOutput && now - t0 > GIVE_UP_NO_PROCESS_MS && !alive) {
                log(out, "JVM 宿主服务没有启动（60 秒内没看到进程）");
                return ERR_NOT_STARTED;
            }
            if (now - lastGrowth > STALL_WARN_MS && now - lastStallWarn > STALL_WARN_MS) {
                lastStallWarn = now;
                log(out, "安装器 " + ((now - lastGrowth) / 1000L) + " 秒没有新输出"
                        + (alive ? "（进程还在跑）" : "（进程已不在）"));
            }
            try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
        }

        // 收尾：把日志读干净
        long[] np2 = new long[]{pos};
        String tail = readNew(log, np2);
        if (!tail.isEmpty()) {
            pending += tail;
            flushLines(pending, out);
        }
        if (code == null) code = readInt(exitFile());

        if (code == null) {
            log(out, "JVM 进程已退出，但没拿到退出码 —— 采集崩溃现场");
            dumpCrash(out, lastPid);
            if (System.currentTimeMillis() >= deadline) {
                log(out, "安装器等待超时（15 分钟）");
                return ERR_TIMEOUT;
            }
            return ERR_NO_CODE;
        }
        log(out, "安装器退出码: " + code);
        if (code != 0) dumpCrash(out, lastPid);
        return code;
    }

    /** 崩溃取证：hs_err + logcat crash buffer + 本进程 main buffer */
    private static void dumpCrash(Log out, int pid) {
        File hs = hsErrFile();
        if (hs.isFile() && hs.length() > 0) {
            log(out, "找到 JVM 崩溃报告 hs_err_wsl.log（前 40 行）:");
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(hs), StandardCharsets.UTF_8))) {
                String line;
                int n = 0;
                while ((line = r.readLine()) != null && n++ < 40) {
                    if (!line.trim().isEmpty()) log(out, "  hs: " + clip(line, 200));
                }
            } catch (Throwable ignored) {}
        } else {
            log(out, "没有 hs_err 报告（说明死在 JVM 自身的信号处理安装之前）");
        }

        String crash = exec(new String[]{"/system/bin/logcat", "-d", "-v", "time", "-b", "crash", "-t", "400"}, 96 * 1024);
        printFiltered(out, crash, "crash", 60);

        if (pid > 0) {
            String main = exec(new String[]{"/system/bin/logcat", "-d", "-v", "time", "-b", "main",
                    "-t", "800", "--pid=" + pid}, 128 * 1024);
            printFiltered(out, main, "logcat", 50);
        }
    }

    private static void printFiltered(Log out, String text, String tag, int maxLines) {
        if (text == null || text.trim().isEmpty()) {
            log(out, tag + ": 没有可用日志（系统限制读取其他进程日志时属正常）");
            return;
        }
        int shown = 0;
        int total = 0;
        for (String line : text.split("\n")) {
            String l = line.trim();
            if (l.isEmpty()) continue;
            total++;
            if (!interesting(l)) continue;
            if (shown >= maxLines) continue;
            shown++;
            log(out, tag + ": " + clip(l, 220));
        }
        if (shown == 0) log(out, tag + ": 共 " + total + " 行，没有命中崩溃关键词");
    }

    private static boolean interesting(String l) {
        String s = l.toLowerCase();
        return s.contains("fatal signal") || s.contains("signal 11") || s.contains("signal 6")
                || s.contains("signal 7") || s.contains("signal 4") || s.contains("backtrace")
                || s.contains(">>> ") || s.contains("#0") || s.contains("#1") || s.contains("#2")
                || s.contains("libjvm") || s.contains("libjli") || s.contains("libpojavexec")
                || s.contains("libc.so") || s.contains("abort") || s.contains("cmdline")
                || s.contains("wsljvm") || s.contains("crash_dump") || s.contains("tombstone")
                || s.contains("jli_launch") || s.contains("java");
    }

    private static String exec(String[] cmd, int maxBytes) {
        Process p = null;
        try {
            p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            try (InputStream is = p.getInputStream()) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = is.read(buf)) > 0) {
                    if (bos.size() < maxBytes) bos.write(buf, 0, Math.min(n, maxBytes - bos.size()));
                }
            }
            try { p.waitFor(); } catch (Throwable ignored) {}
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        } finally {
            if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
        }
    }

    private static Integer readInt(File f) {
        if (f == null || !f.isFile()) return null;
        try {
            byte[] b = new byte[(int) Math.min(f.length(), 32)];
            try (FileInputStream in = new FileInputStream(f)) {
                if (in.read(b) <= 0) return null;
            }
            return Integer.valueOf(new String(b, StandardCharsets.UTF_8).trim());
        } catch (Throwable t) {
            return null;
        }
    }

    /** 返回 {剩余尾巴, "1" 表示本次吐出了真实行} */
    private static String[] flushLines(String pending, Log out) {
        int idx;
        boolean any = false;
        while ((idx = pending.indexOf('\n')) >= 0) {
            String line = pending.substring(0, idx).replace("\r", "").trim();
            pending = pending.substring(idx + 1);
            if (line.isEmpty()) continue;
            if (line.startsWith(WslJvmService.MARK)) continue;
            any = true;
            log(out, clip(line, 300));
        }
        return new String[]{pending, any ? "1" : "0"};
    }

    private static String clip(String s, int max) {
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    private static String readNew(File f, long[] pos) {
        if (f == null || !f.isFile()) return "";
        long len = f.length();
        if (len <= pos[0]) {
            if (len < pos[0]) pos[0] = 0;
            return "";
        }
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(pos[0]);
            long n = Math.min(len - pos[0], 256 * 1024);
            byte[] buf = new byte[(int) n];
            raf.readFully(buf);
            pos[0] = pos[0] + n;
            return new String(buf, StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return "";
        }
    }

    @SuppressWarnings("deprecation")
    private static int pidOf(String suffix) {
        try {
            ActivityManager am = (ActivityManager) Core.ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return 1;
            List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            if (ps == null) return 1;
            String target = Core.ctx.getPackageName() + suffix;
            for (ActivityManager.RunningAppProcessInfo p : ps) {
                if (target.equals(p.processName)) return p.pid;
            }
            return 0;
        } catch (Throwable t) {
            return 1;
        }
    }

    private static void log(Log out, String msg) {
        if (out != null) {
            // 调用方的 Reporter 本身就会落盘，这里不再重复写一遍
            try { out.log(msg); } catch (Throwable ignored) {}
            return;
        }
        try { Core.log(msg); } catch (Throwable ignored) {}
    }
}
