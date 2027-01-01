package com.wanshuang.launcher;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.wanshuang.runtime.GameContainerView;
import com.wanshuang.runtime.GameLauncher;
import com.wanshuang.runtime.InputSender;
import com.wanshuang.runtime.LaunchRequest;
import com.wanshuang.runtime.NativeCompat;
import com.wanshuang.runtime.RuntimeAssets;

import org.lwjgl.glfw.CallbackBridge;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 游戏进程（android:process=":game"）。
 * HotSpot 在同一进程只能创建一次 JVM，所以游戏必须独立进程；
 * 退出时结束本进程，保证下次启动是全新的 JVM。
 *
 * UI 为普通 Android View：GameContainerView（Surface + 虚拟按键）+ 顶部按钮条。
 */
public class GameActivity extends Activity {

    /** 游戏退出广播，启动器据此恢复“启动游戏”按钮。 */
    public static final String ACTION_GAME_EXITED = "com.wanshuang.launcher.GAME_EXITED";

    private static final int GLFW_VISIBLE = 0x20004;
    private static final int GLFW_HOVERED = 0x2000B;

    private LaunchRequest request;
    private boolean jvmExited = false;
    private GameContainerView gameView;
    private LinearLayout topBar;
    private TextView editHint;

    private FrameLayout rootLayout;
    private View ccOverlay;
    private boolean ccOpen = false;
    private TextView ccStats;
    private Button ccMoveBtn, ccMoveJoy, ccMouseRel, ccMouseAbs;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private double fps = 0;
    private long fpsFrames = 0;
    private long fpsStartNanos = 0;
    private final Choreographer.FrameCallback fpsCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            fpsFrames++;
            long now = System.nanoTime();
            if (fpsStartNanos == 0) fpsStartNanos = now;
            if (now - fpsStartNanos >= 1_000_000_000L) {
                fps = fpsFrames * 1e9 / (now - fpsStartNanos);
                fpsFrames = 0;
                fpsStartNanos = now;
            }
            Choreographer.getInstance().postFrameCallback(GameActivity.this.fpsCallback);
        }
    };
    private final Runnable ccRefresh = new Runnable() {
        @Override
        public void run() {
            if (!ccOpen) return;
            refreshCcStats();
            uiHandler.postDelayed(this, 800);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Core.attachProcess(this);
        try {
            NativeCompat.disableHeapTagging();
        } catch (Throwable ignored) {}
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        String versionId = getIntent().getStringExtra("versionId");
        if (versionId == null || versionId.isEmpty()) versionId = "unknown";
        String mainClass = getIntent().getStringExtra("mainClass");
        if (mainClass == null || mainClass.isEmpty()) mainClass = "net.minecraft.client.main.Main";
        String gameDirPath = getIntent().getStringExtra("gameDirPath");
        File gameDir = gameDirPath == null || gameDirPath.isEmpty()
                ? Core.mcDir() : new File(gameDirPath);
        if (!gameDir.isDirectory()) gameDir.mkdirs();

        String[] cp = getIntent().getStringArrayExtra("classpath");
        String[] jvm = getIntent().getStringArrayExtra("jvmArgs");
        String[] game = getIntent().getStringArrayExtra("gameArgs");
        List<File> classpath = new ArrayList<>();
        if (cp != null) for (String p : cp) classpath.add(new File(p));
        List<String> jvmArgs = new ArrayList<>();
        if (jvm != null) for (String a : jvm) jvmArgs.add(a);
        List<String> gameArgs = new ArrayList<>();
        if (game != null) for (String a : game) gameArgs.add(a);

        int memoryMb = getIntent().getIntExtra("memoryMb", 1024);
        if (memoryMb < 512) memoryMb = 1024;
        int width = getIntent().getIntExtra("width", 1280);
        int height = getIntent().getIntExtra("height", 720);

        String renderer = getIntent().getStringExtra("renderer");
        if (renderer == null) renderer = "";
        request = new LaunchRequest(
                versionId, mainClass, classpath, jvmArgs, gameArgs,
                gameDir, Core.assetsDir(),
                getIntent().getIntExtra("javaMajor", 17), memoryMb, width, height, renderer);

        buildUi();
    }

    private void onSurfaceReady(android.view.Surface surface) {
        LaunchRequest req = request;
        if (req == null) return;
        if (GameLauncher.isRunning()) {
            // 切回游戏时 Surface 已重建：重新绑定，恢复画面与触控
            GameLauncher.rebindSurface(surface);
            InputSender.sendScreenSize(req.getWidth(), req.getHeight());
        } else if (!jvmExited) {
            try {
                RuntimeAssets.ensureLwjgl(GameActivity.this, req.getGameDir());
            } catch (Throwable t) {
                Core.log("[game] 复制 LWJGL 组件失败: " + t);
            }
            GameLauncher.start(GameActivity.this, req, surface,
                    text -> Core.log("[game] " + text),
                    code -> {
                        jvmExited = true;
                        quitGame("游戏已退出（" + code + "）");
                    });
        }
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        gameView = new GameContainerView(this);
        gameView.getSurfaceView().requestFocus();
        gameView.getSurfaceView().setOnLog(text -> { Core.log("[game] " + text); return kotlin.Unit.INSTANCE; });
        gameView.getSurfaceView().setOnSurfaceReady(surface -> { onSurfaceReady(surface); return kotlin.Unit.INSTANCE; });
        root.addView(gameView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 顶部按钮条
        topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(10), dp(8), dp(10), dp(8));
        root.addView(topBar, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        editHint = new TextView(this);
        editHint.setTextColor(Color.WHITE);
        editHint.setTextSize(12);
        editHint.setBackgroundColor(0x99000000);
        editHint.setPadding(dp(8), dp(4), dp(8), dp(4));
        editHint.setText("拖动圆形按键调整位置，完成后点「完成」保存");
        editHint.setVisibility(View.GONE);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.gravity = Gravity.START;
        hintLp.topMargin = dp(52);
        hintLp.leftMargin = dp(12);
        root.addView(editHint, hintLp);

        rootLayout = root;
        buildControlCenter(root);
        setContentView(root);
        renderTopBar(false);
    }

    // ── 中控中心：带 Logo 的悬浮按钮 + 左右两侧拉出面板 ──

    private void buildControlCenter(FrameLayout root) {
        ImageView btn = new ImageView(this);
        int logoId = getResources().getIdentifier("logo", "drawable", getPackageName());
        if (logoId != 0) btn.setImageResource(logoId);
        else btn.setImageResource(android.R.drawable.ic_menu_manage);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0xCC101522);
        bg.setStroke(dp(2), 0xFF6F8CFF);
        btn.setBackground(bg);
        btn.setPadding(dp(10), dp(10), dp(10), dp(10));
        btn.setContentDescription("中控中心");
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(52), dp(52));
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.topMargin = dp(6);
        lp.rightMargin = dp(12);
        btn.setOnClickListener(v -> toggleControlCenter());
        root.addView(btn, lp);
    }

    private void toggleControlCenter() {
        if (ccOpen) {
            ccOpen = false;
            if (ccOverlay != null) ccOverlay.setVisibility(View.GONE);
            uiHandler.removeCallbacks(ccRefresh);
            return;
        }
        if (ccOverlay == null) {
            ccOverlay = buildCcOverlay();
            rootLayout.addView(ccOverlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        refreshCcStats();
        ccOpen = true;
        ccOverlay.setVisibility(View.VISIBLE);
        uiHandler.postDelayed(ccRefresh, 800);
    }

    private View buildCcOverlay() {
        SharedPreferences prefs = getSharedPreferences("wsl_runtime_settings", MODE_PRIVATE);
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x77000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> toggleControlCenter());

        // 左侧面板：状态（内存 / FPS）+ 编辑按键
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setBackgroundColor(0xE6141826);
        left.setPadding(dp(14), dp(14), dp(14), dp(14));
        left.setClickable(true);
        left.setOnClickListener(v -> {});
        ccStats = new TextView(this);
        ccStats.setTextColor(Color.WHITE);
        ccStats.setTextSize(14);
        ccStats.setLineSpacing(dp(4), 1f);
        left.addView(ccStats);
        left.addView(ccButton("编辑按键位置", v -> {
            toggleControlCenter();
            gameView.setEditMode(true);
            renderTopBar(true);
        }));
        left.addView(ccButton("关闭", v -> toggleControlCenter()));

        FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(dp(240), ViewGroup.LayoutParams.MATCH_PARENT);
        leftLp.gravity = Gravity.START;
        overlay.addView(left, leftLp);

        // 右侧面板：快捷设置 + 陶瓦联机
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setBackgroundColor(0xE6141826);
        right.setPadding(dp(14), dp(14), dp(14), dp(14));
        right.setClickable(true);
        right.setOnClickListener(v -> {});
        right.addView(ccTitle("移动方式"));
        LinearLayout moveRow = ccRow();
        ccMoveBtn = ccButton("按键", v -> {
            gameView.getControls().applyMovementMode("buttons");
            updateCcSelections();
        });
        ccMoveJoy = ccButton("摇杆", v -> {
            gameView.getControls().applyMovementMode("joystick");
            updateCcSelections();
        });
        moveRow.addView(ccMoveBtn);
        moveRow.addView(ccMoveJoy);
        right.addView(moveRow);

        right.addView(ccTitle("鼠标控制方式"));
        LinearLayout mouseRow = ccRow();
        ccMouseRel = ccButton("相对滑动", v -> {
            gameView.applyMouseMode("relative");
            prefs.edit().putString("mouse_mode", "relative").apply();
            updateCcSelections();
        });
        ccMouseAbs = ccButton("直接定位", v -> {
            gameView.applyMouseMode("absolute");
            prefs.edit().putString("mouse_mode", "absolute").apply();
            updateCcSelections();
        });
        mouseRow.addView(ccMouseRel);
        mouseRow.addView(ccMouseAbs);
        right.addView(mouseRow);

        right.addView(ccTitle("联机"));
        right.addView(ccButton("陶瓦联机", v -> openLauncherPage("multiplayer")));
        right.addView(ccButton("返回启动器", v -> openLauncherPage(null)));

        FrameLayout.LayoutParams rightLp = new FrameLayout.LayoutParams(dp(260), ViewGroup.LayoutParams.MATCH_PARENT);
        rightLp.gravity = Gravity.END;
        overlay.addView(right, rightLp);
        updateCcSelections();
        return overlay;
    }

    private LinearLayout ccRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        return row;
    }

    private TextView ccTitle(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(0xFF9FB3FF);
        t.setTextSize(13);
        t.setPadding(0, dp(14), 0, dp(4));
        return t;
    }

    private Button ccButton(String text, View.OnClickListener onClick) {
        Button b = barButton(text, onClick);
        b.setTextSize(13);
        return b;
    }

    private void updateCcSelections() {
        if (ccMoveBtn == null) return;
        boolean joy = gameView.getControls().isJoystickMode();
        ccMoveBtn.setBackgroundColor(joy ? 0xFF232838 : 0xFF4C8BF5);
        ccMoveJoy.setBackgroundColor(joy ? 0xFF4C8BF5 : 0xFF232838);
        boolean abs = "absolute".equals(gameView.getMouseMode());
        ccMouseRel.setBackgroundColor(abs ? 0xFF232838 : 0xFF4C8BF5);
        ccMouseAbs.setBackgroundColor(abs ? 0xFF4C8BF5 : 0xFF232838);
    }

    private void refreshCcStats() {
        if (ccStats == null) return;
        String mem = "未知";
        String sys = "";
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                sys = "系统可用 " + (mi.availMem / 1048576L) + " / " + (mi.totalMem / 1048576L) + " MB";
                android.os.Debug.MemoryInfo[] pmi = am.getProcessMemoryInfo(new int[]{android.os.Process.myPid()});
                if (pmi != null && pmi.length > 0) mem = (pmi[0].getTotalPss() / 1024L) + " MB";
            }
        } catch (Throwable ignored) {}
        ccStats.setText("游戏内存 " + mem + "\n"
                + "分配上限 " + (request != null ? request.getMemoryMb() : 0) + " MB\n"
                + sys + "\n"
                + "FPS " + String.format("%.1f", fps));
    }

    private void renderTopBar(boolean editing) {
        topBar.removeAllViews();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(0, 0, dp(8), 0);
        if (!editing) {
            topBar.addView(barButton("结束游戏", v -> quitGame("已结束游戏")), lp);
            topBar.addView(barButton("返回启动器", v -> openLauncher()), lp);
            topBar.addView(barButton("按键", v -> {
                gameView.setEditMode(true);
                renderTopBar(true);
            }), lp);
        } else {
            topBar.addView(barButton("重置", v -> gameView.getControls().resetPositions()), lp);
            Button done = barButton("完成", v -> {
                gameView.getControls().savePositions();
                gameView.setEditMode(false);
                renderTopBar(false);
            });
            done.setBackgroundColor(0xFF4C8BF5);
            done.setTextColor(Color.WHITE);
            topBar.addView(done, lp);
        }
        editHint.setVisibility(editing ? View.VISIBLE : View.GONE);
    }

    private Button barButton(String text, View.OnClickListener onClick) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(12);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setPadding(dp(10), dp(4), dp(10), dp(4));
        b.setOnClickListener(onClick);
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    @Override
    public void onBackPressed() {
        quitGame("已结束游戏");
    }

    @Override
    protected void onStart() {
        super.onStart();
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_VISIBLE, 1); } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从启动器切回游戏时恢复窗口焦点，否则触控/鼠标事件会被游戏忽略
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_HOVERED, 1); } catch (Throwable ignored) {}
        fpsStartNanos = 0;
        fpsFrames = 0;
        try { Choreographer.getInstance().postFrameCallback(fpsCallback); } catch (Throwable ignored) {}
    }

    @Override
    protected void onPause() {
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_HOVERED, 0); } catch (Throwable ignored) {}
        if (gameView != null) gameView.releaseInputs();
        try { Choreographer.getInstance().removeFrameCallback(fpsCallback); } catch (Throwable ignored) {}
        super.onPause();
    }

    @Override
    protected void onStop() {
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_VISIBLE, 0); } catch (Throwable ignored) {}
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        try { sendBroadcast(new Intent(ACTION_GAME_EXITED)); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /** 不结束游戏，只把启动器任务切回前台，便于房主创建房间。 */
    private void openLauncher() {
        openLauncherPage(null);
    }

    private void openLauncherPage(String page) {
        try {
            Intent it = new Intent(this, MainActivity.class);
            // MainActivity 与 GameActivity 同在该任务栈中：用 reorder 把它提到前台，保留游戏不被销毁
            it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            if (page != null) it.putExtra("wsl_page", page);
            startActivity(it);
        } catch (Throwable ignored) {}
    }

    /** 结束游戏并销毁本进程，保证下次能重新创建 JVM。 */
    private void quitGame(String message) {
        runOnUiThread(() -> {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
            try { sendBroadcast(new Intent(ACTION_GAME_EXITED)); } catch (Throwable ignored) {}
            Launch.onGameExit(0, false);
            finishAndRemoveTask();
            new Handler(Looper.getMainLooper()).postDelayed(
                    () -> android.os.Process.killProcess(android.os.Process.myPid()), 300);
        });
    }
}
