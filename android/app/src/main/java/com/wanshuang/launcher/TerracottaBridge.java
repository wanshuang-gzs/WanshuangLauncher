package com.wanshuang.launcher;

import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.net.wifi.WifiManager;
import android.os.ParcelFileDescriptor;

import net.burningtnt.terracotta.TerracottaAndroidAPI;

import org.json.JSONObject;

import java.lang.ref.WeakReference;

/**
 * 陶瓦联机（Terracotta）安卓直连桥。
 * 直接调用开源的 net.burningtnt.terracotta.TerracottaAndroidAPI（libterracotta.so），
 * VPN 请求通过自有的 WslTerracottaVpnService 建立。
 *
 * native 层在同一进程内只能初始化一次（initialize 不可重复调用），
 * 因此断开后需要重新开始扫描/加入时，只重启 VPN 服务而不重新初始化 native。
 */
final class TerracottaBridge {

    private static final Object INIT_LOCK = new Object();
    private static final Object START_LOCK = new Object();
    private static volatile boolean initialized = false;
    private static volatile boolean initFailed = false;
    private static volatile String initError = "";
    private static volatile boolean polling = false;

    private static volatile String rawState = "waiting";
    private static volatile String room = "";
    private static volatile String url = "";
    private static volatile int exceptionType = -1;
    private static volatile boolean sessionActive = false;
    private static volatile long epoch = 0;
    private static volatile WeakReference<MainActivity> activityRef;

    private static volatile ParcelFileDescriptor vpnFd;
    private static volatile WifiManager.MulticastLock multicastLock;

    private static String lastEmitted = "";

    private TerracottaBridge() {}

    static void attachActivity(MainActivity act) {
        activityRef = act == null ? null : new WeakReference<>(act);
    }

    /** 初始化 native 层并拉起 VPN 服务。须在 VpnService.prepare 授权之后调用。 */
    static boolean ensureInit() {
        if (initialized) return true;
        synchronized (INIT_LOCK) {
            if (initialized) return true;
            try {
                Context app = Core.ctx.getApplicationContext();
                startVpnService();
                synchronized (TerracottaBridge.class) {
                    if (!initialized) {
                        TerracottaAndroidAPI.initialize(app, () ->
                                new Thread(TerracottaBridge::fulfillVpnRequest, "terracotta-vpn").start());
                        initialized = true;
                    }
                }
                initFailed = false;
                initError = "";
                startPolling();
                Core.log("[terracotta] 原生核心初始化完成");
                return true;
            } catch (Throwable t) {
                initialized = false;
                initFailed = true;
                initError = t.getMessage() == null ? String.valueOf(t) : t.getMessage();
                Core.log("[terracotta] 初始化失败: " + t);
                try {
                    Core.ctx.stopService(new Intent(Core.ctx, WslTerracottaVpnService.class));
                } catch (Throwable ignored) {}
                return false;
            }
        }
    }

    private static void startPolling() {
        if (polling) return;
        polling = true;
        Thread t = new Thread(() -> {
            while (initialized) {
                try {
                    String raw = TerracottaAndroidAPI.getState();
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
            if ("host-ok".equals(st) || "guest-ok".equals(st)) sessionActive = true;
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
            if (("waiting".equals(st) || "idle".equals(st)) && !sessionActive) st = "idle";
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
    /** 游戏内联机页（:game 进程）接管 VPN 授权时使用。 */
    interface VpnRequestListener {
        void onVpnRequest();
    }

    private static volatile VpnRequestListener vpnListener;

    static void setVpnRequestListener(VpnRequestListener listener) {
        vpnListener = listener;
    }

    private static void handleVpnRequest() {
        final MainActivity act = activityRef == null ? null : activityRef.get();
        final VpnRequestListener listener = vpnListener;
        if (act == null) {
            // 启动器界面不在了：交给游戏内联机页，没有就拒绝
            if (listener != null) listener.onVpnRequest();
            else {
                Core.log("[terracotta] 没有可用的 Activity，无法请求 VPN 授权");
                rejectPending();
            }
            return;
        }
        act.runOnUiThread(() -> {
            // 启动器在前台就弹在启动器上；游戏在前台就交给游戏进程弹，避免把用户切回启动器
            if (!act.hasWindowFocus() && listener != null) listener.onVpnRequest();
            else act.requestTerracottaVpn();
        });
    }

    static void startVpnService() {
        try {
            Intent si = new Intent(Core.ctx, WslTerracottaVpnService.class);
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
    }

    static void onVpnRevoked() {
        nativeSetWaiting();
        sessionActive = false;
        rawState = "waiting";
        lastEmitted = "";
        Core.emitObject("et:status", statusObject());
    }

    private static void rejectPending() {
        try {
            TerracottaAndroidAPI.getPendingVpnServiceRequest().reject();
        } catch (Throwable ignored) {}
    }

    private static void nativeSetWaiting() {
        try { TerracottaAndroidAPI.setWaiting(); } catch (Throwable ignored) {}
    }

    private static void fulfillVpnRequest() {
        try {
            WslTerracottaVpnService service = awaitService();
            if (service == null) {
                throw new IllegalStateException("VPN 服务未启动，请重新进入联机页");
            }
            TerracottaAndroidAPI.VpnServiceRequest request = TerracottaAndroidAPI.getPendingVpnServiceRequest();
            VpnService.Builder builder = service.newBuilder();
            builder.setSession("晚霜联机");
            builder.setMtu(1500);
            ParcelFileDescriptor fd = request.startVpnService(builder);
            closeVpnFd();
            vpnFd = fd;
            Core.log("[terracotta] VPN 通道已建立");
        } catch (Throwable t) {
            Core.log("[terracotta] VPN 通道建立失败: " + t);
            rejectPending();
        }
    }

    private static void closeVpnFd() {
        ParcelFileDescriptor old = vpnFd;
        vpnFd = null;
        if (old != null) {
            try { old.close(); } catch (Throwable ignored) {}
        }
    }

    private static WslTerracottaVpnService awaitService() {
        for (int i = 0; i < 50; i++) {
            WslTerracottaVpnService s = WslTerracottaVpnService.getInstance();
            if (s != null) return s;
            try { Thread.sleep(100); } catch (InterruptedException e) { break; }
        }
        return WslTerracottaVpnService.getInstance();
    }

    /** 房主扫描依赖 Minecraft 的局域网组播，需持有 Wifi 组播锁。 */
    private static void acquireMulticast() {
        if (multicastLock != null && multicastLock.isHeld()) return;
        try {
            WifiManager wifi = (WifiManager) Core.ctx.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return;
            WifiManager.MulticastLock lock = wifi.createMulticastLock("wanshuang-lan");
            lock.setReferenceCounted(false);
            lock.acquire();
            multicastLock = lock;
        } catch (Throwable ignored) {}
    }

    private static void releaseMulticast() {
        try {
            WifiManager.MulticastLock lock = multicastLock;
            multicastLock = null;
            if (lock != null && lock.isHeld()) lock.release();
        } catch (Throwable ignored) {}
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
                acquireMulticast();
                final String player = playerName == null || playerName.trim().isEmpty() ? null : playerName.trim();
                try {
                    TerracottaAndroidAPI.setScanning(null, player);
                } catch (Throwable t) {
                    Throwable c = t.getCause() == null ? t : t.getCause();
                    throw new RuntimeException(c.getMessage() == null ? String.valueOf(c) : c.getMessage());
                }
                sessionActive = true;
                lastEmitted = "";
            }
            long myEpoch = epoch;
            String err = waitResult(myEpoch, "host-ok", 150000, "房间创建失败");
            if (err != null) {
                synchronized (START_LOCK) {
                    if (epoch == myEpoch) {
                        sessionActive = false;
                        nativeSetWaiting();
                        rawState = "waiting";
                    }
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
                final String player = playerName == null || playerName.trim().isEmpty() ? null : playerName.trim();
                boolean accepted;
                try {
                    accepted = TerracottaAndroidAPI.setGuesting(code, player);
                } catch (Throwable t) {
                    Throwable c = t.getCause() == null ? t : t.getCause();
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
                    if (epoch == myEpoch) {
                        sessionActive = false;
                        nativeSetWaiting();
                        rawState = "waiting";
                    }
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
        nativeSetWaiting();
        closeVpnFd();
        releaseMulticast();
        try { Core.ctx.stopService(new Intent(Core.ctx, WslTerracottaVpnService.class)); } catch (Throwable ignored) {}
        rawState = "waiting";
        room = ""; url = ""; exceptionType = -1;
        lastEmitted = "";
        Core.emitObject("et:status", statusObject());
        return true;
    }

    /** 是否已完成 VPN 授权。 */
    static boolean vpnPrepared(Context ctx) {
        try {
            return VpnService.prepare(ctx) == null;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 房间码预校验。 */
    static boolean parseRoom(String roomCode) {
        try {
            return TerracottaAndroidAPI.parseRoomCode(roomCode) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    static String qr(String text) {
        // 安卓端不引入二维码依赖；返回 null，前端自动隐藏二维码图片，保留房间码文字
        return null;
    }
}
