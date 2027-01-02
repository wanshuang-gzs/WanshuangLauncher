package com.wanshuang.launcher;

import android.app.Service;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import org.json.JSONObject;

import java.util.ArrayList;

/**
 * 陶瓦联机的跨进程入口（运行在主进程）。
 *
 * 游戏进程（:game）里没有 MainActivity，也没有初始化过的陶瓦 native 核心，
 * 所以游戏内中控的「陶瓦联机」页通过 Messenger 调这里的接口：
 * 查询状态、创建房间、加入房间、断开，以及 VPN 授权结果回传。
 */
public class TerracottaService extends Service {

    static final int MSG_REGISTER = 1;
    static final int MSG_UNREGISTER = 2;
    static final int MSG_STATUS = 3;
    static final int MSG_HOST = 4;
    static final int MSG_JOIN = 5;
    static final int MSG_STOP = 6;
    static final int MSG_VPN_RESULT = 7;
    /** 服务端主动推送：状态变化。 */
    static final int MSG_STATUS_PUSH = 100;
    /** 服务端主动推送：需要用户授权 VPN。 */
    static final int MSG_VPN_REQUEST = 101;

    static final String KEY_JSON = "json";
    static final String KEY_NAME = "name";
    static final String KEY_CODE = "code";
    static final String KEY_GRANTED = "granted";

    private static final long POLL_MS = 700L;

    private final ArrayList<Messenger> clients = new ArrayList<>();
    private HandlerThread thread;
    private Handler handler;
    private Messenger messenger;
    private String lastStatus = "";
    private boolean polling = false;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            polling = false;
            synchronized (clients) {
                if (clients.isEmpty()) return;
            }
            String status;
            try {
                status = TerracottaBridge.status().toString();
            } catch (Throwable t) {
                return;
            }
            if (!status.equals(lastStatus)) {
                lastStatus = status;
                push(MSG_STATUS_PUSH, status);
            }
            schedulePoll();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            if (Core.appContext() == null) Core.attachProcess(getApplicationContext());
        } catch (Throwable ignored) {}
        thread = new HandlerThread("terracotta-ipc");
        thread.start();
        handler = new Handler(thread.getLooper(), this::handle);
        messenger = new Messenger(handler);
        TerracottaBridge.setVpnRequestListener(() -> push(MSG_VPN_REQUEST, null));
    }

    @Override
    public IBinder onBind(Intent intent) {
        return messenger.getBinder();
    }

    @Override
    public void onDestroy() {
        TerracottaBridge.setVpnRequestListener(null);
        if (thread != null) thread.quitSafely();
        super.onDestroy();
    }

    private boolean handle(Message msg) {
        Messenger replyTo = msg.replyTo;
        switch (msg.what) {
            case MSG_REGISTER:
                if (replyTo != null) {
                    synchronized (clients) {
                        if (!clients.contains(replyTo)) clients.add(replyTo);
                    }
                }
                reply(replyTo, MSG_STATUS, TerracottaBridge.status().toString());
                schedulePoll();
                break;
            case MSG_UNREGISTER:
                synchronized (clients) {
                    clients.remove(replyTo);
                }
                break;
            case MSG_STATUS:
                reply(replyTo, MSG_STATUS, TerracottaBridge.status().toString());
                break;
            case MSG_HOST: {
                final String name = arg(msg, KEY_NAME);
                final Messenger target = replyTo;
                new Thread(() -> {
                    JSONObject r = TerracottaBridge.host(name);
                    reply(target, MSG_HOST, r.toString());
                }, "terracotta-host").start();
                break;
            }
            case MSG_JOIN: {
                final String code = arg(msg, KEY_CODE);
                final String name = arg(msg, KEY_NAME);
                final Messenger target = replyTo;
                new Thread(() -> {
                    JSONObject r = TerracottaBridge.join(code, name);
                    reply(target, MSG_JOIN, r.toString());
                }, "terracotta-join").start();
                break;
            }
            case MSG_STOP:
                TerracottaBridge.stop();
                reply(replyTo, MSG_STOP, "true");
                break;
            case MSG_VPN_RESULT:
                if (msg.getData() != null && msg.getData().getBoolean(KEY_GRANTED, false)) {
                    TerracottaBridge.startVpnService();
                } else {
                    TerracottaBridge.onVpnDenied();
                }
                break;
            default:
                break;
        }
        return true;
    }

    private static String arg(Message msg, String key) {
        Bundle data = msg.getData();
        return data == null ? "" : data.getString(key, "");
    }

    private void schedulePoll() {
        if (polling || handler == null) return;
        polling = true;
        handler.postDelayed(poller, POLL_MS);
    }

    private void reply(Messenger target, int what, String json) {
        if (target == null) return;
        try {
            Message m = Message.obtain(null, what);
            Bundle data = new Bundle();
            data.putString(KEY_JSON, json);
            m.setData(data);
            target.send(m);
        } catch (RemoteException ignored) {}
    }

    private void push(int what, String json) {
        ArrayList<Messenger> copy;
        synchronized (clients) {
            copy = new ArrayList<>(clients);
        }
        for (Messenger c : copy) {
            try {
                Message m = Message.obtain(null, what);
                if (json != null) {
                    Bundle data = new Bundle();
                    data.putString(KEY_JSON, json);
                    m.setData(data);
                }
                c.send(m);
            } catch (RemoteException e) {
                synchronized (clients) {
                    clients.remove(c);
                }
            }
        }
    }
}
