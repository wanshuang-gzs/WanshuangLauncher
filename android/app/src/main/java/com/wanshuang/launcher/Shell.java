package com.wanshuang.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Parcelable;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 套壳内核适配层：把“启动游戏”转交给 ZalithLauncher2 2.8.2（GPL-3.0）已验证的
 * Android 进程内 JVM 启动链路（LibPojavExec + LWJGL 组件 + MobileGlues 等）。
 *
 * 这里只通过反射访问 Zalith 的类：Zalith 官方包经过 R8 混淆，但 Parcelable 模型
 * （Version / VersionConfig / VersionInfo / Account / LaunchConfig）与 VMActivity
 * 都保留原名，因此可以直接构造数据并从 Intent 拉起独立进程的 VMActivity。
 */
public final class Shell {

    static final String ZALITH_MMKV_ID = "ZalithLauncher";
    static final String ZALITH_VM_ACTIVITY = "com.movtery.zalithlauncher.ui.activities.VMActivity";
    static final String RENDERER_MOBILEGLUES = "acaf8100-bbaf-4d68-b30d-38bf42fcd640";
    static final String RENDERER_NGGL4ES = "e7b90ed6-e518-4d4e-93dc-5c7133cd5b31";
    static final String RENDERER_GL4ES = "8b52d82d-8f6d-4d3a-a767-dc93f8b72fc7";
    static final String DEFAULT_JVM_ARGS = "--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED -XX:+UseSerialGC";
    static final String PKG_VERSION = "com.movtery.zalithlauncher.game.version.installed.Version";
    static final String PKG_VERSION_CONFIG = "com.movtery.zalithlauncher.game.version.installed.VersionConfig";
    static final String PKG_VERSION_INFO = "com.movtery.zalithlauncher.game.version.installed.VersionInfo";
    static final String PKG_QUICK_PLAY = "com.movtery.zalithlauncher.game.version.installed.VersionInfo$QuickPlay";
    static final String PKG_ACCOUNT = "com.movtery.zalithlauncher.game.account.Account";
    static final String PKG_SKIN_MODEL = "com.movtery.zalithlauncher.game.account.wardrobe.SkinModelType";
    static final String PKG_LAUNCH_CONFIG = "com.movtery.zalithlauncher.game.launch.LaunchConfig";

    private static final Object ASSET_LOCK = new Object();
    private static final Object RUNTIME_LOCK = new Object();
    private static final long MB = 1024L * 1024L;

    private Shell() {}

    // ── 目录（与 Zalith PathManager 一致） ──
    static File externalRoot() {
        File ext = Core.ctx.getExternalFilesDir(null);
        if (ext != null && (ext.exists() || ext.mkdirs())) return ext;
        return Core.ctx.getFilesDir();
    }

    static File filesDir() { return Core.ctx.getFilesDir(); }

    static File gamesDir() {
        File d = new File(Core.ctx.getFilesDir(), "games");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File runtimesDir() {
        File d = new File(gamesDir(), "runtimes");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File jnaDir() {
        File d = new File(new File(gamesDir(), "jna_dir"), "jna");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File accountSkinsDir() {
        File d = new File(gamesDir(), "account_skins");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File componentsDir() {
        File d = new File(Core.ctx.getFilesDir(), "components");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static File controlLayoutsDir() {
        File d = new File(externalRoot(), "control_layouts");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // ── 运行时命名 ──
    /**
     * Android 10+ 的 SELinux 禁止直接 exec /data 下的二进制（哪怕权限是 755，也报 error=13），
     * 借系统 linker 去加载就没有这个限制。返回 null 表示直接执行。
     */
    static String linkerPath() {
        String[] cands = android.os.Build.SUPPORTED_64_BIT_ABIS != null
                && android.os.Build.SUPPORTED_64_BIT_ABIS.length > 0
                ? new String[]{"/system/bin/linker64", "/system/bin/linker"}
                : new String[]{"/system/bin/linker", "/system/bin/linker64"};
        for (String c : cands) {
            try { if (new File(c).canExecute()) return c; } catch (Throwable ignored) {}
        }
        return null;
    }

    /** 直接执行 java（Android 9 及以下可用）。 */
    static java.util.List<String> javaCommand(String javaPath, String... args) {
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(javaPath);
        for (String a : args) cmd.add(a);
        return cmd;
    }

    /**
     * 用系统 linker 加载 java：Android 10+ 的 SELinux 不允许直接 exec app data 下的文件（error=13），
     * linker 加载则放行。注意此时 /proc/self/exe 会指向 linker，JVM 靠它推 java.home 会算错，
     * 所以必须显式补 -Djava.home=<运行时根目录>。
     */
    static java.util.List<String> javaCommandViaLinker(String javaPath, String... args) {
        String linker = linkerPath();
        if (linker == null) return null;
        java.util.List<String> cmd = new java.util.ArrayList<>();
        cmd.add(linker);
        cmd.add(javaPath);
        String root = runtimeRootOf(javaPath);
        boolean hasJavaHome = false;
        for (String a : args) if (a.startsWith("-Djava.home=")) hasJavaHome = true;
        if (!hasJavaHome && !root.isEmpty()) cmd.add("-Djava.home=" + root);
        for (String a : args) cmd.add(a);
        return cmd;
    }

    /** .../Internal-17/bin/java → .../Internal-17 */
    static String runtimeRootOf(String javaPath) {
        try {
            File bin = new File(javaPath).getParentFile();
            File root = bin == null ? null : bin.getParentFile();
            return root == null ? "" : root.getAbsolutePath();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 需要的主版本 → Zalith 内置运行时名（Internal-8/17/21/25）。 */
    static String pickRuntimeName(int requiredMajor) {
        if (requiredMajor <= 8) return "Internal-8";
        if (requiredMajor <= 17) return "Internal-17";
        if (requiredMajor <= 21) return "Internal-21";
        return "Internal-25";
    }

    static String runtimePath(String runtimeName) {
        return new File(new File(runtimesDir(), runtimeName), "bin/java").getAbsolutePath();
    }

    static String runtimeNameFromPath(String javaPath) {
        if (javaPath == null || javaPath.isEmpty()) return null;
        try {
            File root = runtimesDir().getCanonicalFile();
            File f = new File(javaPath).getCanonicalFile();
            String rp = root.getAbsolutePath();
            String fp = f.getAbsolutePath();
            if (!fp.startsWith(rp + "/")) return null;
            String rel = fp.substring(rp.length() + 1);
            int slash = rel.indexOf('/');
            return slash > 0 ? rel.substring(0, slash) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ── 静态组件 / 默认控制布局 ──
    static void ensureStaticAssets() throws Exception {
        synchronized (ASSET_LOCK) {
            File comp = componentsDir();
            // 静态组件只在安装/升级后释放一次，避免每次启动都复制几十 MB 文件拖慢启动
            File marker = new File(comp, ".wsl_assets_" + Core.VERSION_NAME.replaceAll("[^A-Za-z0-9._-]", "_"));
            if (!marker.isFile()) {
                copyAssetTree("components/auth_libs", new File(comp, "auth_libs"));
                copyAssetTree("components/caciocavallo", new File(comp, "caciocavallo"));
                copyAssetTree("components/caciocavallo17", new File(comp, "caciocavallo17"));
                copyAssetTree("components/launcher", new File(comp, "launcher"));
                copyAssetTree("runtimes/jna", jnaDir());
                try { Versions.writeText(marker, String.valueOf(System.currentTimeMillis())); } catch (Throwable ignored) {}
            }
            File def = new File(controlLayoutsDir(), "default.json");
            if (!def.isFile() || def.length() < 1000) {
                copyAsset("default_layout.json", def);
            }
            // 通知渠道（GameService 前台保活需要）
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    NotificationManager nm = (NotificationManager) Core.ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                    if (nm != null) {
                        NotificationChannel ch = new NotificationChannel("game.service", "游戏运行中", NotificationManager.IMPORTANCE_LOW);
                        ch.setShowBadge(false);
                        nm.createNotificationChannel(ch);
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    private static void copyAssetTree(String assetPath, File dest) {
        try {
            android.content.res.AssetManager am = Core.ctx.getAssets();
            String[] kids = am.list(assetPath);
            if (kids != null && kids.length > 0) {
                if (!dest.exists()) dest.mkdirs();
                for (String kid : kids) {
                    copyAssetTree(assetPath + "/" + kid, new File(dest, kid));
                }
            } else {
                try (InputStream in = am.open(assetPath)) {
                    File parent = dest.getParentFile();
                    if (parent != null && !parent.exists()) parent.mkdirs();
                    try (FileOutputStream out = new FileOutputStream(dest)) {
                        byte[] buf = new byte[64 * 1024];
                        int n;
                        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    }
                } catch (Exception e) {
                    if (!dest.exists()) dest.mkdirs();
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void copyAsset(String assetPath, File dest) throws Exception {
        try (InputStream in = Core.ctx.getAssets().open(assetPath);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static void writeAssetText(String assetPath, File dest) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = Core.ctx.getAssets().open(assetPath)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
        }
        try (FileOutputStream out = new FileOutputStream(dest)) {
            out.write(bos.toByteArray());
        }
    }

    // ── 内置 JRE 释放 ──
    /** 确保指定运行时就绪（已经解过直接返回 bin/java 路径）。 */
    static String ensureRuntimeByName(String runtimeName, final JavaRuntime.Reporter rp) throws Exception {
        File dest = new File(runtimesDir(), runtimeName);
        File java = new File(dest, "bin/java");
        File marker = new File(dest, ".wsl_ready");
        if (new File(dest, "release").isFile() && java.isFile() && marker.isFile()
                && ensureJavaExecutable(java)) {
            return java.getAbsolutePath();
        }
        if (!runtimeName.startsWith("Internal-")) {
            if (java.isFile() && new File(dest, "release").isFile()) {
                postPrepare(dest);
                if (!ensureJavaExecutable(java)) {
                    throw new Exception("Java 运行时不可执行，请重新导入: " + runtimeName);
                }
                try { marker.createNewFile(); } catch (Throwable ignored) {}
                return java.getAbsolutePath();
            }
            throw new Exception("未找到 Java 运行时: " + runtimeName);
        }
        String major = runtimeName.substring("Internal-".length());
        synchronized (RUNTIME_LOCK) {
            if (new File(dest, "release").isFile() && java.isFile() && marker.isFile()
                    && ensureJavaExecutable(java)) {
                return java.getAbsolutePath();
            }
            String tag = "Java " + major;
            report(rp, 3, "正在准备内置 " + tag + " 运行时...");
            if (dest.exists()) deleteTree(dest);
            if (!dest.mkdirs()) throw new Exception("无法创建运行时目录: " + dest);
            File cache = new File(Core.ctx.getCacheDir(), "wsl-rt-" + runtimeName + "-" + System.currentTimeMillis());
            if (!cache.mkdirs()) throw new Exception("无法创建临时目录");
            try {
                String assetBase = "runtimes/jre-" + major;
                String[] parts = {"universal.tar.xz", "bin-arm64.tar.xz"};
                for (int i = 0; i < parts.length; i++) {
                    File part = new File(cache, parts[i]);
                    report(rp, 8 + i * 30, "正在读取内置 " + tag + " (" + parts[i] + ")...");
                    copyAsset(assetBase + "/" + parts[i], part);
                    report(rp, 12 + i * 30, "正在释放 " + tag + " (" + parts[i] + ")...");
                    XzTar.extract(part, dest);
                    part.delete();
                }
                try {
                    writeAssetText(assetBase + "/version", new File(dest, "version"));
                } catch (Throwable ignored) {}
                report(rp, 82, "正在整理 " + tag + " 本地库...");
                postPrepare(dest);
                try { marker.createNewFile(); } catch (Throwable ignored) {}
                if (!java.isFile()) throw new Exception("解压后缺少 bin/java");
                if (!ensureJavaExecutable(java)) {
                    throw new Exception("解压后 bin/java 仍不可执行，可能是存储限制，请重启应用后重试");
                }
                report(rp, 100, tag + " 运行时已就绪");
                Core.log("内置 " + tag + " 运行时已释放: " + java.getAbsolutePath());
                return java.getAbsolutePath();
            } catch (Exception e) {
                deleteTree(dest);
                throw new Exception("释放 " + tag + " 失败: " + e.getMessage());
            } finally {
                deleteTree(cache);
            }
        }
    }

    private static void report(JavaRuntime.Reporter rp, int pct, String msg) {
        if (rp != null) {
            try { rp.report(pct, msg); } catch (Throwable ignored) {}
        }
        try { Core.log(msg); } catch (Throwable ignored) {}
    }

    /** 模拟 Zalith RuntimesManager.postPrepare：换 libfreetype、覆盖原生 libawt_xawt / libjsound。 */
    static void postPrepare(File dest) {
        try {
            File libDir = new File(dest, "lib/aarch64");
            if (!libDir.isDirectory()) libDir = new File(dest, "lib");
            if (!libDir.exists()) libDir.mkdirs();
            File nativeDir = new File(Core.ctx.getApplicationInfo().nativeLibraryDir);
            copyIfExists(new File(nativeDir, "libawt_xawt.so"), new File(libDir, "libawt_xawt.so"));
            copyIfExists(new File(nativeDir, "libjsound.so"), new File(libDir, "libjsound.so"));
            File ft6 = new File(libDir, "libfreetype.so.6");
            File ft = new File(libDir, "libfreetype.so");
            if (ft6.isFile() && (!ft.isFile() || ft.length() != ft6.length())) {
                if (ft.exists()) ft.delete();
                ft6.renameTo(ft);
            }
            File bin = new File(dest, "bin");
            if (bin.isDirectory()) forceExec(bin);
        } catch (Throwable ignored) {}
    }

    /** 递归补上执行位：os.chmod 兜底，File.setExecutable 兼容旧实现。 */
    static void forceExec(File f) {
        if (f == null) return;
        String path = f.getAbsolutePath();
        if (f.isDirectory()) {
            try { android.system.Os.chmod(path, 0755); } catch (Throwable ignored) {}
            try { f.setExecutable(true, false); } catch (Throwable ignored) {}
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) forceExec(k);
            return;
        }
        try { android.system.Os.chmod(path, 0755); } catch (Throwable ignored) {}
        try { f.setExecutable(true, false); } catch (Throwable ignored) {}
    }

    /**
     * 保证 bin/java 真的能被执行。
     * 旧版本解压出来的运行时权限位是 644（.wsl_ready 标记已在，导致原地返回不再修），
     * 直接跑安装器会报 error=13 Permission denied，这里先就地修复。
     */
    static boolean ensureJavaExecutable(File java) {
        if (java == null || !java.isFile()) return false;
        if (java.canExecute()) return true;
        File bin = java.getParentFile();
        if (bin != null) forceExec(bin); else forceExec(java);
        if (java.canExecute()) {
            try { Core.log("已修复 Java 执行权限: " + java.getAbsolutePath()); } catch (Throwable ignored) {}
            return true;
        }
        return false;
    }

    private static void copyIfExists(File src, File dst) {
        if (!src.isFile()) return;
        try {
            if (dst.exists()) dst.delete();
            try (FileInputStream in = new FileInputStream(src);
                 FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } catch (Throwable ignored) {}
    }

    static void deleteTree(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        try { f.delete(); } catch (Throwable ignored) {}
    }

    /** 子进程执行 JRE bin/java 时需要的 LD_LIBRARY_PATH。 */
    static String javaLdPath(String javaPath) {
        try {
            File java = new File(javaPath);
            File home = java.getParentFile().getParentFile();
            File libDir = new File(home, "lib/aarch64");
            if (!libDir.isDirectory()) libDir = new File(home, "lib");
            String nativeDir = Core.ctx.getApplicationInfo().nativeLibraryDir;
            StringBuilder sb = new StringBuilder();
            sb.append(nativeDir);
            sb.append(":").append(new File(libDir, "jli").getAbsolutePath());
            File jvmDir = new File(libDir, "server");
            sb.append(":").append(jvmDir.isDirectory() ? jvmDir.getAbsolutePath() : new File(libDir, "client").getAbsolutePath());
            sb.append(":").append(libDir.getAbsolutePath());
            sb.append(":").append(home.getAbsolutePath());
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    // ── MMKV 设置写入（反射，避免编译依赖） ──
    private static Object zalithMMKV() throws Exception {
        Class<?> cls = Class.forName("com.tencent.mmkv.MMKV");
        Object inst = null;
        // Zalith 的 MMKV 包装：static n(int mode, String id)
        for (Method m : cls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            if (m.getReturnType() != cls) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 2 && pt[0] == int.class && pt[1] == String.class) {
                m.setAccessible(true);
                inst = m.invoke(null, 2, ZALITH_MMKV_ID);
                if (inst != null) break;
            }
            if (pt.length == 2 && pt[0] == String.class && pt[1] == int.class) {
                m.setAccessible(true);
                inst = m.invoke(null, ZALITH_MMKV_ID, 2);
                if (inst != null) break;
            }
        }
        if (inst == null) throw new Exception("无法打开 Zalith 设置存储（MMKV）");
        return inst;
    }

    static String normalizeRenderer(String value) {
        String v = value == null ? "" : value.trim();
        if (v.isEmpty() || "mobileglues".equalsIgnoreCase(v) || "mg".equalsIgnoreCase(v)) return RENDERER_MOBILEGLUES;
        if ("nggl4es".equalsIgnoreCase(v) || "krypton".equalsIgnoreCase(v)) return RENDERER_NGGL4ES;
        if ("gl4es".equalsIgnoreCase(v)) return RENDERER_GL4ES;
        return v;
    }

    /**
     * Zalith 会按版本清单里的 jna 版本去 games/jna_dir/jna/<version>/libjnidispatch.so 找匹配的
     * 原生库；正常流程由 Zalith 的组件解包任务完成，套壳版直接拉起 VMActivity 会跳过这一步，
     * 导致 JNA 退回到 APK 自带的 7.0.2 原生库而与游戏内 jna-5.13.0.jar(期望 6.1.6) 冲突。
     * 这里从 APK assets/runtimes/jna 里把各版本原生库解包到位。
     */
    private static void ensureJnaDir() {
        try {
            if (Core.ctx == null) return;
            File base = new File(Core.ctx.getFilesDir(), "games/jna_dir/jna");
            String[] versions = {"5.13.0", "5.14.0", "5.15.0", "5.16.0", "5.17.0", "5.18.0", "5.19.1"};
            // 注意：1.20.1 版本清单里写的是 jna 5.12.1，但 Zalith LaunchArgs 会把实际 jar 换成 5.13.0，
            // 而 assets 里没有 5.12.1 原生库；这里把 5.13.0(ABI 6.1.6) 的原生库同时放到 5.12.1 目录，
            // 让 GameLauncher 按清单版本 5.12.1 也能找到匹配的原生库目录。
            String[] dirs = {"5.12.1", "5.13.0", "5.14.0", "5.15.0", "5.16.0", "5.17.0", "5.18.0", "5.19.1"};
            for (String v : dirs) {
                File out = new File(new File(base, v), "libjnidispatch.so");
                if (out.isFile() && out.length() > 10000) continue;
                String assetVersion = "5.12.1".equals(v) ? "5.13.0" : v;
                InputStream in = null;
                try {
                    in = Core.ctx.getAssets().open("runtimes/jna/" + assetVersion + "/natives/arm64-v8a/libjnidispatch.so");
                    File dir = out.getParentFile();
                    if (dir != null && !dir.isDirectory()) dir.mkdirs();
                    FileOutputStream fos = new FileOutputStream(out);
                    try {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) > 0) fos.write(buf, 0, n);
                    } finally {
                        fos.close();
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (in != null) try { in.close(); } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            Core.log("准备 JNA 原生库失败: " + t);
        }
    }

    static void applySettings(String runtimeName, int maxRam, String jvmArgs, int resW, int resH,
                              String renderer, int resolutionScale, boolean sustainedPerformance) throws Exception {
        Object mmkv = zalithMMKV();
        if (!(mmkv instanceof SharedPreferences)) throw new Exception("Zalith MMKV 类型异常");
        SharedPreferences sp = (SharedPreferences) mmkv;
        SharedPreferences.Editor ed = sp.edit();
        ed.putString("javaRuntime", runtimeName);
        ed.putBoolean("autoPickJavaRuntime", false);
        ed.putBoolean("versionIsolation", false); // 与万双启动器的 .minecraft 根目录布局保持一致
        int ram = maxRam;
        if (ram < 256) ram = 4096;
        ed.putInt("ramAllocation", ram);
        String finalJvmArgs = jvmArgs == null ? "" : jvmArgs.trim();
        if (finalJvmArgs.isEmpty()) finalJvmArgs = DEFAULT_JVM_ARGS;
        String forcedOpens = "--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED";
        if (!finalJvmArgs.contains("--add-opens=java.base/java.lang=")) {
            finalJvmArgs = forcedOpens + " " + finalJvmArgs;
        }
        ed.putString("jvmArgs", finalJvmArgs);
        ensureJnaDir();
        String finalRenderer = normalizeRenderer(renderer);
        ed.putString("renderer", finalRenderer);
        ed.putBoolean("sustainedPerformance", sustainedPerformance);
        ed.putBoolean("gameFullScreen", true);
        ed.putBoolean("requestMaxRefreshRate", true);
        ed.putString("controlLayout", "default.json");
        int scale = resolutionScale;
        if (scale <= 0) scale = 80;
        if (scale < 50) scale = 50;
        if (scale > 100) scale = 100;
        if (resW > 0 && resH > 0) {
            ed.putString("resolutionRule", "CUSTOM");
            ed.putInt("customResolutionWidth", resW);
            ed.putInt("customResolutionHeight", resH);
        } else {
            ed.putString("resolutionRule", "PERCENTAGE");
            ed.putInt("resolutionRatio", scale);
        }
        ed.apply();
        Core.log("已写入 Zalith 内核设置: runtime=" + runtimeName + ", ram=" + ram + "MB"
                + ", renderer=" + finalRenderer
                + ", res=" + (resW > 0 && resH > 0 ? (resW + "x" + resH) : (scale + "%"))
                + ", sustained=" + sustainedPerformance
                + ", jvmArgs=" + finalJvmArgs);
    }

    /**
     * 把 WebView 设置里的摇杆参数写回控制布局。
     * Zalith 默认 deadZoneRatio=0.5、lockThreshold=0.3：死区偏大且往前推 30% 半径就触发前进锁，
     * 这里默认改成死区 0.15、锁定阈值 0.75，并允许用户在设置页自定义/关闭前进锁。
     */
    static void applyJoystickSettings(int sizePercent, int deadZonePercent, int lockPercent, boolean canLock) {
        try {
            File layoutFile = new File(controlLayoutsDir(), "default.json");
            if (!layoutFile.isFile() || layoutFile.length() < 1000) return;
            JSONObject root = new JSONObject(Versions.readText(layoutFile));
            JSONArray layers = root.optJSONArray("layers");
            if (layers == null) return;
            int size = sizePercent <= 0 ? 38 : sizePercent;
            if (size < 25) size = 25;
            if (size > 50) size = 50;
            int dead = deadZonePercent <= 0 ? 15 : deadZonePercent;
            if (dead < 0) dead = 0;
            if (dead > 90) dead = 90;
            int lock = lockPercent <= 0 ? 75 : lockPercent;
            if (lock < 0) lock = 0;
            if (lock > 100) lock = 100;
            boolean changed = false;
            for (int i = 0; i < layers.length(); i++) {
                JSONObject layer = layers.optJSONObject(i);
                if (layer == null) continue;
                JSONArray joys = layer.optJSONArray("joystickButtons");
                if (joys == null) continue;
                for (int j = 0; j < joys.length(); j++) {
                    JSONObject joy = joys.optJSONObject(j);
                    if (joy == null) continue;
                    joy.put("sizeType", "percentage");
                    joy.put("sizePercentage", size * 100);
                    joy.put("deadZoneRatio", dead / 100.0);
                    joy.put("lockThreshold", lock / 100.0);
                    joy.put("canLock", canLock);
                    changed = true;
                }
            }
            if (changed) {
                try (FileOutputStream out = new FileOutputStream(layoutFile)) {
                    out.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
                }
                Core.log("已应用摇杆参数: size=" + size + "%, deadZone=" + dead + "%, lockThreshold=" + lock + "%, canLock=" + canLock);
            }
        } catch (Throwable t) {
            Core.log("应用摇杆参数失败: " + t.getMessage());
        }
    }

    // ── 构造 Zalith 数据模型 ──
    private static Object buildVersionInfo(String mcVersion) throws Exception {
        Class<?> viCls = Class.forName(PKG_VERSION_INFO);
        Class<?> qpCls = Class.forName(PKG_QUICK_PLAY);
        Constructor<?> qpCtor = qpCls.getDeclaredConstructor(boolean.class, boolean.class, boolean.class);
        qpCtor.setAccessible(true);
        Object qp = qpCtor.newInstance(false, false, false);

        Constructor<?> viCtor = null;
        Class<?> typeCls = null;
        for (Constructor<?> c : viCls.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 4 && p[0] == String.class && p[1] == qpCls) {
                viCtor = c;
                typeCls = p[3];
                break;
            }
        }
        if (viCtor == null) throw new Exception("找不到 VersionInfo 构造器");
        viCtor.setAccessible(true);
        Object typeVal = null;
        if (typeCls != null && typeCls.isEnum()) {
            Object[] consts = typeCls.getEnumConstants();
            if (consts != null && consts.length > 0) typeVal = consts[consts.length - 1];
        }
        List<Object> loaderInfos = new ArrayList<Object>();
        return viCtor.newInstance(mcVersion, qp, loaderInfos, typeVal);
    }

    /**
     * 清洗版本清单：移除无坐标依赖、空参数元素等会让底包清单合并链路抛空指针的脏数据。
     * inheritsFrom 必须保留：底包启动时要靠它定位父版本客户端 jar，第二次进入实例也需要继承链。
     */
    static JSONObject sanitizeManifest(JSONObject meta) throws Exception {
        if (meta == null) meta = new JSONObject();

        JSONArray libraries = meta.optJSONArray("libraries");
        if (libraries == null) {
            meta.put("libraries", new JSONArray());
        } else {
            JSONArray cleanLibraries = new JSONArray();
            for (int i = 0; i < libraries.length(); i++) {
                JSONObject library = libraries.optJSONObject(i);
                if (library == null) continue;
                String name = library.optString("name", "");
                if (name.isEmpty()) continue;
                cleanLibraries.put(library);
            }
            meta.put("libraries", cleanLibraries);
        }

        JSONObject arguments = meta.optJSONObject("arguments");
        if (arguments != null) {
            for (String key : new String[]{"game", "jvm"}) {
                JSONArray arr = arguments.optJSONArray(key);
                if (arr == null) continue;
                JSONArray clean = new JSONArray();
                for (int i = 0; i < arr.length(); i++) {
                    if (!arr.isNull(i)) clean.put(arr.opt(i));
                }
                arguments.put(key, clean);
            }
        }

        return meta;
    }

    private static Object buildVersion(String versionId, String gameHome, File versionDir,
                                       Object versionInfo, Object versionConfig, String launchManifest) throws Exception {
        Class<?> verCls = Class.forName(PKG_VERSION);
        Constructor<?> verCtor = null;
        Class<?> typeCls = null;
        for (Constructor<?> c : verCls.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 11 && p[0] == String.class && p[1] == String.class
                    && p[2] == versionConfig.getClass() && p[3].getName().equals(PKG_VERSION_INFO)) {
                verCtor = c;
                typeCls = p[5];
                break;
            }
        }
        if (verCtor == null) throw new Exception("找不到 Version 构造器");
        verCtor.setAccessible(true);
        Object verType = null;
        if (typeCls != null && typeCls.isEnum()) {
            Object[] consts = typeCls.getEnumConstants();
            if (consts != null && consts.length > 0) verType = consts[0];
        }
        return verCtor.newInstance(versionId, gameHome, versionConfig, versionInfo,
                true, verType, launchManifest, false, null, false, false);
    }

    private static Object buildVersionConfig(File versionDir) throws Exception {
        Class<?> cfgCls = Class.forName(PKG_VERSION_CONFIG);
        Constructor<?> c = cfgCls.getDeclaredConstructor(File.class);
        c.setAccessible(true);
        Object cfg = c.newInstance(versionDir);
        // 整合包独立实例：通过自定义游戏目录把 mods / config / saves 指向 versions/<packId>
        if (new File(versionDir, "wsl-pack.json").isFile()) {
            try {
                Method setCustomPath = cfgCls.getMethod("setCustomPath", String.class);
                setCustomPath.invoke(cfg, versionDir.getAbsolutePath());
            } catch (Throwable t) {
                Core.log("设置整合包独立目录失败: " + t);
            }
        }
        return cfg;
    }

    private static Object buildAccount(JSONObject accountJson, String username, String uuid, boolean microsoft,
                                       String token) throws Exception {
        Class<?> accCls = Class.forName(PKG_ACCOUNT);
        Class<?> skinCls = Class.forName(PKG_SKIN_MODEL);
        Object none = null, steve = null, alex = null;
        Object[] skins = skinCls.getEnumConstants();
        if (skins != null) {
            for (Object s : skins) {
                String name = ((Enum<?>) s).name();
                if ("NONE".equals(name)) none = s;
                else if ("STEVE".equals(name)) steve = s;
                else if ("ALEX".equals(name)) alex = s;
            }
        }
        if (none == null && skins != null && skins.length > 0) none = skins[0];

        String cleanName = username == null || username.isEmpty() ? "Steve" : username;
        String cleanUuid = uuid == null || uuid.isEmpty() ? offlineUuid(cleanName) : uuid;
        String unique = microsoft ? ("msa-" + cleanUuid) : cleanUuid;
        String accountType = microsoft ? "Microsoft" : "Local";
        String tok = microsoft ? (token == null || token.isEmpty() ? "0" : token) : "0";
        long expires = microsoft ? System.currentTimeMillis() + 24L * 3600L * 1000L : 0L;

        Object skinModel = none;
        if (!microsoft) {
            try {
                File skin = new File(Skins.skinDir(), Skins.safeName(cleanName) + ".png");
                if (skin.isFile() && skin.length() > 100) {
                    File dest = new File(accountSkinsDir(), unique + ".png");
                    copyIfExists(skin, dest);
                    String variant = "classic";
                    File meta = new File(Skins.skinDir(), Skins.safeName(cleanName) + ".json");
                    if (meta.isFile()) {
                        try {
                            variant = new JSONObject(Versions.readText(meta)).optString("variant", "classic");
                        } catch (Throwable ignored) {}
                    }
                    skinModel = "slim".equals(variant) ? alex : steve;
                    if (skinModel == null) skinModel = none;
                }
            } catch (Throwable ignored) {}
        }

        Constructor<?> ctor = null;
        for (Constructor<?> c : accCls.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 13 && p[0] == String.class && p[2] == long.class && p[12] == skinCls) {
                ctor = c;
                break;
            }
        }
        if (ctor == null) throw new Exception("找不到 Account 构造器");
        ctor.setAccessible(true);
        return ctor.newInstance(unique, tok, expires, "0", cleanName, cleanUuid, "0",
                null, null, null, null, accountType, skinModel);
    }

    static String offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }

    static Object buildLaunchConfig(String versionId, String gameHome, File versionDir,
                                    String mcVersion, JSONObject accountJson, String username, String token,
                                    String launchManifest) throws Exception {
        Object versionInfo = buildVersionInfo(mcVersion == null || mcVersion.isEmpty() ? versionId : mcVersion);
        Object versionConfig = buildVersionConfig(versionDir);
        Object version = buildVersion(versionId, gameHome, versionDir, versionInfo, versionConfig, launchManifest);

        boolean microsoft = accountJson != null && "microsoft".equalsIgnoreCase(accountJson.optString("type"));
        String uuid = accountJson == null ? "" : accountJson.optString("uuid", "");
        Object account = buildAccount(accountJson, username, uuid, microsoft, token);

        Class<?> lcCls = Class.forName(PKG_LAUNCH_CONFIG);
        Constructor<?> lcCtor = lcCls.getDeclaredConstructor(version.getClass(), account.getClass());
        lcCtor.setAccessible(true);
        return lcCtor.newInstance(version, account);
    }

    /** 预写 log4j2 配置：老版本(<=1.11.x)用 1.7 兼容配置，其余用 1.12。 */
    static void ensureLog4jConfig(File versionDir, String mcVersion) {
        try {
            File config = new File(versionDir, "log4j2.xml");
            if (config.isFile() && config.length() > 0) return;
            boolean old = false;
            try {
                if (mcVersion != null && mcVersion.startsWith("1.")) {
                    String rest = mcVersion.substring(2);
                    int cut = 0;
                    while (cut < rest.length() && Character.isDigit(rest.charAt(cut))) cut++;
                    int minor = Integer.parseInt(rest.substring(0, cut));
                    old = minor < 12;
                }
            } catch (Throwable ignored) {}
            String asset = old ? "components/log4j-1.7.xml" : "components/log4j-1.12.xml";
            writeAssetText(asset, config);
        } catch (Throwable ignored) {}
    }

    /** 从版本 JSON 递归推导 Minecraft 本体版本号（整合包 → 加载器 → 原版，供 Zalith old-key / 语言逻辑使用）。 */
    static String minecraftVersionOf(String versionId, JSONObject rawMeta) {
        // 整合包实例（含已合并写入的清单）直接读取 wslPack.mcVersion，避免把实例 id 当成原版版本号
        try {
            JSONObject wsl = rawMeta == null ? null : rawMeta.optJSONObject("wslPack");
            if (wsl != null && !wsl.optString("mcVersion", "").isEmpty()) return wsl.optString("mcVersion");
            java.io.File wslFile = new java.io.File(new java.io.File(Core.versionsDir(), versionId), "wsl-pack.json");
            if (wslFile.isFile()) {
                JSONObject w = new JSONObject(Versions.readText(wslFile));
                String mc = w.optString("mcVersion", "");
                if (!mc.isEmpty()) return mc;
            }
        } catch (Throwable ignored) {}
        String cur = versionId;
        JSONObject meta = rawMeta;
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        while (true) {
            if (meta == null) meta = Versions.readMeta(cur);
            JSONObject wsl = meta == null ? null : meta.optJSONObject("wslPack");
            if (wsl != null && !wsl.optString("mcVersion", "").isEmpty()) return wsl.optString("mcVersion");
            String inh = meta == null ? "" : meta.optString("inheritsFrom", "");
            if (inh.isEmpty()) break;
            if (!seen.add(cur)) break;
            cur = inh;
            meta = null;
        }
        // 本启动器的加载器版本命名：<mc>-fabric / <mc>-forge / <mc>-neoforge / <mc>-quilt（可带自定义后缀）
        String low = cur.toLowerCase();
        String[] tags = {"-fabric", "-quilt", "-forge", "-neoforge"};
        for (String tag : tags) {
            int idx = low.indexOf(tag);
            if (idx > 0) {
                String mc = cur.substring(0, idx);
                if (mc.matches(".*\\d.*")) return mc;
            }
        }
        return cur;
    }

    // ── 启动 ──
    /**
     * Zalith 的 LaunchArgs 会按内置规则替换三种库坐标（与 PC 端一致）：
     *   jna < 5.13.0 → 5.13.0，oshi-core 6.2.0 → 6.3.0，asm-all < 5 → 5.0.4。
     * 我们的安装器按版本清单下载的是旧坐标，这里提前把替换后的 jar 补齐，
     * 避免 classpath 里对应库被跳过。
     */
    static void ensureLibraryReplacements(JSONObject meta) {
        try {
            JSONArray libs = meta.optJSONArray("libraries");
            if (libs == null) return;
            java.util.LinkedHashMap<String, String> needed = new java.util.LinkedHashMap<>();
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null) continue;
                String name = lib.optString("name", "");
                String[] seg = name.split(":");
                if (seg.length < 3) continue;
                String group = seg[0] + ":" + seg[1] + ":";
                String[] vp = seg[2].split("\\.");
                int major = 0, minor = 0;
                try { major = Integer.parseInt(vp[0]); } catch (Throwable ignored) {}
                try { minor = vp.length > 1 ? Integer.parseInt(vp[1]) : 0; } catch (Throwable ignored) {}
                if (group.equals("net.java.dev.jna:jna:")) {
                    if (!(major >= 5 && minor >= 13)) {
                        needed.put("net/java/dev/jna/jna/5.13.0/jna-5.13.0.jar",
                                "https://repo1.maven.org/maven2/net/java/dev/jna/jna/5.13.0/jna-5.13.0.jar");
                    }
                } else if (group.equals("com.github.oshi:oshi-core:")) {
                    if (major == 6 && minor == 2) {
                        needed.put("com/github/oshi/oshi-core/6.3.0/oshi-core-6.3.0.jar",
                                "https://repo1.maven.org/maven2/com/github/oshi/oshi-core/6.3.0/oshi-core-6.3.0.jar");
                    }
                } else if (group.equals("org.ow2.asm:asm-all:")) {
                    if (major < 5) {
                        needed.put("org/ow2/asm/asm-all/5.0.4/asm-all-5.0.4.jar",
                                "https://repo1.maven.org/maven2/org/ow2/asm/asm-all/5.0.4/asm-all-5.0.4.jar");
                    }
                }
            }
            for (java.util.Map.Entry<String, String> e : needed.entrySet()) {
                File dst = new File(Core.librariesDir(), e.getKey());
                if (dst.isFile() && dst.length() > 1000) continue;
                File parent = dst.getParentFile();
                if (parent != null) parent.mkdirs();
                Core.log("补齐内核需要的新版依赖库: " + dst.getName());
                boolean ok = Http.download(e.getValue(), dst, null, 3);
                if (!ok) Core.log("依赖库下载失败（如启动报缺库请切换下载源后重试）: " + e.getKey());
            }
        } catch (Throwable ignored) {}
    }

    static void recordGameLogBaseline(String versionId) {
        try {
            File log = new File(new File(new File(Core.versionsDir(), versionId), "ZalithLauncher"), "latest_game.log");
            Core.put("zlog:" + versionId, String.valueOf(log.isFile() ? log.length() : 0L));
        } catch (Throwable ignored) {}
    }

    /** 游戏结束重启后，把本次 Zalith 游戏日志补进 wsl-last-session.log，WebView 日志面板可见。 */
    static void importLatestGameLog() {
        try {
            File last = new File(new File(Core.mcDir(), "logs"), "wsl-last-session.log");
            File[] vers = Core.versionsDir().listFiles();
            if (vers == null) return;
            for (File v : vers) {
                if (!v.isDirectory()) continue;
                File log = new File(new File(v, "ZalithLauncher"), "latest_game.log");
                if (!log.isFile()) continue;
                String key = "zlog:" + v.getName();
                String stored = Core.get(key, "");
                long len = log.length();
                if (stored.isEmpty()) {
                    Core.put(key, String.valueOf(len));
                    continue;
                }
                long pos;
                try { pos = Long.parseLong(stored); } catch (Throwable t) { pos = 0; }
                if (len <= pos) continue;
                if (len - pos > 512 * 1024) pos = len - 512 * 1024;
                try (FileInputStream in = new FileInputStream(log)) {
                    long skipped = 0;
                    while (skipped < pos) {
                        long s = in.skip(pos - skipped);
                        if (s <= 0) break;
                        skipped += s;
                    }
                    byte[] buf = new byte[64 * 1024];
                    StringBuilder sb = new StringBuilder();
                    int n;
                    while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    FileOutputStream out = new FileOutputStream(last, true);
                    try {
                        String header = "\n──────── Zalith 游戏日志 (" + v.getName() + ") ────────\n";
                        out.write(header.getBytes(StandardCharsets.UTF_8));
                        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
                        out.write("\n──────── 游戏日志结束 ────────\n".getBytes(StandardCharsets.UTF_8));
                    } finally {
                        out.close();
                    }
                } catch (Throwable ignored) {}
                Core.put(key, String.valueOf(len));
            }
        } catch (Throwable ignored) {}
    }

    static JSONObject launch(JSONObject cfg, JSONObject meta, int requiredMajor, String mcVersion) throws Exception {
        JSONObject res = new JSONObject();
        String versionId = cfg.optString("version");
        File versionDir = new File(Core.versionsDir(), versionId);
        if (!versionDir.isDirectory() || !new File(versionDir, versionId + ".json").isFile()) {
            throw new Exception("版本目录不完整，请先安装版本: " + versionId);
        }
        File clientJar = new File(versionDir, versionId + ".jar");
        if (!clientJar.isFile()) {
            JSONObject raw = Versions.readMeta(versionId);
            String inh = raw == null ? "" : raw.optString("inheritsFrom", "");
            if (inh.isEmpty()) throw new Exception("缺少客户端 jar，请先在版本页重新安装该版本");
        }
        String username = cfg.optString("username", "Steve");
        if (username == null || username.trim().isEmpty()) username = "Steve";
        JSONObject account = cfg.optJSONObject("account");
        String token = account == null ? "0" : account.optString("token", "0");

        String runtimeName = pickRuntimeName(requiredMajor);
        Core.log("套壳内核: ZalithLauncher2 2.8.2（独立 :game 进程）");
        Core.log("版本: " + versionId + " (Minecraft " + mcVersion + ")，需要 Java " + (requiredMajor <= 0 ? 17 : requiredMajor));

        ensureStaticAssets();
        ensureLibraryReplacements(meta);
        meta = sanitizeManifest(meta);
        File versionMetaFile = new File(versionDir, versionId + ".json");
        Versions.writeText(versionMetaFile, meta.toString(2));
        String manifestJson = meta.toString();
        Core.log("版本清单已清洗: libraries=" + meta.optJSONArray("libraries").length());
        JavaRuntime.Reporter rp = new JavaRuntime.Reporter() {
            public void report(int pct, String message) {
                try {
                    JSONObject p = new JSONObject();
                    p.put("pct", pct);
                    p.put("filename", message);
                    p.put("message", message);
                    Core.emitObject("mc:javaDlProgress", p);
                } catch (Throwable ignored) {}
            }
        };
        String javaPath;
        try {
            javaPath = ensureRuntimeByName(runtimeName, rp);
        } catch (Exception e) {
            res.put("success", false);
            res.put("error", String.valueOf(e.getMessage()));
            return res;
        }
        Core.put("javaPath", javaPath);

        int maxRam = cfg.optInt("maxRam", 4096);
        String jvmArgs = cfg.optString("jvmArgs", "");
        int resW = parseIntSafe(cfg.optString("resWidth", ""));
        int resH = parseIntSafe(cfg.optString("resHeight", ""));
        String renderer = cfg.optString("renderer", "");
        int resolutionScale = cfg.optInt("resolutionScale", 80);
        boolean sustained = cfg.optBoolean("sustainedPerformance", true);
        applySettings(runtimeName, maxRam, jvmArgs, resW, resH, renderer, resolutionScale, sustained);
        int joySize = cfg.optInt("joystickSize", 38);
        int joyDead = cfg.optInt("joystickDeadzone", 15);
        int joyLock = cfg.optInt("joystickLockThreshold", 75);
        boolean joyCanLock = cfg.optBoolean("joystickCanLock", true);
        applyJoystickSettings(joySize, joyDead, joyLock, joyCanLock);
        ensureLog4jConfig(versionDir, mcVersion);

        String gameHome = Core.mcDir().getAbsolutePath();
        Object launchConfig = buildLaunchConfig(versionId, gameHome, versionDir, mcVersion, account, username, token, manifestJson);

        recordGameLogBaseline(versionId);
        Core.log("渲染器: " + renderer + "（内置可选: gl4es/nggl4es/zink/virgl/freedreno/panfrost/mobileglues）");
        try { Core.log(PluginAudit.describe()); } catch (Throwable ignored) {}
        Core.log("本应用: " + Core.ctx.getPackageName() + " " + Core.VERSION_NAME
                + "，目标=" + ZALITH_VM_ACTIVITY);
        Core.log("正在拉起游戏（Zalith VMActivity）...");
        Intent it = new Intent();
        it.setClassName(Core.ctx.getPackageName(), ZALITH_VM_ACTIVITY);
        it.putExtra("BUNDLE_RUN_GAME", true);
        it.putExtra("INTENT_GAME_CONFIG", (Parcelable) launchConfig);
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Core.ctx.startActivity(it);

        res.put("success", true);
        res.put("pid", 0);
        res.put("shell", true);
        res.put("engine", "ZalithLauncher2/2.8.2");
        return res;
    }

    static int parseIntSafe(String s) {
        if (s == null) return 0;
        s = s.trim();
        if (s.isEmpty()) return 0;
        try {
            int v = Integer.parseInt(s);
            return v > 0 ? v : 0;
        } catch (Throwable t) {
            return 0;
        }
    }
}
