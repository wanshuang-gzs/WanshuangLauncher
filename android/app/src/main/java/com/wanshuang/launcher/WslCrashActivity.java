package com.wanshuang.launcher;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Process;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** 万双自有的崩溃报告界面：避免崩溃时仍套出底包 Zalith 的弹窗。 */
public class WslCrashActivity extends Activity {
    private String logText = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Core.attachProcess(getApplicationContext());
        boolean gameCrash = "EXIT_JVM".equals(getIntent().getStringExtra("BUNDLE_EXIT_TYPE"));
        logText = readLog();

        int padding = dp(24);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(padding, padding, padding, padding);
        root.setBackgroundColor(0xFFF4F7FE);

        TextView title = new TextView(this);
        title.setText(gameCrash ? "游戏运行失败" : "Wanshuang Launcher 遇到问题");
        title.setTextColor(0xFF17263D);
        title.setTextSize(24);
        title.setTypeface(title.getTypeface(), Typeface.BOLD);

        TextView subtitle = new TextView(this);
        subtitle.setText(gameCrash
                ? "游戏进程退出了。请优先分享最新游戏日志，不要只截图当前画面；日志末尾的堆栈是定位模组或运行时问题的关键。"
                : "应用程序意外崩溃了，以下错误信息将帮助定位问题。请优先分享日志，不要只截图当前画面。");
        subtitle.setTextColor(0xFF526178);
        subtitle.setTextSize(13);
        subtitle.setLineSpacing(dp(4), 1f);
        subtitle.setPadding(0, dp(10), 0, dp(16));

        TextView logView = new TextView(this);
        logView.setText(logText);
        logView.setTextColor(0xFF26364D);
        logView.setTextSize(11);
        logView.setPadding(dp(14), dp(14), dp(14), dp(14));
        logView.setTypeface(Typeface.MONOSPACE);

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.addView(logView);
        GradientDrawable card = new GradientDrawable();
        card.setColor(Color.WHITE);
        card.setCornerRadius(dp(18));
        scroll.setBackground(card);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setGravity(Gravity.END);
        actions.setPadding(0, dp(18), 0, 0);

        Button analyze = primaryButton("智能助手分析");
        Button share = secondaryButton("分享日志");
        Button restart = primaryButton("重启应用");
        Button exit = secondaryButton("退出应用");
        analyze.setOnClickListener(v -> analyzeWithAssistant(analyze));
        share.setOnClickListener(v -> shareLog());
        restart.setOnClickListener(v -> restartApp());
        exit.setOnClickListener(v -> exitApp());

        actions.addView(analyze, layout(0, dp(10), true));
        actions.addView(exit, layout(0, dp(10), true));
        actions.addView(share, layout(0, dp(10), true));
        actions.addView(restart, layout(0, dp(10), true));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.addView(title, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        content.addView(subtitle, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        content.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        content.addView(actions, LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);

        root.addView(content, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
    }

    private Button primaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF2F6FED);
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        b.setElevation(dp(1));
        return b;
    }

    private Button secondaryButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextColor(0xFF2F6FED);
        b.setAllCaps(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFFFFFFFF);
        bg.setStroke(dp(1), 0xFFD6E2F8);
        bg.setCornerRadius(dp(12));
        b.setBackground(bg);
        return b;
    }

    private LinearLayout.LayoutParams layout(int weight, int margin, boolean horizontal) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(42), weight);
        if (horizontal) p.setMarginStart(margin);
        return p;
    }

    /** 调用智能助手分析当前崩溃日志（未配置 API Key 时给出明确提示）。 */
    private void analyzeWithAssistant(Button btn) {
        btn.setEnabled(false);
        btn.setText("分析中...");
        TextView tv = new TextView(this);
        tv.setText("正在请求智能助手分析日志，请稍候...");
        tv.setTextSize(13);
        tv.setLineSpacing(dp(4), 1f);
        tv.setPadding(dp(18), dp(14), dp(18), dp(14));
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);
        android.app.AlertDialog dialog = new android.app.AlertDialog.Builder(this)
                .setTitle("智能助手分析")
                .setView(sv)
                .setPositiveButton("关闭", null)
                .create();
        dialog.show();
        new Thread(() -> {
            org.json.JSONObject r = Assistant.analyzeCrash(logText);
            runOnUiThread(() -> {
                btn.setEnabled(true);
                btn.setText("智能助手分析");
                if (r.optBoolean("ok")) {
                    tv.setText(r.optString("text", ""));
                } else {
                    String err = r.optString("error", "未知错误");
                    tv.setText("分析失败：" + err + "\n\n请确认已在启动器左侧「智能助手」页面启用并填写可用的 API Key。");
                }
            });
        }, "wsl-assistant-crash").start();
    }

    private void shareLog() {
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_SUBJECT, "Wanshuang Launcher 崩溃日志");
        intent.putExtra(Intent.EXTRA_TEXT, logText);
        startActivity(Intent.createChooser(intent, "分享日志"));
    }

    private void restartApp() {
        Intent intent = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (intent != null) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
        }
        finish();
    }

    private void exitApp() {
        finish();
        Process.killProcess(Process.myPid());
        System.exit(0);
    }

    private String readLog() {
        try {
            String logPath = getIntent().getStringExtra("logPath");
            if (logPath != null && new File(logPath).isFile()) return readFile(new File(logPath));

            File best = bestLog();
            if (best != null) return readFile(best);
            return "未找到崩溃日志文件。";
        } catch (Throwable t) {
            return "读取崩溃日志失败：" + t;
        }
    }

    /**
     * 底包游戏日志按版本隔离：versions/<版本>/ZalithLauncher/latest_game.log。
     * 崩溃页不能只查 .minecraft/logs，否则会退回启动器日志，看不到游戏堆栈。
     */
    private File bestLog() {
        List<File> roots = new ArrayList<>();
        roots.add(Core.mcDir());
        roots.add(new File(Core.mcDir(), "logs"));
        roots.add(Core.versionsDir());
        roots.add(Shell.externalRoot());
        roots.add(new File(Shell.externalRoot(), "logs"));

        File[] best = new File[1];
        int[] bestPref = new int[]{Integer.MAX_VALUE};
        long[] bestTime = new long[]{0};
        for (File root : roots) {
            if (root != null && root.isDirectory()) collect(root, 0, 3, best, bestPref, bestTime);
        }
        return best[0];
    }

    private void collect(File dir, int depth, int maxDepth, File[] best, int[] bestPref, long[] bestTime) {
        if (depth > maxDepth) return;
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory()) {
                collect(f, depth + 1, maxDepth, best, bestPref, bestTime);
                continue;
            }
            int pref = logPreference(f.getName());
            if (pref < 0 || f.length() <= 0) continue;
            long time = f.lastModified();
            if (pref < bestPref[0] || (pref == bestPref[0] && time > bestTime[0])) {
                best[0] = f;
                bestPref[0] = pref;
                bestTime[0] = time;
            }
        }
    }

    private int logPreference(String name) {
        if ("latest_game.log".equals(name)) return 0;
        if ("latest_jvm.log".equals(name)) return 1;
        if ("latest.log".equals(name)) return 2;
        if ("hs_err_wsl.log".equals(name)) return 3;
        if ("wsl-launcher.log".equals(name)) return 4;
        if ("wsl-last-session.log".equals(name)) return 5;
        if ("wsl-crash.log".equals(name)) return 6;
        if ("launcher_crash.log".equals(name)) return 7;
        return -1;
    }

    private String readFile(File file) throws Throwable {
        try (InputStream in = new FileInputStream(file); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
            return out.toString("UTF-8");
        }
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
