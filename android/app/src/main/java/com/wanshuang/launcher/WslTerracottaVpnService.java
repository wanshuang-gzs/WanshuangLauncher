package com.wanshuang.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 主进程内的 Terracotta VPN 服务。
 * Zalith 自带的 VpnService 运行在 :game 进程；启动器主进程要操作 Terracotta 核心，
 * 因此把建立 TUN 的逻辑移植到主进程（协议字段读取与 Zalith 源码/字节码一致）。
 */
public class WslTerracottaVpnService extends VpnService {
    private static final String CHANNEL_ID = "wsl_terracotta_vpn";
    private static final int NOTIFY_ID = 9917;
    private static final long FD_REJECT = 0x80000001L;

    private static volatile boolean running = false;
    private ParcelFileDescriptor vpnInterface;

    static boolean isRunning() { return running; }

    @Override
    public IBinder onBind(Intent intent) { return super.onBind(intent); }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        running = true;
        try { ensureChannel(); } catch (Throwable ignored) {}
        try {
            Notification n = buildNotification();
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Throwable t) {
            Core.log("[terracotta] 前台通知启动失败: " + t);
        }

        String action = intent == null ? null : intent.getAction();
        if ("STOP".equals(action)) {
            cleanup();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        try {
            Object req = getPendingRequest();
            if (req == null) {
                stopSelf();
                return START_NOT_STICKY;
            }
            Class<?> c = req.getClass();
            Field fa = field(c, "a");
            Field fb = field(c, "b");
            Field fc = field(c, "c");
            Field fd = field(c, "d");
            InetAddress addr = (InetAddress) fa.get(req);
            short prefix = ((Number) fb.get(req)).shortValue();
            String routes = (String) fc.get(req);
            AtomicLong state = (AtomicLong) fd.get(req);

            Builder b = new Builder().setSession("Terracotta Connection");
            try { b.addDisallowedApplication(getPackageName()); } catch (Throwable ignored) {}
            b.addAddress(addr, prefix);
            b.addDnsServer("223.5.5.5");
            b.addDnsServer("114.114.114.114");
            if (routes != null && !routes.isEmpty()) {
                for (String r : routes.split(",")) {
                    String[] parts = r.split("/", 3);
                    if (parts.length == 2) {
                        try {
                            b.addRoute(parts[0], Integer.parseInt(parts[1]));
                        } catch (Throwable ignored) {}
                    }
                }
            }
            ParcelFileDescriptor pfd = b.establish();
            if (pfd == null) throw new IllegalStateException("Cannot establish a VPN connection.");
            state.set(pfd.getFd());
            vpnInterface = pfd;
            Core.log("[terracotta] VPN 隧道已建立 fd=" + pfd.getFd());
            return START_STICKY;
        } catch (Throwable t) {
            Core.log("[terracotta] 建立 VPN 失败: " + t);
            try {
                Object req = getPendingRequest();
                if (req != null) {
                    Field fd = field(req.getClass(), "d");
                    AtomicLong state = (AtomicLong) fd.get(req);
                    if (state != null) state.set(FD_REJECT);
                }
            } catch (Throwable ignored) {}
            cleanup();
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
    }

    private static Field field(Class<?> c, String name) throws Exception {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object getPendingRequest() {
        try {
            Class<?> api = Class.forName("net.burningtnt.terracotta.TerracottaAndroidAPI");
            Method m = api.getMethod("getPendingVpnServiceRequest");
            return m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    @Override
    public void onRevoke() {
        Core.log("[terracotta] VPN 被系统或其它 VPN 断开");
        TerracottaBridge.onVpnRevoked();
        cleanup();
        stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        cleanup();
        super.onDestroy();
    }

    private void cleanup() {
        running = false;
        try {
            if (vpnInterface != null) vpnInterface.close();
        } catch (Throwable ignored) {}
        vpnInterface = null;
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "陶瓦联机 VPN", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentTitle("Wanshuang Launcher · 陶瓦联机")
                .setContentText("联机隧道运行中")
                .setOngoing(true)
                .setShowWhen(false);
        return b.build();
    }
}
