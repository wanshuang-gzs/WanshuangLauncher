package com.wanshuang.launcher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.movtery.zalithlauncher.bridge.LoggerBridge;
import com.movtery.zalithlauncher.bridge.ZLBridge;
import com.movtery.zalithlauncher.bridge.ZLNativeInvoker;
import com.oracle.dalvik.VMLauncher;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 进程内运行 JVM：SurfaceView 提供 ANativeWindow，libpojavexec 的 EGL 桥把
 * LWJGL/GLFW 接到 Android Surface 上，触摸事件通过 ZLBridge.sendInputData 喂给游戏。
 */
public class GameActivity extends Activity implements SurfaceHolder.Callback {
    private static final String TAG = "WSLGame";
    private static volatile GameActivity current;

    private SurfaceView surfaceView;
    private volatile boolean launched = false;
    private volatile int surfW = 1280, surfH = 720;
    private String[] args;
    private String mcDir;
    private String jreHome;
    private String mainClass;
    static volatile File gameLogFile;
    static volatile String logDirPath;
    private static volatile boolean gameLogSurfaced = false;

    /** 把上次运行退出后才刷盘的原生日志（wsl-game-latest.log）补进主日志；由启动器/下次游戏启动时调用。 */
    public static void importPendingGameLog() {
        try {
            File dir = new File(Core.mcDir(), "logs");
            File log = new File(dir, "wsl-game-latest.log");
            if (!log.isFile() || log.length() <= 0) return;
            File posF = new File(dir, "wsl-game-imported.pos");
            long pos = 0;
            try {
                if (posF.isFile() && posF.length() > 0 && posF.length() < 32) {
                    RandomAccessFile pr = new RandomAccessFile(posF, "r");
                    byte[] pb = new byte[(int) posF.length()];
                    try { pr.readFully(pb); } finally { pr.close(); }
                    pos = Long.parseLong(new String(pb, StandardCharsets.UTF_8).trim());
                }
            } catch (Throwable ignored) {}
            long len = log.length();
            if (len <= pos) return;
            int max = 512 * 1024;
            long start = Math.max(pos, len - max);
            RandomAccessFile raf = new RandomAccessFile(log, "r");
            byte[] buf = new byte[(int) (len - start)];
            try { raf.seek(start); raf.readFully(buf); } finally { raf.close(); }
            Core.log("[上次原生日志补充 tail " + buf.length + "/" + len + "B]\n"
                    + new String(buf, StandardCharsets.UTF_8));
            try {
                FileWriter fw = new FileWriter(posF, false);
                try { fw.write(String.valueOf(len)); } finally { fw.close(); }
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            try { Core.log("[原生日志补充] 失败: " + t); } catch (Throwable ignored) {}
        }
    }

    /** 把原生 stderr 重定向文件（wsl-game-latest.log）尾部并入主日志；进程即将 exit 时也能调用。 */
    public static void surfaceGameLog() {
        File f = gameLogFile;
        if (f == null || gameLogSurfaced) return;
        gameLogSurfaced = true;
        try {
            long len = f.length();
            if (len <= 0) { Core.log("[游戏原生日志] 文件为空或不存在: " + f); return; }
            int max = 128 * 1024;
            long start = Math.max(0, len - max);
            RandomAccessFile raf = new RandomAccessFile(f, "r");
            byte[] buf = new byte[(int) (len - start)];
            try { raf.seek(start); raf.readFully(buf); } finally { raf.close(); }
            String s = new String(buf, StandardCharsets.UTF_8);
            Core.log("[游戏原生日志 tail " + buf.length + "/" + len + "B]\n" + s);
        } catch (Throwable t) {
            try { Core.log("[游戏原生日志] 读取失败: " + t); } catch (Throwable ignored) {}
        }
    }

    /** 在 exit 回调里抓取当前线程帧链（绝对地址），随后由符号化对照 /proc/self/maps 定位 exit(1) 的调用方。 */
    public static void dumpExitFrames() {
        try {
            String ld = logDirPath;
            if (ld == null) return;
            File f = new File(ld, "wsl-exit-frames.bin");
            try { if (f.exists()) f.delete(); } catch (Throwable ignored) {}
            CrashDiag.dumpFrames(f.getAbsolutePath());
            FileInputStream in = new FileInputStream(f);
            byte[] b;
            try {
                b = new byte[(int) Math.min(1024, in.available())];
                int n = in.read(b);
                if (n < 0) n = 0;
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i + 7 < n; i += 8) {
                    long v = 0;
                    for (int k = 7; k >= 0; k--) v = (v << 8) | (b[i + k] & 0xFF);
                    sb.append(String.format("0x%016x ", v));
                }
                Core.log("[JVM] 退出帧链(" + (n / 8) + "): " + sb);
            } finally { in.close(); }
        } catch (Throwable t) {
            try { Core.log("[JVM] 帧链抓取失败: " + t); } catch (Throwable ignored) {}
        }
    }

    public static void finishCurrent() {
        final GameActivity a = current;
        if (a != null) {
            a.runOnUiThread(() -> {
                try { a.finish(); } catch (Throwable ignored) {}
            });
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = this;
        Core.log("[游戏] GameActivity.onCreate");
        ZLNativeInvoker.appContext = getApplicationContext();
        ZLNativeInvoker.currentActivity = this;

        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        if (Build.VERSION.SDK_INT >= 19) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }

        Intent it = getIntent();
        args = it.getStringArrayExtra("args");
        mcDir = it.getStringExtra("mcDir");
        jreHome = it.getStringExtra("jreHome");
        mainClass = it.getStringExtra("mainClass");
        if (args == null || args.length == 0) {
            Core.log("游戏启动失败：没有启动参数");
            finish();
            return;
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 右上角小退出按钮
        TextView exit = new TextView(this);
        exit.setText("✕");
        exit.setTextColor(0xCCFFFFFF);
        exit.setTextSize(16);
        exit.setPadding(24, 12, 24, 12);
        exit.setBackgroundColor(0x55000000);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.topMargin = 24;
        lp.rightMargin = 24;
        exit.setOnClickListener(v -> {
            try { finish(); } catch (Throwable ignored) {}
            Core.log("用户退出游戏");
            v.postDelayed(() -> Process.killProcess(Process.myPid()), 300);
        });
        root.addView(exit, lp);

        // 触摸 → 鼠标
        surfaceView.setOnTouchListener((v, ev) -> {
            int action = ev.getActionMasked();
            int x = (int) ev.getX();
            int y = (int) ev.getY();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    ZLBridge.sendMousePos(x, y);
                    ZLBridge.sendMousePress(0, true);
                    break;
                case MotionEvent.ACTION_MOVE:
                    ZLBridge.sendMousePos(x, y);
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    ZLBridge.sendMousePos(x, y);
                    ZLBridge.sendMousePress(0, false);
                    break;
                default:
                    break;
            }
            return true;
        });
        setContentView(root);
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        // 等 surfaceChanged 拿到尺寸后再启动
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        surfW = Math.max(1, width);
        surfH = Math.max(1, height);
        Surface surface = holder.getSurface();
        if (surface == null || !surface.isValid()) return;
        if (!launched) {
            launched = true;
            try {
                Core.log("创建渲染表面 " + surfW + "x" + surfH + "，加载图形桥...");
                ZLBridge.loadNative();
                try {
                    System.loadLibrary("exithook");
                    Core.log("[图形桥] loadLibrary exithook 完成");
                } catch (Throwable t) {
                    Core.log("[图形桥] loadLibrary exithook 失败: " + t);
                }
                Core.log("[图形桥] 调用 setupBridgeWindow...");
                ZLBridge.setupBridgeWindow(surface);
            } catch (Throwable t) {
                Core.log("setupBridgeWindow 失败: " + Log.getStackTraceString(t));
                finish();
                return;
            }
            Core.log("[游戏] setupBridgeWindow 完成，启动 JVM 线程");
            Thread t = new Thread(this::runJvm, "wsl-jvm");
            t.start();
        }
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        try { ZLBridge.releaseBridgeWindow(); } catch (Throwable ignored) {}
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            // 返回键 = ESC（GLFW_KEY_ESCAPE = 256）
            try {
                ZLBridge.sendKey((char) 256, 256, 1);
                ZLBridge.sendKey((char) 256, 256, 0);
            } catch (Throwable ignored) {}
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private static void setEnv(String k, String v) {
        try {
            if (v == null) v = "";
            Os.setenv(k, v, true);
        } catch (Throwable t) {
            Log.w(TAG, "setenv " + k + " failed: " + t);
        }
    }

    private void runJvm() {
        try {
            Core.log("[游戏] JVM 线程开始");
            final Context app = getApplicationContext();
            final String nativeDir = app.getApplicationInfo().nativeLibraryDir;
            final File mc = new File(mcDir != null ? mcDir : Core.mcDir().getAbsolutePath());
            final File tmp = new File(Core.execRoot(), "tmp");
            if (!tmp.exists()) tmp.mkdirs();
            final File logDir = new File(mc, "logs");
            if (!logDir.exists()) logDir.mkdirs();
            logDirPath = logDir.getAbsolutePath();
            final String javaPath = args[0];
            File javaFile = new File(javaPath);
            File jre = jreHome != null && !jreHome.isEmpty() ? new File(jreHome)
                    : (javaFile.getParentFile() == null ? null : javaFile.getParentFile().getParentFile());

            // 1) LD_LIBRARY_PATH
            List<String> ld = new ArrayList<>();
            ld.add(nativeDir);
            ld.add(app.getApplicationInfo().dataDir + "/lib");
            if (jre != null) {
                ld.add(new File(jre, "lib/jli").getAbsolutePath());
                ld.add(new File(jre, "lib/server").getAbsolutePath());
                ld.add(new File(jre, "lib").getAbsolutePath());
                ld.add(jre.getAbsolutePath());
            }
            ld.addAll(Arrays.asList("/system/lib64", "/vendor/lib64", "/vendor/lib64/hw",
                    "/system_ext/lib64", "/product/lib64"));
            File dataDir = Core.execRoot().getParentFile();
            if (dataDir != null) ld.add(dataDir.getAbsolutePath());
            StringBuilder lds = new StringBuilder();
            for (String d : ld) {
                if (lds.length() > 0) lds.append(':');
                lds.append(d);
            }
            final String ldPath = lds.toString();

            // 2) 环境变量（与 ZalithLauncher2 的 JRE 运行环境对齐）
            setEnv("POJAV_NATIVEDIR", nativeDir);
            setEnv("JAVA_HOME", jre == null ? "" : jre.getAbsolutePath());
            setEnv("HOME", mc.getAbsolutePath());
            setEnv("TMPDIR", tmp.getAbsolutePath());
            setEnv("LD_LIBRARY_PATH", ldPath);
            setEnv("PATH", (jre == null ? "" : new File(jre, "bin").getAbsolutePath() + ":")
                    + "/system/bin:/vendor/bin");
            setEnv("AWTSTUB_WIDTH", String.valueOf(surfW));
            setEnv("AWTSTUB_HEIGHT", String.valueOf(surfH));
            setEnv("MOD_ANDROID_RUNTIME", Core.execRoot().getAbsolutePath());
            setEnv("ALSOFT_DRIVERS", "opensl");
            // 渲染后端：MobileGlues（自带的 EGL + 桌面 GL→GLES 转译层）
            setEnv("POJAV_RENDERER", "opengles3_mobileglues");
            setEnv("LIBGL_ES", "3");
            setEnv("LIBGL_EGL", "libmobileglues.so");
            setEnv("LIBGL_GLES", "libmobileglues.so");
            setEnv("POJAVEXEC_EGL", "libmobileglues.so");
            // 诊断期：让 JLI 把启动阶段打印到 stderr（经 LoggerBridge 落盘）
            setEnv("_JAVA_LAUNCHER_DEBUG", "1");
            try {
                setEnv("DALVIK_JAVAVM", String.valueOf(ZLBridge.getJavaVMPointer()));
                setEnv("DALVIK_APPLICATION", ZLBridge.jObjectToString(app));
            } catch (Throwable t) {
                Core.log("DALVIK 环境变量设置失败: " + t);
            }

            Core.log("[游戏] 环境变量设置完成");
            // 3) 日志桥
            LoggerBridge.setListener(s -> {
                try { Core.log(s); } catch (Throwable ignored) {}
            });
            // 上一次退出后 libc 才刷盘的内容：在 LoggerBridge.start 截断文件前先并入主日志
            importPendingGameLog();
            File logFile = new File(logDir, "wsl-game-latest.log");
            gameLogFile = logFile;
            gameLogSurfaced = false;
            try {
                if (!logFile.exists()) logFile.createNewFile();
                LoggerBridge.start(logFile.getAbsolutePath());
                Core.log("[游戏] 原生日志重定向已启动 -> " + logFile.getAbsolutePath());
            } catch (Throwable t) {
                Core.log("LoggerBridge.start 失败: " + t);
            }

            try { ZLNativeInvoker.setStaticLauncher(app); } catch (Throwable ignored) {}

            // 4) 安装原生崩溃诊断（SIGSEGV/SIGABRT… → wsl-launcher.log）
            try {
                CrashDiag.install(new File(logDir, "wsl-launcher.log").getAbsolutePath());
                Core.log("[游戏] 崩溃诊断处理器已安装 (libwsldiag)");
            } catch (Throwable t) {
                Core.log("[游戏] 安装崩溃诊断处理器失败: " + Log.getStackTraceString(t));
            }

            // 5) 历史 hs_err 报告 + 关键映射（用于符号化崩溃地址）
            surfaceCrashArtifacts(mc, logDir);
            logProcMaps();

            // 6) 子进程自检：同样的 JRE 在独立进程里跑 java -version，验证 JRE 本身是否完好
            selfTestJava(javaPath, mc);
            // 6.5) 同参数子进程探测：完整 JVM 参数 + 类路径 + 主类，可自动剔除 JVM 不认识的参数
            args = probeAndHeal(args, javaPath, mc);
            surfaceCrashArtifacts(mc, logDir);

            // 7) linker 搜索路径 + 按 Zalith 顺序预加载 JRE 动态库（带重试）
            Core.log("[游戏] LoggerBridge 就绪，设置 linker 搜索路径");
            try { ZLBridge.setLdLibraryPath(ldPath); } catch (Throwable t) {
                Core.log("setLdLibraryPath 失败: " + t);
            }
            Core.log("[游戏] 预加载 JRE 动态库...");
            preloadJre(jre, nativeDir);
            Core.log("[游戏] JRE 动态库预加载完成");

            // 8) 退出回调 + 工作目录 + 启动 JVM
            try { ZLBridge.setupExitMethod(app); } catch (Throwable t) { Core.log("setupExitMethod: " + t); }
            try {
                ZLBridge.initializeGameExitHook();
                Core.log("[游戏] 退出钩子已安装");
            } catch (Throwable t) { Core.log("initializeGameExitHook: " + t); }
            ZLBridge.chdir(mc.getAbsolutePath());
            logProcMaps();

            startPostExitLogger(logFile, new File(logDir, "wsl-launcher.log"), new File(logDir, "wsl-game-imported.pos"));

            // libpojavexec 的 launchJVM 在调用 JLI_Launch 前会把 1..64 号信号重置（SIGSEGV 甚至设为 SIG_IGN），
            // 所以另起看门狗线程，在 JVM 启动窗口内持续覆盖回 CrashDiag 的信号处理器。
            final String diagLog = new File(logDir, "wsl-launcher.log").getAbsolutePath();
            Thread diagWatch = new Thread(() -> {
                try {
                    long start = System.currentTimeMillis();
                    long until = start + 900;
                    while (System.currentTimeMillis() < until) {
                        try { CrashDiag.install(diagLog); } catch (Throwable ignored) {}
                        if (System.currentTimeMillis() - start > 200) {
                            try { Thread.sleep(1); } catch (InterruptedException e) { break; }
                        }
                    }
                    try { CrashDiag.restore(); } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
            }, "wsl-diag-watch");
            diagWatch.setDaemon(true);
            diagWatch.start();

            Core.log("环境准备完成，进入 VMLauncher.launchJVM (" + args.length + " 个参数)");
            int code = VMLauncher.launchJVM(args);
            Core.log("JVM 已退出，退出码: " + code);
            surfaceGameLog();
            surfaceCrashArtifacts(mc, logDir);
            Launch.onGameExit(code, false);
        } catch (Throwable t) {
            Core.log("进程内 JVM 启动异常: " + Log.getStackTraceString(t));
            surfaceGameLog();
            Launch.onGameExit(-1, false);
        }
    }

    /** 起一个 sh 哨兵子进程：父进程退出后把 libc 退出时才刷盘的原生日志全文追加进主日志。 */
    private void startPostExitLogger(File gameLog, File launcherLog, File posFile) {
        try {
            int pid = Process.myPid();
            String g = gameLog.getAbsolutePath();
            String l = launcherLog.getAbsolutePath();
            String pf = posFile.getAbsolutePath();
            String script = "P=" + pid + "; n=0; "
                    + "while kill -0 $P 2>/dev/null && [ $n -lt 240 ]; do sleep 1; n=$((n+1)); done; "
                    + "sleep 1; "
                    + "{ printf '\\n===== 进程退出后原生日志全文 =====\\n'; cat '" + g + "'; "
                    + "printf '\\n===== 原生日志结束 =====\\n'; } >> '" + l + "'; "
                    + "wc -c < '" + g + "' > '" + pf + "'";
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", script);
            pb.redirectErrorStream(true);
            pb.redirectOutput(ProcessBuilder.Redirect.to(new File("/dev/null")));
            pb.redirectError(ProcessBuilder.Redirect.to(new File("/dev/null")));
            pb.start();
            Core.log("[游戏] 退出后日志哨兵已启动 (等待 pid=" + pid + " 退出)");
        } catch (Throwable t) {
            Core.log("[游戏] 启动退出后日志哨兵失败: " + t);
        }
    }

    private String[] probeAndHeal(String[] in, String javaPath, File mc) {
        String[] cur = in;
        String mainCls = mainClass != null && !mainClass.isEmpty() ? mainClass : "net.minecraft.client.main.Main";
        for (int round = 0; round < 5; round++) {
            int mcIdx = -1;
            for (int i = cur.length - 1; i >= 1; i--) {
                if (mainCls.equals(cur[i])) { mcIdx = i; break; }
            }
            int end = mcIdx > 0 ? mcIdx : cur.length;
            List<String> prefix = new ArrayList<>();
            for (int i = 0; i < end; i++) prefix.add(cur[i]);
            String cp = "";
            for (int i = 0; i < prefix.size() - 1; i++) {
                if ("-cp".equals(prefix.get(i)) || "-classpath".equals(prefix.get(i))) cp = prefix.get(i + 1);
            }
            String out = runProbe(javaPath, mc, prefix, mainCls, cp, round);
            if (out == null) break;
            String bad = findBadOption(out);
            if (bad == null) break;
            List<String> filtered = new ArrayList<>();
            int removed = 0;
            for (String a : cur) {
                if (matchesBad(a, bad)) { removed++; continue; }
                filtered.add(a);
            }
            Core.log("[探测] 自动剔除 JVM 不接受的参数: " + bad + " (移除 " + removed + " 项)");
            if (removed == 0) break;
            cur = filtered.toArray(new String[0]);
        }
        return cur;
    }

    private String runProbe(String javaPath, File mc, List<String> prefix, String mainCls, String cp, int round) {
        java.lang.Process p = null;
        try {
            File pdir = new File(Core.execRoot(), "probe");
            if (!pdir.exists()) pdir.mkdirs();
            File cls = new File(pdir, "WslProbe.class");
            if (!cls.exists() || cls.length() == 0) {
                java.io.InputStream in = Core.ctx.getAssets().open("probe/WslProbe.class");
                try (java.io.FileOutputStream fo = new java.io.FileOutputStream(cls)) {
                    byte[] b = new byte[8192];
                    int n;
                    while ((n = in.read(b)) > 0) fo.write(b, 0, n);
                } finally { try { in.close(); } catch (Exception ignored) {} }
            }
            List<String> cl = new ArrayList<>(prefix);
            String probeCp = cp == null || cp.isEmpty() ? pdir.getAbsolutePath() : (pdir.getAbsolutePath() + ":" + cp);
            boolean replaced = false;
            for (int i = 0; i < cl.size() - 1; i++) {
                if ("-cp".equals(cl.get(i)) || "-classpath".equals(cl.get(i))) {
                    cl.set(i + 1, probeCp); replaced = true; i++;
                }
            }
            if (!replaced) { cl.add("-cp"); cl.add(probeCp); }
            cl.add("WslProbe");
            cl.add(mainCls);
            Core.log("[探测] 全参数子进程验证 round=" + round + " args=" + cl.size());
            ProcessBuilder pb = new ProcessBuilder(cl);
            pb.directory(mc);
            pb.redirectErrorStream(true);
            p = pb.start();
            final StringBuilder out = new StringBuilder();
            final java.lang.Process fp = p;
            Thread rd = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (out) {
                            if (out.length() < 49152) out.append(line).append('\n');
                        }
                    }
                } catch (Throwable ignored) {}
            }, "wsl-probe");
            rd.setDaemon(true);
            rd.start();
            int code = Integer.MIN_VALUE;
            long deadline = System.currentTimeMillis() + 25000;
            while (System.currentTimeMillis() < deadline) {
                try { code = p.exitValue(); break; } catch (IllegalThreadStateException e) { Thread.sleep(100); }
            }
            boolean timeout = code == Integer.MIN_VALUE;
            if (timeout) {
                try { p.destroy(); } catch (Throwable ignored) {}
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
            try { rd.join(2000); } catch (InterruptedException ignored) {}
            String s;
            synchronized (out) { s = out.toString(); }
            Core.log("[探测] 子进程" + (timeout ? "超时(25s)已终止" : ("退出码=" + code)) + "\n" + s);
            return timeout ? null : s;
        } catch (Throwable t) {
            Core.log("[探测] 子进程启动失败: " + Log.getStackTraceString(t));
            if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
            return null;
        }
    }

    private static String findBadOption(String out) {
        if (out == null) return null;
        try {
            Matcher m = Pattern.compile("Unrecognized VM option ['\"]([^'\"]+)['\"]").matcher(out);
            if (m.find()) return "vm:" + m.group(1);
            m = Pattern.compile("Improperly specified VM option ['\"]([^'\"]+)['\"]").matcher(out);
            if (m.find()) return "vm:" + m.group(1);
            m = Pattern.compile("Missing \\+/- setting for VM option ['\"]([^'\"]+)['\"]").matcher(out);
            if (m.find()) return "vm:" + m.group(1);
            m = Pattern.compile("Unrecognized option:? ['\"]?([^'\"\\s]+)['\"]?").matcher(out);
            if (m.find()) return "opt:" + m.group(1);
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean matchesBad(String a, String bad) {
        if (a == null) return false;
        if (bad.startsWith("vm:")) {
            String n = bad.substring(3);
            return a.startsWith("-XX:") && a.contains(n);
        }
        String t = bad.substring(4);
        return a.equals(t) || a.startsWith(t + "=");
    }

    /** 按 Zalith cy5.o() 的顺序预加载 JRE 动态库；失败的再按轮次重试，避免 listFiles 顺序不定导致 DT_NEEDED 永久解析失败。 */
    private void preloadJre(File jre, String nativeDir) {
        List<String> preload = new ArrayList<>();
        addIfFile(preload, nativeDir + "/libc++_shared.so");
        if (jre != null) {
            String lib = new File(jre, "lib").getAbsolutePath();
            // 真实路径（Zalith jre-25 为平铺 JDK 布局：lib/libjli.so、lib/server/libjvm.so）
            addIfFile(preload, lib + "/libjli.so");
            addIfFile(preload, lib + "/jli/libjli.so");
            addIfFile(preload, lib + "/server/libjvm.so");
            addIfFile(preload, lib + "/client/libjvm.so");
            String[] order = {
                    "libfreetype.so", "libverify.so", "libjava.so", "libnet.so", "libnio.so",
                    "libawt.so", "libawt_headless.so", "libfontmanager.so", "libinstrument.so",
                    "libmanagement.so", "libzip.so", "libjimage.so", "libjsig.so", "libjawt.so",
                    "libsctp.so", "libextnet.so", "libj2pkcs11.so", "libj2gss.so", "libprefs.so",
                    "librmi.so", "libdt_socket.so", "libjdwp.so", "liblcms.so", "libsleef.so",
                    "libmlib_image.so", "libsyslookup.so", "libmanagement_agent.so",
                    "libmanagement_ext.so", "libc++_shared.so"
            };
            for (String n : order) addIfFile(preload, lib + "/" + n);
            List<String> sos = new ArrayList<>();
            collectSos(jre, sos, 0);
            Collections.sort(sos);
            preload.addAll(sos);
        }
        addIfFile(preload, nativeDir + "/libopenal.so");

        List<String> failed = new ArrayList<>();
        int okCount = 0;
        for (String p : preload) {
            if (dlopenQuiet(p)) okCount++;
            else failed.add(p);
        }
        Core.log("[游戏] 首轮 dlopen " + okCount + "/" + preload.size() + " 成功");
        for (int round = 1; round <= 4 && !failed.isEmpty(); round++) {
            Core.log("[游戏] 重试加载失败动态库，第 " + round + " 轮，剩余 " + failed.size() + " 个");
            List<String> next = new ArrayList<>();
            int ok = 0;
            for (String p : failed) {
                if (dlopenQuiet(p)) ok++;
                else next.add(p);
            }
            Core.log("[游戏] 第 " + round + " 轮重试成功 " + ok + " 个");
            failed = next;
        }
        if (!failed.isEmpty()) Core.log("[游戏] 仍未加载的动态库(" + failed.size() + "): " + failed);
    }

    private static void addIfFile(List<String> out, String path) {
        try {
            if (new File(path).isFile()) out.add(path);
        } catch (Throwable ignored) {}
    }

    /** 子进程自检：java -version（10 秒超时），确认 JRE 本身能正常初始化。 */
    private void selfTestJava(String javaPath, File mc) {
        java.lang.Process p = null;
        try {
            Core.log("[自检] 启动子进程: " + javaPath + " -version");
            ProcessBuilder pb = new ProcessBuilder(javaPath, "-version");
            pb.directory(mc);
            pb.redirectErrorStream(true);
            p = pb.start();
            final StringBuilder out = new StringBuilder();
            final java.lang.Process fp = p;
            Thread rd = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(fp.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (out) {
                            if (out.length() < 32768) out.append(line).append('\n');
                        }
                    }
                } catch (Throwable ignored) {}
            }, "wsl-selftest");
            rd.setDaemon(true);
            rd.start();
            int code = Integer.MIN_VALUE;
            long deadline = System.currentTimeMillis() + 10000;
            while (System.currentTimeMillis() < deadline) {
                try {
                    code = p.exitValue();
                    break;
                } catch (IllegalThreadStateException e) {
                    Thread.sleep(100);
                }
            }
            boolean timeout = code == Integer.MIN_VALUE;
            if (timeout) {
                try { p.destroy(); } catch (Throwable ignored) {}
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
            try { rd.join(2000); } catch (InterruptedException ignored) {}
            String s;
            synchronized (out) { s = out.toString(); }
            Core.log("[自检] java -version " + (timeout ? "超时(10s)已终止" : ("退出码=" + code)) + "\n" + s);
        } catch (Throwable t) {
            Core.log("[自检] java -version 启动失败: " + Log.getStackTraceString(t));
            if (p != null) {
                try { p.destroy(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 把上次/子进程留下的 hs_err_pid 与 replay_pid 崩溃报告内容转到日志（只转一次，文件名记入标记文件）。 */
    private void surfaceCrashArtifacts(File mc, File logDir) {
        try {
            File marker = new File(logDir, "wsl-hs-err-surfaced.txt");
            Set<String> seen = new HashSet<>();
            if (marker.isFile()) {
                try (BufferedReader br = new BufferedReader(new FileReader(marker))) {
                    String l;
                    while ((l = br.readLine()) != null) {
                        l = l.trim();
                        if (!l.isEmpty()) seen.add(l);
                    }
                } catch (Throwable ignored) {}
            }
            boolean changed = false;
            List<File> dirs = new ArrayList<>();
            dirs.add(mc);
            dirs.add(logDir);
            for (File d : dirs) {
                File[] fs = d.listFiles();
                if (fs == null) continue;
                Arrays.sort(fs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
                int count = 0;
                for (File f : fs) {
                    String n = f.getName();
                    if (!f.isFile()) continue;
                    if (!(n.startsWith("hs_err_pid") || n.startsWith("replay_pid"))) continue;
                    if (!n.endsWith(".log")) continue;
                    String key = f.getAbsolutePath();
                    if (seen.contains(key)) continue;
                    if (count >= 2) break;
                    count++;
                    try {
                        long len = f.length();
                        long skip = Math.max(0, len - 48 * 1024);
                        StringBuilder sb = new StringBuilder();
                        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
                            raf.seek(skip);
                            byte[] buf = new byte[(int) Math.min(48 * 1024, Math.max(0, len - skip))];
                            int nread = raf.read(buf);
                            if (nread > 0) sb.append(new String(buf, 0, nread, StandardCharsets.UTF_8));
                        }
                        Core.log("==== JVM 崩溃报告: " + key + " (" + len + " 字节, 尾部 48KB) ====");
                        Core.log(sb.toString());
                        Core.log("==== 崩溃报告结束: " + n + " ====");
                    } catch (Throwable t) {
                        Core.log("读取崩溃报告失败 " + key + ": " + t);
                    }
                    seen.add(key);
                    changed = true;
                }
            }
            if (changed) {
                try (FileWriter w = new FileWriter(marker, false)) {
                    for (String k : seen) w.write(k + "\n");
                } catch (Throwable ignored) {}
            }
        } catch (Throwable t) {
            Core.log("扫描崩溃报告失败: " + t);
        }
    }

    /** 记录关键原生库在 /proc/self/maps 的基址，便于从 ucontext 的 pc/lr 反查是哪个库哪条指令。 */
    private static void logProcMaps() {
        try {
            BufferedReader br = new BufferedReader(new FileReader("/proc/self/maps"));
            StringBuilder sb = new StringBuilder();
            int n = 0;
            String l;
            while ((l = br.readLine()) != null) {
                if (l.contains("libjvm.so") || l.contains("libjli.so") || l.contains("libpojavexec")
                        || l.contains("libwsldiag") || l.contains("libexithook")
                        || l.contains("libc++_shared") || l.contains("libmobileglues")
                        || l.contains("liblwjgl.so") || l.contains("libopenal.so")
                        || l.contains("libart.so") || l.contains("/libc.so") || l.contains("libdl.so")) {
                    if (sb.length() < 20000) sb.append(l).append('\n');
                    n++;
                }
            }
            br.close();
            Core.log("[游戏] /proc/self/maps 关键映射(" + n + " 条):\n" + sb);
        } catch (Throwable t) {
            Core.log("读取 maps 失败: " + t);
        }
    }

    private static boolean dlopenQuiet(String path) {
        try {
            boolean ok = ZLBridge.dlopen(path);
            if (!ok) Log.w(TAG, "dlopen failed: " + path);
            return ok;
        } catch (Throwable t) {
            Log.w(TAG, "dlopen ex: " + path + " " + t);
            return false;
        }
    }

    private static void collectSos(File dir, List<String> out, int depth) {
        if (dir == null || !dir.isDirectory() || depth > 4) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectSos(k, out, depth + 1);
            else if (k.getName().endsWith(".so")) out.add(k.getAbsolutePath());
        }
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        super.onDestroy();
    }
}