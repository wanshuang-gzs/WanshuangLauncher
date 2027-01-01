package com.wanshuang.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.IBinder;

/**
 * 陶瓦联机使用的 VPN 服务（主进程）。
 * 以常驻通知的前台服务运行，避免进入游戏后主进程被系统回收导致联机通道中断。
 * TUN 由 TerracottaAndroidAPI 在收到 pending 请求后通过 newBuilder() 建立。
 */
public class WslTerracottaVpnService extends VpnService {

    private static final String CHANNEL_ID = "wanshuang_lan";
    private static final int NOTIFICATION_ID = 1001;

    private static volatile WslTerracottaVpnService instance;

    public static WslTerracottaVpnService getInstance() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        startAsForeground();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return super.onBind(intent);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onRevoke() {
        if (instance == this) instance = null;
        try { TerracottaBridge.onVpnRevoked(); } catch (Throwable ignored) {}
        super.onRevoke();
    }

    /** 必须在服务实例上创建 Builder。 */
    public Builder newBuilder() {
        return new Builder();
    }

    private void startAsForeground() {
        try {
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26 && manager != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "联机通道",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                manager.createNotificationChannel(ch);
            }
            Intent openLauncher = new Intent(this, MainActivity.class);
            openLauncher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent pi = PendingIntent.getActivity(this, 0, openLauncher,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(this, CHANNEL_ID)
                    : new Notification.Builder(this);
            b.setSmallIcon(android.R.drawable.stat_notify_chat)
                    .setContentTitle("晚霜联机运行中")
                    .setContentText("正在维持联机通道，请勿结束后台启动器")
                    .setOngoing(true)
                    .setContentIntent(pi);
            if (Build.VERSION.SDK_INT >= 21) b.setCategory(Notification.CATEGORY_SERVICE);
            Notification notification = b.build();

            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable t) {
            try { Core.log("[terracotta] 前台通知启动失败: " + t); } catch (Throwable ignored) {}
        }
    }
}
