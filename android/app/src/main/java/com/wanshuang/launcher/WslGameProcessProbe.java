package com.wanshuang.launcher;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

/**
 * 在 :game 进程里也挂上我们的崩溃记录。
 *
 * MainActivity 只运行在主进程，所以它装的 UncaughtExceptionHandler 覆盖不到 :game。
 * 而「一启动游戏就崩」很可能就崩在 :game 进程里。
 *
 * 注意时机：ContentProvider.onCreate 早于 Application.onCreate，
 * 而 Zalith 的 ZLApplication.onCreate 会无条件覆盖默认处理器，
 * 所以这里把安装动作 post 到主线程消息队列，等 Application.onCreate 跑完再装。
 */
public final class WslGameProcessProbe extends ContentProvider {

    @Override
    public boolean onCreate() {
        try {
            Context c = getContext();
            if (c != null) Core.attachProcess(c.getApplicationContext());
        } catch (Throwable ignored) {}
        try {
            new Handler(Looper.getMainLooper()).post(new Runnable() {
                public void run() {
                    try { WslCrash.install(); } catch (Throwable ignored) {}
                }
            });
        } catch (Throwable ignored) {}
        try {
            Core.log("进程已启动: " + WslCrash.currentProcessName());
        } catch (Throwable ignored) {}
        return true;
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
