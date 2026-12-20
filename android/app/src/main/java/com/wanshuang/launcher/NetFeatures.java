package com.wanshuang.launcher;

import android.text.Html;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 补齐桌面版 main.js 里已实现、安卓早先留空的通用网络功能：
 * - mc:translateText（MyMemory 为主，Google 翻译兜底）
 * - mc:cfSearch / mc:cfDetail / mc:cfVersions（CurseForge，走 curse.tools 代理）
 * - mods:preinstall（从 Modrinth 预装 CustomSkinLoader / Fabric API）
 */
final class NetFeatures {

    private NetFeatures() {}

    private static final String CF_API_MIRROR = "http://wanshuanglauncher.shejiaoquan.top:8668/cf";
    private static final String CF_API_MCIM = "https://mod.mcimirror.top/curseforge/v1";
    private static final String CF_API_DIRECT = "https://api.curse.tools/v1";
    private static final String[] CF_BASES = {CF_API_MIRROR, CF_API_MCIM, CF_API_DIRECT};
    private static final Map<String, Integer> CF_TYPES = new LinkedHashMap<>();
    static {
        CF_TYPES.put("mod", 6);
        CF_TYPES.put("modpack", 4471);
        CF_TYPES.put("resourcepack", 12);
        CF_TYPES.put("shader", 6552);
        CF_TYPES.put("world", 17);
    }

    /** CurseForge 优先走晚霜镜像/MCIM 代理，直连 curse.tools 仅作兜底；直连 403 时自动换源。 */
    private static JSONObject cfGet(String url) throws Exception {
        String sub = cfSub(url);
        if (sub == null) sub = url.startsWith("/") ? url : "/" + url;
        Exception last = null;
        for (String base : CF_BASES) {
            try {
                JSONObject root = Http.getJson(base + sub, 15000);
                if (root.has("data") || root.has("pagination")) return root;
                last = new Exception("CurseForge 返回数据无效");
            } catch (Exception e) { last = e; }
        }
        throw last == null ? new Exception("CurseForge 请求失败") : last;
    }

    private static String cfSub(String url) {
        if (url == null || url.isEmpty()) return null;
        for (String base : CF_BASES) {
            if (url.startsWith(base)) return url.substring(base.length());
        }
        return null;
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s == null ? "" : s;
        }
    }

    // ── 翻译 ──
    private static final LinkedHashMap<String, String> TRANS_CACHE = new LinkedHashMap<String, String>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 200; }
    };

    static String translate(String text, String targetLang) {
        if (text == null || text.isEmpty()) return "";
        String raw = text.replace("\r", "");
        if (raw.length() > 12000) raw = raw.substring(0, 12000);
        boolean toZh = "zh-CN".equals(targetLang);
        String from = toZh ? "en" : "zh-CN";
        String to = toZh ? "zh-CN" : "en";
        String key = from + ">" + to + ":" + raw.hashCode() + ":" + raw.length();
        synchronized (TRANS_CACHE) {
            if (TRANS_CACHE.containsKey(key)) return TRANS_CACHE.get(key);
        }
        List<String> chunks = splitForTranslation(raw);
        StringBuilder out = new StringBuilder();
        int failed = 0;
        for (String chunk : chunks) {
            if (chunk.trim().isEmpty()) { out.append(chunk); continue; }
            String translated = null;
            for (int attempt = 0; attempt < 2 && translated == null; attempt++) {
                try { translated = translateChunkMyMemory(chunk, from, to); } catch (Exception ignored) {}
                if (translated == null) {
                    try { Thread.sleep(350); } catch (InterruptedException ignored) {}
                }
            }
            if (translated == null) {
                try { translated = translateChunkGoogle(chunk, from, to); } catch (Exception ignored) {}
            }
            if (translated == null) { failed++; out.append(chunk); }
            else out.append(translated);
        }
        if (failed == chunks.size()) return null;
        String result = out.toString();
        synchronized (TRANS_CACHE) { TRANS_CACHE.put(key, result); }
        return result;
    }

    private static List<String> splitForTranslation(String raw) {
        List<String> list = new ArrayList<>();
        int max = 1500;
        int i = 0;
        while (i < raw.length()) {
            int end = Math.min(raw.length(), i + max);
            if (end < raw.length()) {
                int cut = raw.lastIndexOf('\n', end);
                if (cut > i + max / 2) end = cut + 1;
            }
            list.add(raw.substring(i, end));
            i = end;
        }
        return list;
    }

    private static String translateChunkMyMemory(String chunk, String from, String to) throws Exception {
        String url = "https://api.mymemory.translated.net/get?q=" + enc(chunk) + "&langpair=" + enc(from + "|" + to);
        JSONObject r = Http.getJson(url);
        JSONObject d = r.optJSONObject("responseData");
        String txt = d == null ? null : d.optString("translatedText", "");
        if (txt == null || txt.isEmpty()) return null;
        txt = decodeEntities(txt);
        if (txt.contains("MYMEMORY WARNING") || txt.contains("QUERY LENGTH LIMIT") || txt.contains("INVALID LANGUAGE PAIR")) return null;
        return txt;
    }

    private static String translateChunkGoogle(String chunk, String from, String to) throws Exception {
        String url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=" + enc(from)
                + "&tl=" + enc(to) + "&dt=t&q=" + enc(chunk);
        String text = Http.get(url, 14000);
        JSONArray arr = new JSONArray(text);
        JSONArray first = arr.optJSONArray(0);
        if (first == null) return null;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < first.length(); i++) {
            JSONArray row = first.optJSONArray(i);
            if (row != null && row.length() > 0) {
                String part = row.optString(0, "");
                if (!part.isEmpty()) sb.append(part);
            }
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    private static String decodeEntities(String s) {
        try { return Html.fromHtml(s, Html.FROM_HTML_MODE_LEGACY).toString(); }
        catch (Throwable t) { return s; }
    }

    // ── CurseForge ──
    private static String cfTypeName(int classId) {
        for (Map.Entry<String, Integer> e : CF_TYPES.entrySet()) {
            if (e.getValue() == classId) return e.getKey();
        }
        return "mod";
    }

    private static JSONObject mapCfHit(JSONObject item) throws Exception {
        JSONObject o = new JSONObject();
        JSONObject logo = item.optJSONObject("logo");
        JSONArray authors = item.optJSONArray("authors");
        int classId = item.optInt("classId", 6);
        o.put("project_id", String.valueOf(item.optLong("id", 0)));
        o.put("title", item.optString("name", ""));
        o.put("author", (authors != null && authors.length() > 0 && authors.optJSONObject(0) != null)
                ? authors.optJSONObject(0).optString("name", "") : "");
        o.put("description", item.optString("summary", ""));
        o.put("icon_url", logo == null ? "" : logo.optString("url", ""));
        o.put("project_type", cfTypeName(classId));
        o.put("downloads", item.optLong("downloadCount", 0));
        o.put("follows", item.optLong("downloadCount", 0));
        o.put("date_modified", item.optString("dateModified", ""));
        o.put("date_created", item.optString("dateCreated", ""));
        JSONArray cats = item.optJSONArray("categories");
        JSONArray catOut = new JSONArray();
        if (cats != null) {
            for (int i = 0; i < cats.length(); i++) {
                JSONObject c = cats.optJSONObject(i);
                if (c != null) catOut.put(c.optString("name", ""));
            }
        }
        o.put("categories", catOut);
        o.put("client_side", "optional");
        o.put("server_side", "optional");
        o.put("isCurseForge", true);
        return o;
    }

    static JSONArray cfSearch(JSONObject opts) {
        JSONArray out = new JSONArray();
        try {
            String query = opts == null ? "" : opts.optString("query", "");
            String type = opts == null ? "" : opts.optString("type", "");
            int limit = opts == null ? 40 : opts.optInt("limit", 40);
            int offset = opts == null ? 0 : opts.optInt("offset", 0);
            StringBuilder url = new StringBuilder("/mods/search?gameId=432")
                    .append("&pageSize=").append(Math.max(1, Math.min(50, limit)))
                    .append("&index=").append(Math.max(0, offset))
                    .append("&sortField=2&sortOrder=desc");
            if (!query.isEmpty()) url.append("&searchFilter=").append(enc(query));
            if (type != null && !type.isEmpty() && !"all".equals(type) && CF_TYPES.containsKey(type)) {
                url.append("&classId=").append(CF_TYPES.get(type));
            }
            JSONObject raw = cfGet(url.toString());
            JSONArray data = raw.optJSONArray("data");
            if (data == null) return out;
            for (int i = 0; i < data.length(); i++) {
                JSONObject item = data.optJSONObject(i);
                if (item != null) out.put(mapCfHit(item));
            }
        } catch (Throwable t) {
            Core.log("CurseForge 搜索失败: " + t.getMessage());
        }
        return out;
    }

    /** 整合包导入：按项目 ID/文件 ID 取 CurseForge 文件元数据，内部走镜像/MCIM/直连兜底。 */
    static JSONObject cfFile(String projectId, String fileId) throws Exception {
        JSONObject raw = cfGet("/mods/" + enc(projectId) + "/files/" + enc(fileId));
        JSONObject d = raw.optJSONObject("data");
        if (d == null) throw new Exception("CurseForge 文件元数据为空");
        return d;
    }

    static JSONObject cfDetail(String projectId) {
        try {
            JSONObject raw = cfGet("/mods/" + enc(projectId));
            JSONObject d = raw.optJSONObject("data");
            if (d == null) return null;
            JSONObject o = new JSONObject();
            JSONObject logo = d.optJSONObject("logo");
            JSONArray authors = d.optJSONArray("authors");
            o.put("project_id", String.valueOf(d.optLong("id", 0)));
            o.put("title", d.optString("name", ""));
            o.put("author", (authors != null && authors.length() > 0 && authors.optJSONObject(0) != null)
                    ? authors.optJSONObject(0).optString("name", "") : "");
            o.put("description", d.optString("summary", ""));
            o.put("body", d.optString("summary", ""));
            o.put("icon_url", logo == null ? "" : logo.optString("url", ""));
            o.put("project_type", cfTypeName(d.optInt("classId", 6)));
            o.put("downloads", d.optLong("downloadCount", 0));
            o.put("follows", d.optLong("downloadCount", 0));
            o.put("published", d.optString("dateCreated", ""));
            o.put("updated", d.optString("dateModified", ""));
            JSONArray cats = d.optJSONArray("categories");
            JSONArray catOut = new JSONArray();
            if (cats != null) {
                for (int i = 0; i < cats.length(); i++) {
                    JSONObject c = cats.optJSONObject(i);
                    if (c != null) catOut.put(c.optString("name", ""));
                }
            }
            o.put("categories", catOut);
            JSONObject lic = d.optJSONObject("license");
            if (lic != null) {
                JSONObject lo = new JSONObject();
                lo.put("name", lic.optString("name", lic.optString("id", "")));
                lo.put("id", lic.optInt("id", 0));
                o.put("license", lo);
            } else {
                o.put("license", JSONObject.NULL);
            }
            o.put("client_side", "optional");
            o.put("server_side", "optional");
            JSONArray gallery = new JSONArray();
            JSONArray shots = d.optJSONArray("screenshots");
            if (shots != null) {
                for (int i = 0; i < shots.length(); i++) {
                    JSONObject s = shots.optJSONObject(i);
                    if (s == null || s.optString("url", "").isEmpty()) continue;
                    JSONObject go = new JSONObject();
                    go.put("url", s.optString("url", ""));
                    go.put("title", s.optString("title", ""));
                    gallery.put(go);
                }
            }
            o.put("gallery", gallery);
            JSONObject links = d.optJSONObject("links");
            o.put("issues_url", links == null ? "" : links.optString("issuesUrl", ""));
            o.put("source_url", links == null ? "" : links.optString("sourceUrl", ""));
            o.put("wiki_url", links == null ? "" : links.optString("wikiUrl", ""));
            o.put("isCurseForge", true);
            return o;
        } catch (Throwable t) {
            Core.log("CurseForge 详情失败: " + t.getMessage());
            return null;
        }
    }

    static JSONArray cfVersions(String projectId, String gameVersion) {
        JSONArray out = new JSONArray();
        try {
            StringBuilder url = new StringBuilder("/mods/").append(enc(projectId)).append("/files?pageSize=50");
            if (gameVersion != null && !gameVersion.isEmpty()) url.append("&gameVersion=").append(enc(gameVersion));
            JSONObject raw = cfGet(url.toString());
            JSONArray data = raw.optJSONArray("data");
            if (data == null) return out;
            for (int i = 0; i < data.length(); i++) {
                JSONObject f = data.optJSONObject(i);
                if (f == null) continue;
                JSONObject o = new JSONObject();
                o.put("version_number", f.optString("displayName", f.optString("fileName", String.valueOf(f.optLong("id", 0)))));
                int rt = f.optInt("releaseType", 1);
                o.put("version_type", rt == 1 ? "release" : rt == 2 ? "beta" : "alpha");
                o.put("date_published", f.optString("fileDate", ""));
                JSONArray gv = f.optJSONArray("gameVersions");
                JSONArray loaders = new JSONArray();
                JSONArray versions = new JSONArray();
                if (gv != null) {
                    for (int j = 0; j < gv.length(); j++) {
                        String v = gv.optString(j, "");
                        String lv = v.toLowerCase();
                        if (lv.equals("forge") || lv.equals("fabric") || lv.equals("quilt") || lv.equals("neoforge")) loaders.put(lv);
                        else if (!v.isEmpty()) versions.put(v);
                    }
                }
                o.put("loaders", loaders);
                o.put("game_versions", versions);
                JSONArray files = new JSONArray();
                JSONObject file = new JSONObject();
                int fileId = f.optInt("id", 0);
                String fileName = f.optString("fileName", "");
                String downloadUrl = f.optString("downloadUrl", "");
                if ((downloadUrl == null || !downloadUrl.startsWith("http")) && fileId > 0 && !fileName.isEmpty()) {
                    // 第三方 API 偶尔不返回 downloadUrl，按 CurseForge CDN 规则回退拼接
                    downloadUrl = "https://edge.forgecdn.net/files/" + (fileId / 1000) + "/"
                            + String.format("%03d", fileId % 1000) + "/" + enc(fileName);
                }
                file.put("id", fileId);
                file.put("url", downloadUrl == null ? "" : downloadUrl);
                file.put("filename", fileName);
                files.put(file);
                o.put("files", files);
                out.put(o);
            }
        } catch (Throwable t) {
            Core.log("CurseForge 版本列表失败: " + t.getMessage());
        }
        return out;
    }

    // ── 预装皮肤模组 ──
    static JSONObject preinstallMods(String versionId) {
        JSONObject res = new JSONObject();
        try {
            File versionDir = new File(Core.versionsDir(), versionId);
            JSONObject meta = null;
            File metaFile = new File(versionDir, versionId + ".json");
            if (metaFile.isFile()) {
                try { meta = new JSONObject(Versions.readText(metaFile)); } catch (Throwable ignored) {}
            }
            JSONObject pack = null;
            File packFile = new File(versionDir, "wsl-pack.json");
            if (packFile.isFile()) {
                try { pack = new JSONObject(Versions.readText(packFile)); } catch (Throwable ignored) {}
            }
            String ids = (versionId + " " + (meta == null ? "" : meta.optString("inheritsFrom", ""))
                    + " " + (meta == null ? "" : meta.optString("jar", ""))
                    + " " + (meta == null ? "" : meta.optString("id", ""))).toLowerCase();
            String loader = pack == null ? "" : pack.optString("loader", "").toLowerCase();
            if (loader.contains("neoforge")) loader = "neoforge";
            else if (loader.contains("fabric")) loader = "fabric";
            else if (loader.contains("quilt")) loader = "quilt";
            else if (loader.contains("forge")) loader = "forge";
            else loader = "";
            if (loader.isEmpty()) {
                if (ids.contains("neoforge")) loader = "neoforge";
                else if (ids.contains("fabric")) loader = "fabric";
                else if (ids.contains("quilt")) loader = "quilt";
                else if (ids.contains("forge")) loader = "forge";
            }
            if (loader.isEmpty()) {
                res.put("success", false);
                res.put("error", "该版本没有安装模组加载器，无法加载皮肤模组");
                return res;
            }
            String mcVersion = pack == null ? "" : pack.optString("mcVersion", "");
            String verRe = "(?:^|[-_])(1\\.\\d{1,2}(?:\\.\\d{1,2})?|\\d{2}\\.\\d{1,2}(?:\\.\\d{1,2})?)(?:$|[-_])";
            if (mcVersion.isEmpty() && meta != null) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(verRe).matcher(meta.optString("inheritsFrom", ""));
                if (m.find()) mcVersion = m.group(1);
            }
            if (mcVersion.isEmpty()) {
                java.util.regex.Matcher m = java.util.regex.Pattern.compile(verRe).matcher(versionId);
                if (m.find()) mcVersion = m.group(1);
            }
            boolean isPack = pack != null;
            File gameDir = isPack ? versionDir : Core.mcDir();
            File modsDir = new File(gameDir, "mods");
            if (!modsDir.exists()) modsDir.mkdirs();
            List<String> existing = new ArrayList<>();
            String[] names = modsDir.list();
            if (names != null) for (String n : names) existing.add(n.toLowerCase());

            List<String[]> targets = new ArrayList<>();
            targets.add(new String[]{"customskinloader", "CustomSkinLoader", "customskinloader"});
            if ("fabric".equals(loader)) targets.add(new String[]{"fabric-api", "Fabric API", "fabric[-_]api"});

            JSONArray installed = new JSONArray();
            for (String[] t : targets) {
                String regex = t[2];
                boolean exists = false;
                for (String f : existing) if (f.matches(".*" + regex + ".*")) { exists = true; break; }
                if (exists) { installed.put(t[1] + " (已存在)"); continue; }
                String[] info = fetchModrinthFile(t[0], loader, mcVersion);
                if (info == null) {
                    Core.log("未找到适配 " + mcVersion + " 的 " + t[1]);
                    continue;
                }
                File dest = new File(modsDir, info[1]);
                if (dest.exists()) { installed.put(t[1] + " (已存在)"); continue; }
                if (Http.download(info[0], dest)) {
                    installed.put(t[1] + " " + info[2]);
                    Core.log("预装模组: " + t[1] + " " + info[2]);
                } else {
                    Core.log("预装模组失败: " + t[1]);
                }
            }
            res.put("success", true);
            res.put("installed", installed);
            res.put("modsDir", modsDir.getAbsolutePath());
            res.put("loader", loader);
            res.put("mcVersion", mcVersion);
        } catch (Throwable t) {
            try {
                res.put("success", false);
                res.put("error", t.getMessage() == null ? t.toString() : t.getMessage());
            } catch (Exception ignored) {}
        }
        return res;
    }

    /** 返回 [url, filename, versionNumber]，找不到返回 null。 */
    private static String[] fetchModrinthFile(String slug, String loader, String mcVersion) {
        List<String> loaders = new ArrayList<>();
        if ("neoforge".equals(loader)) { loaders.add("neoforge"); loaders.add("forge"); }
        else if ("quilt".equals(loader)) { loaders.add("quilt"); loaders.add("fabric"); }
        else loaders.add(loader);
        for (String ld : loaders) {
            try {
                String path = "/project/" + enc(slug) + "/version?loaders="
                        + enc("[\"" + ld + "\"]");
                if (mcVersion != null && !mcVersion.isEmpty()) path += "&game_versions=" + enc("[\"" + mcVersion + "\"]");
                JSONArray list = new JSONArray(Http.getModrinth(path, 12000));
                if (list.length() == 0) continue;
                JSONObject rel = null;
                for (int i = 0; i < list.length(); i++) {
                    JSONObject v = list.optJSONObject(i);
                    if (v != null && "release".equals(v.optString("version_type", ""))) { rel = v; break; }
                }
                if (rel == null) rel = list.optJSONObject(0);
                if (rel == null) continue;
                JSONArray files = rel.optJSONArray("files");
                if (files == null || files.length() == 0) continue;
                JSONObject file = null;
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    if (f != null && f.optBoolean("primary", false)) { file = f; break; }
                }
                if (file == null) file = files.optJSONObject(0);
                if (file == null) continue;
                String fileUrl = file.optString("url", "");
                String filename = file.optString("filename", "");
                if (filename.isEmpty()) filename = slug + ".jar";
                if (!fileUrl.isEmpty()) return new String[]{fileUrl, filename, rel.optString("version_number", "")};
            } catch (Throwable ignored) {}
        }
        return null;
    }
}
