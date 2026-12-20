package com.wanshuang.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安卓端「智能助手」（替换原 AI 队友）：
 * - 用户自行填写 OpenAI 兼容 API Key，配置只保存在本机 SharedPreferences("wsl")
 * - 连通性测试 / 对话 / 模组详情翻译（优先，失败回退内置翻译）
 * - 游戏崩溃日志分析、Modrinth 资源查找
 */
final class Assistant {

    private static final String PREF_ENABLED = "assistant_enabled";
    private static final String PREF_PROVIDER = "assistant_provider";
    private static final String PREF_BASE_URL = "assistant_base_url";
    private static final String PREF_MODEL = "assistant_model";
    private static final String PREF_API_KEY = "assistant_api_key";

    private static final String DEF_PROVIDER = "deepseek";
    private static final String DEF_BASE_URL = "https://api.deepseek.com/v1";
    private static final String DEF_MODEL = "deepseek-chat";

    /** {id, 显示名, Base URL, 默认模型} */
    private static final String[][] PRESETS = {
            {"deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"},
            {"openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o-mini"},
            {"qwen", "通义千问", "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus"},
            {"moonshot", "Kimi (Moonshot)", "https://api.moonshot.cn/v1", "moonshot-v1-8k"},
            {"zhipu", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash"},
            {"siliconflow", "硅基流动", "https://api.siliconflow.cn/v1", "Qwen/Qwen2.5-7B-Instruct"},
            {"custom", "自定义", "", ""},
    };

    private static final Object LOCK = new Object();
    private static final JSONArray HISTORY = new JSONArray();
    private static JSONObject lastTest = null;
    private static final LinkedHashMap<String, String> TRANS_CACHE = new LinkedHashMap<String, String>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 100; }
    };

    private Assistant() {}

    // ── 配置读写 ──
    private static SharedPreferences prefs() {
        Context c = Core.appContext();
        if (c == null) return null;
        return c.getSharedPreferences("wsl", Context.MODE_PRIVATE);
    }

    private static String getStr(String key, String def) {
        SharedPreferences p = prefs();
        if (p == null) return def;
        String v = p.getString(key, def);
        return v == null ? def : v;
    }

    private static boolean isEnabled() { return "1".equals(getStr(PREF_ENABLED, "0")); }
    private static String apiKey() { return getStr(PREF_API_KEY, "").trim(); }

    private static String presetBase(String provider, String fallback) {
        for (String[] p : PRESETS) if (p[0].equals(provider)) return p[2].isEmpty() ? fallback : p[2];
        return fallback;
    }

    private static String presetModel(String provider, String fallback) {
        for (String[] p : PRESETS) if (p[0].equals(provider)) return p[3].isEmpty() ? fallback : p[3];
        return fallback;
    }

    private static String currentProvider() {
        String p = getStr(PREF_PROVIDER, DEF_PROVIDER);
        return p.isEmpty() ? DEF_PROVIDER : p;
    }

    private static String currentBaseUrl() {
        String u = getStr(PREF_BASE_URL, "").trim();
        if (u.isEmpty()) u = presetBase(currentProvider(), DEF_BASE_URL);
        return u;
    }

    private static String currentModel() {
        String m = getStr(PREF_MODEL, "").trim();
        if (m.isEmpty()) m = presetModel(currentProvider(), DEF_MODEL);
        return m;
    }

    private static JSONObject presetsAndLabels() {
        JSONObject presets = new JSONObject();
        JSONObject labels = new JSONObject();
        try {
            for (String[] p : PRESETS) {
                JSONObject o = new JSONObject();
                o.put("baseUrl", p[2]);
                o.put("model", p[3]);
                o.put("label", p[1]);
                presets.put(p[0], o);
                labels.put(p[0], p[1]);
            }
        } catch (Exception ignored) {}
        JSONObject r = new JSONObject();
        try {
            r.put("presets", presets);
            r.put("labels", labels);
        } catch (Exception ignored) {}
        return r;
    }

    static JSONObject configJson() {
        JSONObject o = new JSONObject();
        try {
            String key = apiKey();
            JSONObject pl = presetsAndLabels();
            o.put("enabled", isEnabled());
            o.put("provider", currentProvider());
            o.put("baseUrl", currentBaseUrl());
            o.put("model", currentModel());
            o.put("apiKey", key);
            o.put("hasKey", !key.isEmpty());
            o.put("endpoint", endpoint(currentBaseUrl()));
            o.put("presets", pl.optJSONObject("presets"));
            o.put("labels", pl.optJSONObject("labels"));
            JSONObject lt = lastTest;
            o.put("lastTest", lt == null ? JSONObject.NULL : lt);
        } catch (Exception ignored) {}
        return o;
    }

    static JSONObject status() {
        return configJson();
    }

    static JSONObject saveConfig(JSONObject cfg) throws Exception {
        SharedPreferences p = prefs();
        if (p == null) throw new Exception("存储不可用");
        if (cfg == null) cfg = new JSONObject();
        boolean enabled = cfg.optBoolean("enabled", isEnabled());
        String provider = cfg.optString("provider", DEF_PROVIDER).trim();
        if (provider.isEmpty()) provider = DEF_PROVIDER;
        String baseUrl = cfg.optString("baseUrl", "").trim();
        String model = cfg.optString("model", "").trim();
        String key = cfg.optString("apiKey", "").trim();
        if (baseUrl.isEmpty()) baseUrl = presetBase(provider, DEF_BASE_URL);
        if (model.isEmpty()) model = presetModel(provider, DEF_MODEL);
        if (!baseUrl.startsWith("http://") && !baseUrl.startsWith("https://")) {
            throw new Exception("Base URL 需以 http:// 或 https:// 开头");
        }
        String oldKey = apiKey();
        String oldBase = currentBaseUrl();
        String oldModel = currentModel();
        String oldProvider = currentProvider();
        boolean oldEnabled = isEnabled();
        p.edit()
                .putString(PREF_ENABLED, enabled ? "1" : "0")
                .putString(PREF_PROVIDER, provider)
                .putString(PREF_BASE_URL, baseUrl)
                .putString(PREF_MODEL, model)
                .putString(PREF_API_KEY, key)
                .apply();
        // 连接参数变化后旧的检测结果不再可信
        if (!key.equals(oldKey) || !baseUrl.equals(oldBase) || !model.equals(oldModel)
                || !provider.equals(oldProvider) || enabled != oldEnabled) {
            lastTest = null;
        }
        return configJson();
    }

    static void clearHistory() {
        synchronized (LOCK) {
            while (HISTORY.length() > 0) HISTORY.remove(0);
        }
    }

    // ── HTTP（OpenAI 兼容 /chat/completions） ──
    private static String endpoint(String baseUrl) {
        String u = baseUrl == null ? "" : baseUrl.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/chat/completions")) return u;
        return u + "/chat/completions";
    }

    private static JSONObject msg(String role, String content) throws Exception {
        JSONObject o = new JSONObject();
        o.put("role", role);
        o.put("content", content == null ? "" : content);
        return o;
    }

    private static JSONObject postChat(String baseUrl, String key, String model, JSONArray messages,
                                       int maxTokens, int timeoutMs) throws Exception {
        String ep = endpoint(baseUrl);
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("messages", messages);
        body.put("stream", false);
        if (maxTokens > 0) body.put("max_tokens", maxTokens);
        String lm = model == null ? "" : model.toLowerCase();
        if (!(lm.startsWith("o1") || lm.startsWith("o3") || lm.startsWith("o4"))) {
            body.put("temperature", 0.3);
        }
        HttpURLConnection c = (HttpURLConnection) new URL(ep).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(Math.min(Math.max(timeoutMs, 5000), 15000));
        c.setReadTimeout(Math.max(timeoutMs, 5000));
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("Accept", "application/json");
        c.setRequestProperty("Authorization", "Bearer " + key);
        c.setRequestProperty("User-Agent", Http.UA);
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        c.setFixedLengthStreamingMode(data.length);
        try (OutputStream os = c.getOutputStream()) {
            os.write(data);
        }
        int code;
        try {
            code = c.getResponseCode();
        } catch (Exception e) {
            c.disconnect();
            throw e;
        }
        InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
        String text = is == null ? "" : Http.readAll(is);
        c.disconnect();
        if (code < 200 || code >= 300) {
            String err = extractApiError(text);
            throw new Exception("HTTP " + code + (err.isEmpty() ? "" : "：" + err));
        }
        if (text.trim().isEmpty()) throw new Exception("服务返回了空响应");
        return new JSONObject(text);
    }

    private static String extractApiError(String text) {
        if (text == null || text.trim().isEmpty()) return "";
        try {
            JSONObject o = new JSONObject(text);
            JSONObject err = o.optJSONObject("error");
            if (err != null) {
                String m = err.optString("message", "");
                if (!m.isEmpty()) return m;
            }
            String m = o.optString("message", o.optString("msg", o.optString("detail", "")));
            if (!m.isEmpty()) return m;
        } catch (Exception ignored) {}
        String t = text.trim();
        return t.length() > 200 ? t.substring(0, 200) : t;
    }

    private static String extractContent(JSONObject root) throws Exception {
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) {
            String err = root.optString("error", "");
            throw new Exception(err.isEmpty() ? "模型未返回内容" : err);
        }
        JSONObject first = choices.optJSONObject(0);
        if (first == null) throw new Exception("模型未返回内容");
        JSONObject msg = first.optJSONObject("message");
        String content = msg == null ? "" : msg.optString("content", "");
        if ((content == null || content.isEmpty()) && msg != null) {
            content = msg.optString("reasoning_content", "");
        }
        return content == null ? "" : content.trim();
    }

    private static String friendlyError(Throwable t) {
        if (t == null) return "未知错误";
        String m = t.getMessage();
        if (m == null || m.trim().isEmpty()) m = t.getClass().getSimpleName();
        String l = m.toLowerCase();
        if (l.contains("unable to resolve host") || l.contains("unknownhost") || l.contains("nodename nor servname")) {
            return "无法解析域名，请检查网络或 Base URL";
        }
        if (l.contains("timed out") || l.contains("timeout") || l.contains("sockettimeout")) {
            return "请求超时，请检查网络或服务地址";
        }
        if (l.contains("failed to connect") || l.contains("refused") || l.contains("econnrefused")) {
            return "无法连接到服务，请检查 Base URL 和网络";
        }
        return m;
    }

    // ── 连通性测试 ──
    static JSONObject test() {
        JSONObject res = new JSONObject();
        long t0 = System.currentTimeMillis();
        try {
            String key = apiKey();
            if (key.isEmpty()) throw new Exception("未填写 API Key");
            String baseUrl = currentBaseUrl();
            String model = currentModel();
            if (baseUrl.isEmpty()) throw new Exception("未填写 Base URL");
            JSONArray msgs = new JSONArray();
            msgs.put(msg("user", "ping"));
            JSONObject root = postChat(baseUrl, key, model, msgs, 16, 25000);
            extractContent(root);
            long ms = System.currentTimeMillis() - t0;
            res.put("ok", true);
            res.put("latency", ms);
            res.put("model", model);
            res.put("provider", currentProvider());
            res.put("at", System.currentTimeMillis());
            lastTest = new JSONObject(res.toString());
        } catch (Throwable t) {
            long ms = System.currentTimeMillis() - t0;
            try {
                res.put("ok", false);
                res.put("latency", ms);
                res.put("error", friendlyError(t));
                res.put("model", currentModel());
                res.put("provider", currentProvider());
                res.put("at", System.currentTimeMillis());
                lastTest = new JSONObject(res.toString());
            } catch (Exception ignored) {}
        }
        return res;
    }

    // ── 翻译（优先于内置 NetFeatures.translate，失败返回 null 由调用方回退） ──
    static boolean canTranslate() {
        if (!isEnabled() || apiKey().isEmpty()) return false;
        // 最近一次连通性检测明确失败时不抢内置翻译，直接走保底方案
        JSONObject lt = lastTest;
        if (lt != null && !lt.optBoolean("ok", true)) return false;
        return true;
    }

    static String translate(String text, String targetLang) {
        if (!canTranslate()) return null;
        if (text == null || text.trim().isEmpty()) return null;
        String raw = text.replace("\r", "");
        if (raw.length() > 6000) raw = raw.substring(0, 6000);
        boolean toZh = targetLang == null || targetLang.startsWith("zh");
        String cacheKey = (toZh ? "zh" : "en") + ":" + raw.hashCode() + ":" + raw.length();
        synchronized (TRANS_CACHE) {
            if (TRANS_CACHE.containsKey(cacheKey)) return TRANS_CACHE.get(cacheKey);
        }
        try {
            String langName = toZh ? "简体中文" : "English";
            JSONArray msgs = new JSONArray();
            msgs.put(msg("system", "你是 Minecraft 模组/资源介绍的翻译器。把用户给出的文本翻译成" + langName
                    + "。要求：保留 Markdown 格式、链接、颜色代码、模组名称与专有名词；不要添加解释、前言或后缀，只输出译文。"));
            msgs.put(msg("user", raw));
            JSONObject root = postChat(currentBaseUrl(), apiKey(), currentModel(), msgs, 3000, 30000);
            String out = extractContent(root);
            if (out == null || out.isEmpty()) return null;
            synchronized (TRANS_CACHE) {
                TRANS_CACHE.put(cacheKey, out);
            }
            return out;
        } catch (Throwable t) {
            Core.log("智能助手翻译失败，已回退内置翻译: " + friendlyError(t));
            return null;
        }
    }

    // ── 资源查找（Modrinth） ──
    private static JSONArray searchModrinth(String query, String type, int limit) {
        JSONArray out = new JSONArray();
        try {
            StringBuilder path = new StringBuilder("/search?limit=" + Math.max(1, Math.min(20, limit)));
            if (query != null && !query.trim().isEmpty()) {
                path.append("&query=").append(NetFeatures.enc(query.trim()));
            }
            if (type != null && !type.isEmpty() && !"all".equals(type)) {
                path.append("&facets=").append(NetFeatures.enc("[[\"project_type:" + type + "\"]]"));
            }
            String text = Http.getModrinth(path.toString(), 12000);
            JSONObject root = new JSONObject(text);
            JSONArray hits = root.optJSONArray("hits");
            if (hits == null) return out;
            for (int i = 0; i < hits.length() && out.length() < limit; i++) {
                JSONObject h = hits.optJSONObject(i);
                if (h == null) continue;
                String id = h.optString("project_id", "");
                String slug = h.optString("slug", "");
                JSONObject o = new JSONObject();
                o.put("source", "modrinth");
                o.put("id", id);
                o.put("title", h.optString("title", ""));
                o.put("author", h.optString("author", ""));
                o.put("description", h.optString("description", ""));
                o.put("type", h.optString("project_type", "mod"));
                o.put("downloads", h.optLong("downloads", 0));
                o.put("icon_url", h.optString("icon_url", ""));
                o.put("url", "https://modrinth.com/project/" + (slug.isEmpty() ? id : slug));
                out.put(o);
            }
        } catch (Throwable t) {
            Core.log("智能助手资源检索失败: " + friendlyError(t));
        }
        return out;
    }

    static JSONObject search(String query, String type) {
        JSONObject res = new JSONObject();
        try {
            String q = query == null ? "" : query.trim();
            if (q.isEmpty()) throw new Exception("请输入要查找的资源关键词");
            String t = type == null || type.trim().isEmpty() ? "all" : type.trim();
            JSONArray arr = searchModrinth(q, t, 8);
            res.put("ok", true);
            res.put("query", q);
            res.put("type", t);
            res.put("results", arr);
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", friendlyError(t));
            } catch (Exception ignored) {}
        }
        return res;
    }

    private static boolean isResourceIntent(String s) {
        String l = s.toLowerCase();
        boolean ask = l.matches(".*(找|寻找|推荐|搜索|搜一下|求推荐|有什么|有没有|来点|来几个|求|find|recommend|search|suggest).*");
        boolean thing = l.matches(".*(模组|mod|整合包|modpack|光影|shader|资源包|材质包|resourcepack|世界|地图|datapack|插件|plugin).*");
        return ask && thing;
    }

    private static String inferResourceType(String s) {
        String l = s.toLowerCase();
        if (l.contains("整合包") || l.contains("modpack")) return "modpack";
        if (l.contains("光影") || l.contains("shader")) return "shader";
        if (l.contains("资源包") || l.contains("材质包") || l.contains("resourcepack") || l.contains("texture")) return "resourcepack";
        if (l.contains("世界") || l.contains("地图") || l.contains("datapack")) return "datapack";
        if (l.contains("模组") || l.contains("mod")) return "mod";
        return "all";
    }

    private static String extractResourceQuery(String s) {
        String q = s;
        String[] remove = {
                "帮我找一下", "帮我找", "帮我", "帮忙", "请", "寻找", "找一下", "找找", "找", "推荐一下",
                "推荐一些", "推荐几个", "推荐", "搜索", "搜一下", "搜", "一下", "一些", "几个", "好用的", "好玩",
                "有什么", "有没有", "适合", "求推荐", "求", "整合包", "模组", "光影", "资源包", "材质包", "世界",
                "地图", "modpack", "mod", "shader", "resourcepack", "datapack", "plugin", "我的世界", "minecraft",
                "1.20.1", "1.20", "1.21", "1.19", "1.18", "1.16.5", "1.12.2", "的", "吗", "？", "?", "，", ",", "。"
        };
        for (String r : remove) q = q.replace(r, " ");
        q = q.replaceAll("\\s+", " ").trim();
        // 常见中文诉求映射成英文关键词，Modrinth 检索命中率更高
        String[][] map = {
                {"优化", "optimization"}, {"性能", "performance"}, {"小地图", "minimap"},
                {"辅助", "utility"}, {"科技", "tech"}, {"魔法", "magic"},
                {"冒险", "adventure"}, {"建筑", "building"}, {"生存", "survival"},
                {"拔刀剑", "slashblade"}, {"家具", "furniture"}, {"枪械", "gun"}
        };
        for (String[] m : map) {
            if (q.contains(m[0])) q = q.replace(m[0], " " + m[1] + " ");
        }
        q = q.replaceAll("\\s+", " ").trim();
        if (q.length() > 40) q = q.substring(0, 40).trim();
        return q;
    }

    private static boolean isCrashIntent(String s) {
        String l = s.toLowerCase();
        if (l.contains("崩溃") || l.contains("闪退") || l.contains("crash") || l.contains("报错")
                || l.contains("异常") || l.contains("hs_err") || l.contains("latest_game.log")) return true;
        return l.contains("日志") && (l.contains("分析") || l.contains("看看") || l.contains("原因")
                || l.contains("错误") || l.contains("解读") || l.contains("排查"));
    }

    // ── 最新日志定位（与崩溃页相同的优先级） ──
    private static File latestLogFile() {
        try {
            List<File> roots = new ArrayList<>();
            File mc = Core.mcDir();
            roots.add(mc);
            roots.add(new File(mc, "logs"));
            roots.add(Core.versionsDir());
            try {
                File ext = Shell.externalRoot();
                roots.add(ext);
                roots.add(new File(ext, "logs"));
            } catch (Throwable ignored) {}
            File[] best = new File[1];
            int[] bestPref = new int[]{Integer.MAX_VALUE};
            long[] bestTime = new long[]{0};
            for (File root : roots) {
                if (root != null && root.isDirectory()) collectLogs(root, 0, 3, best, bestPref, bestTime);
            }
            return best[0];
        } catch (Throwable t) {
            return null;
        }
    }

    private static void collectLogs(File dir, int depth, int maxDepth, File[] best, int[] bestPref, long[] bestTime) {
        if (depth > maxDepth) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                collectLogs(f, depth + 1, maxDepth, best, bestPref, bestTime);
                continue;
            }
            int pref = logPreference(f.getName());
            if (pref < 0 || f.length() <= 0) continue;
            long time = f.lastModified();
            if (pref < bestPref[0] || (pref == bestPref[0] && time > bestTime[0])) {
                best[0] = f;
                bestPref[0] = pref;
                bestTime[0] = time;
            }
        }
    }

    private static int logPreference(String name) {
        if ("latest_game.log".equals(name)) return 0;
        if ("latest_jvm.log".equals(name)) return 1;
        if ("latest.log".equals(name)) return 2;
        if ("hs_err_wsl.log".equals(name)) return 3;
        if ("wsl-launcher.log".equals(name)) return 4;
        if ("wsl-last-session.log".equals(name)) return 5;
        if ("wsl-crash.log".equals(name)) return 6;
        if ("launcher_crash.log".equals(name)) return 7;
        return -1;
    }

    private static String readText(File f) throws Exception {
        try (InputStream in = new FileInputStream(f); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }

    private static String tail(String s, int max) {
        if (s == null) return "";
        String t = s.replace("\r", "");
        if (t.length() <= max) return t;
        return "…(前文已截断)\n" + t.substring(t.length() - max);
    }

    // ── 崩溃日志分析 ──
    static JSONObject analyzeCrash(String logText) {
        JSONObject res = new JSONObject();
        try {
            if (!isEnabled()) throw new Exception("智能助手未启用：请先在启动器左侧「智能助手」页面启用并填写 API Key");
            String key = apiKey();
            if (key.isEmpty()) throw new Exception("未配置 API Key：请先在启动器左侧「智能助手」页面填写");
            String log = logText == null ? "" : logText.trim();
            if (log.isEmpty()) throw new Exception("没有可分析的日志");
            log = tail(log, 14000);
            JSONArray msgs = new JSONArray();
            msgs.put(msg("system", "你是 Minecraft 崩溃日志分析专家。请用中文分析用户提供的日志：\n"
                    + "1. 直接原因（一句话）；\n"
                    + "2. 关键报错与涉及的模组/组件；\n"
                    + "3. 按优先级给出可操作的解决步骤；\n"
                    + "4. 如果信息不足，指出还需要查看哪段日志。\n"
                    + "不要编造日志中不存在的模组名，回答简洁清晰。"));
            msgs.put(msg("user", "请分析以下游戏崩溃日志：\n\n" + log));
            JSONObject root = postChat(currentBaseUrl(), key, currentModel(), msgs, 1200, 60000);
            String reply = extractContent(root);
            if (reply.isEmpty()) throw new Exception("模型返回了空内容");
            res.put("ok", true);
            res.put("text", reply);
            res.put("model", currentModel());
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", friendlyError(t));
            } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject analyzeLatest() {
        JSONObject res = new JSONObject();
        try {
            File f = latestLogFile();
            if (f == null) throw new Exception("未找到游戏或崩溃日志");
            String text = readText(f);
            if (text.trim().isEmpty()) throw new Exception("日志文件为空");
            JSONObject r = analyzeCrash(text);
            if (r.optBoolean("ok")) r.put("logName", f.getName());
            return r;
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", friendlyError(t));
            } catch (Exception ignored) {}
            return res;
        }
    }

    // ── 智能对话 ──
    static JSONObject chat(String text) {
        JSONObject res = new JSONObject();
        try {
            String userText = text == null ? "" : text.trim();
            if (userText.isEmpty()) throw new Exception("请输入内容");
            if (!isEnabled()) throw new Exception("智能助手未启用：请先在页面中启用并保存配置");
            String key = apiKey();
            if (key.isEmpty()) throw new Exception("未配置 API Key：请先填写并保存");
            String baseUrl = currentBaseUrl();
            String model = currentModel();

            JSONArray sysExtra = new JSONArray();
            JSONArray resources = new JSONArray();
            boolean usedLog = false;

            if (isCrashIntent(userText)) {
                File f = latestLogFile();
                if (f != null) {
                    String log = readText(f);
                    if (!log.trim().isEmpty()) {
                        usedLog = true;
                        sysExtra.put("以下是本机最新的游戏/崩溃日志（重点看末尾堆栈）：\n" + tail(log, 12000));
                    }
                }
            }
            if (isResourceIntent(userText)) {
                String q = extractResourceQuery(userText);
                String type = inferResourceType(userText);
                if (q.isEmpty() && !"all".equals(type)) q = type;
                resources = searchModrinth(q, type, 5);
                if (resources.length() > 0) {
                    sysExtra.put("已为用户检索 Modrinth 资源，结果如下（JSON）。请结合结果用中文推荐，保留名称与链接，不要编造不存在的项目：\n" + resources.toString());
                } else {
                    sysExtra.put("用户想找资源，但没有检索到匹配结果（关键词：" + q + "，类型：" + type + "）。请给出更合适的英文关键词建议或替代方向，不要编造项目。");
                }
            }

            String system = "你是「万双启动器（Wanshuang Launcher）」安卓版的智能助手，熟悉 Minecraft Java 版、整合包、"
                    + "模组（Fabric/Forge/NeoForge/Quilt）、光影、资源包、Java 运行时与启动器使用。\n"
                    + "回答要简洁、实用，默认使用中文。可以帮用户：分析游戏崩溃/报错日志并指出原因与解决步骤、"
                    + "推荐和查找模组/整合包/光影等资源、解释启动器功能与常见问题。\n"
                    + "不要编造不存在的模组、版本或链接；不确定时请说明。";
            if (sysExtra.length() > 0) {
                StringBuilder sb = new StringBuilder(system);
                for (int i = 0; i < sysExtra.length(); i++) {
                    sb.append("\n\n").append(sysExtra.optString(i));
                }
                system = sb.toString();
            }

            JSONArray messages = new JSONArray();
            messages.put(msg("system", system));
            synchronized (LOCK) {
                for (int i = 0; i < HISTORY.length(); i++) {
                    JSONObject h = HISTORY.optJSONObject(i);
                    if (h != null) messages.put(h);
                }
            }
            messages.put(msg("user", userText));

            JSONObject root = postChat(baseUrl, key, model, messages, 1500, 45000);
            String reply = extractContent(root);
            if (reply.isEmpty()) throw new Exception("模型返回了空内容");

            synchronized (LOCK) {
                HISTORY.put(msg("user", userText));
                HISTORY.put(msg("assistant", reply));
                while (HISTORY.length() > 20) HISTORY.remove(0);
            }
            res.put("ok", true);
            res.put("text", reply);
            res.put("resources", resources);
            res.put("usedLog", usedLog);
        } catch (Throwable t) {
            try {
                res.put("ok", false);
                res.put("error", friendlyError(t));
            } catch (Exception ignored) {}
        }
        return res;
    }
}
