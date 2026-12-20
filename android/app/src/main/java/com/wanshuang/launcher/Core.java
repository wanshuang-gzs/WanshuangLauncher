package com.wanshuang.launcher;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.File;

/**
 * 全局上下文：目录约定、偏好存储、事件回传。
 * 目录结构与 PC 版保持一致（.minecraft / libraries / assets / versions / mods / runtime）。
 */
public final class Core {

    /** 兜底版本号；实际版本以 APK 清单 versionName 为准（attach 时读取，避免与构建版本不一致） */
    public static String VERSION_NAME = "v1.3.5-android.6";

    static Context ctx;
    static SharedPreferences prefs;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile WebView web;

    private Core() {}

    /** 从 PackageManager 读取真实 versionName，避免代码里硬编码的版本号落后于实际 APK。 */
    private static void refreshVersionName() {
        try {
            if (ctx == null) return;
            android.content.pm.PackageInfo pi = ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            String vn = pi == null ? null : pi.versionName;
            if (vn != null && !vn.trim().isEmpty()) {
                vn = vn.trim();
                VERSION_NAME = vn.startsWith("v") || vn.startsWith("V") ? vn : ("v" + vn);
            }
        } catch (Throwable ignored) {}
    }

    /** 供非主进程（:game 等）调用：只挂上下文，不做日志轮转等重活 */
    static void attachProcess(Context c) {
        if (ctx == null && c != null) ctx = c.getApplicationContext();
        refreshVersionName();
    }

    static void attach(Context c) {
        ctx = c.getApplicationContext();
        refreshVersionName();
        prefs = ctx.getSharedPreferences("wsl", Context.MODE_PRIVATE);
        rotateLogOnce();
        try {
            final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
                try {
                    java.io.StringWriter sw = new java.io.StringWriter();
                    ex.printStackTrace(new java.io.PrintWriter(sw));
                    log("!!! 未捕获异常 " + th.getName() + ": " + sw);
                } catch (Throwable ignored) {}
                if (prev != null) prev.uncaughtException(th, ex);
            });
        } catch (Throwable ignored) {}
    }

    static Context appContext() { return ctx; }

    static void setWebView(WebView w) {
        web = w;
    }

    /** 游戏根目录：优先外部私有目录，方便用文件管理器查看/放整合包；不可用时退回内部目录。 */
    public static File mcDir() {
        File ext = ctx.getExternalFilesDir(null);
        File base = (ext != null && (ext.exists() || ext.mkdirs())) ? ext : ctx.getFilesDir();
        File d = new File(base, ".minecraft");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File dir(String name) {
        File d = new File(mcDir(), name);
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File versionsDir() { return dir("versions"); }
    public static File librariesDir() { return dir("libraries"); }
    public static File assetsDir() { return dir("assets"); }
    /** 原生库解压目录也在内部（.so 需要 dlopen，外部 FUSE 不允许）。 */
    public static File nativesDir() {
        File d = new File(execRoot(), "natives");
        if (!d.exists()) d.mkdirs();
        return d;
    }
    public static File modsDir() { return dir("mods"); }

    /**
     * 可执行文件根目录：必须在「内部私有存储」(/data/user/0/<pkg>/files)。
     * 外部存储（/storage/emulated/0/Android/data/...）是 FUSE 挂载，带 noexec，
     * 直接执行 java 或 dlopen .so 会报 error=13 Permission denied。
     */
    public static File execRoot() {
        File d = new File(ctx.getFilesDir(), "exec");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /** Java 运行时根目录：<内部私有存储>/exec/runtime/java */
    public static File runtimeRoot() {
        File d = new File(new File(execRoot(), "runtime"), "java");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    /**
     * 旧版本把 JRE 装在外部目录，外部存储不能执行，这里自动搬到内部目录一次。
     * 只在内部还没有同名 JRE 时复制，搬完立刻修正设置里的 javaPath。
     */
    static void migrateLegacyRuntime() {
        try {
            File ext = ctx.getExternalFilesDir(null);
            if (ext == null) return;
            File oldRoot = new File(new File(ext, "runtime"), "java");
            if (!oldRoot.isDirectory()) return;
            File[] olds = oldRoot.listFiles();
            if (olds == null) return;
            File newRoot = runtimeRoot();
            int moved = 0;
            for (File o : olds) {
                if (!o.isDirectory()) continue;
                File dst = new File(newRoot, o.getName());
                if (dst.exists()) continue;
                if (copyTree(o, dst)) {
                    markExecutable(new File(dst, "bin"));
                    moved++;
                }
            }
            String jp = get("javaPath", "");
            if (!jp.isEmpty() && jp.startsWith(ext.getAbsolutePath())) {
                String rel = jp.substring(ext.getAbsolutePath().length());
                int idx = rel.indexOf("/runtime/java/");
                if (idx >= 0) {
                    String tail = rel.substring(idx + "/runtime/java/".length());
                    String fixed = new File(newRoot, tail).getAbsolutePath();
                    if (new File(fixed).exists()) put("javaPath", fixed);
                }
            }
            if (moved > 0) log("已把 " + moved + " 个 Java 运行时从外部目录迁移到内部可执行目录");
        } catch (Throwable t) {
            log("迁移旧 Java 运行时失败: " + t);
        }
    }

    private static void markExecutable(File dir) {
        if (dir == null) return;
        if (dir.isDirectory()) {
            File[] kids = dir.listFiles();
            if (kids != null) for (File k : kids) {
                if (k.isDirectory()) markExecutable(k);
                else k.setExecutable(true, false);
            }
        } else {
            dir.setExecutable(true, false);
        }
    }

    private static boolean copyTree(File src, File dst) {
        try {
            if (src.isDirectory()) {
                if (!dst.exists() && !dst.mkdirs()) return false;
                File[] kids = src.listFiles();
                if (kids != null) for (File k : kids) copyTree(k, new File(dst, k.getName()));
                return true;
            }
            java.io.InputStream in = new java.io.FileInputStream(src);
            java.io.OutputStream out = new java.io.FileOutputStream(dst);
            try {
                byte[] buf = new byte[128 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            } finally {
                try { in.close(); } catch (Exception ignored) {}
                try { out.close(); } catch (Exception ignored) {}
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ── 事件推送（原生 → 网页） ──
    public static void emit(String channel, String jsonPayload) {
        final String js = "(function(){if(window.__wslEmit){window.__wslEmit("
                + JSONObject.quote(channel) + "," + jsonPayload + ");}})()";
        MAIN.post(() -> {
            WebView w = web;
            if (w != null) {
                try { w.evaluateJavascript(js, null); } catch (Throwable ignored) {}
            }
        });
    }

    public static void emitObject(String channel, JSONObject payload) {
        emit(channel, payload == null ? "null" : payload.toString());
    }

    private static final Object LOG_LOCK = new Object();
    private static boolean logRotated = false;

    /** 每次进程启动把上一次的日志留档为 wsl-last-session.log，便于崩溃后回看。 */
    private static void rotateLogOnce() {
        synchronized (LOG_LOCK) {
            if (logRotated) return;
            logRotated = true;
            try {
                File dir = new File(mcDir(), "logs");
                if (!dir.exists()) dir.mkdirs();
                File cur = new File(dir, "wsl-launcher.log");
                File last = new File(dir, "wsl-last-session.log");
                if (cur.isFile() && cur.length() > 0) {
                    if (last.exists()) last.delete();
                    if (!cur.renameTo(last)) {
                        // rename 失败则尝试复制
                        java.io.FileInputStream in = new java.io.FileInputStream(cur);
                        java.io.FileOutputStream out = new java.io.FileOutputStream(last);
                        byte[] b = new byte[65536]; int n;
                        while ((n = in.read(b)) > 0) out.write(b, 0, n);
                        in.close(); out.close();
                        cur.delete();
                    }
                }
            } catch (Throwable ignored) {}
        }
    }

    /** 读取上一次运行日志的最后 maxLines 行（启动器启动后回放到日志面板）。 */
    static String readLastSessionLog(int maxLines) {
        try {
            File dir = new File(mcDir(), "logs");
            File last = new File(dir, "wsl-last-session.log");
            if (!last.isFile() || last.length() == 0) return "";
            java.io.BufferedReader r = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(last), "UTF-8"));
            java.util.ArrayList<String> lines = new java.util.ArrayList<>();
            String line;
            while ((line = r.readLine()) != null) lines.add(line);
            r.close();
            int from = Math.max(0, lines.size() - maxLines);
            StringBuilder sb = new StringBuilder();
            for (int i = from; i < lines.size(); i++) {
                if (i > from) sb.append('\n');
                sb.append(lines.get(i));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 只显示到面板，不再写入文件（回放旧日志用）。 */
    public static void logReplay(String msg) {
        emit("mc:log", JSONObject.quote(msg == null ? "null" : msg));
    }

    public static void log(String msg) {
        final String s = msg == null ? "null" : msg;
        emit("mc:log", JSONObject.quote(s));
        // 同时落盘：进程崩溃/被杀后还能在 .minecraft/logs/wsl-launcher.log 里找到完整日志
        try {
            synchronized (LOG_LOCK) {
                File dir = new File(mcDir(), "logs");
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, "wsl-launcher.log");
                if (f.length() > 4 * 1024 * 1024) {
                    File old = new File(dir, "wsl-launcher.old.log");
                    if (old.exists()) old.delete();
                    f.renameTo(old);
                }
                java.io.FileWriter w = new java.io.FileWriter(f, true);
                try { w.write(s); w.write("\n"); } finally { w.close(); }
            }
        } catch (Throwable ignored) {}
    }

    // ── 偏好 ──
    public static String get(String key, String def) { return prefs.getString(key, def); }
    public static int getInt(String key, int def) { return prefs.getInt(key, def); }
    public static void put(String key, String v) { prefs.edit().putString(key, v).apply(); }
    public static void putInt(String key, int v) { prefs.edit().putInt(key, v).apply(); }

    public static void toast(String msg) {
        MAIN.post(() -> {
            try { Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
        });
    }

    public static void openExternal(String url) {
        if (url == null) return;
        String u = url.trim();
        if (u.isEmpty()) return;
        if (!u.matches("(?i)^[a-z][a-z0-9+.-]*://.*")) u = "https://" + u;
        try {
            if (ctx == null) {
                log("打开外部链接失败（上下文未初始化）: " + u);
                return;
            }
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
            if (u.startsWith("http://") || u.startsWith("https://")) {
                i.addCategory(Intent.CATEGORY_BROWSABLE);
            }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
        } catch (Throwable t) {
            log("打开外部链接失败: " + u + " " + t);
            toast("无法打开链接，请手动访问: " + u);
        }
    }

    public static void runOnMain(Runnable r) { MAIN.post(r); }

    static void runAsync(Runnable r) {
        Threads.io().execute(() -> {
            try { r.run(); } catch (Throwable t) { log("[err] " + t); }
        });
    }
}