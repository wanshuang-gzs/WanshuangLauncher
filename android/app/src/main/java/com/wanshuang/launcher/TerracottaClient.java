package com.wanshuang.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;

import org.json.JSONObject;

/**
 * 游戏进程（:game）一侧的陶瓦联机客户端：绑定主进程的 {@link TerracottaService}，
 * 把状态、结果和 VPN 授权请求回调到主线程。
 */
final class TerracottaClient {

    interface Listener {
        /** 服务已连接（或断开）。 */
        void onServiceState(boolean connected);

        /** 联机状态变化（running / connected / state / room / url）。 */
        void onStatus(JSONObject status);

        /** 需要用户授权 VPN。 */
        void onVpnRequest();

        /** 创建 / 加入 / 断开 的结果。 */
        void onResult(int action, JSONObject result);
    }

    private final Context context;
    private final Listener listener;
    private final Messenger reply;
    private Messenger service;
    private boolean bound;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = new Messenger(binder);
            send(TerracottaService.MSG_REGISTER, null);
            listener.onServiceState(true);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            listener.onServiceState(false);
        }
    };

    TerracottaClient(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        this.reply = new Messenger(new Handler(Looper.getMainLooper(), this::handle));
    }

    void bind() {
        if (bound) return;
        try {
            bound = context.bindService(new Intent(context, TerracottaService.class), connection,
                    Context.BIND_AUTO_CREATE);
        } catch (Throwable t) {
            bound = false;
        }
        if (!bound) listener.onServiceState(false);
    }

    void unbind() {
        if (!bound) return;
        try {
            send(TerracottaService.MSG_UNREGISTER, null);
            context.unbindService(connection);
        } catch (Throwable ignored) {}
        bound = false;
        service = null;
    }

    boolean isConnected() {
        return service != null;
    }

    void requestStatus() {
        send(TerracottaService.MSG_STATUS, null);
    }

    void host(String playerName) {
        Bundle data = new Bundle();
        data.putString(TerracottaService.KEY_NAME, playerName == null ? "" : playerName);
        send(TerracottaService.MSG_HOST, data);
    }

    void join(String roomCode, String playerName) {
        Bundle data = new Bundle();
        data.putString(TerracottaService.KEY_CODE, roomCode == null ? "" : roomCode);
        data.putString(TerracottaService.KEY_NAME, playerName == null ? "" : playerName);
        send(TerracottaService.MSG_JOIN, data);
    }

    void stop() {
        send(TerracottaService.MSG_STOP, null);
    }

    void vpnResult(boolean granted) {
        Bundle data = new Bundle();
        data.putBoolean(TerracottaService.KEY_GRANTED, granted);
        send(TerracottaService.MSG_VPN_RESULT, data);
    }

    private void send(int what, Bundle data) {
        Messenger s = service;
        if (s == null) return;
        try {
            Message m = Message.obtain(null, what);
            m.replyTo = reply;
            if (data != null) m.setData(data);
            s.send(m);
        } catch (RemoteException ignored) {}
    }

    private boolean handle(Message msg) {
        String json = msg.getData() == null ? null : msg.getData().getString(TerracottaService.KEY_JSON);
        switch (msg.what) {
            case TerracottaService.MSG_STATUS:
            case TerracottaService.MSG_STATUS_PUSH:
                listener.onStatus(parse(json));
                break;
            case TerracottaService.MSG_VPN_REQUEST:
                listener.onVpnRequest();
                break;
            case TerracottaService.MSG_HOST:
            case TerracottaService.MSG_JOIN:
            case TerracottaService.MSG_STOP:
                listener.onResult(msg.what, parse(json));
                break;
            default:
                break;
        }
        return true;
    }

    private static JSONObject parse(String json) {
        if (json == null || json.isEmpty()) return new JSONObject();
        try {
            return new JSONObject(json);
        } catch (Throwable t) {
            return new JSONObject();
        }
    }
}
