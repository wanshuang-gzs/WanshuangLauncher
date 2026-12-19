package com.wanshuang.launcher;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

/** 微软账号登录页：用 WebView 走 OAuth2 授权码流程，拦截 desktop.srf 回调。 */
public class LoginActivity extends Activity {

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.parseColor("#0A0A12"));

        TextView tip = new TextView(this);
        tip.setText("使用微软账号登录（登录成功后会回到启动器）");
        tip.setTextColor(Color.parseColor("#A0A0B0"));
        tip.setTextSize(12);
        tip.setPadding(28, 28, 28, 12);
        root.addView(tip);

        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setIndeterminate(true);
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 6));

        WebView web = new WebView(this);
        root.addView(web, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setUserAgentString("Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36");
        CookieManager.getInstance().setAcceptCookie(true);

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                if (handle(url)) return true;
                return false;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return handle(request.getUrl().toString());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                bar.setVisibility(android.view.View.GONE);
            }
        });

        web.loadUrl(Auth.authorizeUrl());
    }

    private boolean handle(String url) {
        if (url == null) return false;
        if (url.startsWith("https://login.live.com/oauth20_desktop.srf")
                || url.startsWith("https://login.live.com/oauth20_desktop.srf?")
                || url.contains("oauth20_desktop.srf")) {
            Intent data = new Intent();
            Uri u = Uri.parse(url);
            String code = u.getQueryParameter("code");
            String err = u.getQueryParameter("error_description");
            String error = u.getQueryParameter("error");
            if (code != null) data.putExtra("code", code);
            else data.putExtra("error", err != null ? err : ("登录失败: " + error));
            setResult(RESULT_OK, data);
            finish();
            return true;
        }
        return false;
    }
}