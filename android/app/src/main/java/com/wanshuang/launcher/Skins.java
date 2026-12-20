package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;

/**
 * 皮肤：
 * 1) 皮肤库列表（MineSkin v2，贴图转 data URL，过滤掉只有头部的皮肤）；
 * 2) 应用皮肤（微软账号走官方上传，离线账号落盘 + 本地 Yggdrasil 服务 + authlib-injector）。
 * 本地服务与 PC 版同构，所以离线皮肤不需要装任何模组。
 */
public final class Skins {

    private static final String MINESKIN = "https://api.mineskin.org/v2/skins";
    static final String AUTHLIB_INJECTOR_URL = "https://authlib-injector.yushi.moe/artifact/56/authlib-injector-1.2.8.jar";

    private static SkinServer server;

    private Skins() {}

    static File skinDir() {
        File d = new File(Core.mcDir(), "wsl_skins");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    static String safeName(String name) {
        return name == null ? "player" : name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    // ── 皮肤库列表 ──
    static JSONObject list(String after) {
        JSONObject res = new JSONObject();
        try {
            String url = MINESKIN + "?size=24" + (after == null || after.isEmpty() ? "" : "&after=" + after);
            JSONObject data = Http.getJson(url);
            JSONArray arr = data.optJSONArray("skins");
            if (arr == null) throw new Exception("皮肤库接口无响应");
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject s = arr.getJSONObject(i);
                String texture = s.optString("texture");
                if (texture.isEmpty()) continue;
                String texUrl = "https://textures.minecraft.net/texture/" + texture;
                File tmp = new File(Core.ctx.getCacheDir(), "skin_" + texture + ".png");
                if (!tmp.exists() && !Http.download(texUrl, tmp, null, 2)) continue;
                byte[] png = readBytes(tmp);
                if (png == null || png.length < 100 || png.length > 50000) continue;
                if (!isFullSkin(png)) continue;
                JSONObject o = new JSONObject();
                o.put("uuid", s.optString("uuid"));
                o.put("name", s.optString("name", s.optString("shortId", "")));
                o.put("texture", texture);
                o.put("url", texUrl);
                o.put("time", s.optLong("timestamp"));
                o.put("dataUrl", "data:image/png;base64," + Base64.getEncoder().encodeToString(png));
                out.put(o);
            }
            res.put("success", true);
            res.put("skins", out);
            JSONObject pagination = data.optJSONObject("pagination");
            JSONObject next = pagination == null ? null : pagination.optJSONObject("next");
            res.put("next", next == null ? JSONObject.NULL : next.optString("after"));
        } catch (Exception e) {
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
        }
        return res;
    }

    /** 只保留完整皮肤（排除只有头部的 64x32 半身图）。 */
    private static boolean isFullSkin(byte[] png) {
        try {
            if (png.length < 24) return false;
            int w = ((png[16] & 0xff) << 24) | ((png[17] & 0xff) << 16) | ((png[18] & 0xff) << 8) | (png[19] & 0xff);
            int h = ((png[20] & 0xff) << 24) | ((png[21] & 0xff) << 16) | ((png[22] & 0xff) << 8) | (png[23] & 0xff);
            if (w % 64 != 0) return false;
            int k = w / 64;
            return k >= 1 && k <= 4 && (h == 64 || h == 32);
        } catch (Exception e) {
            return false;
        }
    }

    // ── 应用皮肤 ──
    static JSONObject apply(JSONObject payload) {
        JSONObject res = new JSONObject();
        try {
            JSONObject account = payload == null ? null : payload.optJSONObject("account");
            String skinUrl = payload == null ? "" : payload.optString("skinUrl");
            String variant = payload == null ? "classic" : payload.optString("variant", "classic");
            if (account == null || account.optString("name").isEmpty()) throw new Exception("请先选择账号");
            if (skinUrl.isEmpty()) throw new Exception("皮肤地址无效");

            String name = account.optString("name");
            File dir = skinDir();
            String safe = safeName(name);
            File skinFile = new File(dir, safe + ".png");

            if (skinUrl.startsWith("data:image/png;base64,")) {
                byte[] bytes = Base64.getDecoder().decode(skinUrl.substring("data:image/png;base64,".length()));
                try (FileOutputStream out = new FileOutputStream(skinFile)) { out.write(bytes); }
            } else if (!Http.download(skinUrl, skinFile)) {
                throw new Exception("皮肤下载失败");
            }

            byte[] png = readBytes(skinFile);
            if (png == null || png.length < 100) throw new Exception("下载到的文件不是有效 PNG 皮肤");
            if (!isFullSkin(png)) throw new Exception("皮肤尺寸必须为 64x64、64x32 或其等比例高清尺寸");

            JSONObject meta = new JSONObject();
            meta.put("variant", "slim".equals(variant) ? "slim" : "classic");
            meta.put("updatedAt", System.currentTimeMillis());
            Versions.writeText(new File(dir, safe + ".json"), meta.toString(2));

            boolean microsoft = "microsoft".equals(account.optString("type"));
            if (microsoft && !account.optString("token").isEmpty()) {
                String body = uploadMinecraftSkin(account.optString("token"), png,
                        "slim".equals(variant) ? "slim" : "classic");
                if (body != null) throw new Exception(body);
                Core.log("皮肤已上传到 Minecraft 账号: " + name);
                res.put("success", true);
                res.put("mode", "online");
                return res;
            }

            // 离线账号：同时写入 CustomSkinLoader 目录，兼容装了该模组的情况
            File csl = new File(Core.mcDir(), "CustomSkinLoader/LocalSkin/skins");
            csl.mkdirs();
            copy(skinFile, new File(csl, safe + ".png"));
            Versions.writeText(new File(csl, safe + ".json"), meta.toString(2));
            if (server != null) server.clearCache();
            Core.log("离线皮肤已保存: " + new File(csl, safe + ".png"));
            res.put("success", true);
            res.put("mode", "local");
            res.put("path", new File(csl, safe + ".png").getAbsolutePath());
            return res;
        } catch (Exception e) {
            try {
                res.put("success", false);
                res.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {}
            return res;
        }
    }

    /** 微软皮肤上传：multipart/form-data，成功返回 null，失败返回错误文案。 */
    private static String uploadMinecraftSkin(String token, byte[] png, String variant) {
        try {
            java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL("https://api.minecraftservices.com/minecraft/profile/skins").openConnection();
            String boundary = "----wsl" + System.currentTimeMillis();
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setRequestProperty("Authorization", "Bearer " + token);
            c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
            try (OutputStream os = c.getOutputStream()) {
                os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"variant\"\r\n\r\n"
                        + variant + "\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"skin.png\"\r\n"
                        + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                os.write(png);
                os.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code >= 200 && code < 300) return null;
            String text = c.getErrorStream() == null ? "" : Http.readAll(c.getErrorStream());
            c.disconnect();
            if (code == 401) return "登录已过期，请重新登录微软账号后再试";
            return "皮肤上传失败 (HTTP " + code + ") " + Http.trim(text, 120);
        } catch (Exception e) {
            return "皮肤上传失败: " + e.getMessage();
        }
    }

    // ── 启动时挂载离线皮肤服务 ──
    interface Logger { void log(String msg); }

    /** 离线账号：确保 authlib-injector 就绪并启动本地皮肤服务，返回 -javaagent 参数。 */
    static String ensureAgent(String playerName, String uuid, Logger log) {
        try {
            File agent = ensureInjector(log);
            if (agent == null) throw new Exception("authlib-injector 下载失败");
            if (server == null) server = new SkinServer();
            server.setPlayer(playerName, uuid);
            server.start();
            log.log("离线皮肤服务: " + server.url());
            return "-javaagent:" + agent.getAbsolutePath() + "=" + server.url();
        } catch (Exception e) {
            log.log("皮肤服务未启用: " + e.getMessage());
            return null;
        }
    }

    private static File ensureInjector(Logger log) {
        File dir = new File(Core.mcDir(), "skin-agent");
        dir.mkdirs();
        File dest = new File(dir, "authlib-injector-1.2.8.jar");
        if (dest.exists() && dest.length() > 100000) return dest;
        for (int i = 0; i < 2; i++) {
            log.log("下载 authlib-injector（第 " + (i + 1) + " 次）...");
            if (Http.download(AUTHLIB_INJECTOR_URL, dest) && dest.length() > 100000) return dest;
            dest.delete();
        }
        return null;
    }

    private static byte[] readBytes(File f) {
        try (InputStream in = new java.io.FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static void copy(File src, File dst) {
        try (InputStream in = new java.io.FileInputStream(src); FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        } catch (Exception ignored) {}
    }

    /**
     * 极简 Yggdrasil 皮肤服务：只实现 authlib-injector 需要的两个端点。
     * 用 ServerSocket 手写 HTTP，安卓上没有 com.sun.net.httpserver。
     */
    static final class SkinServer {
        private final KeyPair keyPair;
        private final String publicPem;
        private final Map<String, Boolean> cache = new HashMap<>();
        private String playerName = "Steve";
        private String playerUuid = "00000000-0000-0000-0000-000000000000";
        private int port = 0;
        private volatile boolean running;

        SkinServer() throws Exception {
            KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
            kpg.initialize(2048);
            keyPair = kpg.generateKeyPair();
            publicPem = pem(keyPair.getPublic().getEncoded());
        }

        void setPlayer(String name, String uuid) {
            playerName = name;
            playerUuid = uuid == null ? playerUuid : uuid;
            cache.clear();
        }

        void clearCache() { cache.clear(); }

        String url() { return "http://127.0.0.1:" + port; }

        void start() throws Exception {
            if (running) return;
            ServerSocket ss = new ServerSocket(0, 16, java.net.InetAddress.getByName("127.0.0.1"));
            port = ss.getLocalPort();
            running = true;
            Thread t = new Thread(() -> {
                while (running) {
                    try (Socket s = ss.accept()) {
                        handle(s);
                    } catch (Exception ignored) {}
                }
            }, "skin-server");
            t.setDaemon(true);
            t.start();
            Core.log("本地皮肤服务已启动: " + url());
        }

        private void handle(Socket s) {
            try {
                s.setSoTimeout(4000);
                java.io.BufferedReader r = new java.io.BufferedReader(
                        new java.io.InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
                String line = r.readLine();
                if (line == null) return;
                String path = line.split(" ").length > 1 ? line.split(" ")[1] : "/";
                OutputStream out = s.getOutputStream();

                if (path.equals("/") || path.startsWith("/api/yggdrasil")) {
                    JSONObject o = new JSONObject();
                    JSONObject meta = new JSONObject();
                    meta.put("serverName", "Wanshuang Launcher");
                    meta.put("implementationName", "wanshuang-skin-service");
                    meta.put("implementationVersion", Core.VERSION_NAME);
                    o.put("meta", meta);
                    JSONArray domains = new JSONArray();
                    domains.put("127.0.0.1");
                    domains.put("localhost");
                    o.put("skinDomains", domains);
                    o.put("signaturePublickey", publicPem);
                    respond(out, 200, "application/json", o.toString().getBytes(StandardCharsets.UTF_8));
                    return;
                }

                if (path.contains("/minecraft/profile/")) {
                    String id = path.substring(path.lastIndexOf('/') + 1).replace("-", "").toLowerCase();
                    if (!id.equals(playerUuid.replace("-", "").toLowerCase())) {
                        respond(out, 404, "application/json", "{\"error\":\"Not found\"}".getBytes(StandardCharsets.UTF_8));
                        return;
                    }
                    JSONObject skin = readLocalSkin(playerName);
                    JSONObject profile = new JSONObject();
                    profile.put("id", id);
                    profile.put("name", playerName);
                    JSONArray props = new JSONArray();
                    if (skin != null) {
                        JSONObject textures = new JSONObject();
                        textures.put("timestamp", System.currentTimeMillis());
                        textures.put("profileId", id);
                        textures.put("profileName", playerName);
                        textures.put("signatureRequired", true);
                        JSONObject tex = new JSONObject();
                        JSONObject skinObj = new JSONObject();
                        skinObj.put("url", skin.optString("url"));
                        JSONObject md = new JSONObject();
                        md.put("model", skin.optString("model", "classic"));
                        skinObj.put("metadata", md);
                        tex.put("SKIN", skinObj);
                        textures.put("textures", tex);
                        String value = Base64.getEncoder().encodeToString(
                                textures.toString().getBytes(StandardCharsets.UTF_8));
                        Signature sig = Signature.getInstance("SHA1withRSA");
                        sig.initSign(keyPair.getPrivate());
                        sig.update(value.getBytes(StandardCharsets.UTF_8));
                        JSONObject prop = new JSONObject();
                        prop.put("name", "textures");
                        prop.put("value", value);
                        prop.put("signature", Base64.getEncoder().encodeToString(sig.sign()));
                        props.put(prop);
                    }
                    profile.put("properties", props);
                    respond(out, 200, "application/json", profile.toString().getBytes(StandardCharsets.UTF_8));
                    return;
                }

                if (path.startsWith("/skins/")) {
                    File f = new File(skinDir(), safeName(playerName) + ".png");
                    if (f.exists()) {
                        respond(out, 200, "image/png", readBytes(f));
                        return;
                    }
                }
                respond(out, 404, "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
            } catch (Exception ignored) {
            }
        }

        private JSONObject readLocalSkin(String name) {
            try {
                File png = new File(skinDir(), safeName(name) + ".png");
                if (!png.exists()) return null;
                JSONObject meta = new JSONObject();
                File metaFile = new File(skinDir(), safeName(name) + ".json");
                String model = "classic";
                if (metaFile.exists()) {
                    try {
                        model = new JSONObject(Versions.readText(metaFile)).optString("variant", "classic");
                    } catch (Exception ignored) {}
                }
                meta.put("url", url() + "/skins/" + safeName(name) + ".png");
                meta.put("model", model);
                return meta;
            } catch (Exception e) {
                return null;
            }
        }

        private void respond(OutputStream out, int code, String type, byte[] body) {
            try {
                if (body == null) body = new byte[0];
                String head = "HTTP/1.1 " + code + " " + (code == 200 ? "OK" : "ERR") + "\r\n"
                        + "Content-Type: " + type + "\r\n"
                        + "Content-Length: " + body.length + "\r\n"
                        + "Access-Control-Allow-Origin: *\r\n"
                        + "Connection: close\r\n\r\n";
                out.write(head.getBytes(StandardCharsets.UTF_8));
                out.write(body);
                out.flush();
            } catch (Exception ignored) {}
        }

        private static String pem(byte[] der) {
            String b64 = Base64.getEncoder().encodeToString(der);
            StringBuilder sb = new StringBuilder("-----BEGIN PUBLIC KEY-----\n");
            for (int i = 0; i < b64.length(); i += 64) {
                sb.append(b64, i, Math.min(b64.length(), i + 64)).append('\n');
            }
            sb.append("-----END PUBLIC KEY-----\n");
            return sb.toString();
        }
    }
}