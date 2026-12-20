package com.wanshuang.launcher;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** HTTP 封装：镜像转发、JSON 请求、带进度的下载。对应 PC 版 main.js 的 httpGet / httpPost / downloadWithRetry。 */
public final class Http {

    static final String UA = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) WanshuangLauncher";

    /** 默认域名；可用 WSL_DOMAIN 环境变量或 wsl.domain 系统属性覆盖，便于打包测试。 */
    static final String WANSHUANG_DOMAIN = resolveConfig("wanshuanglauncher.shejiaoquan.top", "WSL_DOMAIN", "wsl.domain");
    static final String WANSHUANG_MIRROR_URL = "http://" + WANSHUANG_DOMAIN + ":8668";

    static final String[] MIRROR_NAMES = {"Official", "BMCLAPI", "MCIM", "MC-SDK", "晚霜镜像"};
    static final String[] MIRROR_URLS = {
            "https://piston-meta.mojang.com",
            "https://bmclapi2.bangbang93.com",
            "https://download.mcimirror.top",
            "https://mc-sdk.xinghai.dev",
            WANSHUANG_MIRROR_URL
    };
    /** 晚霜镜像是全量镜像：清单、客户端、库、资源、加载器元数据与 Maven 都走同一套路径映射。 */
    static final boolean[] FULL_MIRROR = {false, false, false, false, true};
    static final String MODRINTH_API = "https://api.modrinth.com/v2";
    static final String MODRINTH_MIRROR = "https://mod.mcimirror.top/modrinth/v2";

    private Http() {}

    private static String resolveConfig(String def, String env, String prop) {
        String v = System.getenv(env);
        if (v != null && !v.trim().isEmpty()) return v.trim();
        v = System.getProperty(prop);
        if (v != null && !v.trim().isEmpty()) return v.trim();
        return def;
    }

    static int mirrorIndex() {
        int i = Core.getInt("mirror", 0);
        return (i < 0 || i >= MIRROR_URLS.length) ? 0 : i;
    }

    static void setMirrorIndex(int i) {
        if (i >= 0 && i < MIRROR_URLS.length) {
            Core.putInt("mirror", i);
            Core.putInt("mirror_probed_v2", 1);
        }
    }

    /** 首次启动在后台探测可用镜像，避免固定官方源导致版本列表/下载超时。 */
    static void probeMirrorIfNeeded() {
        if (Core.getInt("mirror_probed_v2", 0) == 1) return;
        Thread t = new Thread(() -> {
            try {
                int cur = mirrorIndex();
                java.util.List<Integer> order = new java.util.ArrayList<>();
                order.add(cur);
                for (int i = 0; i < MIRROR_URLS.length; i++) if (!order.contains(i)) order.add(i);
                int chosen = -1;
                for (int idx : order) {
                    try {
                        HttpURLConnection c = openRaw(MIRROR_URLS[idx] + "/mc/game/version_manifest_v2.json", 6000);
                        int code = c.getResponseCode();
                        c.disconnect();
                        if (code == 200) { chosen = idx; break; }
                    } catch (Exception ignored) {}
                }
                if (chosen >= 0) {
                    Core.putInt("mirror", chosen);
                    Core.putInt("mirror_probed_v2", 1);
                    if (chosen != cur) Core.emit("mc:mirrorProbed", String.valueOf(chosen));
                }
            } catch (Throwable ignored) {}
        }, "wsl-mirror-probe");
        t.setDaemon(true);
        t.start();
    }

    /** /mc/game/version_manifest_v2.json 之类的路径按当前镜像改写 */
    static String mirrorUrl(String path) {
        int i = mirrorIndex();
        if (i == 0) return MIRROR_URLS[0] + path;
        return MIRROR_URLS[i] + path;
    }

    static boolean isFullMirror(int i) {
        return i >= 0 && i < FULL_MIRROR.length && FULL_MIRROR[i];
    }

    static boolean currentIsFullMirror() {
        return isFullMirror(mirrorIndex());
    }

    /** 当前下载源对应的地址改写；Official 保持原地址，其它既有源保留原有映射。 */
    static String rewriteMirror(String url) {
        int i = mirrorIndex();
        if (i == 0 || url == null || url.isEmpty()) return url;
        if (FULL_MIRROR[i]) return rewriteFullMirror(url, MIRROR_URLS[i]);
        return rewriteMojang(url);
    }

    /** 加载器（Fabric/Forge/NeoForge/Quilt）域名按镜像改写 */
    static String loaderMirrorUrl(String url) {
        int i = mirrorIndex();
        if (i == 0 || url == null || url.isEmpty()) return url;
        if (FULL_MIRROR[i]) return rewriteFullMirror(url, MIRROR_URLS[i]);
        String[][] map = {
                {"meta.fabricmc.net", "/fabric-meta"},
                {"maven.fabricmc.net", "/maven"},
                {"maven.minecraftforge.net", "/maven"},
                {"maven.neoforged.net", "/maven"},
                {"maven.quiltmc.org", "/maven"},
                {"meta.quiltmc.org", "/quilt-meta"},
        };
        for (String[] m : map) {
            if (url.contains(m[0])) return url.replace("https://" + m[0], MIRROR_URLS[i] + m[1]);
        }
        return url;
    }

    /**
     * 晚霜全量镜像路径约定：
     * Mojang 元数据/客户端直挂原路径，Maven 库与 Libraries 挂 /maven，资源对象挂 /assets，
     * Fabric/Quilt 元数据分别挂 /fabric-meta、/quilt-meta。
     */
    private static String rewriteFullMirror(String url, String base) {
        try {
            URL u = new URL(url);
            String host = u.getHost().toLowerCase();
            String path = u.getPath();
            String query = u.getQuery();
            String tail = query == null || query.isEmpty() ? path : path + "?" + query;
            switch (host) {
                case "piston-meta.mojang.com":
                case "launchermeta.mojang.com":
                case "piston-data.mojang.com":
                case "launcher.mojang.com":
                    return joinMirrorPath(base, "", tail);
                case "libraries.minecraft.net":
                case "maven.minecraftforge.net":
                case "maven.fabricmc.net":
                case "maven.neoforged.net":
                case "maven.quiltmc.org":
                    return joinMirrorPath(base, "/maven", tail);
                case "meta.fabricmc.net":
                    return joinMirrorPath(base, "/fabric-meta", tail);
                case "meta.quiltmc.org":
                    return joinMirrorPath(base, "/quilt-meta", tail);
                case "resources.download.minecraft.net":
                    return joinMirrorPath(base, "/assets", tail);
                default:
                    return url;
            }
        } catch (Exception ignored) {
            return url;
        }
    }

    /** 拼接镜像路径，避免 base、prefix、tail 之间出现重复斜杠。 */
    private static String joinMirrorPath(String base, String prefix, String tail) {
        String b = base.replaceAll("/+$", "");
        String p = prefix.isEmpty() ? "" : (prefix.startsWith("/") ? prefix : "/" + prefix);
        String t = tail.startsWith("/") ? tail.substring(1) : tail;
        return b + p + "/" + t;
    }

    /** 选了既有镜像时，把 Mojang 官方下载地址改写到镜像站（BMCLAPI 等兼容这些路径）。 */
    static String rewriteMojang(String url) {
        int i = mirrorIndex();
        if (i == 0 || url == null) return url;
        String base = MIRROR_URLS[i];
        String[] hosts = {
                "https://piston-meta.mojang.com",
                "https://launchermeta.mojang.com",
                "https://launcher.mojang.com",
                "https://piston-data.mojang.com"
        };
        for (String h : hosts) {
            if (url.startsWith(h)) return base + url.substring(h.length());
        }
        String lib = "https://libraries.minecraft.net";
        if (url.startsWith(lib)) return base + "/maven" + url.substring(lib.length());
        String res = "https://resources.download.minecraft.net";
        if (url.startsWith(res)) return base + "/assets" + url.substring(res.length());
        return url;
    }

    /** 第三方资源 CDN：国内先走 MCIM 镜像，失败后再回退原始 CDN。 */
    static java.util.List<String> cdnMirrorCandidates(String url) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (url == null || url.isEmpty()) return out;
        String mirrored = mcimCdnMirror(url);
        if (!mirrored.equals(url)) out.add(mirrored);
        out.add(url);
        return out;
    }

    private static String mcimCdnMirror(String url) {
        String edge = "https://edge.forgecdn.net";
        if (url.startsWith(edge)) return "https://mod.mcimirror.top" + url.substring(edge.length());
        String modrinth = "https://cdn.modrinth.com";
        if (url.startsWith(modrinth)) return "https://mod.mcimirror.top" + url.substring(modrinth.length());
        return url;
    }

    /** 把 Mojang/资源/依赖库地址直接改写到 BMCLAPI（用于当前镜像失败时兜底）。 */
    static String rewriteToBmclapi(String url) {
        if (url == null) return "";
        String base = "https://bmclapi2.bangbang93.com";
        String[] hosts = {
                "https://piston-meta.mojang.com",
                "https://launchermeta.mojang.com",
                "https://launcher.mojang.com",
                "https://piston-data.mojang.com"
        };
        for (String h : hosts) {
            if (url.startsWith(h)) return base + url.substring(h.length());
        }
        String lib = "https://libraries.minecraft.net";
        if (url.startsWith(lib)) return base + "/maven" + url.substring(lib.length());
        String res = "https://resources.download.minecraft.net";
        if (url.startsWith(res)) return base + "/assets" + url.substring(res.length());
        String fm = "https://maven.fabricmc.net";
        if (url.startsWith(fm)) return base + "/maven" + url.substring(fm.length());
        return url;
    }

    /**
     * Forge/NeoForge 官方安装器使用的 Maven 镜像根地址（对应安装器 --mirror 参数）。
     * 不经过镜像时返回空串，安装器走默认官方源。
     */
    static String forgeMavenMirror() {
        int i = mirrorIndex();
        if (i == 4) return WANSHUANG_MIRROR_URL + "/maven";
        if (i == 1 || i == 2 || i == 3) return "https://bmclapi2.bangbang93.com/maven";
        return "";
    }

    /** 拉取 Mojang JSON：先试当前镜像，镜像失败回退原始官方地址，最后再试 BMCLAPI。 */
    static JSONObject getJsonMojangWithFallback(String url) throws Exception {
        Exception last = null;
        String mapped = rewriteMirror(url);
        if (!mapped.equals(url)) {
            try { return getJsonRaw(mapped, 15000); } catch (Exception e) { last = e; }
            try { return getJsonRaw(url, 15000); } catch (Exception e) { last = e; }
        } else {
            try { return getJsonRaw(url, 15000); } catch (Exception e) { last = e; }
        }
        String backup = rewriteToBmclapi(url);
        if (!backup.equals(url)) {
            try { return getJsonRaw(backup, 15000); } catch (Exception e) { last = e; }
        }
        throw last == null ? new IOException("无法获取文件: " + url) : last;
    }

    /** 拉取加载器元数据文本：镜像失败后回退原始官方地址。 */
    static String getLoaderText(String url, int timeoutMs) throws Exception {
        Exception last = null;
        String mapped = loaderMirrorUrl(url);
        if (!mapped.equals(url)) {
            try { return getRaw(mapped, timeoutMs); } catch (Exception e) { last = e; }
            if (currentIsFullMirror()) {
                try { return getRaw(url, timeoutMs); } catch (Exception e) { last = e; }
            }
        } else {
            try { return getRaw(url, timeoutMs); } catch (Exception e) { last = e; }
        }
        throw last == null ? new IOException("无法获取加载器配置: " + url) : last;
    }

    /** 拉取加载器元数据 JSON：镜像失败后回退原始官方地址。 */
    static JSONObject getJsonLoader(String url) throws Exception {
        return new JSONObject(getLoaderText(url, 15000));
    }

    /** 拉取加载器版本数组：镜像失败后回退原始官方地址。 */
    static org.json.JSONArray getJsonArrayLoader(String url) throws Exception {
        return new org.json.JSONArray(getLoaderText(url, 15000));
    }

    /** 获取版本清单：当前镜像失败时自动按顺序尝试其他镜像（官方 / BMCLAPI / MCIM / MC-SDK / MCBBS）。 */
    static JSONObject manifestJson() throws Exception {
        int pref = mirrorIndex();
        java.util.List<Integer> order = new java.util.ArrayList<>();
        order.add(pref);
        for (int i = 0; i < MIRROR_URLS.length; i++) if (i != pref) order.add(i);
        Exception last = null;
        for (int idx : order) {
            try {
                return getJsonRaw(MIRROR_URLS[idx] + "/mc/game/version_manifest_v2.json", 10000);
            } catch (Exception e) {
                last = e;
            }
        }
        throw last == null ? new IOException("无法获取版本清单") : last;
    }

    private static HttpURLConnection openRaw(String url, int timeoutMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(Math.min(10000, Math.max(3000, timeoutMs)));
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("User-Agent", UA);
        c.setRequestProperty("Connection", "close");
        c.setInstanceFollowRedirects(true);
        return c;
    }

    static HttpURLConnection open(String url, int timeoutMs) throws IOException {
        return openRaw(rewriteMirror(url), timeoutMs);
    }

    /** 下载回退时使用：跳过镜像改写，直连原始地址。 */
    private static HttpURLConnection openDirect(String url, int timeoutMs) throws IOException {
        return openRaw(url, timeoutMs);
    }

    private static HttpURLConnection openDownload(String url, boolean rewrite, int timeoutMs) throws IOException {
        return rewrite ? open(url, timeoutMs) : openDirect(url, timeoutMs);
    }

    static String getRaw(String url, int timeout) throws IOException {
        HttpURLConnection c = openRaw(url, timeout);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code + ": " + url);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    static JSONObject getJsonRaw(String url, int timeout) throws Exception {
        return new JSONObject(getRaw(url, timeout));
    }

    /** Modrinth API：官方优先，失败自动切 MCIM 镜像；每个地址失败后重试一次。 */
    static String getModrinth(String path, int timeoutMs) throws IOException {
        if (path == null) path = "";
        if (!path.startsWith("/")) path = "/" + path;
        Exception last = null;
        String[] bases = {MODRINTH_API, MODRINTH_MIRROR};
        for (String base : bases) {
            for (int attempt = 1; attempt <= 2; attempt++) {
                try {
                    return get(base + path, timeoutMs);
                } catch (Exception e) {
                    last = e;
                }
            }
        }
        if (last instanceof IOException) throw (IOException) last;
        throw new IOException(last == null ? "Modrinth 请求失败" : last.getMessage());
    }

    static String get(String url) throws IOException {
        return get(url, 20000);
    }

    static String get(String url, int timeout) throws IOException {
        HttpURLConnection c = open(url, timeout);
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code + ": " + url);
            return readAll(c.getInputStream());
        } finally {
            c.disconnect();
        }
    }

    static JSONObject getJson(String url) throws Exception {
        return new JSONObject(get(url));
    }

    static JSONObject getJson(String url, int timeout) throws Exception {
        return new JSONObject(get(url, timeout));
    }

    static JSONObject getJsonAuth(String url, String bearer) throws Exception {
        HttpURLConnection c = open(url, 20000);
        c.setRequestProperty("Authorization", "Bearer " + bearer);
        try {
            int code = c.getResponseCode();
            String text = readAll(code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream());
            if (code < 200 || code >= 300) throw new IOException("HTTP " + code + ": " + trim(text, 300));
            return new JSONObject(text);
        } finally {
            c.disconnect();
        }
    }

    static JSONObject postJson(String url, JSONObject body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", UA);
        try (OutputStream os = c.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String text = is == null ? "" : readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) throw new IOException("HTTP " + code + ": " + trim(text, 300));
        return text.isEmpty() ? new JSONObject() : new JSONObject(text);
    }

    static String postForm(String url, String form) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(30000);
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("User-Agent", UA);
        try (OutputStream os = c.getOutputStream()) {
            os.write(form.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String text = is == null ? "" : readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) throw new IOException("HTTP " + code + ": " + trim(text, 300));
        return text;
    }

    interface Progress { void onBytes(long done, long total); }

    /** 单文件下载（3 次重试），先写 .tmp 再改名，避免半截文件被当成完整文件。 */
    static boolean download(String url, File dest) {
        return download(url, dest, null, 3);
    }

    static boolean download(String url, File dest, Progress cb, int retries) {
        return download(url, dest, cb, retries, 30000);
    }

    static boolean download(String url, File dest, Progress cb, int retries, int timeoutMs) {
        String lastError = null;
        for (String candidate : cdnMirrorCandidates(url)) {
            String mapped = rewriteMirror(candidate);
            if (currentIsFullMirror() && !mapped.equals(candidate)) {
                String mirrorError = null;
                try {
                    if (downloadCore(mapped, dest, cb, retries, timeoutMs, true)) return true;
                } catch (Exception e) {
                    mirrorError = safeMessage(e);
                }
                lastError = mirrorError == null ? "下载失败" : mirrorError;
                Core.log("晚霜镜像不可用，回退原始地址: " + candidate + "（" + lastError + "）");
                if (downloadCore(candidate, dest, cb, retries, timeoutMs, false)) return true;
            } else if (downloadCore(mapped, dest, cb, retries, timeoutMs, true)) {
                return true;
            }
            lastError = "下载失败";
        }
        return false;
    }

    private static boolean downloadCore(String url, File dest, Progress cb, int retries, int timeoutMs,
                                       boolean rewrite) {
        File tmp = new File(dest.getAbsolutePath() + ".tmp");
        File parent = tmp.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        if (tmp.exists()) tmp.delete();
        int threads = downloadThreads();
        DownloadCenter.Task task = DownloadCenter.begin(url, dest, threads);
        boolean success = false;
        String lastError = "";
        try {
            long total = threads > 1 ? totalOf(url, timeoutMs, task, rewrite) : -1L;
            if (threads > 1 && total >= MULTI_MIN_BYTES) {
                int pieces = (int) Math.min((long) threads, Math.max(2L, total / (1024L * 1024L)));
                pieces = Math.max(2, pieces);
                DownloadCenter.mode(task, "multi", pieces, total, total / pieces);
                Core.log("分段下载: " + dest.getName() + "（" + pieces + " 线程，" + total + " 字节）");
                Boolean r = downloadMulti(url, dest, cb, retries, timeoutMs, pieces, total, task, rewrite);
                if (r != null && r) {
                    success = true;
                    return true;
                }
                if (DownloadCenter.isCancelled(task)) return false;
                lastError = "分片下载未完成，已自动回退单连接";
                Core.log(lastError + ": " + dest.getName());
                if (tmp.exists()) tmp.delete();
            }
            DownloadCenter.mode(task, "single", 1, task.total, 0L);
            success = downloadSingle(url, dest, cb, retries, timeoutMs, task, rewrite);
            return success;
        } catch (Throwable t) {
            lastError = safeMessage(t);
            Core.log("下载异常: " + lastError);
            return false;
        } finally {
            if (!success && tmp.exists()) tmp.delete();
            DownloadCenter.finish(task, success, lastError);
        }
    }

    /** 加载器 Maven 库/安装器下载：先按加载器镜像映射，晚霜镜像失败时回退原始地址。 */
    static boolean downloadLoader(String url, File dest, Progress cb, int retries, int timeoutMs) {
        String mapped = loaderMirrorUrl(url);
        if (!mapped.equals(url)) {
            String mirrorError = null;
            try {
                if (downloadCore(mapped, dest, cb, retries, timeoutMs, true)) return true;
            } catch (Exception e) {
                mirrorError = safeMessage(e);
            }
            if (currentIsFullMirror()) {
                Core.log("加载器镜像不可用，回退原始地址: " + url + "（" + (mirrorError == null ? "下载失败" : mirrorError) + "）");
                return downloadCore(url, dest, cb, retries, timeoutMs, false);
            }
        }
        return downloadCore(mapped, dest, cb, retries, timeoutMs, true);
    }

    // ── 多线程分片下载 ──
    /** 小于这个体积不值得开多连接（版本 json、小 jar 等直接单线程） */
    static final long MULTI_MIN_BYTES = 4L * 1024L * 1024L;

    /** 大文件分片线程数：默认 8，对齐 PC 版客户端核心下载并发；用户可在下载中心修改，范围 1~8。 */
    static final int DEFAULT_DOWNLOAD_THREADS = 8;
    static final int MAX_DOWNLOAD_THREADS = 8;

    static int downloadThreads() {
        int n = Core.getInt("dlThreads", DEFAULT_DOWNLOAD_THREADS);
        if (n < 1) n = 1;
        if (n > MAX_DOWNLOAD_THREADS) n = MAX_DOWNLOAD_THREADS;
        return n;
    }

    static void setDownloadThreads(int n) {
        if (n < 1) n = 1;
        if (n > MAX_DOWNLOAD_THREADS) n = MAX_DOWNLOAD_THREADS;
        Core.putInt("dlThreads", n);
    }

    /** 探测总长度；服务端忽略 Range 时保留 Content-Length 供界面显示。 */
    private static long totalOf(String url, int timeoutMs, DownloadCenter.Task task, boolean rewrite) {
        HttpURLConnection c = null;
        try {
            DownloadCenter.checkCancelled(task);
            c = openDownload(url, rewrite, timeoutMs);
            DownloadCenter.register(task, c);
            c.setReadTimeout(timeoutMs);
            c.setRequestProperty("Range", "bytes=0-0");
            c.setRequestProperty("Accept-Encoding", "identity");
            int code = c.getResponseCode();
            if (code == 206) {
                String cr = c.getHeaderField("Content-Range");
                long total = -1L;
                if (cr != null) {
                    int slash = cr.lastIndexOf('/');
                    if (slash > 0) {
                        try { total = Long.parseLong(cr.substring(slash + 1).trim()); } catch (Throwable ignored) {}
                    }
                }
                if (total <= 0) total = c.getContentLengthLong();
                DownloadCenter.range(task, true, total);
                return total;
            }
            if (code == 200) {
                DownloadCenter.range(task, false, c.getContentLengthLong());
                return -1L;
            }
            throw new IOException("HTTP " + code);
        } catch (Throwable t) {
            DownloadCenter.noteError(task, "连接探测: " + safeMessage(t));
            return -1L;
        } finally {
            DownloadCenter.unregister(task, c);
            if (c != null) c.disconnect();
        }
    }

    /** 每片一个连接，各自写 .tmp 的不同偏移；失败重试不会重复累计字节。 */
    private static Boolean downloadMulti(final String url, File dest, final Progress cb,
                                         int retries, final int timeoutMs, int pieces, long total,
                                         DownloadCenter.Task task, boolean rewrite) {
        File tmp = new File(dest.getAbsolutePath() + ".tmp");
        final long chunk = total / pieces;
        if (chunk <= 0) return null;
        for (int attempt = 1; attempt <= Math.max(1, retries); attempt++) {
            try {
                DownloadCenter.checkCancelled(task);
                if (attempt > 1) DownloadCenter.mode(task, "multi", pieces, total, chunk);
                try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tmp, "rw")) {
                    raf.setLength(total);
                }
                final java.util.concurrent.atomic.AtomicLong done = new java.util.concurrent.atomic.AtomicLong(0);
                final java.util.List<Throwable> errs = java.util.Collections.synchronizedList(new java.util.ArrayList<Throwable>());
                Thread[] ts = new Thread[pieces];
                for (int i = 0; i < pieces; i++) {
                    final long start = i * chunk;
                    final long end = (i == pieces - 1) ? total - 1 : (start + chunk - 1);
                    final int index = i;
                    ts[i] = new Thread(() -> {
                        try {
                            DownloadCenter.segmentState(task, index, "downloading");
                            fetchChunk(url, tmp, start, end, done, total, cb, timeoutMs,
                                    Math.max(2, retries), task, index, rewrite);
                            DownloadCenter.segmentState(task, index, "done");
                        } catch (Throwable t) {
                            errs.add(t);
                            DownloadCenter.segmentState(task, index, "error");
                        }
                    }, "wsl-dl-" + i);
                    ts[i].start();
                }
                for (Thread t : ts) {
                    try { t.join(); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IOException("下载线程被中断");
                    }
                }
                if (DownloadCenter.isCancelled(task)) return Boolean.FALSE;
                if (!errs.isEmpty()) throw new IOException(safeMessage(errs.get(0)));
                if (tmp.length() != total) throw new IOException("下载不完整: " + tmp.length() + "/" + total);
                if (dest.exists() && !dest.delete()) throw new IOException("无法替换 " + dest.getName());
                if (!tmp.renameTo(dest)) throw new IOException("无法写入目标文件");
                DownloadCenter.progress(task, 0, chunk, total, total);
                if (cb != null) cb.onBytes(total, total);
                return Boolean.TRUE;
            } catch (Throwable t) {
                DownloadCenter.noteError(task, safeMessage(t));
                if (tmp.exists()) tmp.delete();
                if (DownloadCenter.isCancelled(task)) return Boolean.FALSE;
                Core.log("多线程下载第 " + attempt + " 组失败(" + dest.getName() + "): " + t.getMessage());
                if (attempt < retries) {
                    try { Thread.sleep(400L * attempt); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return Boolean.FALSE;
                    }
                }
            }
        }
        return Boolean.FALSE;
    }

    private static void fetchChunk(String url, File tmp, long start, long end,
                                   java.util.concurrent.atomic.AtomicLong done, long total,
                                   Progress cb, int timeoutMs, int tries,
                                   DownloadCenter.Task task, int index, boolean rewrite) throws IOException {
        long pos = start;
        int fails = 0;
        long lastCb = 0L;
        while (pos <= end) {
            HttpURLConnection c = null;
            try {
                DownloadCenter.checkCancelled(task);
                c = openDownload(url, rewrite, timeoutMs);
                DownloadCenter.register(task, c);
                c.setReadTimeout(timeoutMs);
                c.setRequestProperty("Range", "bytes=" + pos + "-" + end);
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code != 206) throw new IOException("HTTP " + code);
                String contentRange = c.getHeaderField("Content-Range");
                if (contentRange == null || !contentRange.startsWith("bytes " + pos + "-")) {
                    throw new IOException("服务端返回了错误的 Content-Range");
                }
                try (InputStream in = c.getInputStream();
                     java.io.RandomAccessFile raf = new java.io.RandomAccessFile(tmp, "rw")) {
                    raf.seek(pos);
                    byte[] buf = new byte[64 * 1024];
                    int r;
                    while (pos <= end && (r = in.read(buf)) > 0) {
                        DownloadCenter.checkCancelled(task);
                        if (pos + r > end + 1) r = (int) (end + 1 - pos);
                        raf.write(buf, 0, r);
                        pos += r;
                        long d = done.addAndGet(r);
                        DownloadCenter.progress(task, index, pos - start, d, total);
                        long now = System.currentTimeMillis();
                        if (cb != null && (now - lastCb > 150 || pos > end)) {
                            lastCb = now;
                            cb.onBytes(d, total);
                        }
                    }
                }
            } catch (Throwable t) {
                DownloadCenter.noteError(task, safeMessage(t));
                if (DownloadCenter.isCancelled(task) || ++fails >= tries) {
                    throw new IOException("分片 " + start + "-" + end + " 失败: " + safeMessage(t));
                }
                DownloadCenter.segmentState(task, index, "retrying");
                try { Thread.sleep(300L * fails); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("分片下载被中断");
                }
            } finally {
                DownloadCenter.unregister(task, c);
                if (c != null) c.disconnect();
            }
        }
        DownloadCenter.progress(task, index, end - start + 1, done.get(), total);
    }

    static boolean downloadSingle(String url, File dest, Progress cb, int retries, int timeoutMs,
                                  DownloadCenter.Task task, boolean rewrite) {
        for (int attempt = 1; attempt <= Math.max(1, retries); attempt++) {
            File tmp = new File(dest.getAbsolutePath() + ".tmp");
            HttpURLConnection c = null;
            try {
                DownloadCenter.checkCancelled(task);
                c = openDownload(url, rewrite, timeoutMs);
                DownloadCenter.register(task, c);
                c.setReadTimeout(timeoutMs);
                c.setRequestProperty("Accept-Encoding", "identity");
                int code = c.getResponseCode();
                if (code != 200) throw new IOException("HTTP " + code);
                long total = c.getContentLengthLong();
                DownloadCenter.range(task, false, total);
                long done = 0;
                try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        DownloadCenter.checkCancelled(task);
                        out.write(buf, 0, n);
                        done += n;
                        DownloadCenter.progress(task, 0, done, done, total);
                        if (cb != null) cb.onBytes(done, total);
                    }
                    out.getFD().sync();
                    if (total > 0 && done != total) throw new IOException("下载不完整: " + done + "/" + total);
                }
                if (dest.exists() && !dest.delete()) throw new IOException("无法替换 " + dest.getName());
                if (!tmp.renameTo(dest)) throw new IOException("无法写入目标文件");
                DownloadCenter.progress(task, 0, done, done, done);
                if (cb != null) cb.onBytes(done, done);
                return true;
            } catch (Exception e) {
                DownloadCenter.noteError(task, safeMessage(e));
                if (tmp.exists()) tmp.delete();
                if (DownloadCenter.isCancelled(task)) return false;
                if (attempt < retries) {
                    Core.log("下载重试(" + attempt + "): " + safeMessage(e));
                    try { Thread.sleep(400L * attempt); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                } else {
                    Core.log("下载失败: " + url + " - " + safeMessage(e));
                }
            } finally {
                DownloadCenter.unregister(task, c);
                if (c != null) c.disconnect();
            }
        }
        return false;
    }

    private static String safeMessage(Throwable t) {
        if (t == null) return "未知网络错误";
        String msg = t.getMessage();
        return msg == null || msg.trim().isEmpty() ? t.getClass().getSimpleName() : msg;
    }


    static String readAll(InputStream is) throws IOException {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            char[] buf = new char[8192];
            int n;
            while ((n = r.read(buf)) > 0) sb.append(buf, 0, n);
        }
        return sb.toString();
    }

    static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n) + "...";
    }

    /** 镜像测速：取 version_manifest 的响应时间。 */
    static org.json.JSONArray speedTest() {
        org.json.JSONArray arr = new org.json.JSONArray();
        for (int i = 0; i < MIRROR_URLS.length; i++) {
            long t0 = System.currentTimeMillis();
            boolean ok;
            try {
                HttpURLConnection c = openRaw(MIRROR_URLS[i] + "/mc/game/version_manifest_v2.json", 6000);
                ok = c.getResponseCode() == 200;
                c.disconnect();
            } catch (Exception e) {
                ok = false;
            }
            long dt = System.currentTimeMillis() - t0;
            try {
                JSONObject o = new JSONObject();
                o.put("name", MIRROR_NAMES[i]);
                o.put("url", MIRROR_URLS[i]);
                o.put("ok", ok);
                o.put("ms", ok ? dt : -1);
                o.put("ping", ok ? (dt + " ms") : "超时");
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }
}