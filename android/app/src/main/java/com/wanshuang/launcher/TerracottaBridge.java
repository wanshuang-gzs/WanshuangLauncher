package com.wanshuang.launcher;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 陶瓦联机（Terracotta）安卓直连桥。
 * 复用 Zalith APK 内置的 libterracotta.so + net.burningtnt.terracotta.TerracottaAndroidAPI，
 * 通过反射适配 R8 混淆后的回调/VPN 请求对象。
 */
final class TerracottaBridge {
    private TerracottaBridge() {}

    private static final Object INIT_LOCK = new Object();
    private static final Object START_LOCK = new Object();
    private static volatile boolean initialized = false;
    private static volatile boolean initFailed = false;
    private static volatile String initError = "";
    private static volatile boolean polling = false;

    private static volatile String state = "idle";
    private static volatile String rawState = "waiting";
    private static volatile String room = "";
    private static volatile String url = "";
    private static volatile int exceptionType = -1;
    private static volatile boolean sessionActive = false;
    private static volatile long epoch = 0;
    private static volatile WeakReference<MainActivity> activityRef;

    private static String lastEmitted = "";

    static void attachActivity(MainActivity act) {
        activityRef = act == null ? null : new WeakReference<>(act);
    }

    private static Methods api() throws Exception {
        Class<?> c = Class.forName("net.burningtnt.terracotta.TerracottaAndroidAPI");
        return new Methods(c);
    }

    private static final class Methods {
        final Class<?> c;
        final Method getState, setWaiting, setScanning, setGuesting, getPending, initialize, parseRoomCode;
        Methods(Class<?> c) throws Exception {
            this.c = c;
            getState = c.getMethod("getState");
            setWaiting = c.getMethod("setWaiting");
            setScanning = c.getMethod("setScanning", String.class, String.class, List.class);
            setGuesting = c.getMethod("setGuesting", String.class, String.class, List.class);
            getPending = c.getMethod("getPendingVpnServiceRequest");
            Method init = null;
            for (Method m : c.getMethods()) {
                if ("initialize".equals(m.getName()) && m.getParameterCount() == 3) { init = m; break; }
            }
            initialize = init;
            Method pr = null;
            try { pr = c.getMethod("parseRoomCode", String.class); } catch (Throwable ignored) {}
            parseRoomCode = pr;
        }
    }

    private static Object makeCallback(final Class<?> callbackInterface) {
        List<Class<?>> ifaces = new ArrayList<>();
        ifaces.add(callbackInterface);
        if (callbackInterface != Runnable.class) ifaces.add(Runnable.class);
        try {
            Class<?> hwa = Class.forName("hwa");
            if (hwa.isInterface() && !ifaces.contains(hwa)) ifaces.add(hwa);
        } catch (Throwable ignored) {}
        Class<?>[] arr = ifaces.toArray(new Class<?>[0]);
        return Proxy.newProxyInstance(callbackInterface.getClassLoader(), arr, new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                String name = method.getName();
                if ("toString".equals(name)) return "WslTerracottaVpnCallback";
                if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                if ("equals".equals(name)) return proxy == (args == null ? null : args[0]);
                // 原生线程通过该回调请求 VpnService 授权
                try { handleVpnRequest(); } catch (Throwable t) { Core.log("[terracotta] VPN 回调处理失败: " + t); }
                Class<?> rt = method.getReturnType();
                if (rt == boolean.class) return false;
                if (rt == int.class) return 0;
                if (rt == long.class) return 0L;
                if (rt == short.class) return (short) 0;
                if (rt == byte.class) return (byte) 0;
                if (rt == float.class) return 0f;
                if (rt == double.class) return 0d;
                if (rt == char.class) return (char) 0;
                return null;
            }
        });
    }

    static boolean ensureInit() {
        if (initialized) return true;
        if (initFailed) { /* 允许重试 */ }
        synchronized (INIT_LOCK) {
            if (initialized) return true;
            try {
                Methods m = api();
                if (m.initialize == null) throw new NoSuchMethodException("TerracottaAndroidAPI.initialize");
                Class<?> cbType = m.initialize.getParameterTypes()[2];
                Object cb = makeCallback(cbType);
                File dir = new File(Core.ctx.getFilesDir(), "terracotta");
                if (!dir.exists()) dir.mkdirs();
                File log = new File(Core.ctx.getFilesDir(), "terracotta.log");
                try { m.initialize.invoke(null, dir.getAbsolutePath(), log.getAbsolutePath(), cb); }
                catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable cause = ite.getCause() == null ? ite : ite.getCause();
                    throw new RuntimeException(cause.toString(), cause);
                }
                initialized = true;
                initFailed = false;
                initError = "";
                startPolling(m);
                Core.log("[terracotta] 原生核心初始化完成");
                return true;
            } catch (Throwable t) {
                initialized = false;
                initFailed = true;
                initError = String.valueOf(t);
                Core.log("[terracotta] 初始化失败: " + t);
                return false;
            }
        }
    }

    private static void startPolling(final Methods m) {
        if (polling) return;
        polling = true;
        Thread t = new Thread(() -> {
            while (initialized) {
                try {
                    String raw = String.valueOf(m.getState.invoke(null));
                    updateFromStateJson(raw);
                } catch (Throwable ignored) {}
                try { Thread.sleep(700); } catch (InterruptedException e) { break; }
            }
            polling = false;
        }, "terracotta-poll");
        t.setDaemon(true);
        t.start();
    }

    private static void updateFromStateJson(String raw) {
        if (raw == null || raw.isEmpty() || "null".equals(raw)) return;
        try {
            JSONObject o = new JSONObject(raw);
            String st = o.optString("state", "waiting");
            rawState = st;
            if (o.has("room") && !o.isNull("room")) room = o.optString("room", "");
            if (o.has("url") && !o.isNull("url")) url = o.optString("url", "");
            if ("exception".equals(st)) exceptionType = o.optInt("type", -1);
            if ("host-ok".equals(st) || "guest-ok".equals(st)) {
                sessionActive = true;
            }
            String mapped = st;
            if ("waiting".equals(st) || "idle".equals(st)) {
                mapped = sessionActive ? "idle" : "idle";
            }
            if ("exception".equals(st)) {
                // 保持异常状态供 et:host/et:join 读取；下轮成功后覆盖
            }
            state = mapped;
            JSONObject payload = statusObject();
            String cmp = payload.toString();
            if (!cmp.equals(lastEmitted)) {
                lastEmitted = cmp;
                Core.emitObject("et:status", payload);
            }
        } catch (Throwable ignored) {}
    }

    private static JSONObject statusObject() {
        JSONObject o = new JSONObject();
        try {
            boolean connected = "host-ok".equals(rawState) || "guest-ok".equals(rawState);
            boolean running = sessionActive && initialized && !"waiting".equals(rawState) && !"idle".equals(rawState);
            if ("exception".equals(rawState) && sessionActive) running = true;
            o.put("running", running);
            o.put("connected", connected);
            String st = rawState == null ? "idle" : rawState;
            if ("waiting".equals(st) || "idle".equals(st)) st = sessionActive ? st : "idle";
            o.put("state", st);
            if (!room.isEmpty()) o.put("room", room);
            if (!url.isEmpty()) o.put("url", url);
        } catch (Throwable ignored) {}
        return o;
    }

    static JSONObject status() {
        if (!initialized) {
            JSONObject o = new JSONObject();
            try { o.put("running", false); o.put("connected", false); o.put("state", "idle"); } catch (Throwable ignored) {}
            return o;
        }
        return statusObject();
    }

    static boolean start() {
        return ensureInit();
    }

    // ── 回调：请求 VPN 权限 ──
    private static void handleVpnRequest() {
        MainActivity act = activityRef == null ? null : activityRef.get();
        if (act == null) {
            Core.log("[terracotta] 没有可用的 Activity，无法请求 VPN 授权");
            rejectPending();
            return;
        }
        act.requestTerracottaVpn();
    }

    static void startVpnService() {
        try {
            android.content.Intent si = new android.content.Intent(Core.ctx, WslTerracottaVpnService.class);
            si.setAction("START");
            if (android.os.Build.VERSION.SDK_INT >= 26) Core.ctx.startForegroundService(si);
            else Core.ctx.startService(si);
        } catch (Throwable t) {
            Core.log("[terracotta] 启动 VPN 服务失败: " + t);
            rejectPending();
        }
    }

    static void onVpnDenied() {
        Core.log("[terracotta] 用户拒绝 VPN 授权");
        rejectPending();
        nativeSetWaiting();
        sessionActive = false;
        rawState = "exception";
        exceptionType = -1;
        state = "exception";
    }

    static void onVpnRevoked() {
        nativeSetWaiting();
        sessionActive = false;
        rawState = "waiting";
        state = "idle";
        lastEmitted = "";
        Core.emitObject("et:status", statusObject());
    }

    private static void rejectPending() {
        try {
            Methods m = api();
            Object req = m.getPending.invoke(null);
            if (req != null) {
                java.lang.reflect.Field f = req.getClass().getDeclaredField("d");
                f.setAccessible(true);
                Object v = f.get(req);
                if (v instanceof AtomicLong) ((AtomicLong) v).set(0x80000001L);
            }
        } catch (Throwable ignored) {}
    }

    private static boolean nativeSetWaiting() {
        try {
            Methods m = api();
            m.setWaiting.invoke(null);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static List<String> fetchNodes() {
        try {
            String text = Http.get("https://terracotta.glavo.site/nodes", 6000);
            JSONArray arr = new JSONArray(text);
            List<String> list = new ArrayList<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                String u = o.optString("url", "").trim();
                if (!u.isEmpty()) list.add(u);
            }
            return list.isEmpty() ? null : list;
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean waitForWaiting(int timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if ("waiting".equals(rawState)) return true;
            try { Thread.sleep(60); } catch (InterruptedException e) { return false; }
        }
        return "waiting".equals(rawState);
    }

    private static String waitResult(long myEpoch, String target, int timeoutMs, String failPrefix) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        boolean sawActive = false;
        while (System.currentTimeMillis() < deadline) {
            if (epoch != myEpoch) return "已取消";
            String st = rawState;
            if (target.equals(st)) return null;
            if ("exception".equals(st)) {
                int tp = exceptionType;
                return failPrefix + (tp >= 0 ? " (code " + tp + ")" : "");
            }
            if (!"waiting".equals(st) && !"idle".equals(st)) {
                sawActive = true;
            } else if (sawActive) {
                return failPrefix + "：连接已结束";
            }
            try { Thread.sleep(250); } catch (InterruptedException e) { return "已取消"; }
        }
        return failPrefix + "：超时";
    }

    static JSONObject host(String playerName) {
        JSONObject res = new JSONObject();
        try {
            if (!ensureInit()) throw new RuntimeException("陶瓦联机核心初始化失败: " + initError);
            synchronized (START_LOCK) {
                long myEpoch = ++epoch;
                sessionActive = false;
                room = ""; url = ""; exceptionType = -1;
                nativeSetWaiting();
                waitForWaiting(2000);
                if (epoch != myEpoch) throw new RuntimeException("已取消");
                List<String> nodes = fetchNodes();
                Methods m = api();
                try {
                    m.setScanning.invoke(null, null, playerName == null || playerName.isEmpty() ? null : playerName, nodes);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause() == null ? ite : ite.getCause();
                    throw new RuntimeException(c.getMessage() == null ? String.valueOf(c) : c.getMessage());
                }
                sessionActive = true;
                lastEmitted = "";
            }
            long myEpoch = epoch;
            String err = waitResult(myEpoch, "host-ok", 150000, "房间创建失败");
            if (err != null) {
                synchronized (START_LOCK) {
                    if (epoch == myEpoch) { sessionActive = false; nativeSetWaiting(); rawState = "waiting"; state = "idle"; }
                }
                res.put("ok", false);
                res.put("error", err);
                return res;
            }
            res.put("ok", true);
            res.put("code", room);
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", t.getMessage() == null ? String.valueOf(t) : t.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    static JSONObject join(String roomCode, String playerName) {
        JSONObject res = new JSONObject();
        try {
            if (!ensureInit()) throw new RuntimeException("陶瓦联机核心初始化失败: " + initError);
            String code = roomCode == null ? "" : roomCode.trim().toUpperCase();
            if (code.isEmpty()) throw new RuntimeException("无效的房间码");
            synchronized (START_LOCK) {
                long myEpoch = ++epoch;
                sessionActive = false;
                room = ""; url = ""; exceptionType = -1;
                nativeSetWaiting();
                waitForWaiting(2000);
                if (epoch != myEpoch) throw new RuntimeException("已取消");
                List<String> nodes = fetchNodes();
                Methods m = api();
                boolean accepted;
                try {
                    Object r = m.setGuesting.invoke(null, code, playerName == null || playerName.isEmpty() ? null : playerName, nodes);
                    accepted = Boolean.TRUE.equals(r);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    Throwable c = ite.getCause() == null ? ite : ite.getCause();
                    throw new RuntimeException(c.getMessage() == null ? String.valueOf(c) : c.getMessage());
                }
                if (!accepted) {
                    nativeSetWaiting();
                    rawState = "waiting";
                    throw new RuntimeException("房间码无效");
                }
                sessionActive = true;
                lastEmitted = "";
            }
            long myEpoch = epoch;
            String err = waitResult(myEpoch, "guest-ok", 180000, "加入失败");
            if (err != null) {
                synchronized (START_LOCK) {
                    if (epoch == myEpoch) { sessionActive = false; nativeSetWaiting(); rawState = "waiting"; state = "idle"; }
                }
                res.put("ok", false);
                res.put("error", err);
                return res;
            }
            res.put("ok", true);
            if (!url.isEmpty()) res.put("url", url);
        } catch (Throwable t) {
            try { res.put("ok", false); res.put("error", t.getMessage() == null ? String.valueOf(t) : t.getMessage()); } catch (Exception ignored) {}
        }
        return res;
    }

    static boolean stop() {
        epoch++;
        sessionActive = false;
        try { nativeSetWaiting(); } catch (Throwable ignored) {}
        try { Core.ctx.stopService(new android.content.Intent(Core.ctx, WslTerracottaVpnService.class)); } catch (Throwable ignored) {}
        rawState = "waiting";
        state = "idle";
        room = ""; url = ""; exceptionType = -1;
        lastEmitted = "";
        Core.emitObject("et:status", statusObject());
        return true;
    }

    static String qr(String text) {
        // 安卓端不引入二维码依赖；返回 null，前端自动隐藏二维码图片，保留房间码文字
        return null;
    }
}
