package com.movtery.zalithlauncher.bridge;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;

/**
 * 原生代码回调入口（方法签名与 libpojavexec 中 FindClass 的查找一致）。
 */
public final class ZLNativeInvoker {
    public static volatile Context appContext;
    public static volatile Activity currentActivity;

    private ZLNativeInvoker() {}

    public static Context getStaticLauncher() {
        return appContext;
    }

    public static void setStaticLauncher(Context ctx) {
        appContext = ctx == null ? null : ctx.getApplicationContext();
    }

    /** JVM 退出/崩溃时由原生回调。 */
    public static void jvmExit(int exitCode, boolean isSignal) {
        try {
            com.wanshuang.launcher.Core.log("[JVM] 进程内 JVM 退出回调: code=" + exitCode + " signal=" + isSignal);
        } catch (Throwable ignored) {}
        // System.exit 马上会杀掉进程：抓退出调用栈 + 把原生 stderr（JLI/HotSpot 报错原文）并入主日志
        try {
            com.wanshuang.launcher.GameActivity.dumpExitFrames();
        } catch (Throwable ignored) {}
        try {
            com.wanshuang.launcher.GameActivity.surfaceGameLog();
        } catch (Throwable ignored) {}
        try {
            com.wanshuang.launcher.Launch.onGameExit(exitCode, isSignal);
        } catch (Throwable ignored) {}
        try {
            com.wanshuang.launcher.GameActivity.finishCurrent();
        } catch (Throwable ignored) {}
    }

    public static void openLink(String link) {
        try {
            Context c = appContext;
            if (c == null || link == null) return;
            Intent it;
            if (link.startsWith("/") || link.startsWith("file:")) {
                String path = link.startsWith("file:") ? Uri.parse(link).getPath() : link;
                it = new Intent(Intent.ACTION_VIEW);
                Uri u = Uri.parse("file://" + path);
                it.setDataAndType(u, "*/*");
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } else {
                it = new Intent(Intent.ACTION_VIEW, Uri.parse(link));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            c.startActivity(it);
        } catch (Throwable ignored) {}
    }

    public static void putClipboardData(String data, String mimeType) {
        try {
            Context c = appContext;
            if (c == null || data == null) return;
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return;
            if ("text/html".equals(mimeType)) {
                cm.setPrimaryClip(ClipData.newHtmlText("wsl", data, data));
            } else {
                cm.setPrimaryClip(ClipData.newPlainText("wsl", data));
            }
        } catch (Throwable ignored) {}
    }

    public static void querySystemClipboard() {
        try {
            Context c = appContext;
            if (c == null) return;
            ClipboardManager cm = (ClipboardManager) c.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || cm.getPrimaryClip() == null || cm.getPrimaryClip().getItemCount() == 0) {
                ZLBridge.clipboardReceived(null, null);
                return;
            }
            CharSequence t = cm.getPrimaryClip().getItemAt(0).getText();
            if (t == null) ZLBridge.clipboardReceived(null, null);
            else ZLBridge.clipboardReceived(t.toString(), "plain");
        } catch (Throwable t) {
            try { ZLBridge.clipboardReceived(null, null); } catch (Throwable ignored) {}
        }
    }
}