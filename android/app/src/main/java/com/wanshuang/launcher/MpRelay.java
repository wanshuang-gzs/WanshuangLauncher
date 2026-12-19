package com.wanshuang.launcher;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自建中继联机（桌面 main.js 的 mp:* / account:* 逻辑，安卓端原生实现）。
 * 账号服务 + 中继协议保持与桌面版完全一致。
 */
final class MpRelay {
    private MpRelay() {}

    private static String accountBase() {
        String env = System.getenv("WSL_ACCOUNT_URL");
        if (env != null && !env.trim().isEmpty()) return env.trim();
        return "http://" + Http.WANSHUANG_DOMAIN + ":8666";
    }
    private static final Object LOCK = new Object();
    private static final List<JSONObject> SERVERS = new ArrayList<>();
    private static boolean loaded = false;
    private static ScheduledExecutorService poller;
    private static java.util.concurrent.ExecutorService relayExec = Executors.newCachedThreadPool();

    private static String role = null;
    private static String curServerId = "";
    private static String curRoom = "";
    private static int curLanPort = 0;
    private static int curLocalPort = 0;
    private static Socket relaySocket;
    private static ServerSocket localServer;
    private static Socket localClient;
    private static Thread relayReadThread;
    private static Thread relayAcceptThread;
    private static Thread lanThread;
    private static volatile boolean relayAlive = false;
    private static final Map<Integer, Socket> PEERS = new ConcurrentHashMap<>();

    private static File file(String name) { return new File(Core.ctx.getFilesDir(), name); }

    // ── 持久化 ──
    private static void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        try {
            File f = file("mp_servers.json");
            if (f.isFile()) {
                String s = readText(f);
                JSONArray arr = new JSONArray(s);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) SERVERS.add(o);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void saveServers() {
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject o : SERVERS) arr.put(o);
            writeText(file("mp_servers.json"), arr.toString());
        } catch (Throwable t) { Core.log("[mp] 保存服务器失败: " + t.getMessage()); }
    }

    private static JSONObject loadAccount() {
        try {
            File f = file("account.json");
            if (!f.isFile()) return null;
            JSONObject o = new JSONObject(readText(f));
            String token = o.optString("token", "");
            JSONObject acct = o.optJSONObject("account");
            boolean hasPhone = acct != null && !acct.optString("phone", "").isEmpty();
            return (token.isEmpty() && !hasPhone) ? null : o;
        } catch (Throwable t) { return null; }
    }

    /** 通过自建服务器绑定成功后，也记住手机号（不依赖中央账号服务，服务器控制台/devMode 也能用）。 */
    private static void rememberRelayAccount(String phone) {
        try {
            File f = file("account.json");
            String token = "";
            if (f.isFile()) {
                try { token = new JSONObject(readText(f)).optString("token", ""); } catch (Throwable ignored) {}
            }
            JSONObject acct = new JSONObject();
            acct.put("phone", phone);
            acct.put("type", "relay");
            saveAccount(token, acct);
        } catch (Throwable ignored) {}
    }

    private static void saveAccount(String token, JSONObject account) {
        try {
            JSONObject o = new JSONObject();
            o.put("token", token);
            o.put("account", account == null ? JSONObject.NULL : account);
            writeText(file("account.json"), o.toString());
        } catch (Throwable ignored) {}
    }

    private static void clearAccount() { try { file("account.json").delete(); } catch (Throwable ignored) {} }

    private static String readText(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] b = new byte[8192]; int n;
            while ((n = in.read(b)) > 0) bo.write(b, 0, n);
            return new String(bo.toByteArray(), StandardCharsets.UTF_8);
        } finally { in.close(); }
    }

    private static void writeText(File f, String s) throws Exception {
        FileOutputStream out = new FileOutputStream(f);
        try { out.write(s.getBytes(StandardCharsets.UTF_8)); } finally { out.close(); }
    }

    // ── HTTP ──
    private static JSONObject httpJson(String host, int port, String method, String path,
                                       JSONObject body, int timeout, String bearer) throws Exception {
        java.net.URL url = new java.net.URL("http://" + host + ":" + port + path);
        java.net.HttpURLConnection c = (java.net.HttpURLConnection) url.openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(timeout);
        c.setReadTimeout(timeout);
        c.setRequestProperty("User-Agent", Http.UA);
        c.setRequestProperty("Accept", "application/json");
        if (bearer != null && !bearer.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + bearer);
        byte[] data = null;
        if (body != null) {
            data = body.toString().getBytes(StandardCharsets.UTF_8);
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            c.setFixedLengthStreamingMode(data.length);
        }
        try {
            if (data != null) {
                OutputStream os = c.getOutputStream();
                os.write(data);
                os.close();
            }
            int code = c.getResponseCode();
            InputStream is = code >= 200 && code < 300 ? c.getInputStream() : c.getErrorStream();
            String text = is == null ? "" : Http.readAll(is);
            JSONObject j = null;
            try { if (!text.isEmpty()) j = new JSONObject(text); } catch (Exception ignored) {}
            if (code >= 200 && code < 300) return j == null ? new JSONObject() : j;
            String msg = j != null ? j.optString("error", j.optString("message", "")) : "";
            if (msg.isEmpty()) msg = "HTTP " + code;
            if (code == 401) throw new IOException("401:" + msg);
            throw new IOException(msg);
        } finally { c.disconnect(); }
    }

    private static JSONObject postJson(String host, int port, String path, JSONObject body, int timeout, String bearer) throws Exception {
        return httpJson(host, port, "POST", path, body, timeout, bearer);
    }

    private static JSONObject getJson(String host, int port, String path, int timeout, String bearer) throws Exception {
        return httpJson(host, port, "GET", path, null, timeout, bearer);
    }

    private static String[] accountAddr() {
        try {
            java.net.URL u = new java.net.URL(accountBase());
            int port = u.getPort();
            if (port <= 0) port = "https".equals(u.getProtocol()) ? 443 : 80;
            return new String[]{u.getHost(), String.valueOf(port)};
        } catch (Exception e) {
            return new String[]{Http.WANSHUANG_DOMAIN, "8666"};
        }
    }

    private static JSONObject accountLogin(String phone, String code) throws Exception {
        String[] a = accountAddr();
        JSONObject body = new JSONObject();
        body.put("phone", phone);
        body.put("code", code);
        JSONObject r = postJson(a[0], Integer.parseInt(a[1]), "/api/auth/login", body, 15000, null);
        String token = r.optString("token", "");
        if (token.isEmpty()) throw new IOException("登录失败");
        saveAccount(token, r.optJSONObject("account"));
        return r;
    }

    private static JSONObject accountMeInternal() {
        JSONObject saved = loadAccount();
        if (saved == null) return null;
        String token = saved.optString("token", "");
        // 本地绑定（自建服务器 /api/bind/verify）没有中央账号 token，直接返回保存的手机号
        if (token.isEmpty()) return saved.optJSONObject("account");
        try {
            String[] a = accountAddr();
            JSONObject r = getJson(a[0], Integer.parseInt(a[1]), "/api/auth/me", 4000, token);
            JSONObject account = r.optJSONObject("account");
            if (account != null) {
                saveAccount(token, account);
                return account;
            }
            return saved.optJSONObject("account");
        } catch (Exception e) {
            if (e.getMessage() != null && e.getMessage().startsWith("401:")) {
                clearAccount();
                return null;
            }
            return saved.optJSONObject("account");
        }
    }

    private static void accountLogoutInternal() {
        JSONObject saved = loadAccount();
        if (saved != null && !saved.optString("token", "").isEmpty()) {
            try {
                String[] a = accountAddr();
                postJson(a[0], Integer.parseInt(a[1]), "/api/auth/logout", null, 4000, saved.optString("token", ""));
            } catch (Throwable ignored) {}
        }
        clearAccount();
    }

    // ── 服务器列表 ──
    private static JSONObject publicServer(JSONObject s) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", s.optString("id", ""));
        o.put("address", s.optString("address", ""));
        o.put("host", s.optString("host", ""));
        o.put("port", s.optInt("port", 8666));
        o.put("serverId", s.optString("serverId", ""));
        o.put("phone", s.optString("phone", ""));
        o.put("name", s.optString("name", ""));
        o.put("addedAt", s.optLong("addedAt", 0));
        return o;
    }

    static JSONArray serversList() {
        ensureLoaded();
        JSONArray out = new JSONArray();
        synchronized (LOCK) {
            for (JSONObject s : SERVERS) {
                try { out.put(publicServer(s)); } catch (Exception ignored) {}
            }
        }
        return out;
    }

    static boolean startPolling() {
        ensureLoaded();
        synchronized (LOCK) {
            if (poller != null) poller.shutdownNow();
            poller = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "mp-poll"); t.setDaemon(true); return t;
            });
            poller.scheduleWithFixedDelay(() -> {
                try { pollOnce(); } catch (Throwable ignored) {}
            }, 0, 5, TimeUnit.SECONDS);
        }
        return true;
    }

    private static void pollOnce() {
        List<JSONObject> snapshot;
        synchronized (LOCK) { snapshot = new ArrayList<>(SERVERS); }
        JSONArray out = new JSONArray();
        for (JSONObject s : snapshot) {
            try {
                JSONObject st = getJson(s.optString("host"), s.optInt("port", 8666),
                        "/api/public/status?serverId=" + NetFeatures.enc(s.optString("serverId")), 5000, null);
                JSONObject o = new JSONObject();
                o.put("id", s.optString("id"));
                o.put("online", true);
                o.put("users", st.optInt("users", 0));
                o.put("rooms", st.optInt("rooms", 0));
                o.put("name", st.optString("serverName", s.optString("name", "")));
                o.put("relayPort", st.optInt("relayPort", 6667));
                out.put(o);
            } catch (Throwable t) {
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", s.optString("id"));
                    o.put("online", false);
                    o.put("users", 0);
                    o.put("rooms", 0);
                    out.put(o);
                } catch (Exception ignored) {}
            }
        }
        Core.emit("mp:serversStatus", out.toString());
    }

    /** 旧版自建中继服务器没有 /api/bind/* 接口时才回退到中央账号服务。 */
    private static boolean isMissingEndpoint(Exception e) {
        String m = e.getMessage();
        if (m == null) return false;
        String low = m.toLowerCase();
        return m.contains("HTTP 404") || m.contains("接口不存在") || low.contains("not found")
                || low.contains("cannot post") || low.contains("cannot get");
    }

    static JSONObject sendCode(JSONObject opts) {
        JSONObject res = new JSONObject();
        try {
            String phone = opts == null ? "" : opts.optString("phone", "").trim();
            if (!phone.matches("^1[3-9]\\d{9}$")) throw new IOException("手机号格式不正确");
            String[] hp = normAddress(opts == null ? "" : opts.optString("address", ""));
            String serverId = opts == null ? "" : opts.optString("serverId", "").trim().toUpperCase();
            if (serverId.isEmpty()) throw new IOException("请输入服务器 ID");
            JSONObject body = new JSONObject();
            body.put("serverId", serverId);
            body.put("phone", phone);
            try {
                // 优先走用户自建中继服务器的绑定接口（不依赖中央账号服务，devMode 会把验证码打印在服务器终端）
                JSONObject r = postJson(hp[0], Integer.parseInt(hp[1]), "/api/bind/send", body, 15000, null);
                if (!r.optBoolean("ok", true)) throw new IOException(r.optString("error", "验证码发送失败"));
                res.put("ok", true);
                res.put("devMode", r.optBoolean("devMode", false));
                return res;
            } catch (IOException e) {
                if (!isMissingEndpoint(e)) throw e;
            }
            // 兼容旧服务器：回退中央账号服务
            String[] a = accountAddr();
            JSONObject legacy = new JSONObject();
            legacy.put("phone", phone);
            postJson(a[0], Integer.parseInt(a[1]), "/api/auth/send-code", legacy, 15000, null);
            res.put("ok", true);
        } catch (Exception e) {
            try { res.put("ok", false); res.put("error", msg(e)); } catch (Exception ignored) {}
        }
        return res;
    }

    private static String[] normAddress(String input) throws IOException {
        String s = input == null ? "" : input.trim();
        if (s.isEmpty()) throw new IOException("请输入服务器地址");
        s = s.replaceFirst("(?i)^https?://", "").replaceFirst("/.*$", "");
        Pattern p = Pattern.compile("^\\[?([^:\\]]+)\\]?(?::(\\d+))?$");
        Matcher m = p.matcher(s);
        if (!m.find() || m.group(1) == null || m.group(1).isEmpty()) throw new IOException("服务器地址无效");
        String host = m.group(1);
        int port = m.group(2) == null ? 8666 : Integer.parseInt(m.group(2));
        if (!(port > 0 && port < 65536)) throw new IOException("端口无效");
        return new String[]{host, String.valueOf(port)};
    }

    static JSONObject add(JSONObject opts) {
        JSONObject res = new JSONObject();
        try {
            String[] hp = normAddress(opts == null ? "" : opts.optString("address", ""));
            String host = hp[0]; int port = Integer.parseInt(hp[1]);
            String serverId = opts.optString("serverId", "").trim().toUpperCase();
            String phone = opts.optString("phone", "").trim();
            if (serverId.isEmpty()) throw new IOException("请输入服务器 ID");
            if (!phone.matches("^1[3-9]\\d{9}$")) throw new IOException("手机号格式不正确");
            String code = opts.optString("code", "").trim();
            if (!code.matches("^\\d{4,8}$")) throw new IOException("请输入验证码");
            JSONObject r = null;
            try {
                // 优先使用自建服务器的直接绑定流程：/api/bind/verify 返回本服务器 token
                JSONObject body = new JSONObject();
                body.put("serverId", serverId);
                body.put("phone", phone);
                body.put("code", code);
                body.put("device", "Android-" + Build.MODEL);
                r = postJson(host, port, "/api/bind/verify", body, 15000, null);
                if (!r.optBoolean("ok", true) || r.optString("token", "").isEmpty()) {
                    throw new IOException(r.optString("error", "绑定失败"));
                }
                rememberRelayAccount(phone);
            } catch (IOException e) {
                if (!isMissingEndpoint(e)) throw e;
                // 兼容旧版服务器：先登录中央账号，再用 accountToken 调 /api/bind/account
                r = null;
                JSONObject login = accountLogin(phone, code);
                JSONObject body = new JSONObject();
                body.put("serverId", serverId);
                body.put("accountToken", login.optString("token", ""));
                body.put("device", "Android-" + Build.MODEL);
                try {
                    r = postJson(host, port, "/api/bind/account", body, 12000, null);
                } catch (IOException e2) {
                    if (e2.getMessage() != null && e2.getMessage().startsWith("401:")) clearAccount();
                    throw e2;
                }
                if (!r.optBoolean("ok", false) || r.optString("token", "").isEmpty()) {
                    throw new IOException(r.optString("error", "绑定失败"));
                }
            }
            String id = host + ":" + port + "|" + serverId;
            JSONObject entry = new JSONObject();
            entry.put("id", id);
            entry.put("address", host + ":" + port);
            entry.put("host", host);
            entry.put("port", port);
            entry.put("serverId", serverId);
            entry.put("phone", phone);
            entry.put("token", r.optString("token", ""));
            entry.put("name", r.optString("serverName", "我的服务器"));
            entry.put("addedAt", System.currentTimeMillis());
            ensureLoaded();
            synchronized (LOCK) {
                SERVERS.removeIf(s -> id.equals(s.optString("id")));
                SERVERS.add(0, entry);
                saveServers();
            }
            startPolling();
            res.put("ok", true);
            res.put("server", publicServer(entry));
        } catch (Exception e) {
            try { res.put("ok", false); res.put("error", msg(e)); } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject remove(String id) {
        ensureLoaded();
        JSONObject entry = findServer(id);
        if (entry != null && role != null && entry.optString("serverId").equals(curServerId)) relayStopInternal();
        synchronized (LOCK) {
            SERVERS.removeIf(s -> s.optString("id").equals(id));
            saveServers();
        }
        try { return new JSONObject().put("ok", true); } catch (Exception e) { return new JSONObject(); }
    }

    static JSONObject me() {
        JSONObject res = new JSONObject();
        try {
            JSONObject acc = accountMeInternal();
            res.put("ok", true);
            res.put("account", acc == null ? JSONObject.NULL : acc);
        } catch (Exception e) { try { res.put("ok", false); res.put("error", msg(e)); } catch (Exception ignored) {} }
        return res;
    }

    static JSONObject logout() {
        accountLogoutInternal();
        try { return new JSONObject().put("ok", true); } catch (Exception e) { return new JSONObject(); }
    }

    private static JSONObject findServer(String id) {
        ensureLoaded();
        synchronized (LOCK) {
            for (JSONObject s : SERVERS) if (id != null && id.equals(s.optString("id"))) return s;
        }
        return null;
    }

    private static JSONObject findServerByServerId(String serverId) {
        ensureLoaded();
        synchronized (LOCK) {
            for (JSONObject s : SERVERS) if (s.optString("serverId").equals(serverId)) return s;
        }
        return null;
    }

    private static int getRelayPort(JSONObject entry) {
        try {
            JSONObject st = getJson(entry.optString("host"), entry.optInt("port", 8666),
                    "/api/public/status?serverId=" + NetFeatures.enc(entry.optString("serverId")), 5000, null);
            int p = st.optInt("relayPort", 0);
            if (p > 0) return p;
        } catch (Throwable ignored) {}
        return 6667;
    }

    private static String msg(Throwable e) {
        String m = e.getMessage();
        if (m == null || m.isEmpty()) return e.toString();
        // 去掉 Java socket 常见的 "failed to connect..." 噪声
        if (m.contains("ECONNREFUSED") || m.contains("Connection refused")) return "无法连接到服务器，请检查地址和端口";
        String low = m.toLowerCase();
        if (low.contains("timed out") || m.contains("ETIMEDOUT") || low.contains("failed to connect")) return "连接服务器超时";
        if (low.contains("unable to resolve host") || low.contains("unknownhost")) return "无法解析服务器地址";
        if (low.contains("network is unreachable") || low.contains("enetunreach")) return "网络不可用";
        return m;
    }

    // ── 中继协议 ──
    private static byte[] recvLine(DataInputStream in, ByteArrayOutputStream rest) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b == -1) throw new IOException("中继服务器响应异常");
            if (b == '\n') break;
            line.write(b);
            if (line.size() > 1024 * 1024) throw new IOException("中继服务器响应异常");
        }
        byte[] buf = new byte[8192];
        int avail = in.available();
        while (avail > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, avail));
            if (n <= 0) break;
            rest.write(buf, 0, n);
            avail = in.available();
        }
        return line.toByteArray();
    }

    private static JSONObject handshake(Socket sock, JSONObject msg, byte[] outRest) throws IOException {
        sock.setSoTimeout(10000);
        sock.setKeepAlive(true);
        OutputStream os = sock.getOutputStream();
        os.write((msg.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
        DataInputStream in = new DataInputStream(sock.getInputStream());
        ByteArrayOutputStream rest = new ByteArrayOutputStream();
        byte[] line = recvLine(in, rest);
        JSONObject j;
        try { j = new JSONObject(new String(line, StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IOException("中继服务器响应异常"); }
        if ("error".equals(j.optString("t"))) throw new IOException(j.optString("error", "中继服务器拒绝连接"));
        if (outRest != null) {
            byte[] r = rest.toByteArray();
            System.arraycopy(r, 0, outRest, 0, Math.min(r.length, outRest.length));
            // store actual length in outRest[outRest.length-1]? simpler: caller passes ByteArrayOutputStream
        }
        return j;
    }

    private static void sendFrame(OutputStream os, int type, int stream, byte[] payload) {
        if (os == null) return;
        try {
            int len = payload == null ? 0 : payload.length;
            byte[] head = new byte[9];
            head[0] = (byte) (type & 0xff);
            head[1] = (byte) ((stream >>> 24) & 0xff);
            head[2] = (byte) ((stream >>> 16) & 0xff);
            head[3] = (byte) ((stream >>> 8) & 0xff);
            head[4] = (byte) (stream & 0xff);
            head[5] = (byte) ((len >>> 24) & 0xff);
            head[6] = (byte) ((len >>> 16) & 0xff);
            head[7] = (byte) ((len >>> 8) & 0xff);
            head[8] = (byte) (len & 0xff);
            synchronized (os) {
                os.write(head);
                if (len > 0) os.write(payload);
                os.flush();
            }
        } catch (Throwable ignored) {}
    }

    private static void sendFrame(Socket s, int type, int stream, byte[] payload) {
        if (s == null || s.isClosed()) return;
        try { sendFrame(s.getOutputStream(), type, stream, payload); } catch (Throwable ignored) {}
    }

    interface FrameHandler { void onFrame(int type, int stream, byte[] payload); }

    private static void attachFrames(final Socket sock, final byte[] initial, final FrameHandler handler, final Runnable onClose) {
        Thread t = new Thread(() -> {
            try {
                DataInputStream in = new DataInputStream(sock.getInputStream());
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                if (initial != null && initial.length > 0) buf.write(initial, 0, initial.length);
                byte[] chunk = new byte[16384];
                while (true) {
                    int n = in.read(chunk);
                    if (n < 0) break;
                    buf.write(chunk, 0, n);
                    while (true) {
                        byte[] data = buf.toByteArray();
                        if (data.length < 9) break;
                        int type = data[0] & 0xff;
                        int stream = ((data[1] & 0xff) << 24) | ((data[2] & 0xff) << 16) | ((data[3] & 0xff) << 8) | (data[4] & 0xff);
                        int len = ((data[5] & 0xff) << 24) | ((data[6] & 0xff) << 16) | ((data[7] & 0xff) << 8) | (data[8] & 0xff);
                        if (len < 0 || len > 8 * 1024 * 1024) { try { sock.close(); } catch (Throwable ignored) {} return; }
                        if (data.length < 9 + len) break;
                        byte[] payload = new byte[len];
                        System.arraycopy(data, 9, payload, 0, len);
                        ByteArrayOutputStream rest = new ByteArrayOutputStream();
                        rest.write(data, 9 + len, data.length - 9 - len);
                        buf = rest;
                        try { handler.onFrame(type, stream, payload); } catch (Throwable ignored) {}
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                try { sock.close(); } catch (Throwable ignored) {}
                try { if (onClose != null) onClose.run(); } catch (Throwable ignored) {}
            }
        }, "mp-frame");
        t.setDaemon(true);
        t.start();
    }

    // 带剩余字节缓冲的握手
    private static JSONObject doHandshake(Socket sock, JSONObject msg, ByteArrayOutputStream restOut) throws IOException {
        sock.setSoTimeout(10000);
        sock.setKeepAlive(true);
        OutputStream os = sock.getOutputStream();
        os.write((msg.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        os.flush();
        DataInputStream in = new DataInputStream(sock.getInputStream());
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        while (true) {
            int b = in.read();
            if (b == -1) throw new IOException("中继服务器响应异常");
            if (b == '\n') break;
            line.write(b);
        }
        int avail = in.available();
        byte[] buf = new byte[8192];
        while (avail > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, avail));
            if (n <= 0) break;
            restOut.write(buf, 0, n);
            avail = in.available();
        }
        JSONObject j;
        try { j = new JSONObject(new String(line.toByteArray(), StandardCharsets.UTF_8)); }
        catch (Exception e) { throw new IOException("中继服务器响应异常"); }
        if ("error".equals(j.optString("t"))) throw new IOException(j.optString("error", "中继服务器拒绝连接"));
        return j;
    }

    // ── 局域网发现/广播 ──
    private static int discoverLanPort(int timeoutMs) {
        MulticastSocket sock = null;
        WifiManager.MulticastLock lock = null;
        try {
            try {
                WifiManager wm = (WifiManager) Core.ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    lock = wm.createMulticastLock("wsl-mp-lan");
                    lock.setReferenceCounted(false);
                    lock.acquire();
                }
            } catch (Throwable ignored) {}
            sock = new MulticastSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(4445));
            sock.setSoTimeout(500);
            try { sock.joinGroup(InetAddress.getByName("224.0.2.60")); } catch (Throwable ignored) {}
            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[1024];
            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    sock.receive(p);
                    String text = new String(p.getData(), p.getOffset(), p.getLength(), StandardCharsets.UTF_8);
                    if (text.contains("Wanshuang")) continue;
                    Matcher m = Pattern.compile("\\[AD\\](\\d+)\\[/AD\\]").matcher(text);
                    if (m.find()) {
                        try { return Integer.parseInt(m.group(1)); } catch (Exception ignored) {}
                    }
                } catch (java.net.SocketTimeoutException ignored) {}
            }
        } catch (Throwable t) {
            Core.log("[mp] 发现局域网端口失败: " + msg(t));
        } finally {
            try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
            try { if (lock != null) lock.release(); } catch (Throwable ignored) {}
        }
        return 0;
    }

    private static void startLanBroadcast(final int port, final String label, final AtomicBoolean stop) {
        Thread t = new Thread(() -> {
            DatagramSocket sock = null;
            try {
                sock = new DatagramSocket();
                sock.setBroadcast(true);
                try { sock.setTrafficClass(0); } catch (Throwable ignored) {}
                byte[] payload = ("[MOTD]" + label + "[/MOTD][AD]" + port + "[/AD]").getBytes(StandardCharsets.UTF_8);
                InetAddress group = InetAddress.getByName("224.0.2.60");
                DatagramPacket p = new DatagramPacket(payload, payload.length, group, 4445);
                while (!stop.get() && relayAlive) {
                    try { sock.send(p); } catch (Throwable ignored) {}
                    try { Thread.sleep(1500); } catch (InterruptedException e) { break; }
                }
            } catch (Throwable err) {
                Core.log("[mp] LAN 广播失败: " + msg(err));
            } finally {
                try { if (sock != null) sock.close(); } catch (Throwable ignored) {}
            }
        }, "mp-lan-broadcast");
        t.setDaemon(true);
        lanThread = t;
        t.start();
    }

    // ── 宿主/客机 ──
    private static JSONObject relayStatusObj(boolean running, String role, String room, int lanPort, int localPort) {
        JSONObject o = new JSONObject();
        try {
            o.put("running", running);
            if (running) {
                o.put("role", role);
                o.put("room", room);
                if ("host".equals(role)) o.put("lanPort", lanPort);
                else o.put("localPort", localPort);
            }
        } catch (Exception ignored) {}
        return o;
    }

    static JSONObject relayHost(String serverId, String playerName) {
        JSONObject res = new JSONObject();
        try {
            JSONObject entry = findServerByServerId(serverId);
            if (entry == null) throw new IOException("请先在「我的服务器」中添加该服务器");
            relayStopInternal();
            final int lanPort = discoverLanPort(15000);
            if (lanPort == 0) throw new IOException("未检测到 Minecraft 局域网世界，请先在游戏中「对局域网开放」再创建房间");
            int relayPort = getRelayPort(entry);
            Socket sock = new Socket();
            sock.connect(new InetSocketAddress(entry.optString("host"), relayPort), 8000);
            JSONObject hsMsg = new JSONObject();
            hsMsg.put("t", "host");
            hsMsg.put("serverId", entry.optString("serverId"));
            hsMsg.put("phone", entry.optString("phone"));
            hsMsg.put("token", entry.optString("token"));
            hsMsg.put("name", playerName == null ? "" : playerName);
            ByteArrayOutputStream rest = new ByteArrayOutputStream();
            JSONObject hs;
            try {
                hs = doHandshake(sock, hsMsg, rest);
            } catch (Exception e) {
                try { sock.close(); } catch (Throwable ignored) {}
                throw e;
            }
            if (!"host-ok".equals(hs.optString("t")) || hs.optString("room").isEmpty()) {
                try { sock.close(); } catch (Throwable ignored) {}
                throw new IOException(hs.optString("error", "中继服务器未返回房间"));
            }
            final String room = hs.optString("room");
            synchronized (LOCK) {
                role = "host"; curServerId = serverId; curRoom = room; curLanPort = lanPort; curLocalPort = 0;
                relaySocket = sock; relayAlive = true; PEERS.clear();
            }
            final OutputStream relayOut = sock.getOutputStream();
            attachFrames(sock, rest.toByteArray(), (type, stream, payload) -> {
                if (type == 0) {
                    Socket peer = PEERS.get(stream);
                    if (peer != null && !peer.isClosed()) {
                        try { peer.getOutputStream().write(payload); peer.getOutputStream().flush(); } catch (Throwable ignored) {}
                    }
                } else if (type == 1) {
                    Socket prev = PEERS.remove(stream);
                    if (prev != null) { try { prev.close(); } catch (Throwable ignored) {} }
                    connectLanPeer(relayOut, stream, true);
                } else if (type == 2) {
                    Socket peer = PEERS.remove(stream);
                    if (peer != null) { try { peer.close(); } catch (Throwable ignored) {} }
                }
            }, () -> {
                synchronized (LOCK) { if (relaySocket == sock) { resetRelayState(); } }
                Core.emitObject("mp:relayStatus", relayStatusObj(false, null, "", 0, 0));
            });
            Core.emitObject("mp:relayStatus", relayStatusObj(true, "host", room, lanPort, 0));
            res.put("ok", true);
            res.put("room", room);
            res.put("lanPort", lanPort);
        } catch (Exception e) {
            try { res.put("ok", false); res.put("error", msg(e)); } catch (Exception ignored) {}
        }
        return res;
    }

    private static void connectLanPeer(final OutputStream relayOut, final int stream, final boolean retry) {
        try {
            final Socket peer = new Socket();
            PEERS.put(stream, peer);
            peer.connect(new InetSocketAddress("127.0.0.1", curLanPort), 3000);
            peer.setTcpNoDelay(true);
            Thread pump = new Thread(() -> {
                try {
                    InputStream in = peer.getInputStream();
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) >= 0) {
                        byte[] data = new byte[n];
                        System.arraycopy(buf, 0, data, 0, n);
                        sendFrame(relayOut, 0, stream, data);
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (PEERS.get(stream) == peer) {
                        PEERS.remove(stream);
                        sendFrame(relayOut, 2, stream, null);
                    }
                }
            }, "mp-peer");
            pump.setDaemon(true);
            pump.start();
        } catch (Throwable e) {
            PEERS.remove(stream);
            if (retry && "host".equals(role)) {
                relayExec.execute(() -> {
                    int port = discoverLanPort(15000);
                    if (port != 0 && "host".equals(role)) {
                        curLanPort = port;
                        connectLanPeer(relayOut, stream, false);
                    } else {
                        sendFrame(relayOut, 2, stream, null);
                    }
                });
            } else {
                sendFrame(relayOut, 2, stream, null);
            }
        }
    }

    static JSONObject relayJoin(String serverId, String roomCode) {
        JSONObject res = new JSONObject();
        try {
            JSONObject entry = findServerByServerId(serverId);
            if (entry == null) throw new IOException("请先在「我的服务器」中添加该服务器");
            final String room = roomCode == null ? "" : roomCode.trim().toUpperCase();
            if (room.isEmpty()) throw new IOException("请输入房间码");
            relayStopInternal();
            int relayPort = getRelayPort(entry);
            final Socket sock = new Socket();
            sock.connect(new InetSocketAddress(entry.optString("host"), relayPort), 8000);
            JSONObject hsMsg = new JSONObject();
            hsMsg.put("t", "join");
            hsMsg.put("serverId", entry.optString("serverId"));
            hsMsg.put("phone", entry.optString("phone"));
            hsMsg.put("token", entry.optString("token"));
            hsMsg.put("room", room);
            ByteArrayOutputStream rest = new ByteArrayOutputStream();
            JSONObject hs;
            try {
                hs = doHandshake(sock, hsMsg, rest);
            } catch (Exception e) {
                try { sock.close(); } catch (Throwable ignored) {}
                throw e;
            }
            if (!"join-ok".equals(hs.optString("t"))) {
                try { sock.close(); } catch (Throwable ignored) {}
                throw new IOException(hs.optString("error", "加入房间失败"));
            }
            final int stream = hs.optInt("stream", 0);
            final String finalRoom = hs.optString("room", room);
            ServerSocket ss;
            int localPort;
            try {
                try {
                    ss = new ServerSocket();
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(25565));
                    localPort = 25565;
                } catch (Exception first) {
                    ss = new ServerSocket(0);
                    localPort = ss.getLocalPort();
                }
            } catch (Exception e) {
                try { sock.close(); } catch (Throwable ignored) {}
                throw e;
            }
            synchronized (LOCK) {
                role = "guest"; curServerId = serverId; curRoom = finalRoom; curLanPort = 0; curLocalPort = localPort;
                relaySocket = sock; relayAlive = true; localServer = ss; localClient = null;
            }
            final OutputStream relayOut = sock.getOutputStream();
            final ServerSocket finalSs = ss;
            relayAcceptThread = new Thread(() -> {
                try {
                    while (relayAlive && !finalSs.isClosed()) {
                        Socket client = finalSs.accept();
                        client.setTcpNoDelay(true);
                        synchronized (LOCK) {
                            Socket prev = localClient;
                            if (prev != null && prev != client) { try { prev.close(); } catch (Throwable ignored) {} }
                            localClient = client;
                        }
                        sendFrame(relayOut, 1, stream, null);
                        Thread pump = new Thread(() -> {
                            try {
                                InputStream in = client.getInputStream();
                                byte[] buf = new byte[16384];
                                int n;
                                while ((n = in.read(buf)) >= 0) {
                                    byte[] data = new byte[n];
                                    System.arraycopy(buf, 0, data, 0, n);
                                    sendFrame(relayOut, 0, stream, data);
                                }
                            } catch (Throwable ignored) {
                            } finally {
                                synchronized (LOCK) {
                                    if (localClient == client) {
                                        localClient = null;
                                        sendFrame(relayOut, 2, stream, null);
                                    }
                                }
                            }
                        }, "mp-local-client");
                        pump.setDaemon(true);
                        pump.start();
                    }
                } catch (Throwable ignored) {}
            }, "mp-local-accept");
            relayAcceptThread.setDaemon(true);
            relayAcceptThread.start();

            attachFrames(sock, rest.toByteArray(), (type, st, payload) -> {
                if (type == 0) {
                    Socket c = localClient;
                    if (c != null && !c.isClosed()) {
                        try { c.getOutputStream().write(payload); c.getOutputStream().flush(); } catch (Throwable ignored) {}
                    }
                } else if (type == 2) {
                    Socket c;
                    synchronized (LOCK) { c = localClient; localClient = null; }
                    if (c != null) { try { c.close(); } catch (Throwable ignored) {} }
                }
            }, () -> {
                synchronized (LOCK) { if (relaySocket == sock) { resetRelayState(); } }
                Core.emitObject("mp:relayStatus", relayStatusObj(false, null, "", 0, 0));
            });
            startLanBroadcast(localPort, "Wanshuang " + finalRoom, new AtomicBoolean(false));
            Core.emitObject("mp:relayStatus", relayStatusObj(true, "guest", finalRoom, 0, localPort));
            res.put("ok", true);
            res.put("room", finalRoom);
            res.put("localPort", localPort);
        } catch (Exception e) {
            try { res.put("ok", false); res.put("error", msg(e)); } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject relayStop() {
        relayStopInternal();
        JSONObject o = relayStatusObj(false, null, "", 0, 0);
        try { o.put("ok", true); } catch (Exception ignored) {}
        return o;
    }

    private static void resetRelayState() {
        role = null; curServerId = ""; curRoom = ""; curLanPort = 0; curLocalPort = 0;
        relayAlive = false;
        for (Socket p : PEERS.values()) { try { p.close(); } catch (Throwable ignored) {} }
        PEERS.clear();
        Socket lc = localClient; localClient = null;
        if (lc != null) { try { lc.close(); } catch (Throwable ignored) {} }
        ServerSocket ss = localServer; localServer = null;
        if (ss != null) { try { ss.close(); } catch (Throwable ignored) {} }
        Socket rs = relaySocket; relaySocket = null;
        if (rs != null) { try { rs.close(); } catch (Throwable ignored) {} }
    }

    private static void relayStopInternal() {
        boolean wasRunning;
        synchronized (LOCK) {
            wasRunning = role != null;
            resetRelayState();
        }
        if (wasRunning) Core.emitObject("mp:relayStatus", relayStatusObj(false, null, "", 0, 0));
    }

    static JSONObject relayStatus() {
        synchronized (LOCK) {
            if (!relayAlive || role == null) return relayStatusObj(false, null, "", 0, 0);
            return relayStatusObj(true, role, curRoom, curLanPort, curLocalPort);
        }
    }
}
