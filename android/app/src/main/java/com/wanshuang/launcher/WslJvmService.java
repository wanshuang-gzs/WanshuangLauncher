package com.wanshuang.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.Process;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 我们自己的进程内 JVM 宿主（独立进程 :wsljvm）。
 *
 * 为什么不用底包的 JvmService / VMActivity：它们的 Launcher 会强制塞入
 * cacio AWT 引擎参数、LWJGL natives、渲染插件，并且走 exitTrap + UDP 回传；
 * 实测在 :jvm 进程里 JLI_Launch 一进去就静默死亡（连一行 stderr 都没有）。
 * 这里只做最小集合：加载 pojavexec → 设置 LD 路径 → dlopen JRE 核心库 →
 * chdir → VMLauncher.launchJVM，不带任何 AWT/渲染参数，每一步都写日志。
 */
public final class WslJvmService extends Service {

    static final String EXTRA_JAVA = "wsl.java";
    static final String EXTRA_JAR = "wsl.jar";
    static final String EXTRA_MC = "wsl.mc";
    static final String EXTRA_MIRROR = "wsl.mirror";
    static final String LOG_NAME = "latest_wsljvm.log";
    /** 退出码标记行，客户端按这个解析 */
    static final String MARK = "__WSL_JVM_EXIT__=";

    private static final String CHANNEL_ID = "wsl_jvm";

    @Override
    public void onCreate() {
        super.onCreate();
        // 本进程是独立的 :wsljvm，Core/MainActivity 都不会初始化，这里自己挂上上下文
        try {
            if (Core.ctx == null) Core.attach(getApplicationContext());
        } catch (Throwable ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForegroundSafe();
        final Intent copy = intent == null ? null : new Intent(intent);
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    work(copy);
                } catch (Throwable t2) {
                    out("启动器内部异常: " + t2);
                    writeMark(-1000);
                }
                try { Process.killProcess(Process.myPid()); } catch (Throwable ignored) {}
            }
        }, "wsl-jvm");
        t.setDaemon(false);
        t.start();
        return START_NOT_STICKY;
    }

    private void work(Intent intent) {
        if (intent == null) {
            out("没有收到启动参数");
            writeMark(-1001);
            return;
        }
        String javaPath = intent.getStringExtra(EXTRA_JAVA);
        String jarPath = intent.getStringExtra(EXTRA_JAR);
        String mcPath = intent.getStringExtra(EXTRA_MC);
        String mirror = intent.getStringExtra(EXTRA_MIRROR);
        out("WSL JVM 宿主启动 pid=" + Process.myPid() + " java=" + javaPath);
        if (javaPath == null || jarPath == null || mcPath == null) {
            out("参数不完整，放弃");
            writeMark(-1002);
            return;
        }

        File log = new File(Shell.externalRoot(), LOG_NAME);
        log.getParentFile().mkdirs();
        if (log.exists()) {
            //noinspection ResultOfMethodCallIgnored
            log.delete();
        }
        try {
            log.createNewFile();
        } catch (Throwable ignored) {}

        // 1) 把本进程的 stdout + stderr 重定向进日志文件（底包 LoggerBridge 用 dup2 实现）
        boolean redirect = false;
        try {
            Class<?> lb = Class.forName("com.movtery.zalithlauncher.bridge.LoggerBridge");
            lb.getMethod("start", String.class).invoke(null, log.getAbsolutePath());
            redirect = true;
            redirected = true;
        } catch (Throwable t) {
            appendRaw(log, "[wsl] 日志重定向失败（只影响日志采集）: " + t + "\n");
        }
        if (redirect) {
            out("");
            out("============ WSL JVM ============");
            out("java  = " + javaPath);
            out("jar   = " + jarPath);
            out("mc    = " + mcPath);
        }

        File home = new File(javaPath).getParentFile();
        home = home == null ? null : home.getParentFile();
        if (home == null || !home.isDirectory()) {
            out("JRE 目录不存在: " + home);
            writeMark(-1003);
            return;
        }
        out("jre   = " + home.getAbsolutePath());

        // 2) 载入 pojavexec（VMLauncher 就在里面）
        try {
            System.loadLibrary("pojavexec");
            out("[1/6] pojavexec 载入成功");
        } catch (Throwable t) {
            out("[1/6] pojavexec 载入失败: " + t);
            writeMark(-1004);
            return;
        }

        Class<?> zb;
        try {
            zb = Class.forName("com.movtery.zalithlauncher.bridge.ZLBridge");
        } catch (Throwable t) {
            out("找不到 ZLBridge: " + t);
            writeMark(-1005);
            return;
        }

        // 3) LD 搜索路径
        String ld = buildLdPath(home);
        String first = ld.split(":")[0];
        File jvmSo = new File(new File(libDir(home), "server").isDirectory()
                ? new File(libDir(home), "server") : new File(libDir(home), "client"), "libjvm.so");
        try {
            zb.getMethod("setLdLibraryPath", String.class).invoke(null, ld);
            out("[2/6] LD_LIBRARY_PATH = " + ld);
            out("[2/6] libjvm.so = " + jvmSo.getAbsolutePath()
                    + "，LD 首段与 libjvm 目录"
                    + (first.equals(jvmSo.getParentFile().getAbsolutePath())
                       ? "一致（JLI 不会再 exec 自身）" : "不一致（JLI 会 exec /proc/self/exe，必须修）"));
        } catch (Throwable t) {
            out("[2/6] 设置 LD 路径失败: " + t);
        }

        // 4) dlopen JRE 核心库
        List<String> libs = coreLibs(home);
        int ok = 0;
        for (String so : libs) {
            if (!new File(so).isFile()) {
                out("      跳过(不存在) " + so);
                continue;
            }
            try {
                zb.getMethod("dlopen", String.class).invoke(null, so);
                ok++;
            } catch (Throwable t) {
                out("      dlopen 失败 " + so + " -> " + rootMessage(t));
            }
        }
        out("[3/6] dlopen 完成，成功 " + ok + "/" + libs.size());

        // 5) 切换工作目录
        try {
            zb.getMethod("chdir", String.class).invoke(null, mcPath);
            out("[4/6] chdir -> " + mcPath);
        } catch (Throwable t) {
            out("[4/6] chdir 失败: " + t);
        }

        // 6) 启动 JVM
        List<String> argv = buildArgs(javaPath, home, jarPath, mcPath, mirror);
        for (String a : argv) out("      arg: " + a);
        out("[5/6] 即将调用 JLI_Launch —— 如果本文件在此行之后再也没有新内容，"
                + "说明 JVM 在初始化阶段被直接干掉（原生崩溃/被杀），不是安装器的问题");
        flush();
        int code;
        try {
            Object r = Class.forName("com.oracle.dalvik.VMLauncher")
                    .getMethod("launchJVM", String[].class)
                    .invoke(null, (Object) argv.toArray(new String[0]));
            code = r instanceof Integer ? (Integer) r : 0;
        } catch (Throwable t) {
            out("[6/6] launchJVM 抛异常: " + rootMessage(t));
            code = -1006;
        }
        out("[6/6] JVM 已返回，退出码 " + code);
        flush();
        writeMark(code);
    }

    /** JRE 里必须预载的库：不含 AWT / 渲染 / LWJGL */
    private static List<String> coreLibs(File home) {
        File lib = libDir(home);
        List<String> l = new ArrayList<String>();
        // libjli 必须在第一位：原生启动器只按 soname dlopen("libjli.so")，
        // 这里不用绝对路径预载的话，它永远找不到（.31 就死在这里）
        l.add(libFile(lib, "libjli.so"));
        l.add(libFile(new File(lib, "jli"), "libjli.so"));
        File jvmDir = new File(lib, "server").isDirectory() ? new File(lib, "server") : new File(lib, "client");
        l.add(new File(jvmDir, "libjvm.so").getAbsolutePath());
        for (String n : new String[]{"libverify.so", "libjava.so", "libnet.so", "libnio.so",
                "libzip.so", "libjimage.so", "libfreetype.so", "libj2pkcs11.so"}) {
            l.add(new File(lib, n).getAbsolutePath());
        }
        return l;
    }

    private static String libFile(File dir, String name) {
        return new File(dir, name).getAbsolutePath();
    }

    private static File libDir(File home) {
        File a = new File(home, "lib/aarch64");
        return a.isDirectory() ? a : new File(home, "lib");
    }

    /**
     * LD 搜索路径。
     *
     * 第一段必须是 libjvm.so 所在目录（通常 lib/server）：libjli 的
     * RequiresSetenv() 会拿 LD_LIBRARY_PATH 和 dirname(libjvm.so) 比前缀，
     * 对不上就 execv("/proc/self/exe") 重建环境 —— 在安卓进程里那是
     * app_process64，进程被直接换掉，连一句报错都来不及打（.30 就是这么死的）。
     * 前缀对上了它就直接 return，全程不 exec。
     */
    private static String buildLdPath(File home) {
        File lib = libDir(home);
        File jvmDir = new File(lib, "server").isDirectory() ? new File(lib, "server") : new File(lib, "client");
        StringBuilder sb = new StringBuilder();
        sb.append(jvmDir.getAbsolutePath());                 // 必须排第一
        sb.append(":").append(lib.getAbsolutePath());
        sb.append(":").append(new File(lib, "jli").getAbsolutePath());
        sb.append(":").append(home.getAbsolutePath());
        sb.append(":").append(Core.ctx.getApplicationInfo().nativeLibraryDir);
        sb.append(":/system/lib64:/vendor/lib64:/vendor/lib64/hw:/system_ext/lib64");
        return sb.toString();
    }

    private static List<String> buildArgs(String javaPath, File home, String jarPath, String mcPath, String mirror) {
        String cache = Core.ctx.getCacheDir().getAbsolutePath();
        List<String> a = new ArrayList<String>();
        a.add(javaPath);
        a.add("-Djava.home=" + home.getAbsolutePath());
        a.add("-Djava.io.tmpdir=" + cache);
        a.add("-Duser.home=" + Shell.externalRoot().getAbsolutePath());
        a.add("-Dfile.encoding=UTF-8");
        a.add("-Duser.language=en");
        a.add("-Duser.country=US");
        a.add("-Djava.awt.headless=true");
        a.add("-Xms256M");
        a.add("-Xmx1024M");
        a.add("-XX:+UseSerialGC");
        a.add("-XX:ErrorFile=" + new File(Shell.externalRoot(), "hs_err_wsl.log").getAbsolutePath());
        a.add("-jar");
        a.add(jarPath);
        a.add("--installClient");
        a.add(mcPath);
        // 官方安装器默认从 maven.minecraftforge.net 串行拉库，国内极慢；有镜像时显式指定
        if (mirror != null && !mirror.trim().isEmpty()) {
            a.add("--mirror");
            a.add(mirror.trim());
        }
        return a;
    }

    private static String rootMessage(Throwable t) {
        Throwable c = t;
        while (c.getCause() != null && c.getCause() != c) c = c.getCause();
        return c.getClass().getSimpleName() + ": " + c.getMessage();
    }

    private static volatile boolean redirected = false;

    private static void out(String msg) {
        try {
            System.out.println("[wsl] " + msg);
            System.out.flush();
        } catch (Throwable ignored) {}
        // 重定向成功后 System.out 已经进了日志文件，客户端读回来会再打一遍，
        // 所以这里只在重定向失败时才直接写应用日志
        if (!redirected) {
            try { Core.log("[wsl-jvm] " + msg); } catch (Throwable ignored) {}
        }
    }

    private static void flush() {
        try { System.out.flush(); } catch (Throwable ignored) {}
        try { System.err.flush(); } catch (Throwable ignored) {}
    }

    /** 重定向生效前的兜底写文件 */
    private static void appendRaw(File f, String s) {
        try (FileOutputStream fos = new FileOutputStream(f, true)) {
            fos.write(s.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    /** 退出码写两处：日志标记行 + 独立文件（日志被截断也不丢） */
    private static void writeMark(int code) {
        flush();
        out(MARK + code);
        flush();
        try {
            File f = new File(Shell.externalRoot(), "wsl_jvm_exit.txt");
            try (FileOutputStream fos = new FileOutputStream(f, false)) {
                fos.write(String.valueOf(code).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    private void startForegroundSafe() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "加载器安装",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                b = new Notification.Builder(this, CHANNEL_ID);
            } else {
                b = new Notification.Builder(this);
            }
            b.setContentTitle("Wanshuang Launcher")
                    .setContentText("正在运行游戏加载器安装器…")
                    .setSmallIcon(android.R.drawable.stat_sys_download)
                    .setOngoing(true);
            if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
            startForeground(0x5753, b.build());
        } catch (Throwable t) {
            try { Core.log("[wsl-jvm] 前台通知失败: " + t); } catch (Throwable ignored) {}
        }
    }
}
