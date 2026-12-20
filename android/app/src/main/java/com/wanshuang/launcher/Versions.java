package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 版本管理：清单、解析（含 inheritsFrom 合并）、依赖库/资源/运行库安装。
 * 逻辑对齐 PC 版 main.js 的 resolveVersion / resolveLibraries / resolveAssets / extractNatives。
 * 平台判定统一按 linux 处理（安卓内核），架构 arm64 由上层启动参数接管。
 */
public final class Versions {

    interface Reporter { void report(String stage, String message, int pct); }

    /** 依赖库与资源文件并发数：对齐 PC 版资源批量并发，避免手机版逐文件排队。 */
    private static final int LIBRARY_CONCURRENCY = 8;
    private static final int ASSET_CONCURRENCY = 20;

    private Versions() {}

    // ── 清单 ──
    static JSONArray manifest() throws Exception {
        JSONObject root = Http.manifestJson();
        JSONArray src = root.optJSONArray("versions");
        JSONArray out = new JSONArray();
        if (src == null) return out;
        for (int i = 0; i < src.length(); i++) {
            JSONObject v = src.getJSONObject(i);
            JSONObject o = new JSONObject();
            o.put("id", v.optString("id"));
            o.put("type", v.optString("type"));
            o.put("time", v.optString("time"));
            o.put("releaseTime", v.optString("releaseTime"));
            o.put("url", v.optString("url"));
            out.put(o);
        }
        return out;
    }

    static JSONArray localVersions() {
        JSONArray arr = new JSONArray();
        File[] dirs = Core.versionsDir().listFiles();
        if (dirs == null) return arr;
        for (File d : dirs) {
            if (d.isDirectory() && new File(d, d.getName() + ".json").exists()) arr.put(d.getName());
        }
        return arr;
    }

    static File metaFile(String id) {
        return new File(new File(Core.versionsDir(), id), id + ".json");
    }

    static JSONObject readMeta(String id) {
        JSONObject meta = rawReadMeta(id);
        if (meta != null) repairMeta(id, meta);
        return meta;
    }

    private static JSONObject rawReadMeta(String id) {
        try {
            return new JSONObject(readText(metaFile(id)));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 兼容早期被启动器清单清洗误删掉 inheritsFrom 的整合包实例：
     * wsl-pack.json 仍保留 MC 版本和加载器类型，可据此把父版本链补回来，
     * 并把继承链上的原版/加载器 jar 复制到实例目录，避免第二次进入时误报缺客户端 jar。
     */
    private static void repairMeta(String id, JSONObject meta) {
        try {
            if (meta == null) return;
            File dir = new File(Core.versionsDir(), id);
            File wslPack = new File(dir, "wsl-pack.json");
            JSONObject wsl = wslPack.isFile() ? new JSONObject(readText(wslPack)) : meta.optJSONObject("wslPack");
            if (wsl == null) return;

            // Shell.launch 会把合并后的完整清单写回实例 json（含 mainClass + libraries，不含 inheritsFrom）。
            // 这类已合并清单不能再补 inheritsFrom，否则每次启动都会把父版本参数重复拼接一遍。
            boolean mergedManifest = !meta.optString("mainClass", "").trim().isEmpty() && meta.has("libraries");
            if (mergedManifest) {
                if (meta.has("inheritsFrom")) {
                    meta.remove("inheritsFrom");
                    writeText(metaFile(id), meta.toString(2));
                }
                ensureInstanceJar(id, new HashSet<String>());
                return;
            }

            String mc = wsl.optString("mcVersion", "");
            String loader = wsl.optString("loader", "vanilla");
            String parent = meta.optString("inheritsFrom", "");
            if (parent.isEmpty() && !mc.isEmpty()) {
                List<String> candidates = new ArrayList<>();
                if ("vanilla".equals(loader)) {
                    candidates.add(mc);
                } else {
                    candidates.add(mc + "-" + loader);
                    candidates.add(mc);
                }
                for (String candidate : candidates) {
                    if (candidate.isEmpty()) continue;
                    File parentDir = new File(Core.versionsDir(), candidate);
                    if (parentDir.isDirectory() && metaFile(candidate).isFile()) {
                        parent = candidate;
                        break;
                    }
                }
                if (!parent.isEmpty()) {
                    meta.put("inheritsFrom", parent);
                    writeText(metaFile(id), meta.toString(2));
                }
            }
            ensureInstanceJar(id, new HashSet<String>());
        } catch (Throwable ignored) {}
    }

    private static void ensureInstanceJar(String id, Set<String> seen) {
        if (id == null || id.isEmpty() || !seen.add(id)) return;
        File own = new File(new File(Core.versionsDir(), id), id + ".jar");
        if (own.isFile() && own.length() > 0) return;
        File src = findChainJar(id, new HashSet<String>());
        if (src != null) {
            try { copyFile(src, own); } catch (Throwable ignored) {}
        }
    }

    private static File findChainJar(String id, Set<String> seen) {
        if (id == null || id.isEmpty() || !seen.add(id)) return null;
        File dir = new File(Core.versionsDir(), id);
        File jar = new File(dir, id + ".jar");
        if (jar.isFile() && jar.length() > 0) return jar;
        JSONObject meta = rawReadMeta(id);
        String parent = meta == null ? "" : meta.optString("inheritsFrom", "");
        if (parent.isEmpty()) {
            // 已合并清单的整合包实例没有 inheritsFrom，按 wsl-pack.json 里的加载器/原版版本找回父 jar
            try {
                File wslPack = new File(dir, "wsl-pack.json");
                if (wslPack.isFile()) {
                    JSONObject wsl = new JSONObject(readText(wslPack));
                    String mc = wsl.optString("mcVersion", "");
                    String loader = wsl.optString("loader", "vanilla");
                    if (!mc.isEmpty()) {
                        if (!"vanilla".equals(loader)) {
                            File p = findChainJar(mc + "-" + loader, seen);
                            if (p != null) return p;
                        }
                        File p = findChainJar(mc, seen);
                        if (p != null) return p;
                    }
                }
            } catch (Throwable ignored) {}
            return null;
        }
        return findChainJar(parent, seen);
    }

    private static void copyFile(File src, File dst) throws Exception {
        File parent = dst.getParentFile();
        if (parent != null) parent.mkdirs();
        try (InputStream in = new FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    static String readText(File f) throws Exception {
        long length = f.length();
        if (length < 0 || length > 16L * 1024L * 1024L) throw new Exception("文件过大或不可读: " + f.getName());
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream((int) length);
        try (InputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 解析版本：本地有就直接读，没有就从镜像拉；带 inheritsFrom 时递归合并并拦截循环引用。 */
    static JSONObject resolve(String id) throws Exception {
        return resolve(id, new HashSet<String>());
    }

    private static JSONObject resolve(String id, HashSet<String> visiting) throws Exception {
        if (id == null || id.trim().isEmpty()) throw new Exception("版本 id 为空");
        if (!visiting.add(id)) throw new Exception("版本继承关系存在循环: " + id);
        if (visiting.size() > 16) throw new Exception("版本继承层级过深: " + id);
        File local = metaFile(id);
        JSONObject meta;
        if (local.exists()) {
            meta = new JSONObject(readText(local));
        } else {
            JSONObject manifest = Http.manifestJson();
            JSONArray vs = manifest.optJSONArray("versions");
            String url = null;
            if (vs != null) {
                for (int i = 0; i < vs.length(); i++) {
                    if (id.equals(vs.getJSONObject(i).optString("id"))) {
                        url = vs.getJSONObject(i).optString("url");
                        break;
                    }
                }
            }
            if (url == null) throw new Exception("未找到父版本或版本: " + id);
            meta = Http.getJsonMojangWithFallback(url);
            File dir = local.getParentFile();
            if (dir != null && !dir.exists()) dir.mkdirs();
            writeText(local, meta.toString(2));
        }
        String parentId = meta.optString("inheritsFrom", "");
        if (!parentId.isEmpty()) {
            JSONObject parent = resolve(parentId, visiting);
            meta = merge(parent, meta);
        }
        visiting.remove(id);
        return meta;
    }

    /** 子版本覆盖父版本：libraries 按名字去重、arguments 拼接、mainClass 取子版本。 */
    static JSONObject merge(JSONObject parent, JSONObject child) throws Exception {
        JSONObject out = new JSONObject(parent.toString());
        java.util.Iterator<String> keys = child.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if ("inheritsFrom".equals(key)) continue;
            Object cv = child.get(key);
            if ("libraries".equals(key)) {
                Set<String> childNames = new HashSet<>();
                JSONArray cl = child.optJSONArray("libraries");
                if (cl != null) for (int i = 0; i < cl.length(); i++) childNames.add(cl.getJSONObject(i).optString("name"));
                JSONArray merged = new JSONArray();
                JSONArray pl = parent.optJSONArray("libraries");
                if (pl != null) {
                    for (int i = 0; i < pl.length(); i++) {
                        JSONObject lib = pl.getJSONObject(i);
                        if (!childNames.contains(lib.optString("name"))) merged.put(lib);
                    }
                }
                if (cl != null) for (int i = 0; i < cl.length(); i++) merged.put(cl.get(i));
                out.put("libraries", merged);
            } else if ("arguments".equals(key) && cv instanceof JSONObject) {
                JSONObject pa = parent.optJSONObject("arguments");
                JSONObject ca = (JSONObject) cv;
                JSONObject args = pa == null ? new JSONObject() : new JSONObject(pa.toString());
                if (ca.has("game")) args.put("game", concat(pa == null ? null : pa.optJSONArray("game"), ca.optJSONArray("game")));
                if (ca.has("jvm")) args.put("jvm", concat(pa == null ? null : pa.optJSONArray("jvm"), ca.optJSONArray("jvm")));
                out.put("arguments", args);
            } else {
                out.put(key, cv);
            }
        }
        return out;
    }

    private static JSONArray concat(JSONArray a, JSONArray b) {
        JSONArray r = new JSONArray();
        if (a != null) for (int i = 0; i < a.length(); i++) r.put(a.opt(i));
        if (b != null) for (int i = 0; i < b.length(); i++) r.put(b.opt(i));
        return r;
    }

    // ── 规则判定（安卓按 linux） ──
    static boolean ruleMatches(JSONObject lib) {
        JSONArray rules = lib.optJSONArray("rules");
        if (rules == null || rules.length() == 0) return true;
        for (int i = 0; i < rules.length(); i++) {
            JSONObject rule = rules.optJSONObject(i);
            boolean match = true;
            JSONObject os = rule == null ? null : rule.optJSONObject("os");
            if (os != null) {
                String name = os.optString("name", "");
                if (!name.isEmpty() && !"linux".equals(name)) match = false;
                String arch = os.optString("arch", "");
                if (!arch.isEmpty() && !"aarch64".equals(arch) && !"arm64".equals(arch) && !"x86_64".equals(arch)) {
                    // 安卓为 arm64；PC 端写法是 x86，这里不把 x86 专属库当匹配
                    if (!arch.contains("arm")) match = false;
                }
            }
            JSONObject features = rule.optJSONObject("features");
            if (features != null && features.optBoolean("is_demo_user", false)) match = false;
            if (match) return !"disallow".equals(rule.optString("action"));
        }
        return false;
    }

    static String mavenPath(String name) {
        String[] p = name.split(":");
        if (p.length < 3) return null;
        String version = p[2];
        String classifier = p.length > 3 ? p[3] : "";
        String ext = "jar";
        int at = version.indexOf('@');
        if (at >= 0) {
            ext = version.substring(at + 1);
            version = version.substring(0, at);
        }
        at = classifier.indexOf('@');
        if (at >= 0) {
            ext = classifier.substring(at + 1);
            classifier = classifier.substring(0, at);
        }
        String suffix = classifier.isEmpty() ? "" : "-" + classifier;
        return p[0].replace('.', '/') + "/" + p[1] + "/" + version + "/" +
                p[1] + "-" + version + suffix + "." + ext;
    }

    static File libraryPath(JSONObject lib) {
        JSONObject artifact = lib.optJSONObject("downloads") == null ? null : lib.optJSONObject("downloads").optJSONObject("artifact");
        String p = artifact == null ? null : artifact.optString("path", "");
        if (p == null || p.isEmpty()) p = mavenPath(lib.optString("name", ""));
        return p == null ? null : new File(Core.librariesDir(), p);
    }

    static String libraryUrl(JSONObject lib) {
        JSONObject downloads = lib.optJSONObject("downloads");
        JSONObject artifact = downloads == null ? null : downloads.optJSONObject("artifact");
        if (artifact != null && !artifact.optString("url", "").isEmpty()) return artifact.optString("url");
        String base = lib.optString("url", "");
        String p = mavenPath(lib.optString("name", ""));
        if (!base.isEmpty() && p != null) {
            if (!base.endsWith("/")) base += "/";
            return base + p;
        }
        return null;
    }

    static final String[] NATIVE_KEYS = {"natives-linux", "natives-linux-64", "natives-linux-arm64", "natives-android", "natives-android-arm64"};

    static String nativeKey(JSONObject lib) {
        JSONObject downloads = lib.optJSONObject("downloads");
        JSONObject classifiers = downloads == null ? null : downloads.optJSONObject("classifiers");
        if (classifiers != null) {
            for (String c : NATIVE_KEYS) if (classifiers.has(c)) return c;
            return null;
        }
        // 26.x 起的新格式：classifier 直接写在 name 末尾（org.lwjgl:lwjgl:3.4.1:natives-linux），artifact 就是 native jar
        String name = lib.optString("name", "");
        int idx = name.lastIndexOf(':');
        if (idx > 0) {
            String cls = name.substring(idx + 1);
            for (String c : NATIVE_KEYS) if (c.equals(cls)) return c;
        }
        return null;
    }

    static boolean isNative(JSONObject lib) { return nativeKey(lib) != null; }

    // ── 安装 ──
    static JSONObject install(String versionId, Reporter report) {
        JSONObject result = new JSONObject();
        try {
            report.report("meta", "正在获取版本信息...", 3);
            JSONObject meta = resolve(versionId);
            Core.log("开始安装版本: " + versionId);

            // 1) 依赖库 + 客户端 jar
            List<JSONObject> libs = new ArrayList<>();
            JSONArray la = meta.optJSONArray("libraries");
            if (la != null) {
                for (int i = 0; i < la.length(); i++) {
                    JSONObject lib = la.optJSONObject(i);
                    if (lib != null && ruleMatches(lib) && !isNative(lib)) libs.add(lib);
                }
            }
            int total = libs.size() + 1;
            final int[] done = {0};
            final int[] libFailed = {0};
            report.report("libraries", "正在下载依赖库 0/" + total, 8);
            ExecutorService libPool = Executors.newFixedThreadPool(LIBRARY_CONCURRENCY);
            List<Future<?>> libJobs = new ArrayList<>();
            for (JSONObject lib : libs) {
                libJobs.add(libPool.submit(() -> {
                    File dest = libraryPath(lib);
                    boolean ok = true;
                    if (dest == null) {
                        ok = false;
                    } else if (!dest.isFile() || dest.length() == 0) {
                        String url = libraryUrl(lib);
                        ok = false;
                        if (url != null) ok = downloadMojangWithFallback(url, dest, 3, 30000);
                        ok = ok && dest.isFile() && dest.length() > 0;
                    }
                    if (!ok) {
                        synchronized (libFailed) { libFailed[0]++; }
                        Core.log("依赖库缺失或下载失败: " + lib.optString("name"));
                    }
                    int d;
                    synchronized (done) { d = ++done[0]; }
                    int pct = 8 + (int) ((d / (double) Math.max(total, 1)) * 32);
                    if (d % 4 == 0 || d == total) report.report("libraries", "正在下载依赖库 " + d + "/" + total, pct);
                    return null;
                }));
            }
            for (Future<?> fj : libJobs) {
                try { fj.get(); } catch (Exception ignored) {}
            }
            libPool.shutdown();

            File clientJar = new File(new File(Core.versionsDir(), versionId), versionId + ".jar");
            JSONObject downloads = meta.optJSONObject("downloads");
            JSONObject client = downloads == null ? null : downloads.optJSONObject("client");
            if ((!clientJar.isFile() || clientJar.length() == 0) && client != null && !client.optString("url", "").isEmpty()) {
                Core.log("下载客户端 jar: " + versionId);
                downloadMojangWithFallback(client.optString("url"), clientJar, 3, 30000);
            }
            boolean clientReady = clientJar.isFile() && clientJar.length() > 0;
            if (!clientReady) Core.log("客户端 jar 缺失或下载失败: " + versionId);
            done[0]++;
            report.report("libraries", "依赖库完成 " + done[0] + "/" + total, 40);

            // 2) 资源索引
            report.report("assets-index", "正在获取资源索引...", 42);
            JSONObject assetIndex = meta.optJSONObject("assetIndex");
            JSONObject indexData = null;
            if (assetIndex != null) {
                File idxFile = new File(Core.assetsDir(), "indexes/" + assetIndex.optString("id") + ".json");
                if (!idxFile.exists()) {
                    Core.log("下载资源索引: " + assetIndex.optString("id"));
                    downloadMojangWithFallback(assetIndex.optString("url"), idxFile, 3, 30000);
                }
                if (idxFile.exists()) indexData = new JSONObject(readText(idxFile));
            }

            // 3) 资源对象
            int assetsOk = 0, assetsTotal = 0, assetsFailed = 0;
            if (indexData != null) {
                report.report("assets", "正在校验资源文件...", 45);
                JSONObject objects = indexData.optJSONObject("objects");
                assetsTotal = objects == null ? 0 : objects.length();
                int[] assetRes = downloadAssets(objects, report, assetsTotal);
                assetsOk = assetRes[0];
                assetsFailed = assetRes[1];
            }

            // 4) 运行库解压
            report.report("natives", "正在解压运行库...", 97);
            extractNatives(meta, versionId);

            int failedTotal = assetsFailed + libFailed[0] + (clientReady ? 0 : 1) + (assetIndex != null && indexData == null ? 1 : 0);
            int fatalFailed = libFailed[0] + (clientReady ? 0 : 1) + (assetIndex != null && indexData == null ? 1 : 0);
            if (failedTotal == 0) {
                try {
                    writeText(new File(new File(Core.versionsDir(), versionId), ".wsl_ready"), String.valueOf(System.currentTimeMillis()));
                } catch (Exception ignored) {}
            } else {
                new File(new File(Core.versionsDir(), versionId), ".wsl_ready").delete();
            }
            boolean installed = fatalFailed == 0;
            String summary = installed ? (assetsFailed == 0 ? "安装完成" : "安装完成，但有 " + assetsFailed + " 个资源文件待补齐")
                    : "安装未完成：" + fatalFailed + " 个关键文件缺失";
            report.report(installed ? "done" : "error", summary, installed ? 100 : 0);
            Core.log("版本安装" + (installed ? "完成" : "未完成") + ": " + versionId + "（新下载资源 " + assetsOk + "/" + assetsTotal + "，资源失败 " + assetsFailed + "，依赖库失败 " + libFailed[0] + "，客户端 " + clientReady + "）");
            result.put("success", installed);
            result.put("versionId", versionId);
            if (failedTotal > 0) result.put(installed ? "warning" : "error", summary + "，请重试安装补齐");
        } catch (Exception e) {
            Core.log("安装失败: " + e.getMessage());
            report.report("error", String.valueOf(e.getMessage()), 0);
            try {
                result.put("success", false);
                result.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return result;
    }


    /** 标记：原版依赖库 / 客户端 / 资源 / 运行库都已补齐。 */
    static boolean isBaseReady(String versionId) {
        return new File(new File(Core.versionsDir(), versionId), ".wsl_ready").isFile();
    }

    /** 安装加载器 / 导入整合包前确保原版完整安装，避免只下了一个 client.jar 导致缺 libs/assets 启动失败。 */
    static JSONObject ensureBaseInstalled(String versionId, Reporter report) {
        if (isBaseReady(versionId)) {
            JSONObject o = new JSONObject();
            try { o.put("success", true); o.put("alreadyInstalled", true); } catch (Exception ignored) {}
            return o;
        }
        return install(versionId, report);
    }

    private static int[] downloadAssets(JSONObject objects, Reporter report, int total) throws Exception {
        if (objects == null || total == 0) return new int[]{0, 0};
        JSONArray keys = objects.names();
        if (keys == null) return new int[]{0, 0};
        File objectsDir = new File(Core.assetsDir(), "objects");
        ExecutorService pool = Executors.newFixedThreadPool(ASSET_CONCURRENCY);
        final int[] checked = {0};
        final int[] downloaded = {0};
        final int[] failed = {0};
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < keys.length(); i++) {
            final String key = keys.optString(i);
            futures.add(pool.submit(() -> {
                try {
                    JSONObject obj = objects.optJSONObject(key);
                    if (obj == null) return null;
                    String hash = obj.optString("hash");
                    if (hash.length() < 4) return null;
                    String prefix = hash.substring(0, 2);
                    File dest = new File(objectsDir, prefix + "/" + hash);
                    long expectedSize = obj.optLong("size", -1L);
                    if (!dest.exists() || dest.length() == 0 || (expectedSize > 0 && dest.length() != expectedSize)) {
                        String primary = "https://resources.download.minecraft.net/" + prefix + "/" + hash;
                        String backup = "https://bmclapi2.bangbang93.com/assets/" + prefix + "/" + hash;
                        boolean ok = Http.download(primary, dest, null, 3, 30000);
                        if (!ok) ok = Http.download(backup, dest, null, 3, 30000);
                        if (ok) synchronized (downloaded) { downloaded[0]++; }
                        else synchronized (failed) { failed[0]++; }
                    }
                } catch (Exception ignored) {
                    synchronized (failed) { failed[0]++; }
                } finally {
                    int c;
                    synchronized (checked) { c = ++checked[0]; }
                    if (c % 100 == 0 || c == total) {
                        int pct = 45 + (int) ((c / (double) Math.max(total, 1)) * 50);
                        report.report("assets", "正在下载资源文件 " + c + "/" + total, pct);
                        Core.emit("mc:progress", String.valueOf(Math.round(c * 100f / Math.max(total, 1))));
                    }
                }
                return null;
            }));
        }
        for (Future<?> f : futures) {
            try { f.get(); } catch (Exception ignored) {}
        }
        pool.shutdown();
        return new int[]{downloaded[0], failed[0]};
    }

    static void extractNatives(JSONObject meta, String versionId) {
        File out = new File(Core.nativesDir(), versionId);
        if (!out.exists()) out.mkdirs();
        JSONArray libs = meta.optJSONArray("libraries");
        if (libs == null) return;
        int found = 0, extracted = 0;
        for (int i = 0; i < libs.length(); i++) {
            JSONObject lib = libs.optJSONObject(i);
            if (lib == null || !ruleMatches(lib)) continue;
            String key = nativeKey(lib);
            if (key == null) continue;
            found++;
            try {
                JSONObject dl = lib.optJSONObject("downloads");
                JSONObject classifiers = dl == null ? null : dl.optJSONObject("classifiers");
                JSONObject cls = classifiers == null ? null : classifiers.optJSONObject(key);
                // 新格式没有 classifiers，artifact 本身就是 native jar
                if (cls == null && dl != null) cls = dl.optJSONObject("artifact");
                if (cls == null) continue;
                File jar = new File(Core.librariesDir(), cls.optString("path"));
                if (!jar.exists() && !cls.optString("url", "").isEmpty()) {
                    downloadMojangWithFallback(cls.optString("url"), jar, 3, 30000);
                }
                if (!jar.exists()) continue;
                try (ZipFile zip = new ZipFile(jar)) {
                    Enumeration<? extends ZipEntry> en = zip.entries();
                    while (en.hasMoreElements()) {
                        ZipEntry e = en.nextElement();
                        if (e.isDirectory() || e.getName().contains("META-INF")) continue;
                        File target = new File(out, new File(e.getName()).getName());
                        try (InputStream in = zip.getInputStream(e); FileOutputStream fo = new FileOutputStream(target)) {
                            byte[] buf = new byte[32 * 1024];
                            int n;
                            while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                        }
                    }
                    extracted++;
                }
            } catch (Exception e) {
                Core.log("运行库解压失败: " + e.getMessage());
            }
        }
        if (found == 0) Core.log("该版本没有需要解压的原生库");
        else Core.log("原生库解压: " + extracted + "/" + found);
    }

    /** 下载 Mojang 文件；首选失败（含镜像失败）时回退 BMCLAPI 直链。 */
    static boolean downloadMojangWithFallback(String url, File dest, int retries, int timeoutMs) {
        if (url == null || url.isEmpty()) return false;
        if (Http.download(url, dest, null, retries, timeoutMs)) return true;
        String backup = Http.rewriteToBmclapi(url);
        if (!backup.equals(url)) return Http.download(backup, dest, null, Math.max(2, retries), timeoutMs);
        return false;
    }

    static void writeText(File f, String text) throws Exception {
        File p = f.getParentFile();
        if (p != null && !p.exists()) p.mkdirs();
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }
}