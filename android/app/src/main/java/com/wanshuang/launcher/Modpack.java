package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.URLEncoder;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 整合包导入：支持 Modrinth (.mrpack) 与 CurseForge (.zip, manifest.json)。
 * 解析清单 → 补全原版并安装加载器 → 创建独立实例 → 下载模组并校验 → 写入 overrides。
 */
public final class Modpack {

    interface Reporter {
        void progress(String stage, String message, int pct);
    }

    private Modpack() {}

    private static final class PackInfo {
        String kind;          // "modrinth" / "curseforge"
        JSONObject root;      // modrinth.index.json 或 manifest.json
        JSONObject minecraft; // CF minecraft 对象，MR 为 dependencies
        String mc = "";
        String name = "";
        String version = "1.0";
        String loaderType;    // fabric/quilt/forge/neoforge/null
        String loaderVersion = "";
        String overrideDir = "overrides";
    }

    private static JSONObject readJson(ZipFile zf, String entry) throws Exception {
        ZipEntry e = zf.getEntry(entry);
        if (e == null) return null;
        try (InputStream in = zf.getInputStream(e)) {
            return new JSONObject(Http.readAll(in));
        }
    }

    private static PackInfo readPackInfo(File pack) throws Exception {
        try (ZipFile zf = new ZipFile(pack)) {
            JSONObject mr = readJson(zf, "modrinth.index.json");
            if (mr != null) {
                PackInfo p = new PackInfo();
                p.kind = "modrinth";
                p.root = mr;
                JSONObject deps = mr.optJSONObject("dependencies");
                p.minecraft = deps;
                p.mc = deps == null ? "" : deps.optString("minecraft", "");
                p.name = mr.optString("name", stripExt(pack.getName()));
                p.version = mr.optString("versionId", "1.0");
                p.loaderType = loaderType(deps);
                if (p.loaderType != null) {
                    String key = p.loaderType.equals("fabric") ? "fabric-loader"
                            : p.loaderType.equals("quilt") ? "quilt-loader" : p.loaderType;
                    p.loaderVersion = deps.optString(key, "");
                }
                return p;
            }
            JSONObject cf = readJson(zf, "manifest.json");
            if (cf != null && cf.optJSONObject("minecraft") != null) {
                PackInfo p = new PackInfo();
                p.kind = "curseforge";
                p.root = cf;
                p.minecraft = cf.optJSONObject("minecraft");
                p.mc = p.minecraft.optString("version", "");
                p.name = cf.optString("name", stripExt(pack.getName()));
                p.version = cf.optString("version", "1.0");
                p.overrideDir = cf.isNull("overrides") ? "overrides" : cf.optString("overrides", "overrides");
                if (p.overrideDir == null || p.overrideDir.trim().isEmpty() || "null".equals(p.overrideDir.trim())) {
                    p.overrideDir = "overrides";
                }
                p.overrideDir = p.overrideDir.trim();
                while (p.overrideDir.startsWith("/")) p.overrideDir = p.overrideDir.substring(1);
                while (p.overrideDir.endsWith("/")) p.overrideDir = p.overrideDir.substring(0, p.overrideDir.length() - 1);

                JSONArray mls = p.minecraft.optJSONArray("modLoaders");
                JSONObject chosen = null;
                if (mls != null) {
                    for (int i = 0; i < mls.length(); i++) {
                        JSONObject m = mls.optJSONObject(i);
                        if (m == null) continue;
                        if (chosen == null || m.optBoolean("primary", false)) chosen = m;
                        if (m.optBoolean("primary", false)) break;
                    }
                }
                if (chosen != null) {
                    String id = chosen.optString("id", "");
                    String low = id.toLowerCase();
                    if (low.startsWith("neoforge-")) {
                        p.loaderType = "neoforge";
                        p.loaderVersion = id.substring("neoforge-".length());
                    } else if (low.startsWith("forge-")) {
                        p.loaderType = "forge";
                        p.loaderVersion = id.substring("forge-".length());
                    } else if (low.startsWith("fabric-")) {
                        p.loaderType = "fabric";
                        p.loaderVersion = id.substring("fabric-".length());
                    } else if (low.startsWith("quilt-")) {
                        p.loaderType = "quilt";
                        p.loaderVersion = id.substring("quilt-".length());
                    }
                }
                return p;
            }
            throw new Exception("不是有效的整合包（缺少 modrinth.index.json 或 CurseForge manifest.json）");
        }
    }

    static JSONObject parse(File pack) {
        JSONObject res = new JSONObject();
        try {
            if (pack == null || !pack.isFile()) throw new Exception("找不到整合包文件");
            PackInfo info = readPackInfo(pack);
            boolean cf = "curseforge".equals(info.kind);
            JSONArray files = info.root.optJSONArray("files");
            long total = 0;
            JSONArray preview = new JSONArray();
            int fileCount = files == null ? 0 : files.length();
            if (!cf && files != null) {
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f != null) total += f.optLong("fileSize", 0);
                }
            }
            if (files != null) {
                for (int i = 0; i < Math.min(files.length(), 30); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f == null) continue;
                    JSONObject pv = new JSONObject();
                    if (cf) {
                        pv.put("path", "项目 " + f.optString("projectID") + " / 文件 " + f.optString("fileID"));
                        pv.put("size", 0);
                    } else {
                        pv.put("path", f.optString("path"));
                        pv.put("size", f.optLong("fileSize", 0));
                    }
                    preview.put(pv);
                }
            }
            JSONObject loader = null;
            if (info.loaderType != null) {
                loader = new JSONObject();
                loader.put("name", loaderDisplay(info.loaderType));
                loader.put("version", info.loaderVersion);
            }
            res.put("success", true);
            res.put("filePath", pack.getAbsolutePath());
            res.put("kind", info.kind);
            res.put("files", preview);
            res.put("name", info.name);
            res.put("version", info.version);
            res.put("mcVersion", info.mc);
            res.put("loader", loader == null ? JSONObject.NULL : loader);
            res.put("fileCount", fileCount);
            res.put("totalSize", total);
            res.put("overrideCount", countOverrides(pack, info));
        } catch (Exception e) {
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject importPack(File pack, Reporter rp) {
        JSONObject res = new JSONObject();
        File instanceDir = null;
        try {
            rp.progress("parse", "正在解析整合包...", 2);
            PackInfo info = readPackInfo(pack);
            if (info.mc == null || info.mc.isEmpty()) throw new Exception("整合包未指定 Minecraft 版本");
            String mc = info.mc;
            String packName = info.name;
            String packVersion = info.version;
            boolean cf = "curseforge".equals(info.kind);

            // 补全原版：之前只下了 client.jar，缺少 libraries/assets 会让整合包导入后无法启动
            boolean baseWasReady = Versions.isBaseReady(mc);
            if (!baseWasReady) {
                rp.progress("base", "正在补全原版 " + mc + " 的依赖库与资源（首次需要几分钟）...", 5);
                JSONObject br = Versions.install(mc, (stage, msg, pct) ->
                        rp.progress("base", msg, 5 + (int) (pct * 12 / 100.0)));
                if (!br.optBoolean("success")) {
                    throw new Exception("原版 " + mc + " 安装失败: " + br.optString("error", "未知错误"));
                }
            }

            // 加载器（Loaders.install 内部也会确认原版完整）
            String loaderId = mc;
            String type = info.loaderType;
            if (type != null) {
                rp.progress("loader", "正在安装加载器 " + loaderDisplay(type) + "...", 20);
                JSONObject opts = new JSONObject();
                opts.put("mcVersion", mc);
                opts.put("loaderType", type);
                opts.put("loaderName", loaderDisplay(type));
                opts.put("loaderVersion", info.loaderVersion);
                final int[] loadLines = {0};
                JSONObject lr = Loaders.install(opts, new Loaders.Reporter() {
                    public void queue(String[] names, int done) {}
                    public void log(String msg) {
                        Core.log(msg);
                        // 安装器跑起来后进度条一直停在 20% 会让人以为卡死，
                        // 这里按日志行数把 20% 缓慢爬到 27%，并且把最新一行顶到标题上
                        loadLines[0]++;
                        int pct = 20 + Math.min(7, loadLines[0] / 8);
                        String shortMsg = msg == null ? "" : (msg.length() > 60 ? msg.substring(0, 60) : msg);
                        rp.progress("loader", shortMsg, pct);
                    }
                });
                if (!lr.optBoolean("success")) throw new Exception("加载器安装失败: " + lr.optString("error"));
                loaderId = lr.optString("newVersionId", mc);
                rp.progress("loader", "加载器就绪", 28);
            }

            String packId = uniqueId(sanitize(packName) + "-" + sanitize(packVersion));
            instanceDir = new File(Core.versionsDir(), packId);
            instanceDir.mkdirs();
            Core.log("开始导入整合包: " + packName + " (" + packId + ", " + info.kind + ")");

            // 实例 profile
            rp.progress("profile", "正在创建独立实例...", 30);
            JSONObject profile = new JSONObject();
            profile.put("id", packId);
            profile.put("inheritsFrom", loaderId);
            profile.put("type", "release");
            JSONObject wsl = new JSONObject();
            wsl.put("name", packName);
            wsl.put("version", packVersion);
            wsl.put("source", cf ? "CurseForge" : "Modrinth");
            wsl.put("mcVersion", mc);
            wsl.put("loader", type == null ? "vanilla" : type);
            profile.put("wslPack", wsl);
            Versions.writeText(Versions.metaFile(packId), profile.toString(2));
            Versions.writeText(new File(instanceDir, "wsl-pack.json"), wsl.toString(2));

            File parentJar = new File(new File(Core.versionsDir(), loaderId), loaderId + ".jar");
            if (parentJar.exists()) copyFile(parentJar, new File(instanceDir, packId + ".jar"));

            // 下载文件
            List<String> failed;
            if (cf) {
                JSONArray cfFiles = info.root.optJSONArray("files");
                List<JSONObject> todoCf = new ArrayList<>();
                if (cfFiles != null) {
                    for (int i = 0; i < cfFiles.length(); i++) {
                        JSONObject f = cfFiles.optJSONObject(i);
                        if (f != null && f.optInt("projectID", 0) > 0 && f.optInt("fileID", 0) > 0) todoCf.add(f);
                    }
                }
                rp.progress("mods", "正在下载整合包文件 0/" + todoCf.size(), 34);
                failed = downloadCurseForge(instanceDir, todoCf, rp, 34, 90);
            } else {
                JSONArray files = info.root.optJSONArray("files");
                List<JSONObject> todo = new ArrayList<>();
                if (files != null) {
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject f = files.optJSONObject(i);
                        if (f == null || f.optString("path", "").isEmpty()) continue;
                        JSONObject env = f.optJSONObject("env");
                        if (env != null && "unsupported".equals(env.optString("client"))) continue;
                        todo.add(f);
                    }
                }
                rp.progress("mods", "正在下载模组 0/" + todo.size(), 34);
                failed = downloadAll(instanceDir, todo, rp, 34, 90);
            }

            // overrides
            rp.progress("overrides", "正在写入整合包配置...", 92);
            int ov = 0, cov = 0;
            if (cf) {
                if (!info.overrideDir.isEmpty()) {
                    ov = extractDir(pack, info.overrideDir + "/", instanceDir);
                }
            } else {
                ov = extractDir(pack, "overrides/", instanceDir);
                cov = extractDir(pack, "client-overrides/", instanceDir);
            }
            Core.log("已写入整合包配置: overrides " + ov + " 个" + (cf ? "" : ", client-overrides " + cov + " 个"));

            // Android JVM 兼容补丁：TIL 模组库默认的 NativeDriver 依赖 glibc 原生库，在 Android 上会崩溃
            TilPatch.applyToInstance(instanceDir);

            File failedMark = new File(instanceDir, "wsl-pack-failed.json");
            File missingMark = new File(instanceDir, "wsl-pack-missing.json");
            // 旧版本留下的阻断标记不再生效，避免已导入的实例被永久拦截
            if (failedMark.exists()) failedMark.delete();
            if (!failed.isEmpty()) {
                // CurseForge 部分文件作者关闭了第三方分发（API 不返回 downloadUrl，MCIM/官方 CDN 也拿不到），
                // 这类单个文件缺失不应阻断整个整合包导入与启动：记录缺失清单后继续完成实例创建。
                Versions.writeText(missingMark, new JSONArray(failed).toString(2));
                Core.log("有 " + failed.size() + " 个文件无法下载，已跳过并继续导入: " + failed);
                rp.progress("done", "导入完成（" + failed.size() + " 个文件缺失，已跳过）", 100);
                res.put("success", true);
                StringBuilder warn = new StringBuilder("以下文件无法从下载源获取，已跳过：");
                for (int i = 0; i < failed.size(); i++) {
                    if (i > 0) warn.append("、");
                    warn.append(failed.get(i));
                }
                res.put("warning", warn.toString());
            } else {
                if (missingMark.exists()) missingMark.delete();
                rp.progress("done", "导入完成", 100);
                res.put("success", true);
            }
            res.put("versionId", packId);
            res.put("name", packName);
            res.put("failed", failed.size());
        } catch (Exception e) {
            Core.log("整合包导入失败: " + e.getMessage());
            rp.progress("error", String.valueOf(e.getMessage()), 0);
            if (instanceDir != null) deleteRecursive(instanceDir);
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return res;
    }

    private static List<String> downloadAll(File instanceDir, List<JSONObject> files, Reporter rp, int base, int span) {
        final List<String> failed = new ArrayList<>();
        if (files.isEmpty()) return failed;
        ExecutorService pool = Executors.newFixedThreadPool(4);
        final int total = files.size();
        final int[] finished = {0};
        List<Future<?>> futures = new ArrayList<>();
        for (JSONObject f : files) {
            futures.add(pool.submit(() -> {
                String path = f.optString("path");
                try {
                    File dest = safeFile(instanceDir, path);
                    if (dest.exists() && (!f.has("fileSize") || dest.length() == f.optLong("fileSize"))) {
                        return null;
                    }
                    File parent = dest.getParentFile();
                    if (parent != null) parent.mkdirs();
                    boolean ok = false;
                    JSONArray urls = f.optJSONArray("downloads");
                    if (urls != null) {
                        for (int u = 0; u < urls.length() && !ok; u++) {
                            String url = urls.optString(u);
                            if (url == null || url.isEmpty()) continue;
                            if (!Http.download(url, dest, null, 3)) continue;
                            if (!verify(dest, f.optJSONObject("hashes"))) {
                                dest.delete();
                                Core.log("校验失败，换源重试: " + path);
                                continue;
                            }
                            ok = true;
                        }
                    }
                    if (!ok) {
                        synchronized (failed) { failed.add(path); }
                        Core.log("下载失败: " + path);
                    }
                } catch (Exception e) {
                    synchronized (failed) { failed.add(path); }
                } finally {
                    int n;
                    synchronized (finished) { n = ++finished[0]; }
                    if (n % 2 == 0 || n == total) {
                        rp.progress("mods", "正在下载模组 " + n + "/" + total, base + (int) (n * (span - base) / (double) total));
                    }
                }
                return null;
            }));
        }
        for (Future<?> fu : futures) {
            try { fu.get(); } catch (Exception ignored) {}
        }
        pool.shutdown();
        return failed;
    }

    private static List<String> downloadCurseForge(File instanceDir, List<JSONObject> files, Reporter rp, int base, int span) {
        final List<String> failed = new ArrayList<>();
        if (files.isEmpty()) return failed;
        File modsDir = new File(instanceDir, "mods");
        if (!modsDir.exists()) modsDir.mkdirs();
        final int total = files.size();
        final int[] finished = {0};
        List<JSONObject> pending = new ArrayList<>(files);
        // 首次全量下载后，对失败项再重试一轮，避免镜像偶发 502/超时被当成永久失败
        for (int pass = 0; pass < 2 && !pending.isEmpty(); pass++) {
            final boolean firstPass = pass == 0;
            final List<JSONObject> retry = new ArrayList<>();
            ExecutorService pool = Executors.newFixedThreadPool(4);
            List<Future<?>> futures = new ArrayList<>();
            for (JSONObject f : pending) {
                futures.add(pool.submit(() -> {
                    int projectId = f.optInt("projectID");
                    int fileId = f.optInt("fileID");
                    String label = "CurseForge " + projectId + "/" + fileId;
                    String missingName = label;
                    boolean ok = false;
                    try {
                        JSONObject data = NetFeatures.cfFile(String.valueOf(projectId), String.valueOf(fileId));
                        String fileName = data.optString("fileName", "");
                        if (fileName == null || fileName.isEmpty()) fileName = "mod-" + projectId + "-" + fileId + ".jar";
                        fileName = fileName.replaceAll("[\\\\/:*?\"<>|]", "_");
                        missingName = "mods/" + fileName;
                        // 注意：Android 自带 org.json 的 optString 会把 JSON null 变成字符串 "null"，
                        // CurseForge 未开放 API 分发时会返回 downloadUrl:null，必须按非 http 地址回退拼接 CDN
                        String directUrl = data.optString("downloadUrl", "");
                        if (directUrl == null || !directUrl.startsWith("http")) directUrl = forgeCdnUrl(fileId, fileName);
                        File dest = new File(modsDir, fileName);
                        if (dest.exists() && isValidArchive(dest, fileName)) {
                            ok = true;
                            return null;
                        }
                        if (dest.exists()) dest.delete();
                        File parent = dest.getParentFile();
                        if (parent != null) parent.mkdirs();
                        for (String url : cfDownloadCandidates(directUrl, fileId, fileName)) {
                            if (url == null || url.isEmpty()) continue;
                            Core.log("CF 下载候选: " + fileName + " → " + url);
                            if (Http.download(url, dest, null, 3) && isValidArchive(dest, fileName)) {
                                ok = true;
                                break;
                            }
                            if (dest.exists()) dest.delete();
                        }
                    } catch (Exception e) {
                        Core.log("下载失败: " + label + " - " + e.getMessage());
                    }
                    if (!ok) {
                        if (firstPass) {
                            synchronized (retry) { retry.add(f); }
                        } else {
                            synchronized (failed) { failed.add(missingName); }
                            Core.log("下载失败（已跳过）: " + label + " (" + missingName + ")");
                        }
                    }
                    if (firstPass) {
                        int n;
                        synchronized (finished) { n = ++finished[0]; }
                        if (n % 2 == 0 || n == total) {
                            rp.progress("mods", "正在下载整合包文件 " + n + "/" + total, base + (int) (n * (span - base) / (double) total));
                        }
                    }
                    return null;
                }));
            }
            for (Future<?> fu : futures) {
                try { fu.get(); } catch (Exception ignored) {}
            }
            pool.shutdown();
            pending = retry;
            if (!pending.isEmpty()) {
                Core.log("有 " + pending.size() + " 个文件首次下载失败，正在重试...");
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
            }
        }
        return failed;
    }

    /** 校验下载结果是否像有效文件：jar/zip 必须是合法 ZIP 头，其它文件至少非空。 */
    private static boolean isValidArchive(File f, String fileName) {
        if (!f.isFile() || f.length() <= 0) return false;
        String lower = fileName == null ? "" : fileName.toLowerCase();
        if (lower.endsWith(".jar") || lower.endsWith(".zip")) {
            if (f.length() < 64) return false;
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                byte[] head = new byte[4];
                if (in.read(head) < 4) return false;
                // 普通 ZIP 头 "PK\3\4"；空包/异常包不是合法模组文件
                return head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4;
            } catch (Exception e) {
                return false;
            }
        }
        return true;
    }

    /** CurseForge API 不返回 downloadUrl 时，按 CDN 规则拼出直链 */
    private static String forgeCdnUrl(int fileId, String fileName) {
        try {
            long id = fileId;
            String encoded = URLEncoder.encode(fileName, "UTF-8").replace("+", "%20");
            return "https://edge.forgecdn.net/files/" + (id / 1000) + "/" + String.format("%03d", id % 1000) + "/" + encoded;
        } catch (Exception e) {
            return "";
        }
    }

    /** 国内访问 edge.forgecdn.net 不稳定，先走 MCIM CDN 镜像，再回退官方 CDN。 */
    private static List<String> cfDownloadCandidates(String directUrl, int fileId, String fileName) {
        List<String> urls = new ArrayList<>();
        String edge = (directUrl != null && directUrl.startsWith("http")) ? directUrl : forgeCdnUrl(fileId, fileName);
        String mirrored = mcimForgeCdnUrl(edge);
        if (mirrored != null && !mirrored.isEmpty() && !mirrored.equals(edge)) urls.add(mirrored);
        if (edge != null && !edge.isEmpty()) urls.add(edge);
        return urls;
    }

    private static String mcimForgeCdnUrl(String url) {
        if (url == null || url.isEmpty()) return "";
        for (String host : new String[]{"https://edge.forgecdn.net", "https://mediafilez.forgecdn.net"}) {
            if (url.startsWith(host)) return "https://mod.mcimirror.top" + url.substring(host.length());
        }
        return url;
    }

    private static boolean verify(File f, JSONObject hashes) {
        if (hashes == null) return true;
        try {
            String algo = hashes.has("sha1") ? "SHA-1" : hashes.has("sha512") ? "SHA-512" : null;
            if (algo == null) return true;
            String expected = hashes.optString(algo.equals("SHA-1") ? "sha1" : "sha512").toLowerCase();
            MessageDigest md = MessageDigest.getInstance(algo);
            try (InputStream in = new java.io.FileInputStream(f)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format("%02x", b));
            return sb.toString().equals(expected);
        } catch (Exception e) {
            return false;
        }
    }

    private static int extractDir(File pack, String prefix, File dest) {
        int count = 0;
        try (ZipFile zf = new ZipFile(pack)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                if (!e.getName().startsWith(prefix) || e.isDirectory()) continue;
                String rel = e.getName().substring(prefix.length());
                if (rel.isEmpty()) continue;
                File out;
                try {
                    out = safeFile(dest, rel);
                } catch (Exception ex) {
                    Core.log("跳过非法路径: " + e.getName());
                    continue;
                }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (InputStream in = zf.getInputStream(e); FileOutputStream fo = new FileOutputStream(out)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
                }
                count++;
            }
        } catch (Exception e) {
            Core.log("写入 overrides 失败: " + e.getMessage());
        }
        return count;
    }

    private static int countOverrides(File pack, PackInfo info) {
        int count = 0;
        String prefix = "curseforge".equals(info.kind) ? (info.overrideDir + "/") : "overrides/";
        try (ZipFile zf = new ZipFile(pack)) {
            Enumeration<? extends ZipEntry> en = zf.entries();
            while (en.hasMoreElements()) {
                ZipEntry e = en.nextElement();
                String n = e.getName();
                if (!e.isDirectory() && (n.startsWith(prefix)
                        || (!"curseforge".equals(info.kind) && n.startsWith("client-overrides/")))) count++;
            }
        } catch (Exception ignored) {}
        return count;
    }

    private static File safeFile(File base, String rel) throws Exception {
        String clean = rel.replace('\\', '/');
        while (clean.startsWith("./")) clean = clean.substring(2);
        if (clean.startsWith("/") || clean.contains("..")) throw new Exception("非法路径: " + rel);
        File f = new File(base, clean);
        String bp = base.getCanonicalPath();
        String fp = f.getCanonicalPath();
        if (!fp.startsWith(bp + File.separator) && !fp.equals(bp)) throw new Exception("非法路径: " + rel);
        return f;
    }

    private static String loaderType(JSONObject deps) {
        if (deps == null) return null;
        if (deps.has("fabric-loader")) return "fabric";
        if (deps.has("quilt-loader")) return "quilt";
        if (deps.has("neoforge")) return "neoforge";
        if (deps.has("forge")) return "forge";
        return null;
    }

    private static String loaderDisplay(String type) {
        if ("neoforge".equals(type)) return "NeoForge";
        if ("fabric".equals(type)) return "Fabric";
        if ("quilt".equals(type)) return "Quilt";
        if ("forge".equals(type)) return "Forge";
        return type == null ? "vanilla" : type;
    }

    private static String uniqueId(String base) {
        String id = base;
        int i = 2;
        while (new File(Core.versionsDir(), id).exists()) {
            id = base + "-" + i;
            i++;
        }
        return id;
    }

    private static String sanitize(String s) {
        if (s == null) return "pack";
        String out = s.trim().replaceAll("[\\\\/:*?\"<>|\\s]+", "-");
        if (out.length() > 40) out = out.substring(0, 40);
        return out.isEmpty() ? "pack" : out;
    }

    private static String stripExt(String name) {
        int i = name.lastIndexOf('.');
        return i > 0 ? name.substring(0, i) : name;
    }

    private static void copyFile(File src, File dst) {
        try (InputStream in = new java.io.FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Exception ignored) {}
    }

    private static void deleteRecursive(File f) {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }
}