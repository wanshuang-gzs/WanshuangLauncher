package com.wanshuang.launcher;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.net.Uri;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.ValueCallback;
import android.app.Activity;
import android.widget.Toast;

import org.json.JSONArray;

import java.io.File;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 唯一界面容器：用 WebView 承载从 PC 版迁移过来的前端（assets/ui），
 * 原生侧通过 WslBridge 暴露与 preload.js 完全一致的接口。
 */
public class MainActivity extends Activity {

    static final String UI_URL = "file:///android_asset/ui/index.html";
    private static final int REQ_LOGIN = 1001;
    private static final int REQ_FILE = 1002;
    private static final int REQ_PICK = 1003;
    private static final int REQ_VPN = 1004;
    private static final int REQ_IMPORT = 1005;
    private volatile boolean vpnFlowActive = false;
    private ValueCallback<Uri[]> pendingFileCallback;
    private volatile CountDownLatch pickLatch;
    private volatile Uri pickedUri;
    private volatile String pickError;
    private volatile CountDownLatch importLatch;
    private volatile List<Uri> importUris;
    private volatile String importError;

    private WebView web;
    private volatile String pendingImportPath;
    private volatile int pendingImportTries = 0;
    private volatile CountDownLatch loginLatch;
    private volatile String loginCode;
    private volatile String loginError;

    /** GameActivity 退出（结束游戏/崩溃/正常退出）时广播，收到后复位运行状态。 */
    private final android.content.BroadcastReceiver gameExitReceiver = new android.content.BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Launch.onGameExit(0, false);
        }
    };

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Core.attach(this);
        try { setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE); } catch (Throwable ignored) {}
        TerracottaBridge.attachActivity(this);
        try { Shell.importLatestGameLog(); } catch (Throwable ignored) {}
        try { WslCrash.install(); } catch (Throwable ignored) {}
        try { WslCrash.logLastCrash(); } catch (Throwable ignored) {}
        try { PluginAudit.logStartup(); } catch (Throwable ignored) {}

        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 21) {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        }
        applyImmersiveFullscreen();
        Http.probeMirrorIfNeeded();

        WebView.setWebContentsDebuggingEnabled(true);
        web = new WebView(this);
        web.setBackgroundColor(0xFF0A0A12);
        web.setFitsSystemWindows(false);
        setContentView(web);
        applyImmersiveFullscreen();
        web.postDelayed(this::injectCutoutInsets, 500);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(false);
        s.setTextZoom(100);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        if (Build.VERSION.SDK_INT >= 26) s.setSafeBrowsingEnabled(false);

        web.addJavascriptInterface(new Bridge(this), "WslBridge");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                view.postDelayed(MainActivity.this::replayLastLog, 1200);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (url.startsWith("file://")) return false;
                Core.log("打开外部链接: " + url);
                Core.openExternal(url);
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> cb,
                                             FileChooserParams params) {
                // 皮肤导入、背景图导入都走 <input type=file>，必须接管，否则点了没反应
                if (pendingFileCallback != null) pendingFileCallback.onReceiveValue(null);
                pendingFileCallback = cb;
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try {
                    startActivityForResult(i, REQ_FILE);
                } catch (Exception e) {
                    pendingFileCallback = null;
                    return false;
                }
                return true;
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage cm) {
                if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                    Core.log("[web] " + cm.message() + " @" + cm.lineNumber());
                }
                return true;
            }
        });

        Core.setWebView(web);
        web.loadUrl(UI_URL);

        // 游戏退出广播：恢复“启动游戏”按钮状态
        try {
            android.content.IntentFilter filter = new android.content.IntentFilter(Launch.ACTION_GAME_EXITED);
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(gameExitReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(gameExitReceiver, filter);
            }
        } catch (Throwable t) {
            Core.log("注册游戏退出广播失败: " + t);
        }

        if (Build.VERSION.SDK_INT >= 23 && Build.VERSION.SDK_INT <= 29) {
            if (checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
            }
        }
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    /** 外部「用 ... 打开 / 分享」进来的整合包：拷到缓存后交给前端走导入流程。 */
    private void handleIncomingIntent(android.content.Intent intent) {
        if (intent == null) return;
        String page = intent.getStringExtra("wsl_page");
        if (page != null && !page.isEmpty()) {
            final String p = page;
            if (web != null) {
                web.postDelayed(() -> {
                    try { web.evaluateJavascript("switchPage('" + p + "')", null); } catch (Throwable ignored) {}
                }, 400);
            }
            return;
        }
        Uri data = null;
        String action = intent.getAction();
        if (android.content.Intent.ACTION_VIEW.equals(action)) {
            data = intent.getData();
        } else if (android.content.Intent.ACTION_SEND.equals(action)) {
            android.os.Parcelable extra = intent.getParcelableExtra(android.content.Intent.EXTRA_STREAM);
            if (extra instanceof Uri) data = (Uri) extra;
        }
        if (data == null) return;
        final Uri uri = data;
        new Thread(() -> {
            try {
                String name = incomingName(uri);
                String lower = name.toLowerCase();
                if (!(lower.endsWith(".mrpack") || lower.endsWith(".zip"))) {
                    Core.log("[import] 收到非整合包文件，已忽略: " + name);
                    return;
                }
                java.io.File dir = new java.io.File(Core.ctx.getCacheDir(), "incoming");
                if (!dir.exists()) dir.mkdirs();
                java.io.File dst = new java.io.File(dir, name);
                try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(dst)) {
                    if (in == null) throw new Exception("无法读取该文件");
                    byte[] buf = new byte[128 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                Core.log("[import] 已接收外部整合包: " + name + " (" + dst.length() + " B)");
                deliverImportToUi(dst.getAbsolutePath());
            } catch (Throwable t) {
                Core.log("[import] 接收外部文件失败: " + t);
            }
        }, "wsl-incoming").start();
    }

    /** 取文件名：兼容 content:// 的 DISPLAY_NAME，兜底用路径末段。 */
    String displayName(Uri uri) {
        String name = null;
        try (android.database.Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Throwable ignored) {}
        if (name == null || name.trim().isEmpty()) name = uri.getLastPathSegment();
        if (name == null || name.trim().isEmpty()) name = "imported";
        if (name.contains("?")) name = name.substring(0, name.indexOf("?"));
        return name;
    }

    /** 取文件名：兼容 content:// 的 DISPLAY_NAME，兜底用路径末段。 */
    private String incomingName(Uri uri) {
        String name = displayName(uri);
        if (name == null || name.trim().isEmpty()) name = "incoming.zip";
        name = name.replace('/', '_').replace('\\', '_');
        if (name.contains("?")) name = name.substring(0, name.indexOf('?'));
        String lower = name.toLowerCase();
        if (!(lower.endsWith(".mrpack") || lower.endsWith(".zip"))) name = name + ".zip";
        return name;
    }

    /** UI 还没就绪时每 800ms 重试，最多 20 次。 */
    private void deliverImportToUi(final String path) {
        if (web == null) { pendingImportPath = path; return; }
        final String js = "(function(){ if (window.wslImportFromPath) { window.wslImportFromPath("
                + org.json.JSONObject.quote(path) + "); return 'ok'; } return 'no'; })()";
        runOnUiThread(() -> {
            if (web == null) return;
            web.evaluateJavascript(js, value -> {
                if (value != null && value.contains("no")) {
                    if (pendingImportTries++ < 20) {
                        pendingImportPath = path;
                        new android.os.Handler(android.os.Looper.getMainLooper())
                                .postDelayed(() -> deliverImportToUi(path), 800);
                    } else {
                        Core.log("[import] 前端未响应导入请求，文件已在: " + path);
                    }
                } else {
                    pendingImportTries = 0;
                    pendingImportPath = null;
                }
            });
        });
    }

    private void replayLastLog() {
        try {
            String prev = Core.readLastSessionLog(150);
            if (prev == null || prev.isEmpty()) return;
            Core.logReplay("──────── 上次运行日志（末尾 150 行）────────");
            for (String line : prev.split("\n")) Core.logReplay(line);
            Core.logReplay("──────── 上次日志结束 ────────");
        } catch (Throwable ignored) {}
    }

    /** 陶瓦联机：原生线程回调后切到 UI 线程申请 VPN 权限。 */
    void requestTerracottaVpn() {
        runOnUiThread(() -> {
            if (vpnFlowActive) return;
            vpnFlowActive = true;
            try {
                Intent i = VpnService.prepare(this);
                if (i != null) {
                    startActivityForResult(i, REQ_VPN);
                } else {
                    vpnFlowActive = false;
                    TerracottaBridge.startVpnService();
                }
            } catch (Throwable t) {
                vpnFlowActive = false;
                Core.log("[terracotta] 请求 VPN 授权失败: " + t);
                TerracottaBridge.onVpnDenied();
            }
        });
    }

    // ── 桥接回调 ──
    void resolve(String id, boolean ok, String payload) {
        final String js = "window.__wslResolve(" + org.json.JSONObject.quote(id) + "," + ok + "," + payload + ")";
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    // ── 微软登录：拉起 LoginActivity 并等待授权码 ──
    String awaitMicrosoftCode() {
        loginCode = null;
        loginError = null;
        loginLatch = new CountDownLatch(1);
        runOnUiThread(() -> startActivityForResult(new Intent(this, LoginActivity.class), REQ_LOGIN));
        try {
            if (!loginLatch.await(300, TimeUnit.SECONDS)) throw new RuntimeException("登录超时");
        } catch (InterruptedException e) {
            throw new RuntimeException("登录被中断");
        }
        if (loginError != null) throw new RuntimeException(loginError);
        if (loginCode == null) throw new RuntimeException("未获得授权码");
        return loginCode;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_LOGIN) {
            if (data != null) {
                loginCode = data.getStringExtra("code");
                loginError = data.getStringExtra("error");
            } else {
                loginError = "已取消登录";
            }
            CountDownLatch l = loginLatch;
            if (l != null) l.countDown();
        } else if (requestCode == REQ_PICK) {
            Uri uri = null;
            if (resultCode == RESULT_OK && data != null) {
                uri = data.getData();
                if (uri == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                    uri = data.getClipData().getItemAt(0).getUri();
                }
            }
            pickedUri = uri;
            pickError = null;
            CountDownLatch l = pickLatch;
            if (l != null) l.countDown();
        } else if (requestCode == REQ_IMPORT) {
            List<Uri> uris = new ArrayList<>();
            if (resultCode == RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        Uri u = clip.getItemAt(i).getUri();
                        if (u != null) uris.add(u);
                    }
                }
                Uri single = data.getData();
                if (uris.isEmpty() && single != null) uris.add(single);
            }
            importUris = uris;
            importError = null;
            CountDownLatch il = importLatch;
            if (il != null) il.countDown();
        } else if (requestCode == REQ_VPN) {
            vpnFlowActive = false;
            if (resultCode == RESULT_OK) {
                TerracottaBridge.startVpnService();
            } else {
                TerracottaBridge.onVpnDenied();
            }
        } else if (requestCode == REQ_FILE) {
            if (pendingFileCallback != null) {
                Uri uri = null;
                if (resultCode == RESULT_OK && data != null) {
                    uri = data.getData();
                    if (uri == null && data.getClipData() != null && data.getClipData().getItemCount() > 0) {
                        uri = data.getClipData().getItemAt(0).getUri();
                    }
                }
                pendingFileCallback.onReceiveValue(uri == null ? null : new Uri[]{uri});
                pendingFileCallback = null;
            }
        }
    }

    /** 全屏沉浸：隐藏状态栏/导航栏，并把内容画进刘海/挖孔区域，去掉左侧和顶部黑边。 */
    private void applyImmersiveFullscreen() {
        try {
            Window w = getWindow();
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                        ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
            if (Build.VERSION.SDK_INT >= 30) {
                w.setDecorFitsSystemWindows(false);
                android.view.WindowInsetsController c = w.getInsetsController();
                if (c != null) {
                    c.setSystemBarsBehavior(android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                    c.hide(android.view.WindowInsets.Type.statusBars() | android.view.WindowInsets.Type.navigationBars());
                }
            } else {
                View decor = w.getDecorView();
                int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
                decor.setSystemUiVisibility(flags);
            }
            w.setStatusBarColor(0x00000000);
            w.setNavigationBarColor(0x00000000);
        } catch (Throwable ignored) {}
    }

    /** 把刘海安全区注入 CSS 变量，让侧栏/顶栏背景铺进挖孔区，同时图标不被摄像头挡住。 */
    private void injectCutoutInsets() {
        if (web == null) return;
        try {
            int l = 0, t = 0, r = 0, b = 0;
            if (Build.VERSION.SDK_INT >= 28) {
                android.view.WindowInsets insets = web.getRootWindowInsets();
                if (insets != null) {
                    android.view.DisplayCutout dc = insets.getDisplayCutout();
                    if (dc != null) {
                        int vw = Math.max(web.getWidth(), 1);
                        int vh = Math.max(web.getHeight(), 1);
                        for (Rect rect : dc.getBoundingRects()) {
                            if (rect == null) continue;
                            if (rect.centerX() < vw / 2) l = Math.max(l, rect.right);
                            else r = Math.max(r, vw - rect.left);
                            if (rect.centerY() < vh / 2) t = Math.max(t, rect.bottom);
                            else b = Math.max(b, vh - rect.top);
                        }
                        l = Math.max(l, dc.getSafeInsetLeft());
                        t = Math.max(t, dc.getSafeInsetTop());
                        r = Math.max(r, dc.getSafeInsetRight());
                        b = Math.max(b, dc.getSafeInsetBottom());
                    }
                }
            }
            float d = getResources().getDisplayMetrics().density;
            if (d <= 0) d = 1f;
            String js = "(function(){var s=document.documentElement.style;"
                    + "s.setProperty('--safe-l','" + (l / d) + "px');"
                    + "s.setProperty('--safe-r','" + (r / d) + "px');"
                    + "s.setProperty('--safe-top','" + (t / d) + "px');"
                    + "s.setProperty('--safe-b','" + (b / d) + "px');"
                    + "})();";
            web.evaluateJavascript(js, null);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyImmersiveFullscreen();
        if (web != null) web.postDelayed(() -> { applyImmersiveFullscreen(); injectCutoutInsets(); }, 300);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersiveFullscreen();
            if (web != null) web.postDelayed(this::injectCutoutInsets, 200);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        Core.setWebView(web);
        try {
            String pending = Core.get("pendingApk", "");
            if (!pending.isEmpty() && Build.VERSION.SDK_INT >= 26
                    && getPackageManager().canRequestPackageInstalls()) {
                File apk = new File(pending);
                Core.put("pendingApk", "");
                if (apk.isFile()) doInstallApk(apk);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (web == null) {
                finish();
                return true;
            }
            web.evaluateJavascript("(window.__wslBack && window.__wslBack()) ? 'true' : 'false'", value -> {
                if (!"true".equals(value)) {
                    if (Launch.isRunning()) {
                        Toast.makeText(this, "游戏仍在运行中", Toast.LENGTH_SHORT).show();
                    } else {
                        finish();
                    }
                }
            });
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        try { unregisterReceiver(gameExitReceiver); } catch (Throwable ignored) {}
        TerracottaBridge.attachActivity(null);
        Launch.kill();
        if (web != null) {
            web.removeJavascriptInterface("WslBridge");
            web.destroy();
        }
        super.onDestroy();
    }

    /** 原生文件选择：导入整合包 / JRE 包都走这里，返回复制到缓存后的本地文件。 */
    File pickFile(final String mime, final String title) {
        pickedUri = null;
        pickError = null;
        pickLatch = new CountDownLatch(1);
        runOnUiThread(() -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (title != null && !title.isEmpty()) {
                // 系统文件选择器没有标题栏 API，使用 MAYBE 让用户明确选择来源；避免 createChooser 吞掉返回结果
                i.putExtra(Intent.EXTRA_TITLE, title);
            }
            try {
                startActivityForResult(i, REQ_PICK);
            } catch (Exception e) {
                pickError = "无法打开系统文件选择器: " + e.getMessage();
                CountDownLatch l = pickLatch;
                if (l != null) l.countDown();
            }
        });
        try {
            if (!pickLatch.await(180, TimeUnit.SECONDS)) return null;
        } catch (InterruptedException e) {
            return null;
        }
        Uri uri = pickedUri;
        if (uri == null) {
            if (pickError != null) Core.toast(pickError);
            return null;
        }
        // 复制大文件（整合包/JRE）放在当前 IO 线程做，避免阻塞主线程导致 ANR
        try {
            return copyToCache(uri);
        } catch (Exception e) {
            Core.toast("读取文件失败: " + e.getMessage());
            return null;
        }
    }

    /** 原生多选文件：用于导入模组/资源到指定目录，返回 content:// 列表（空表示取消）。 */
    List<Uri> pickFiles(final String mime, final String title) {
        importUris = null;
        importError = null;
        importLatch = new CountDownLatch(1);
        runOnUiThread(() -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType(mime == null || mime.isEmpty() ? "*/*" : mime);
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (title != null && !title.isEmpty()) i.putExtra(Intent.EXTRA_TITLE, title);
            try {
                startActivityForResult(i, REQ_IMPORT);
            } catch (Exception e) {
                importError = "无法打开系统文件选择器: " + e.getMessage();
                CountDownLatch l = importLatch;
                if (l != null) l.countDown();
            }
        });
        try {
            if (!importLatch.await(300, TimeUnit.SECONDS)) {
                Core.toast("选择文件超时");
                return new ArrayList<>();
            }
        } catch (InterruptedException e) {
            return new ArrayList<>();
        }
        if (importError != null) Core.toast(importError);
        List<Uri> out = importUris;
        return out == null ? new ArrayList<>() : out;
    }

    private File copyToCache(Uri uri) throws Exception {
        String name = "picked_" + System.currentTimeMillis();
        try {
            android.database.Cursor c = getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) name = n.replaceAll("[\\\\/:*?\"<>|]", "_");
                }
                c.close();
            }
        } catch (Exception ignored) {}
        File out = new File(getCacheDir(), name);
        try (java.io.InputStream in = getContentResolver().openInputStream(uri);
             java.io.FileOutputStream os = new java.io.FileOutputStream(out)) {
            if (in == null) throw new Exception("无法读取该文件");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
        return out;
    }

    /** 拉起系统安装器安装 APK（Android 8+ 需要“安装未知应用”授权，用自带 ContentProvider 传 content://）。 */
    static void installApk(File apk) {
        try {
            File target = apk;
            File cache = Core.ctx.getCacheDir();
            if (!apk.getAbsolutePath().startsWith(cache.getAbsolutePath())) {
                target = new File(cache, apk.getName());
                try (java.io.InputStream in = new java.io.FileInputStream(apk);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(target)) {
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
            }
            if (!Updater.isValidApk(target)) {
                String msg = "安装包不完整或已损坏（" + target.length() + " 字节），请重新下载";
                Core.log(msg + ": " + target.getAbsolutePath());
                Toast.makeText(Core.ctx, msg, Toast.LENGTH_LONG).show();
                return;
            }
            if (Build.VERSION.SDK_INT >= 26 && !Core.ctx.getPackageManager().canRequestPackageInstalls()) {
                Core.put("pendingApk", target.getAbsolutePath());
                Core.log("需要授予“安装未知应用”权限，已跳转系统设置");
                Intent s = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + Core.ctx.getPackageName()));
                s.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                Core.ctx.startActivity(s);
                Toast.makeText(Core.ctx, "请允许安装未知应用，返回后将自动继续安装", Toast.LENGTH_LONG).show();
                return;
            }
            doInstallApk(target);
        } catch (Exception e) {
            Core.log("安装包启动失败: " + e.getMessage());
            Toast.makeText(Core.ctx, "无法调起安装器: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    static void doInstallApk(File target) {
        try {
            Uri uri = Uri.parse("content://" + ApkProvider.AUTHORITY + "/" + Uri.encode(target.getName()));
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            Core.ctx.startActivity(i);
        } catch (Exception e) {
            Core.log("安装包启动失败: " + e.getMessage());
            Toast.makeText(Core.ctx, "无法调起安装器: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** JS 调用入口：与 preload.js 的 ipcRenderer.invoke 一一对应。 */
    public static class Bridge {
        private final MainActivity act;

        Bridge(MainActivity a) { this.act = a; }

        @JavascriptInterface
        public void invoke(final String id, final String channel, final String argsJson) {
            Threads.io().execute(() -> {
                boolean ok = true;
                String payload;
                try {
                    JSONArray args = new JSONArray(argsJson == null || argsJson.isEmpty() ? "[]" : argsJson);
                    payload = Api.dispatch(act, channel, args);
                    if (payload == null) payload = "null";
                } catch (Throwable t) {
                    ok = false;
                    String msg = t.getMessage() == null ? t.toString() : t.getMessage();
                    Core.log("[" + channel + "] " + msg);
                    payload = org.json.JSONObject.quote(msg);
                }
                act.resolve(id, ok, payload);
            });
        }
    }
}