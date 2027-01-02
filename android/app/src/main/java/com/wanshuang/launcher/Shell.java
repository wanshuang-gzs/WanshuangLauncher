package com.wanshuang.launcher;

import android.content.Intent;
import android.os.Build;

import com.wanshuang.runtime.JreInstaller;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/**
 * 晚霜自研启动内核（Phase 1）。
 *
 * 启动流程全部由本类组装，不再依赖 ZalithLauncher2 底包：
 *   1. 清洗版本清单（sanitizeManifest）；
 *   2. 沿继承链定位客户端 jar，收集依赖库 classpath
 *      （跳过 org.lwjgl* 官方库 / 原生库 / 规则不匹配项，去重）；
 *   3. LaunchArguments 生成 JVM 与游戏参数（1.13+ arguments / 旧版 minecraftArguments）；
 *   4. 准备内置 JRE（com.wanshuang.runtime.JreInstaller）；
 *   5. 组装 LaunchRequest，交给独立 :game 进程的 GameActivity 运行。
 *
 * JVM 宿主是自研 libwslcore.so（JNI_CreateJavaVM 拉起内置 JRE）；Surface/输入桥仍由 libpojavexec.so 提供。
 */
public final class Shell {

    static final String DEFAULT_JVM_ARGS = "--add-opens=java.base/java.lang=ALL-UNNAMED --add-opens=java.base/java.lang.reflect=ALL-UNNAMED -XX:+UseSerialGC";
    static final String ENGINE = "wslcore";

    private static final Object RUNTIME_LOCK = new Object();

    private Shell() {}

    // ── 目录 ──
    static File externalRoot() {
        File ext = Core.ctx.getExternalFilesDir(null);
        if (ext != null && (ext.exists() || ext.mkdirs())) return ext;
        return Core.ctx.getFilesDir();
    }

    static File filesDir() { return Core.ctx.getFilesDir(); }

    /** 运行时根目录：内部存储（需要可执行权限），内置 JRE 与自定义导入都在这里。 */
    static File runtimesDir() {
        File d = new File(Core.ctx.getFilesDir(), "runtimes");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    // ── 运行时命名：jre8 / jre17 / jre21（大于 21 归一到 21） ──
    static String pickRuntimeName(int requiredMajor) {
        if (requiredMajor <= 8) return "jre8";
        if (requiredMajor <= 17) return "jre17";
        return "jre21";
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
            if (!fp.startsWith(rp + File.separator)) return null;
            String rel = fp.substring(rp.length() + 1);
            int slash = rel.indexOf(File.separatorChar);
            return slash > 0 ? rel.substring(0, slash) : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ── 子进程执行 Java（加载器安装器在 Android 9 及以下 / 兜底路径使用） ──
    /**
     * Android 10+ 的 SELinux 禁止直接 exec /data 下的二进制（哪怕权限是 755，也报 error=13），
     * 借系统 linker 去加载就没有这个限制。返回 null 表示直接执行。
     */
    static String linkerPath() {
        String[] cands = Build.SUPPORTED_64_BIT_ABIS != null
                && Build.SUPPORTED_64_BIT_ABIS.length > 0
                ? new String[]{"/system/bin/linker64", "/system/bin/linker"}
                : new String[]{"/system/bin/linker", "/system/bin/linker64"};
        for (String c : cands) {
            try { if (new File(c).canExecute()) return c; } catch (Throwable ignored) {}
        }
        return null;
    }

    /** 直接执行 java（Android 9 及以下可用）。 */
    static List<String> javaCommand(String javaPath, String... args) {
        List<String> cmd = new ArrayList<>();
        cmd.add(javaPath);
        for (String a : args) cmd.add(a);
        return cmd;
    }

    /**
     * 用系统 linker 加载 java：Android 10+ 的 SELinux 不允许直接 exec app data 下的文件（error=13），
     * linker 加载则放行。注意此时 /proc/self/exe 会指向 linker，JVM 靠它推 java.home 会算错，
     * 所以必须显式补 -Djava.home=<运行时根目录>。
     */
    static List<String> javaCommandViaLinker(String javaPath, String... args) {
        String linker = linkerPath();
        if (linker == null) return null;
        List<String> cmd = new ArrayList<>();
        cmd.add(linker);
        cmd.add(javaPath);
        String root = runtimeRootOf(javaPath);
        boolean hasJavaHome = false;
        for (String a : args) if (a.startsWith("-Djava.home=")) hasJavaHome = true;
        if (!hasJavaHome && !root.isEmpty()) cmd.add("-Djava.home=" + root);
        for (String a : args) cmd.add(a);
        return cmd;
    }

    /** .../jre17/bin/java → .../jre17 */
    static String runtimeRootOf(String javaPath) {
        try {
            File bin = new File(javaPath).getParentFile();
            File root = bin == null ? null : bin.getParentFile();
            return root == null ? "" : root.getAbsolutePath();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 子进程执行 JRE bin/java 时需要的 LD_LIBRARY_PATH。 */
    static String javaLdPath(String javaPath) {
        try {
            File java = new File(javaPath);
            File home = java.getParentFile().getParentFile();
            File libDir = new File(home, "lib");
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

    /** 递归补上执行位：os.chmod 兜底，File.setExecutable 兼容旧实现。 */
    static void forceExec(File f) {
        if (f == null) return;
        String path = f.getAbsolutePath();
        try { android.system.Os.chmod(path, 0755); } catch (Throwable ignored) {}
        try { f.setExecutable(true, false); } catch (Throwable ignored) {}
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) forceExec(k);
        }
    }

    /**
     * 保证 bin/java 真的能被执行。
     * 旧版本解压出来的运行时权限位可能是 644，先就地修复。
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

    /**
     * 自定义导入运行时的善后：换 libfreetype、覆盖原生 libawt_xawt / libjsound、补执行位。
     * （内置 JRE 由 JreInstaller 完成同样的整理。）
     */
    static void postPrepare(File dest) {
        try {
            File libDir = new File(dest, "lib");
            if (!libDir.isDirectory()) libDir.mkdirs();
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

    /** 确保指定运行时就绪。内置名（jre8/jre17/jre21）走 JreInstaller，其它按自定义目录处理。 */
    static String ensureRuntimeByName(String runtimeName, final JavaRuntime.Reporter rp) throws Exception {
        File dest = new File(runtimesDir(), runtimeName);
        File java = new File(dest, "bin/java");
        if (!runtimeName.startsWith("jre")) {
            // 自定义运行时：只要目录完整就直接用
            if (java.isFile() && ensureJavaExecutable(java)) {
                postPrepare(dest);
                return java.getAbsolutePath();
            }
            throw new Exception("未找到 Java 运行时: " + runtimeName);
        }
        synchronized (RUNTIME_LOCK) {
            int major = "jre8".equals(runtimeName) ? 8 : ("jre17".equals(runtimeName) ? 17 : 21);
            report(rp, 3, "正在准备内置 Java " + major + " 运行时...");
            File root = JreInstaller.ensure(Core.ctx, major, text -> {
                report(rp, 40, text);
                return kotlin.Unit.INSTANCE;
            });
            forceExec(new File(root, "bin"));
            File jspawn = new File(root, "lib/jspawnhelper");
            if (jspawn.isFile()) forceExec(jspawn);
            report(rp, 100, "Java " + major + " 运行时已就绪");
            Core.log("内置 Java " + major + " 运行时已释放: " + root.getAbsolutePath());
            return new File(root, "bin/java").getAbsolutePath();
        }
    }

    private static void report(JavaRuntime.Reporter rp, int pct, String msg) {
        if (rp != null) {
            try { rp.report(pct, msg); } catch (Throwable ignored) {}
        }
        try { Core.log(msg); } catch (Throwable ignored) {}
    }

    static String offlineUuid(String name) {
        return UUID.nameUUIDFromBytes(("OfflinePlayer:" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }

    /**
     * 清洗版本清单：移除无坐标依赖、空参数元素等会让参数构建抛空指针的脏数据。
     * inheritsFrom 必须保留：启动时要靠它定位父版本客户端 jar。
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
            copyAsset(asset, config);
        } catch (Throwable ignored) {}
    }

    /**
     * 游戏语言默认设为简体中文：options.txt 里没有 lang 这一项、或者还是官方默认的 en_us 时，写成 zh_cn。
     * 玩家自己在游戏里换成别的语言（ja_jp、zh_tw 等）就不再改动。
     */
    static void ensureDefaultLanguage(File gameDir) {
        try {
            File options = new File(gameDir, "options.txt");
            String text = "";
            boolean needWrite = true;
            if (options.isFile()) {
                StringBuilder sb = new StringBuilder();
                try (InputStream in = new FileInputStream(options)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
                }
                text = sb.toString();
                for (String line : text.split("\n")) {
                    String v = line.trim();
                    if (!v.startsWith("lang:")) continue;
                    String lang = v.substring("lang:".length()).trim().toLowerCase();
                    // 已经是非默认语言：尊重玩家选择
                    if (!lang.isEmpty() && !lang.equals("en_us")) needWrite = false;
                    break;
                }
            }
            if (!needWrite) return;
            final String zh = "zh_cn";
            // 去掉已有的 lang 行（可能不止一行），其余行原样保留，最后统一补一行 zh_cn
            StringBuilder out = new StringBuilder();
            if (!text.isEmpty()) {
                for (String line : text.split("\n")) {
                    if (line.trim().startsWith("lang:")) continue;
                    out.append(line).append('\n');
                }
            }
            out.append("lang:").append(zh).append('\n');
            try (FileOutputStream fos = new FileOutputStream(options)) {
                fos.write(out.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Core.log("写入默认语言失败: " + t);
        }
    }

    private static void copyAsset(String assetPath, File dest) throws Exception {
        try (InputStream in = Core.ctx.getAssets().open(assetPath);
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    /** 从版本 JSON 递归推导 Minecraft 本体版本号（整合包 → 加载器 → 原版）。 */
    static String minecraftVersionOf(String versionId, JSONObject rawMeta) {
        // 整合包实例（含已合并写入的清单）直接读取 wslPack.mcVersion，避免把实例 id 当成原版版本号
        try {
            JSONObject wsl = rawMeta == null ? null : rawMeta.optJSONObject("wslPack");
            if (wsl != null && !wsl.optString("mcVersion", "").isEmpty()) return wsl.optString("mcVersion");
            File wslFile = new File(new File(Core.versionsDir(), versionId), "wsl-pack.json");
            if (wslFile.isFile()) {
                JSONObject w = new JSONObject(Versions.readText(wslFile));
                String mc = w.optString("mcVersion", "");
                if (!mc.isEmpty()) return mc;
            }
        } catch (Throwable ignored) {}
        String cur = versionId;
        JSONObject meta = rawMeta;
        HashSet<String> seen = new HashSet<>();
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

    // ── 游戏日志基线 ──
    private static File latestLogOf(String versionId) {
        File gameDir = gameDirFor(versionId);
        return new File(gameDir, "latestlog.txt");
    }

    /** 整合包实例使用独立游戏目录（versions/<实例id>/），普通版本使用公共 .minecraft。 */
    static File gameDirFor(String versionId) {
        try {
            File versionDir = new File(Core.versionsDir(), versionId);
            if (new File(versionDir, "wsl-pack.json").isFile()) return versionDir;
        } catch (Throwable ignored) {}
        return Core.mcDir();
    }

    static void recordGameLogBaseline(String versionId) {
        try {
            File log = latestLogOf(versionId);
            Core.put("wlog:" + versionId, String.valueOf(log.isFile() ? log.length() : 0L));
        } catch (Throwable ignored) {}
    }

    /** 游戏结束重启后，把本次游戏日志补进 wsl-last-session.log，WebView 日志面板可见。 */
    static void importLatestGameLog() {
        try {
            File last = new File(new File(Core.mcDir(), "logs"), "wsl-last-session.log");
            File[] vers = Core.versionsDir().listFiles();
            if (vers == null) return;
            for (File v : vers) {
                if (!v.isDirectory()) continue;
                File log = new File(gameDirFor(v.getName()), "latestlog.txt");
                if (!log.isFile()) continue;
                String key = "wlog:" + v.getName();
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
                        String header = "\n──────── 游戏日志 (" + v.getName() + ") ────────\n";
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

    // ── 启动 ──

    /** 沿继承链从实例版本向上找第一份存在的客户端 jar。 */
    private static File findClientJar(String versionId, JSONObject rawMeta) throws Exception {
        String current = versionId;
        JSONObject currentMeta = rawMeta;
        HashSet<String> visited = new HashSet<>();
        while (currentMeta != null) {
            if (!visited.add(current)) throw new Exception("版本继承关系存在循环: " + current);
            File jar = new File(new File(Core.versionsDir(), current), current + ".jar");
            if (jar.isFile() && jar.length() > 0) return jar;
            String parent = currentMeta.optString("inheritsFrom", "");
            if (parent.isEmpty()) throw new Exception("缺少客户端 jar（" + current + "），请重新安装该版本");
            current = parent;
            currentMeta = Versions.readMeta(current);
            if (currentMeta == null) throw new Exception("缺少父版本清单（" + current + "），请重新导入整合包");
        }
        throw new Exception("缺少客户端 jar，请重新安装版本");
    }

    /**
     * 组装启动计划并拉起 GameActivity（独立 :game 进程）。
     * 入参 meta 为 Versions.resolve 合并后的有效清单。
     */
    static JSONObject launch(JSONObject cfg, JSONObject meta, int requiredMajor, String mcVersion) throws Exception {
        JSONObject res = new JSONObject();
        String versionId = cfg.optString("version");
        File versionDir = new File(Core.versionsDir(), versionId);
        if (!versionDir.isDirectory() || !new File(versionDir, versionId + ".json").isFile()) {
            throw new Exception("版本目录不完整，请先安装版本: " + versionId);
        }

        String mainClass = meta.optString("mainClass", "");
        if (mainClass == null || mainClass.trim().isEmpty()) {
            mainClass = "net.minecraft.client.main.Main";
        }
        JSONObject assetIndexObj = meta.optJSONObject("assetIndex");
        String assetsIndex = assetIndexObj == null ? "" : assetIndexObj.optString("id", "");
        if (assetsIndex.isEmpty()) assetsIndex = meta.optString("assets", "5");
        String type = meta.optString("type", "release");

        Core.log("启动内核: 晚霜自研内核 wanshuang（独立 :game 进程）");
        Core.log("版本: " + versionId + " (Minecraft " + mcVersion + ")，需要 Java "
                + (requiredMajor <= 0 ? 17 : requiredMajor));

        // 1) 清单清洗并回写
        meta = sanitizeManifest(meta);
        Versions.writeText(new File(versionDir, versionId + ".json"), meta.toString(2));

        // 2) 客户端 jar + 依赖库 classpath
        File clientJar = findClientJar(versionId, Versions.readMeta(versionId));
        clientJar = TitleBranding.patched(clientJar, Core::log);
        List<File> classpath = new ArrayList<>();
        classpath.add(clientJar);
        List<String> missing = new ArrayList<>();
        HashSet<String> seenPaths = new HashSet<>();
        JSONArray libs = meta.optJSONArray("libraries");
        if (libs != null) {
            for (int i = 0; i < libs.length(); i++) {
                JSONObject lib = libs.optJSONObject(i);
                if (lib == null) continue;
                if (!LaunchArguments.rulesAllowed(lib.optJSONArray("rules"))) continue;
                String name = lib.optString("name", "");
                if (name.startsWith("org.lwjgl")) continue; // 运行层自带适配 Android 的 LWJGL
                if (Versions.isNative(lib)) continue;       // 原生库由运行层 APK 提供
                File path = Versions.libraryPath(lib);
                if (path == null) continue;
                if (!seenPaths.add(path.getAbsolutePath())) continue;
                if (!path.isFile() || path.length() == 0) {
                    missing.add(name.isEmpty() ? path.getName() : name);
                    continue;
                }
                classpath.add(path);
            }
        }
        if (!missing.isEmpty()) {
            StringBuilder examples = new StringBuilder();
            for (int i = 0; i < Math.min(3, missing.size()); i++) {
                if (i > 0) examples.append("、");
                examples.append(missing.get(i));
            }
            throw new Exception("缺少 " + missing.size() + " 个运行库（" + examples
                    + (missing.size() > 3 ? "…" : "") + "）。请重新安装版本或重试导入整合包。");
        }

        // 3) Java 版本与运行时准备（主进程就绪，:game 进程内 ensure 会直接复用）
        int javaMajor = requiredMajor > 0 ? requiredMajor : 17;
        if (javaMajor > 21) javaMajor = 21;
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
        try {
            ensureRuntimeByName(pickRuntimeName(javaMajor), rp);
        } catch (Exception e) {
            res.put("success", false);
            res.put("error", String.valueOf(e.getMessage()));
            return res;
        }

        // 4) 内存 / 渲染器 / 分辨率
        int memoryMb = cfg.optInt("maxRam", 4096);
        if (memoryMb < 512) memoryMb = 4096;
        String rendererCfg = cfg.optString("renderer", "");
        Core.log("渲染器: " + rendererCfg + "（gl4es 用 libgl4es_114，Krypton/LTW 用 libltw，可用性以实际启动为准）");
        int resW = parseIntSafe(cfg.optString("resWidth", ""));
        int resH = parseIntSafe(cfg.optString("resHeight", ""));
        int scale = cfg.optInt("resolutionScale", 80);
        if (scale < 50) scale = 50;
        if (scale > 100) scale = 100;
        android.util.DisplayMetrics dm = Core.ctx.getResources().getDisplayMetrics();
        int width = resW > 0 ? resW : dm.widthPixels * scale / 100;
        int height = resH > 0 ? resH : dm.heightPixels * scale / 100;
        if (height > width) { int t = width; width = height; height = t; } // 游戏固定横屏
        if (width < 320) width = 320;
        if (height < 240) height = 240;

        // 5) 游戏目录与参数
        File gameDir = gameDirFor(versionId);
        if (!gameDir.isDirectory()) gameDir.mkdirs();
        File assetsDir = Core.assetsDir();
        ensureLog4jConfig(versionDir, mcVersion);
        ensureDefaultLanguage(gameDir);

        // 账号
        String username = cfg.optString("username", "Steve");
        if (username == null || username.trim().isEmpty()) username = "Steve";
        JSONObject account = cfg.optJSONObject("account");
        boolean microsoft = account != null && "microsoft".equalsIgnoreCase(account.optString("type"));
        String uuid = account == null ? "" : account.optString("uuid", "");
        if (uuid == null || uuid.trim().isEmpty()) uuid = offlineUuid(username);
        String accessToken = account == null ? "0" : account.optString("token", "0");
        if (accessToken == null || accessToken.isEmpty()) accessToken = "0";
        String userType = microsoft ? "msa" : "legacy";

        LaunchArguments.LaunchArgs args = LaunchArguments.build(
                meta, versionId, assetsIndex, type, gameDir, assetsDir, Core.librariesDir(),
                Core.ctx.getApplicationInfo().nativeLibraryDir, classpath,
                username, uuid, accessToken, userType);

        List<String> gameArgs = new ArrayList<>(args.gameArgs);
        // 游戏左下角的版本显示统一为「<游戏版本>/wanshuang launcher」
        String shownVersion = (mcVersion == null || mcVersion.trim().isEmpty()) ? versionId : mcVersion.trim();
        for (int i = 0; i + 1 < gameArgs.size(); i++) {
            if ("--version".equals(gameArgs.get(i))) {
                gameArgs.set(i + 1, shownVersion + "/wanshuang launcher");
                break;
            }
        }
        String serverAddress = cfg.optString("serverAddress", "");
        if (serverAddress != null && !serverAddress.trim().isEmpty()) {
            serverAddress = serverAddress.trim();
            if (supportsQuickPlay(mcVersion)) {
                gameArgs.add("--quickPlayMultiplayer");
                gameArgs.add(serverAddress);
            } else {
                String host = serverAddress;
                String port = "25565";
                int colon = serverAddress.lastIndexOf(':');
                if (colon > 0) {
                    host = serverAddress.substring(0, colon);
                    port = serverAddress.substring(colon + 1);
                }
                gameArgs.add("--server");
                gameArgs.add(host);
                gameArgs.add("--port");
                gameArgs.add(port);
            }
        }

        List<String> jvmArgs = new ArrayList<>();
        File log4jConfig = new File(versionDir, "log4j2.xml");
        if (log4jConfig.isFile()) {
            jvmArgs.add("-Dlog4j.configurationFile=" + log4jConfig.getAbsolutePath());
        }
        String userJvmArgs = cfg.optString("jvmArgs", "");
        if (userJvmArgs == null || userJvmArgs.trim().isEmpty()) userJvmArgs = DEFAULT_JVM_ARGS;
        java.util.StringTokenizer tok = new java.util.StringTokenizer(userJvmArgs.trim());
        while (tok.hasMoreTokens()) jvmArgs.add(tok.nextToken());

        // 6) 启动计划写入 Intent，交给 :game 进程
        Intent it = new Intent();
        it.setClassName(Core.ctx.getPackageName(), "com.wanshuang.launcher.GameActivity");
        it.putExtra("versionId", versionId);
        it.putExtra("mainClass", mainClass);
        it.putExtra("gameDirPath", gameDir.getAbsolutePath());
        it.putExtra("javaMajor", javaMajor);
        it.putExtra("memoryMb", memoryMb);
        it.putExtra("width", width);
        it.putExtra("height", height);
        it.putExtra("classpath", pathsOf(classpath));
        it.putExtra("jvmArgs", jvmArgs.toArray(new String[0]));
        it.putExtra("gameArgs", gameArgs.toArray(new String[0]));
        it.putExtra("renderer", rendererCfg);
        // 启动器「性能与操控」新配置：随启动参数带进 :game 进程作为本次运行的初始设置
        it.putExtra("resolutionScale", scale);
        it.putExtra("overlayOpacity", clampInt(cfg.optInt("overlayOpacity", 100), 15, 100));
        it.putExtra("cursorScale", clampInt(cfg.optInt("cursorScale", 100), 50, 200));
        it.putExtra("mouseSensitivity", clampInt(cfg.optInt("mouseSensitivity", 100), 20, 300));
        it.putExtra("cursorHidden", cfg.optBoolean("cursorHidden", false));
        it.putExtra("showHandle", cfg.optBoolean("showHandle", true));
        it.putExtra("gamepadEnabled", cfg.optBoolean("gamepadEnabled", false));
        it.putExtra("gamepadDeadzone", clampInt(cfg.optInt("gamepadDeadzone", 15), 5, 40));
        it.putExtra("gamepadSensitivity", clampInt(cfg.optInt("gamepadSensitivity", 100), 50, 300));
        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Core.ctx.startActivity(it);

        recordGameLogBaseline(versionId);
        try { Core.log(PluginAudit.describe()); } catch (Throwable ignored) {}
        Core.log("正在拉起游戏（晚霜 wanshuang 内核）...");
        Launch.markRunning();
        res.put("success", true);
        res.put("pid", 0);
        res.put("shell", true);
        res.put("engine", ENGINE);
        return res;
    }

    /** MC 1.20+ 支持 quickPlay 直连参数。 */
    private static boolean supportsQuickPlay(String mcVersion) {
        try {
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("(\\d+)\\.(\\d+)").matcher(mcVersion == null ? "" : mcVersion);
            if (!m.find()) return false;
            return Integer.parseInt(m.group(2)) >= 20;
        } catch (Throwable t) {
            return false;
        }
    }

    private static String[] pathsOf(List<File> files) {
        String[] out = new String[files.size()];
        for (int i = 0; i < files.size(); i++) out[i] = files.get(i).getAbsolutePath();
        return out;
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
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
