package com.wanshuang.launcher;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.os.Build;

import java.io.File;
import java.io.RandomAccessFile;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 用底包 ZalithLauncher2 的 :jvm 服务跑安装器。
 *
 * 为什么不再 exec：Android 10+ 的 SELinux 不给 app_data_file 执行位，
 * 哪怕 chmod 755 也报 error=13；借 linker64 加载虽然能进 java 启动器，
 * 但 libjli 内部还会再 exec 一次自身，同样 EACCES（日志里那句
 * "Error: trying to exec .../bin/java" 就是它打的）。
 * 底包的 JvmService 走的是 Pojavexec 的进程内 JVM（JLI_Launch +
 * 已预加载的 libjli/libjvm），全程没有 exec，是本机唯一验证过的路径。
 *
 * 这一版加了看门狗：服务没起来、进程死掉、日志长时间不动都会被点名，
 * 不会再无声无息地卡在进度条上等到 15 分钟超时。
 */
final class InstallerJvm {

    /** 清单里注册的组件名（apktool 解码出来的真实运行名，不会被混淆） */
    static final String JVM_SERVICE = "com.movtery.zalithlauncher.game.download.jvm_server.JvmService";
    static final String KEY_ARGS = "service.jvm.args";
    static final String KEY_JRE = "service.jre.name";
    static final String KEY_HOME = "service.user.home";
    static final String KEY_SUMMARY = "service.post.summary";
    /** 底包约定的退出码回传端口（JvmService.sendCode） */
    static final int PORT = 53151;

    /** 服务压根没起来，调用方应回退到旧的 exec 方式 */
    static final int ERR_NOT_STARTED = Integer.MIN_VALUE;
    /** 服务跑完了但没收到退出码 */
    static final int ERR_NO_CODE = -3;
    /** 等待超时 */
    static final int ERR_TIMEOUT = -4;

    /** 服务启动后多久还看不到 :jvm 进程就报警 */
    private static final long WARN_NO_PROCESS_MS = 15_000L;
    /** 多久还看不到 :jvm 进程就判定服务没起来（回退旧方式） */
    private static final long GIVE_UP_NO_PROCESS_MS = 60_000L;
    /** 日志多久不动就提醒一次（安装器下载依赖时可能长时间没输出） */
    private static final long STALL_WARN_MS = 120_000L;

    interface Log { void log(String msg); }

    private InstallerJvm() {}

    /** JVM 日志文件（底包 LoggerBridge 固定写这里） */
    static File logFile() {
        return new File(Shell.externalRoot(), "latest_process.log");
    }

    /**
     * 在 :jvm 进程里跑一段 java 命令行。
     *
     * @param javaPath 用来推导 JRE 名（Internal-17 等），传给底包由它自己拼 bin/java
     * @param args     除 java 本体之外的全部参数（路径已加引号，底包按引号安全切分）
     * @return 安装器退出码；见上面几个 ERR_ 常量
     */
    static int run(String javaPath, String args, Log out, long timeoutMs) {
        long t0 = System.currentTimeMillis();
        File log = logFile();
        try { if (log.exists()) log.delete(); } catch (Throwable ignored) {}

        String comp = resolveService(out);

        DatagramSocket sock = null;
        try {
            sock = new DatagramSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT));
            sock.setSoTimeout(300);
        } catch (Throwable t) {
            if (sock != null) { try { sock.close(); } catch (Throwable ignored) {} }
            sock = null;
            log(out, "退出码端口 " + PORT + " 被占用，改用进程存活状态判断安装结果");
        }

        try {
            Intent it = new Intent();
            it.setClassName(Core.ctx.getPackageName(), JVM_SERVICE);
            it.putExtra(KEY_ARGS, args);
            String jre = Shell.runtimeNameFromPath(javaPath);
            if (jre != null && !jre.isEmpty()) it.putExtra(KEY_JRE, jre);
            it.putExtra(KEY_HOME, Shell.externalRoot().getAbsolutePath());
            it.putExtra(KEY_SUMMARY, "正在安装游戏加载器");
            try {
                if (Build.VERSION.SDK_INT >= 26) Core.ctx.startForegroundService(it);
                else Core.ctx.startService(it);
            } catch (Throwable t) {
                log(out, "内核 JVM 服务启动失败: " + t);
                return ERR_NOT_STARTED;
            }
            log(out, "已请求内核 JVM 服务（" + (comp == null ? JVM_SERVICE : comp) + "，JRE="
                    + (jre == null ? "默认" : jre) + "），等待安装器输出...");

            long deadline = t0 + timeoutMs;
            long pos = 0L;
            String pending = "";
            Integer code = null;
            boolean sawLog = false;
            long lastGrowth = System.currentTimeMillis();
            long lastStallWarn = 0;
            long diedAt = 0;
            boolean warnedNoProcess = false;
            File kernelLog = null;
            long kernelPos = 0;
            int kernelLines = 0;

            while (System.currentTimeMillis() < deadline) {
                // 1) 安装器 stdout
                long[] np = new long[]{pos};
                String chunk = readNew(log, np);
                pos = np[0];
                if (!chunk.isEmpty()) {
                    sawLog = true;
                    lastGrowth = System.currentTimeMillis();
                    pending += chunk;
                    pending = flushLines(pending, out);
                }
                // 2) 内核自己的进程日志（JvmService 崩溃原因写这里）
                if (kernelLog == null) {
                    kernelLog = newestKernelLog(t0);
                    if (kernelLog != null) {
                        kernelPos = 0;
                        log(out, "发现内核进程日志: " + kernelLog.getName());
                    }
                }
                if (kernelLog != null && kernelLog.isFile()) {
                    long[] kp = new long[]{kernelPos};
                    String kc = readNew(kernelLog, kp);
                    kernelPos = kp[0];
                    if (!kc.isEmpty()) {
                        String[] lines = kc.split("\n");
                        for (String line : lines) {
                            String l = line.replace("\r", "").trim();
                            if (l.isEmpty()) continue;
                            if (kernelLines >= 400) break;
                            kernelLines++;
                            log(out, "内核: " + (l.length() > 300 ? l.substring(0, 300) : l));
                        }
                    }
                }
                // 3) 退出码
                if (sock != null) {
                    try {
                        byte[] buf = new byte[64];
                        DatagramPacket p = new DatagramPacket(buf, buf.length);
                        sock.receive(p);
                        String s = new String(p.getData(), 0, p.getLength(), StandardCharsets.UTF_8).trim();
                        try { code = Integer.parseInt(s); } catch (Throwable ignored) {}
                        if (code != null) break;
                    } catch (SocketTimeoutException ignored) {
                    } catch (Throwable ignored) {}
                }
                // 4) 进程存活看门狗
                long now = System.currentTimeMillis();
                boolean alive = jvmAlive();
                if (!alive) {
                    if (diedAt == 0) diedAt = now;
                    // 进程已经退出：等 3 秒把日志和退出码收干净再收工
                    if (now - diedAt > 3000L) {
                        if (code == null) log(out, "内核 JVM 进程已退出（未回传退出码）");
                        break;
                    }
                } else {
                    diedAt = 0;
                    if (!sawLog && !warnedNoProcess && now - t0 > WARN_NO_PROCESS_MS) {
                        warnedNoProcess = true;
                        log(out, "内核 JVM 进程已起来，但安装器还没有任何输出，继续等待...");
                    }
                }
                if (!sawLog && now - t0 > GIVE_UP_NO_PROCESS_MS && !alive) {
                    log(out, "内核 JVM 服务没有启动（60 秒内没看到 :jvm 进程）");
                    return ERR_NOT_STARTED;
                }
                if (now - lastGrowth > STALL_WARN_MS && now - lastStallWarn > STALL_WARN_MS) {
                    lastStallWarn = now;
                    log(out, "安装器 " + ((now - lastGrowth) / 1000L) + " 秒没有新输出"
                            + (alive ? "（进程还在跑，可能在下载 Forge 依赖）" : "（进程已不在）"));
                }
                try { Thread.sleep(250L); } catch (InterruptedException ignored) {}
            }
            // 收尾
            long[] np2 = new long[]{pos};
            String tail = readNew(log, np2);
            if (!tail.isEmpty()) {
                pending += tail;
                flushLines(pending, out);
            }
            if (code != null) {
                log(out, "安装器退出码: " + code);
                return code;
            }
            if (System.currentTimeMillis() >= deadline) {
                log(out, "安装器等待超时（15 分钟），可强制停止应用后重试");
                return ERR_TIMEOUT;
            }
            return ERR_NO_CODE;
        } finally {
            if (sock != null) { try { sock.close(); } catch (Throwable ignored) {} }
        }
    }

    /** 把 pending 里完整的行吐出去，返回剩下没换行的尾巴 */
    private static String flushLines(String pending, Log out) {
        int idx;
        while ((idx = pending.indexOf('\n')) >= 0) {
            String line = pending.substring(0, idx).replace("\r", "").trim();
            pending = pending.substring(idx + 1);
            if (!line.isEmpty()) log(out, line.length() > 300 ? line.substring(0, 300) : line);
        }
        return pending;
    }

    /** 包管理器确认组件是否真的存在（混淆/清单不同步时能立刻看出来） */
    private static String resolveService(Log out) {
        try {
            Intent probe = new Intent();
            probe.setClassName(Core.ctx.getPackageName(), JVM_SERVICE);
            ResolveInfo ri = Core.ctx.getPackageManager().resolveService(probe, 0);
            if (ri == null) {
                log(out, "警告: 清单里没找到内核 JVM 服务组件，将直接回退旧方式");
                return null;
            }
            return ri.serviceInfo.name;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 找 :jvm 进程新产生的日志文件（底包 Logger 按进程名落盘） */
    private static File newestKernelLog(long since) {
        try {
            File dir = new File(Shell.externalRoot(), "logs");
            File[] fs = dir.listFiles();
            if (fs == null) return null;
            File best = null;
            for (File f : fs) {
                String n = f.getName();
                if (!n.startsWith("log_") || !n.contains("_jvm")) continue;
                if (f.lastModified() < since - 10_000L) continue;
                if (best == null || f.lastModified() > best.lastModified()) best = f;
            }
            return best;
        } catch (Throwable t) {
            return null;
        }
    }

    /** :jvm 进程是否还在跑 */
    @SuppressWarnings("deprecation")
    private static boolean jvmAlive() {
        try {
            ActivityManager am = (ActivityManager) Core.ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return true;
            List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
            if (ps == null) return true;
            String target = Core.ctx.getPackageName() + ":jvm";
            for (ActivityManager.RunningAppProcessInfo p : ps) {
                if (target.equals(p.processName)) return true;
            }
            return false;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 读 [pos, EOF) 的新增内容，并把 pos 前推 */
    private static String readNew(File f, long[] pos) {
        if (f == null || !f.isFile()) return "";
        long len = f.length();
        if (len <= pos[0]) {
            if (len < pos[0]) pos[0] = 0; // 文件被截断重写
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

    private static void log(Log out, String msg) {
        if (out != null) {
            try { out.log(msg); } catch (Throwable ignored) {}
        }
        try { Core.log(msg); } catch (Throwable ignored) {}
    }
}
