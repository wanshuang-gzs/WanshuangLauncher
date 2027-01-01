package com.wanshuang.launcher;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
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

        request = new LaunchRequest(
                versionId, mainClass, classpath, jvmArgs, gameArgs,
                gameDir, Core.assetsDir(),
                getIntent().getIntExtra("javaMajor", 17), memoryMb, width, height);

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

        setContentView(root);
        renderTopBar(false);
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
    }

    @Override
    protected void onPause() {
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_HOVERED, 0); } catch (Throwable ignored) {}
        if (gameView != null) gameView.releaseInputs();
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
        try {
            Intent it = new Intent(this, MainActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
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
