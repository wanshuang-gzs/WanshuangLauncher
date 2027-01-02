package com.wanshuang.launcher;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 频道分发：channels 与 PC 版 preload.js 一一对应。
 * 返回值为要回传给网页的 JSON 字符串（null 表示空值）。
 */
public final class Api {

    private Api() {}

    static String dispatch(MainActivity act, String channel, JSONArray a) throws Exception {
        switch (channel) {
            // ── 应用 ──
            case "app:version": return quote(Core.VERSION_NAME);
            case "app:logo": return quote(logoDataUrl());
            case "app:checkUpdate": return Updater.check().toString();
            case "app:installUpdate": {
                JSONObject o = a.optJSONObject(0);
                return Updater.downloadAndInstall(
                        o == null ? null : o.optString("url"),
                        o == null ? null : o.optString("name"),
                        o == null ? 0L : o.optLong("size", 0L)).toString();
            }

            // ── 窗口（安卓无窗口控制） ──
            case "win:minimize":
            case "win:maximize":
            case "win:close": return "null";

            // ── 账号 ──
            case "auth:microsoft": {
                String code = act.awaitMicrosoftCode();
                return Auth.loginWithCode(code, Core::log).toString();
            }
            case "auth:microsoftRefresh": {
                return Auth.loginWithRefresh(a.optString(0), Core::log).toString();
            }
            case "auth:logout": return "null";
            case "account:me": return MpRelay.me().toString();
            case "account:logout": return MpRelay.logout().toString();

            // ── Java ──
            case "java:detectAll": return JavaRuntime.detectAll().toString();
            case "java:detectBest": {
                String best = JavaRuntime.detectBest(requiredMajor(argStr(a, 0)));
                if (best == null) return "null";
                JSONObject o = new JSONObject();
                o.put("path", best);
                String major = JavaRuntime.probeMajor(best);
                o.put("major", major == null ? 0 : Integer.parseInt(major));
                return o.toString();
            }
            case "java:detect": {
                String best = JavaRuntime.detectBest(requiredMajor(argStr(a, 0)));
                return best == null ? "null" : quote(best);
            }
            case "java:browse": {
                // 安卓没有目录选择器可用，改成「选一个 JRE 压缩包导入」
                File picked = act.pickFile("*/*", "选择 Java 运行时压缩包");
                if (picked == null) return "null";
                JSONObject r = JavaRuntime.importArchive(picked, (pct, msg) -> {
                    try {
                        JSONObject p = new JSONObject();
                        p.put("pct", pct);
                        p.put("filename", msg);
                        Core.emitObject("mc:javaDlProgress", p);
                    } catch (Exception ignored) {}
                });
                if (!r.optBoolean("success")) {
                    Core.toast(r.optString("error", "Java 导入失败"));
                    return "null";
                }
                // 前端会把返回值直接写进「Java 路径」输入框
                return quote(r.optString("javaPath", r.optString("path", "")));
            }
            case "mc:downloadJava": {
                JSONObject opts = a.optJSONObject(0);
                int major = opts == null ? 0 : opts.optInt("major", 0);
                if (major <= 0) major = requiredMajor(opts == null ? "" : opts.optString("mcVersion", ""));
                if (major <= 0) major = 17;
                String url = opts == null ? "" : opts.optString("url", "");
                String path = opts == null ? "" : opts.optString("path", "");
                JavaRuntime.Reporter rp = (pct, msg) -> {
                    try {
                        JSONObject p = new JSONObject();
                        p.put("pct", pct);
                        p.put("filename", msg);
                        p.put("message", msg);
                        Core.emitObject("mc:javaDlProgress", p);
                    } catch (Exception ignored) {}
                };
                if (!path.isEmpty()) return JavaRuntime.importArchive(new File(path), rp).toString();
                if (!url.isEmpty()) return JavaRuntime.installFromUrl(url, major, rp).toString();
                return JavaRuntime.install(major, rp).toString();
            }
            case "mc:importJava": {
                // 直接扫描 Download 目录里用户放好的 JRE 压缩包
                int major = a.optInt(0, 17);
                return JavaRuntime.importFromDownloads(major, (pct, msg) -> {
                    try {
                        JSONObject p = new JSONObject();
                        p.put("pct", pct);
                        p.put("filename", msg);
                        p.put("message", msg);
                        Core.emitObject("mc:javaDlProgress", p);
                    } catch (Exception ignored) {}
                }).toString();
            }

            // ── 镜像 ──
            case "mc:getMirrors": {
                JSONArray arr = new JSONArray();
                for (int i = 0; i < Http.MIRROR_NAMES.length; i++) {
                    JSONObject o = new JSONObject();
                    o.put("name", Http.MIRROR_NAMES[i]);
                    o.put("url", Http.MIRROR_URLS[i]);
                    o.put("fullMirror", Http.isFullMirror(i));
                    arr.put(o);
                }
                return arr.toString();
            }
            case "mc:getCurrentMirror": return String.valueOf(Http.mirrorIndex());
            case "mc:setMirror": {
                Http.setMirrorIndex(a.optInt(0, 0));
                return "true";
            }
            case "mc:speedTest": return Http.speedTest().toString();

            // ── 版本 ──
            case "mc:fetchVersions": return Versions.manifest().toString();
            case "mc:getLocalVersions": return Versions.localVersions().toString();
            case "mc:getVersionMeta": {
                JSONObject meta = Versions.readMeta(a.optString(0));
                return meta == null ? "null" : meta.toString();
            }
            case "mc:installVersion": {
                String id = a.optString(0);
                JSONObject r = Versions.install(id, (stage, message, pct) -> {
                    try {
                        JSONObject p = new JSONObject();
                        p.put("stage", stage);
                        p.put("message", message);
                        p.put("pct", Math.max(0, Math.min(100, pct)));
                        Core.emitObject("mc:installProgress", p);
                    } catch (Exception ignored) {}
                });
                return r.toString();
            }
            case "mc:launch": {
                JSONObject cfg = a.optJSONObject(0);
                if (cfg == null) throw new Exception("启动参数缺失");
                return Launch.start(cfg).toString();
            }

            // ── 文件系统 ──
            case "mc:minecraftDir": return quote(Core.mcDir().getAbsolutePath());
            case "mc:fileExists": return String.valueOf(new File(a.optString(0)).exists());
            case "mc:readFile": {
                File f = new File(a.optString(0));
                if (!f.exists()) return "null";
                return quote(Versions.readText(f));
            }
            case "mc:ensureDir": {
                File f = new File(a.optString(0));
                return String.valueOf(f.exists() || f.mkdirs());
            }
            case "mc:readDir": {
                File f = new File(a.optString(0));
                JSONArray arr = new JSONArray();
                String[] names = f.list();
                if (names != null) for (String n : names) arr.put(n);
                return arr.toString();
            }
            case "mc:listDir": return listDir(argStr(a, 0)).toString();
            case "mc:importFiles": {
                String targetDir = argStr(a, 0);
                JSONArray exts = a.optJSONArray(1);
                return importFiles(act, targetDir, exts).toString();
            }
            case "mc:downloadFile": {
                File dest = new File(a.optString(1));
                return String.valueOf(Http.download(a.optString(0), dest));
            }
            case "mc:downloadCenter": return DownloadCenter.snapshot().toString();
            case "mc:setDownloadThreads": {
                Http.setDownloadThreads(a.optInt(0, Http.DEFAULT_DOWNLOAD_THREADS));
                return DownloadCenter.snapshot().toString();
            }
            case "mc:cancelDownload": return String.valueOf(DownloadCenter.cancel(argStr(a, 0)));
            case "mc:retryDownload": return String.valueOf(DownloadCenter.retry(argStr(a, 0)));
            case "mc:clearFinishedDownloads": return String.valueOf(DownloadCenter.clearFinished());
            case "mc:openDir": {
                Core.toast("目录位置：" + a.optString(0));
                return "null";
            }
            case "mc:openUrl": {
                Core.openExternal(a.optString(0));
                return "null";
            }
            case "mc:deleteFile": return String.valueOf(deleteRecursive(new File(a.optString(0))));

            // ── 模组 ──
            case "mc:listMods": return listMods(argStr(a, 0)).toString();
            case "mc:toggleMod": return String.valueOf(toggleMod(argStr(a, 0)));
            case "mods:preinstall": return NetFeatures.preinstallMods(argStr(a, 0)).toString();

            // ── 资源（Modrinth 公开 API） ──
            case "mc:searchResources": {
                JSONObject opts = a.optJSONObject(0);
                return searchModrinth(opts).toString();
            }
            case "mc:getResourceDetail": {
                try {
                    return Http.getModrinth("/project/" + argStr(a, 0), 15000);
                } catch (Exception e) { return "null"; }
            }
            case "mc:getResourceVersions": {
                String path = "/project/" + argStr(a, 0) + "/version";
                String gv = argStr(a, 1);
                if (!gv.isEmpty()) path += "?game_versions=%5B%22" + java.net.URLEncoder.encode(gv, "UTF-8") + "%22%5D";
                try { return Http.getModrinth(path, 15000); } catch (Exception e) { return "[]"; }
            }
            case "mc:cfSearch": return NetFeatures.cfSearch(a.optJSONObject(0)).toString();
            case "mc:cfDetail": {
                JSONObject o = NetFeatures.cfDetail(argStr(a, 0));
                return o == null ? "null" : o.toString();
            }
            case "mc:cfVersions": return NetFeatures.cfVersions(argStr(a, 0), argStr(a, 1)).toString();
            case "mc:translateText": {
                String src = a.optString(0, "");
                String lang = a.optString(1, "zh-CN");
                String t = null;
                // 启用智能助手且已配置 API Key 时优先使用智能助手，失败/未启用回退内置翻译保底
                try {
                    if (Assistant.canTranslate()) t = Assistant.translate(src, lang);
                } catch (Throwable ignored) {}
                if (t == null || t.trim().isEmpty()) {
                    t = NetFeatures.translate(src, lang);
                }
                return t == null ? "null" : quote(t);
            }

            // ── 加载器：Fabric/Quilt 走 profile json，Forge/NeoForge 跑官方安装器 ──
            case "mc:getLoaders": return getLoaders(argStr(a, 0)).toString();
            case "mc:installLoader": {
                JSONObject opts = a.optJSONObject(0);
                if (opts == null) throw new Exception("缺少参数");
                final int[] lastPct = {0};
                return Loaders.install(opts, new Loaders.Reporter() {
                    public void queue(String[] names, int done) {
                        JSONArray items = new JSONArray();
                        for (int i = 0; i < names.length; i++) {
                            try {
                                JSONObject p = new JSONObject();
                                p.put("name", names[i]);
                                p.put("progress", i < done ? 100 : (i == done ? 55 : 0));
                                p.put("status", i < done ? "done" : (i == done ? "downloading" : "waiting"));
                                items.put(p);
                            } catch (Exception ignored) {}
                        }
                        Core.emit("mc:queueProgress", items.toString());
                    }
                    public void log(String msg) { Core.log(msg); }
                }).toString();
            }

            // ── 下载队列：逐条串行下载，边下边报进度 ──
            case "mc:queueDownload": {
                final JSONArray items = a.optJSONArray(0);
                Core.runAsync(() -> runQueue(items));
                JSONObject o = new JSONObject();
                o.put("id", "q" + System.currentTimeMillis());
                o.put("count", items == null ? 0 : items.length());
                return o.toString();
            }
            case "mc:cancelQueue": return String.valueOf(DownloadCenter.cancelAll());
            case "mc:parseModpack": {
                String parsePath = argStr(a, 0);
                File pack = parsePath.isEmpty() ? null : new File(parsePath);
                if (pack == null || !pack.exists()) pack = act.pickFile("*/*", "选择整合包 (.mrpack / .zip)");
                if (pack == null) {
                    JSONObject o = new JSONObject();
                    o.put("canceled", true);
                    return o.toString();
                }
                return Modpack.parse(pack).toString();
            }
            case "mc:importModpack": {
                String path = argStr(a, 0);
                File pack = path.isEmpty() ? null : new File(path);
                if (pack == null || !pack.exists()) {
                    pack = act.pickFile("*/*", "选择整合包 (.mrpack / .zip)");
                    if (pack == null) {
                        JSONObject o = new JSONObject();
                        o.put("canceled", true);
                        return o.toString();
                    }
                }
                return Modpack.importPack(pack, (stage, message, pct) -> {
                    try {
                        JSONObject p = new JSONObject();
                        p.put("stage", stage);
                        p.put("message", message);
                        p.put("percent", Math.max(0, Math.min(100, pct)));
                        Core.emitObject("mc:importProgress", p);
                    } catch (Exception ignored) {}
                }).toString();
            }

            // ── 皮肤：库列表 + 应用（离线走本地 Yggdrasil 服务） ──
            case "skins:list": {
                JSONObject o = a.optJSONObject(0);
                return Skins.list(o == null ? "" : o.optString("after", "")).toString();
            }
            case "skins:apply": return Skins.apply(a.optJSONObject(0)).toString();

            // ── 陶瓦联机（内置 Terracotta 核心） ──
            case "et:start": return String.valueOf(TerracottaBridge.start());
            case "et:status": return TerracottaBridge.status().toString();
            case "et:host": return TerracottaBridge.host(a.optString(0, "")).toString();
            case "et:join": return TerracottaBridge.join(a.optString(0, ""), a.optString(1, "")).toString();
            case "et:stop": return String.valueOf(TerracottaBridge.stop());
            case "et:qr": {
                String qr = TerracottaBridge.qr(a.optString(0, ""));
                return qr == null ? "null" : quote(qr);
            }

            // ── 自建中继 / 账号 ──
            case "mp:servers:list": return MpRelay.serversList().toString();
            case "mp:servers:startPolling": return String.valueOf(MpRelay.startPolling());
            case "mp:servers:sendCode": return MpRelay.sendCode(a.optJSONObject(0)).toString();
            case "mp:servers:add": return MpRelay.add(a.optJSONObject(0)).toString();
            case "mp:servers:remove": return MpRelay.remove(a.optString(0, "")).toString();
            case "mp:relay:host": {
                JSONObject o = a.optJSONObject(0);
                return MpRelay.relayHost(o == null ? "" : o.optString("serverId", ""), o == null ? "" : o.optString("playerName", "")).toString();
            }
            case "mp:relay:join": {
                JSONObject o = a.optJSONObject(0);
                return MpRelay.relayJoin(o == null ? "" : o.optString("serverId", ""), o == null ? "" : o.optString("room", "")).toString();
            }
            case "mp:relay:stop": return MpRelay.relayStop().toString();
            case "music:start":
            case "music:stop":
            case "music:control":
            case "music:search": return "null";
            case "im:register":
            case "im:login":
            case "im:logout":
            case "im:connect":
            case "im:disconnect":
            case "im:me":
            case "im:friends:list":
            case "im:friends:search":
            case "im:friends:add":
            case "im:friends:remove":
            case "im:chat:send":
            case "im:chat:history":
            case "im:chat:read":
            case "im:chat:unread": return "null";

            // ── 智能助手（替换原 AI 队友）：用户自填 API Key，OpenAI 兼容接口 ──
            case "assistant:config:get": return Assistant.configJson().toString();
            case "assistant:config:save": return Assistant.saveConfig(a.optJSONObject(0)).toString();
            case "assistant:status": return Assistant.status().toString();
            case "assistant:test": return Assistant.test().toString();
            case "assistant:chat": return Assistant.chat(argStr(a, 0)).toString();
            case "assistant:chat:clear":
                Assistant.clearHistory();
                return "{}";
            case "assistant:search": {
                JSONObject o = a.optJSONObject(0);
                return Assistant.search(
                        o == null ? "" : o.optString("query", ""),
                        o == null ? "all" : o.optString("type", "all")).toString();
            }
            case "assistant:crashAnalyze": return Assistant.analyzeLatest().toString();

            // ── 界面主题：同步给游戏进程，游戏内中控中心跟随启动器配色 ──
            case "ui:theme": {
                String theme = argStr(a, 0);
                if (Core.prefs != null && !theme.isEmpty()) Core.put("uiTheme", theme);
                return quote(theme);
            }

            default:
                return "null";
        }
    }

    // ── 辅助 ──
    /** 从版本号/版本 id 推断所需 Java 主版本，本地没有元数据时按 MC 版本区间兜底。 */
    static int requiredMajor(String ver) {
        if (ver == null || ver.trim().isEmpty()) return 0;
        String v = ver.trim();
        if (v.matches("\\d{1,2}")) {
            int n = Integer.parseInt(v);
            return n >= 8 && n <= 25 ? n : 0;
        }
        try {
            JSONObject meta = Versions.readMeta(v);
            if (meta != null) {
                JSONObject jv = meta.optJSONObject("javaVersion");
                if (jv != null && jv.optInt("majorVersion", 0) > 0) return jv.optInt("majorVersion");
            }
        } catch (Exception ignored) {}
        // 去掉加载器后缀（1.20.1-fabric / 1.20.1-forge-47.x 等）后再解析本体版本号
        String base = v;
        int dash = base.indexOf('-');
        if (dash > 0) base = base.substring(0, dash);
        String[] parts = base.split("[.\\-_]");
        if (parts.length >= 3 && "1".equals(parts[0])) {
            try {
                int minor = Integer.parseInt(parts[1]);
                int patch = Integer.parseInt(parts[2]);
                if (minor >= 21) return 21;
                if (minor == 20 && patch >= 5) return 21;
                if (minor >= 18) return 17;
                if (minor == 17) return 16;
                return 8;
            } catch (Exception ignored) {}
        }
        if (base.startsWith("1.21") || base.startsWith("1.22")) return 21;
        return 0;
    }

    private static String quote(String s) { return JSONObject.quote(s == null ? "" : s); }

    /** 安全读取字符串参数：JS 传 undefined 会变成 JSON null，不能当成 "null" 文件名。 */
    private static String argStr(JSONArray a, int idx) {
        if (a == null || idx < 0 || idx >= a.length()) return "";
        Object v = a.opt(idx);
        if (v == null || v == JSONObject.NULL) return "";
        String s = String.valueOf(v);
        return "null".equals(s) || "undefined".equals(s) ? "" : s;
    }

    private static String logoDataUrl() {
        try (InputStream in = Core.ctx.getAssets().open("ui/logo.png")) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return "data:image/png;base64," + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    static boolean deleteRecursive(File f) {
        if (f == null || !f.exists()) return false;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteRecursive(k);
        }
        return f.delete();
    }

    /** 列出目录内容，目录排在前面，供启动器内置文件浏览器使用。 */
    private static JSONArray listDir(String path) {
        JSONArray arr = new JSONArray();
        if (path == null || path.isEmpty()) return arr;
        File dir = new File(path);
        if (!dir.exists() || !dir.isDirectory()) return arr;
        File[] files = dir.listFiles();
        if (files == null) return arr;
        java.util.Arrays.sort(files, (x, y) -> {
            boolean dx = x.isDirectory(), dy = y.isDirectory();
            if (dx != dy) return dx ? -1 : 1;
            return x.getName().compareToIgnoreCase(y.getName());
        });
        for (File f : files) {
            try {
                JSONObject o = new JSONObject();
                o.put("name", f.getName());
                o.put("path", f.getAbsolutePath());
                o.put("dir", f.isDirectory());
                o.put("size", f.isDirectory() ? 0 : f.length());
                o.put("mtime", f.lastModified());
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    /** 从系统文件选择器导入文件到指定目录；exts 为空表示不限制扩展名。 */
    private static JSONObject importFiles(MainActivity act, String targetDir, JSONArray exts) throws Exception {
        JSONObject result = new JSONObject();
        JSONArray imported = new JSONArray();
        JSONArray failed = new JSONArray();
        result.put("imported", imported);
        result.put("failed", failed);
        result.put("dir", targetDir == null ? "" : targetDir);
        if (targetDir == null || targetDir.isEmpty()) {
            result.put("error", "目标目录为空");
            return result;
        }
        File dir = new File(targetDir);
        if (!dir.exists() && !dir.mkdirs()) {
            result.put("error", "无法创建目标目录");
            return result;
        }
        if (!dir.isDirectory()) {
            result.put("error", "目标路径不是文件夹");
            return result;
        }
        List<Uri> uris = act.pickFiles("*/*", "选择要导入的文件");
        if (uris == null || uris.isEmpty()) {
            result.put("cancelled", true);
            return result;
        }
        for (Uri uri : uris) {
            String rawName = act.displayName(uri);
            String name = safeImportName(rawName);
            File tmp = new File(dir, "." + name + ".wslimport");
            try {
                if (name.isEmpty() || ".".equals(name) || "..".equals(name)) throw new Exception("文件名无效");
                if (!allowedImportName(name, exts)) throw new Exception("不支持的文件类型");
                File out = new File(dir, name);
                try (InputStream in = Core.ctx.getContentResolver().openInputStream(uri);
                     FileOutputStream os = new FileOutputStream(tmp)) {
                    if (in == null) throw new Exception("无法读取文件");
                    byte[] buf = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                if (out.exists() && !out.delete()) throw new Exception("无法覆盖同名文件");
                if (!tmp.renameTo(out)) throw new Exception("保存失败");
                imported.put(name);
            } catch (Throwable t) {
                try { if (tmp.exists()) tmp.delete(); } catch (Throwable ignored) {}
                JSONObject f = new JSONObject();
                f.put("name", rawName == null ? "" : rawName);
                f.put("error", t.getMessage() == null ? String.valueOf(t) : t.getMessage());
                failed.put(f);
            }
        }
        return result;
    }

    private static boolean allowedImportName(String name, JSONArray exts) {
        if (exts == null || exts.length() == 0) return true;
        String lower = name.toLowerCase();
        for (int i = 0; i < exts.length(); i++) {
            String e = exts.optString(i, "").trim().toLowerCase();
            if (!e.isEmpty() && (lower.endsWith("." + e) || lower.endsWith("." + e + ".disabled"))) return true;
        }
        return false;
    }

    private static String safeImportName(String raw) {
        if (raw == null) return "";
        String name = raw.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        name = name.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (name.length() > 180) name = name.substring(name.length() - 180);
        return name;
    }

    private static JSONArray listMods(String version) {
        JSONArray arr = new JSONArray();
        File dir = Core.modsDir();
        if (version != null && !version.isEmpty()) {
            File vd = new File(Core.versionsDir(), version);
            // 整合包是独立实例，模组放在 versions/<id>/mods；普通版本沿用根目录 mods
            if (new File(vd, "wsl-pack.json").exists()) {
                dir = new File(vd, "mods");
                if (!dir.exists()) dir.mkdirs();
            }
        }
        File[] files = dir.listFiles();
        if (files == null) return arr;
        for (File f : files) {
            String entry = f.getName();
            boolean enabled = true;
            String filename = entry;
            if (entry.endsWith(".disabled")) {
                enabled = false;
                filename = entry.substring(0, entry.length() - 9);
            }
            if (!filename.endsWith(".jar")) continue;
            String name = filename.replace(".jar", "");
            String ver = "?";
            String desc = "";
            try (ZipFile zip = new ZipFile(f)) {
                ZipEntry e = zip.getEntry("fabric.mod.json");
                if (e != null) {
                    JSONObject meta = new JSONObject(Http.readAll(zip.getInputStream(e)));
                    name = meta.optString("name", name);
                    ver = meta.optString("version", ver);
                    desc = trim(meta.optString("description", ""), 100);
                } else {
                    ZipEntry e2 = zip.getEntry("mcmod.info");
                    if (e2 != null) {
                        JSONArray arr2 = new JSONArray(Http.readAll(zip.getInputStream(e2)));
                        if (arr2.length() > 0) {
                            JSONObject m = arr2.optJSONObject(0);
                            name = m.optString("name", name);
                            ver = m.optString("version", ver);
                            desc = trim(m.optString("description", ""), 100);
                        }
                    }
                }
            } catch (Exception ignored) {}
            try {
                JSONObject o = new JSONObject();
                o.put("name", name);
                o.put("version", ver);
                o.put("enabled", enabled);
                o.put("filename", entry);
                o.put("description", desc);
                o.put("size", f.length());
                arr.put(o);
            } catch (Exception ignored) {}
        }
        return arr;
    }

    private static boolean toggleMod(String filename) {
        File base = Core.modsDir();
        File f = new File(base, filename);
        if (!f.exists()) {
            // 可能在某个版本独立目录
            File[] vers = Core.versionsDir().listFiles();
            if (vers != null) {
                for (File v : vers) {
                    File cand = new File(new File(v, "mods"), filename);
                    if (cand.exists()) { f = cand; break; }
                }
            }
        }
        if (!f.exists()) return false;
        String name = f.getName();
        File target;
        if (name.endsWith(".disabled")) target = new File(f.getParentFile(), name.substring(0, name.length() - 9));
        else target = new File(f.getParentFile(), name + ".disabled");
        return f.renameTo(target);
    }

    private static String trim(String s, int n) {
        if (s == null) return "";
        return s.length() <= n ? s : s.substring(0, n);
    }

    private static JSONObject searchModrinth(JSONObject opts) throws Exception {
        if (opts == null) opts = new JSONObject();
        String query = opts.optString("query", "");
        String type = opts.optString("type", "all");
        int limit = opts.optInt("limit", 20);
        int offset = opts.optInt("offset", 0);
        StringBuilder path = new StringBuilder("/search?limit=" + limit + "&offset=" + offset);
        if (!query.isEmpty()) path.append("&query=").append(Uri.encode(query));
        if (!type.isEmpty() && !"all".equals(type)) {
            path.append("&facets=").append(Uri.encode("[[\"project_type:" + type + "\"]]"));
        }
        return new JSONObject(Http.getModrinth(path.toString(), 15000));
    }

    private static JSONArray getLoaders(String versionId) {
        JSONArray out = new JSONArray();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        List<java.util.concurrent.Future<JSONObject>> jobs = new ArrayList<>();
        jobs.add(pool.submit(() -> {
            try {
                JSONArray data = Http.getJsonArrayLoader(
                        "https://meta.fabricmc.net/v2/versions/loader/" + versionId);
                if (data.length() > 0) {
                    JSONObject loader = data.getJSONObject(0).optJSONObject("loader");
                    String lv = loader == null ? "" : loader.optString("version");
                    if (!lv.isEmpty()) return loaderEntry("Fabric", "fabric", lv, "loader-fabric");
                }
            } catch (Exception ignored) {}
            return null;
        }));
        jobs.add(pool.submit(() -> {
            try {
                JSONArray data = Http.getJsonArrayLoader(
                        "https://meta.quiltmc.org/v3/versions/loader/" + versionId);
                if (data.length() > 0) {
                    JSONObject loader = data.getJSONObject(0).optJSONObject("loader");
                    String lv = loader == null ? "" : loader.optString("version");
                    if (!lv.isEmpty()) return loaderEntry("Quilt", "quilt", lv, "loader-quilt");
                }
            } catch (Exception ignored) {}
            return null;
        }));
        jobs.add(pool.submit(() -> {
            try {
                JSONObject promos = Http.getJson(
                        "https://files.minecraftforge.net/net/minecraftforge/forge/promotions_slim.json")
                        .optJSONObject("promos");
                if (promos != null) {
                    String lv = promos.optString(versionId + "-recommended", promos.optString(versionId + "-latest", ""));
                    if (!lv.isEmpty()) return loaderEntry("Forge", "forge", lv, "loader-forge");
                }
            } catch (Exception ignored) {}
            return null;
        }));
        jobs.add(pool.submit(() -> {
            try {
                String ver = versionId.startsWith("1.") ? versionId.substring(2) : versionId;
                if (compareVer(versionId, "1.20.1") >= 0) {
                    String prefix = "1.20.1".equals(versionId) ? "47." : (ver + ".");
                    JSONArray versions = Http.getJsonLoader(
                            "https://maven.neoforged.net/api/maven/versions/releases/net/neoforged/neoforge")
                            .optJSONArray("versions");
                    String best = null;
                    if (versions != null) {
                        for (int i = 0; i < versions.length(); i++) {
                            String v = versions.optString(i);
                            if (!v.startsWith(prefix) || v.contains("beta")) continue;
                            if (best == null || compareVer(v, best) > 0) best = v;
                        }
                    }
                    if (best != null) return loaderEntry("NeoForge", "neoforge", best, "loader-neoforge");
                }
            } catch (Exception ignored) {}
            return null;
        }));
        for (java.util.concurrent.Future<JSONObject> fu : jobs) {
            try {
                JSONObject o = fu.get(8000, java.util.concurrent.TimeUnit.MILLISECONDS);
                if (o != null) out.put(o);
            } catch (Exception ignored) { fu.cancel(true); }
        }
        pool.shutdownNow();
        return out;
    }

    private static JSONObject loaderEntry(String name, String type, String version, String icon) {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("type", type);
            o.put("version", version);
            o.put("icon", icon);
            o.put("downloadUrl", "");
        } catch (Exception ignored) {}
        return o;
    }

    /** 版本号比较，用于挑最新加载器版本。 */
    static int compareVer(String a, String b) {
        String[] x = a.split("[.\\-_]");
        String[] y = b.split("[.\\-_]");
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int xi = i < x.length ? toInt(x[i]) : 0;
            int yi = i < y.length ? toInt(y[i]) : 0;
            if (xi != yi) return xi > yi ? 1 : -1;
        }
        return 0;
    }

    private static int toInt(String s) {
        try {
            return Integer.parseInt(s.replaceAll("[^0-9]", ""));
        } catch (Exception e) {
            return 0;
        }
    }

    private static void runQueue(JSONArray items) {
        if (items == null) return;
        for (int i = 0; i < items.length(); i++) {
            JSONObject item = items.optJSONObject(i);
            if (item == null) continue;
            String url = item.optString("url");
            String dest = item.optString("path", item.optString("dest"));
            if (dest == null || dest.trim().isEmpty()) {
                Core.log("队列下载失败: 第 " + (i + 1) + " 项缺少保存路径");
                continue;
            }
            String name = item.optString("name", new File(dest).getName());
            try {
                JSONArray progress = new JSONArray();
                JSONObject p = new JSONObject();
                p.put("name", name);
                p.put("progress", 0);
                p.put("status", "downloading");
                progress.put(p);
                Core.emit("mc:queueProgress", progress.toString());
                boolean ok = Http.download(url, new File(dest));
                p.put("progress", 100);
                p.put("status", ok ? "done" : "error");
                Core.emit("mc:queueProgress", progress.toString());
            } catch (Exception e) {
                Core.log("队列下载失败: " + name + " " + e.getMessage());
            }
        }
    }
}