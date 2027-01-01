package com.wanshuang.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.wanshuang.launcher.ui.CloseIconView;
import com.wanshuang.launcher.ui.LogoMarkView;
import com.wanshuang.launcher.ui.MeterView;
import com.wanshuang.launcher.ui.OverlayUi;
import com.wanshuang.launcher.ui.SegmentedView;
import com.wanshuang.runtime.GameContainerView;
import com.wanshuang.runtime.GameLauncher;
import com.wanshuang.runtime.InputSender;
import com.wanshuang.runtime.LaunchRequest;
import com.wanshuang.runtime.NativeCompat;
import com.wanshuang.runtime.OverlayTheme;
import com.wanshuang.runtime.RuntimeAssets;

import org.lwjgl.glfw.CallbackBridge;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 游戏进程（android:process=":game"）。
 * HotSpot 在同一进程只能创建一次 JVM，所以游戏必须独立进程；
 * 退出时结束本进程，保证下次启动是全新的 JVM。
 *
 * 界面：GameContainerView（Surface + 虚拟按键）+ 右上角 Logo 入口 + 中控中心卡片 + 按键编辑栏。
 * 平时只有虚拟按键和 Logo 入口可见，其余都收进中控中心，尽量不挡游戏画面。
 */
public class GameActivity extends Activity {

    /** 游戏退出广播，启动器据此恢复“启动游戏”按钮。 */
    public static final String ACTION_GAME_EXITED = "com.wanshuang.launcher.GAME_EXITED";

    private static final int GLFW_VISIBLE = 0x20004;
    private static final int GLFW_HOVERED = 0x2000B;

    /** 「结束游戏」需要连续点两次才生效的间隔。 */
    private static final long QUIT_CONFIRM_MS = 3000L;

    private LaunchRequest request;
    private boolean jvmExited = false;
    private GameContainerView gameView;

    private FrameLayout rootLayout;
    private LogoMarkView handle;
    private View sheetOverlay;
    private View sheetCard;
    private LinearLayout editBar;
    private boolean ccOpen = false;

    private TextView fpsValue;
    private TextView gameMemValue;
    private TextView sysMemValue;
    private TextView limitValue;
    private MeterView meter;
    private TextView quitBtn;
    private long quitArmedAt = 0;

    private int safeLeft = 0;
    private int safeTop = 0;
    private int safeRight = 0;
    private int safeBottom = 0;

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
            refreshStats();
            uiHandler.postDelayed(this, 800);
        }
    };
    private final Runnable quitDisarm = new Runnable() {
        @Override
        public void run() {
            quitArmedAt = 0;
            if (quitBtn != null) quitBtn.setText("结束游戏");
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

        // 右上角 Logo：打开 / 收起中控中心
        handle = new LogoMarkView(this);
        handle.setContentDescription("中控中心");
        handle.setOnClickListener(v -> toggleControlCenter());
        handle.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90).start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
            }
            return false;
        });
        root.addView(handle, handleLp());

        rootLayout = root;
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            applyWindowInsets(insets);
            return insets;
        });
        root.requestApplyInsets();
    }

    // ── 安全区（挖孔 / 系统栏） ──

    private void applyWindowInsets(WindowInsets insets) {
        int l = 0, t = 0, r = 0, b = 0;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            DisplayCutout cutout = insets.getDisplayCutout();
            if (cutout != null) {
                l = cutout.getSafeInsetLeft();
                t = cutout.getSafeInsetTop();
                r = cutout.getSafeInsetRight();
                b = cutout.getSafeInsetBottom();
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars());
            l = Math.max(l, bars.left);
            t = Math.max(t, bars.top);
            r = Math.max(r, bars.right);
            b = Math.max(b, bars.bottom);
        } else {
            l = Math.max(l, insets.getSystemWindowInsetLeft());
            t = Math.max(t, insets.getSystemWindowInsetTop());
            r = Math.max(r, insets.getSystemWindowInsetRight());
            b = Math.max(b, insets.getSystemWindowInsetBottom());
        }
        safeLeft = l;
        safeTop = t;
        safeRight = r;
        safeBottom = b;
        if (gameView != null) gameView.setSafeInsets(l, t, r, b);
        if (handle != null) handle.setLayoutParams(handleLp());
        if (editBar != null) editBar.setLayoutParams(editBarLp());
    }

    private FrameLayout.LayoutParams handleLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(44), dp(44));
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.topMargin = safeTop + dp(10);
        lp.rightMargin = safeRight + dp(10);
        return lp;
    }

    private FrameLayout.LayoutParams editBarLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.topMargin = safeTop + dp(12);
        return lp;
    }

    // ── 中控中心 ──

    private void toggleControlCenter() {
        if (ccOpen) closeControlCenter();
        else openControlCenter();
    }

    private void openControlCenter() {
        if (ccOpen) return;
        if (sheetOverlay == null) {
            sheetOverlay = buildSheet();
            rootLayout.addView(sheetOverlay, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            handle.bringToFront();
        }
        sheetOverlay.setVisibility(View.VISIBLE);
        ccOpen = true;
        handle.setActive(true);
        refreshStats();
        uiHandler.removeCallbacks(ccRefresh);
        uiHandler.postDelayed(ccRefresh, 800);

        sheetOverlay.setAlpha(0f);
        sheetOverlay.animate().alpha(1f).setDuration(160).start();
        sheetCard.setAlpha(0f);
        sheetCard.setScaleX(0.96f);
        sheetCard.setScaleY(0.96f);
        sheetCard.setTranslationY(dp(10));
        sheetCard.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                .setDuration(220).setInterpolator(new DecelerateInterpolator()).start();
    }

    private void closeControlCenter() {
        if (!ccOpen) return;
        ccOpen = false;
        handle.setActive(false);
        uiHandler.removeCallbacks(ccRefresh);
        sheetOverlay.animate().cancel();
        sheetOverlay.animate().alpha(0f).setDuration(140).withEndAction(() -> {
            if (!ccOpen) sheetOverlay.setVisibility(View.GONE);
        }).start();
    }

    private View buildSheet() {
        SharedPreferences prefs = getSharedPreferences("wsl_runtime_settings", MODE_PRIVATE);

        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x73000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> closeControlCenter());

        int available = getResources().getDisplayMetrics().widthPixels - safeLeft - safeRight;
        int cardW = Math.min(dp(620), available - dp(32));
        FrameLayout card = new FrameLayout(this);
        card.setBackground(OverlayUi.shape(this, 0xF50E0E18, 24, 0x1FFFFFFF, 1));
        card.setElevation(dp(16));
        card.setClickable(true); // 吞掉点击，避免点到卡片上就关闭
        card.setPadding(dp(20), dp(20), dp(20), dp(20));
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        overlay.addView(card, cardLp);

        int maxContentH = getResources().getDisplayMetrics().heightPixels - safeTop - safeBottom - dp(64);
        MaxHeightScrollView scroll = new MaxHeightScrollView(this, maxContentH);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        card.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        scroll.addView(cols, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        cols.addView(buildStatusColumn(), new LinearLayout.LayoutParams(dp(236),
                LinearLayout.LayoutParams.WRAP_CONTENT));
        View divider = new View(this);
        divider.setBackgroundColor(0x14FFFFFF);
        cols.addView(divider, new LinearLayout.LayoutParams(dp(1),
                LinearLayout.LayoutParams.MATCH_PARENT));
        LinearLayout actions = buildActionColumn(prefs);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        actionsLp.leftMargin = dp(20);
        cols.addView(actions, actionsLp);

        CloseIconView close = new CloseIconView(this);
        close.setContentDescription("关闭");
        close.setOnClickListener(v -> closeControlCenter());
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(dp(32), dp(32));
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.topMargin = dp(10);
        closeLp.rightMargin = dp(10);
        card.addView(close, closeLp);

        sheetCard = card;
        return overlay;
    }

    /** 左栏：标题 + 运行状态。 */
    private LinearLayout buildStatusColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        LogoMarkView logo = new LogoMarkView(this);
        logo.setShowPlate(false);
        header.addView(logo, new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView title = OverlayUi.label(this, "中控中心", 16, OverlayTheme.TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.leftMargin = dp(10);
        header.addView(title, titleLp);
        col.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(28)));

        addGap(col, 14);
        OverlayUi.StatTile fpsTile = OverlayUi.statTile(this, "FPS");
        fpsValue = fpsTile.value;
        col.addView(fpsTile.root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        addGap(col, 8);
        OverlayUi.StatTile memTile = OverlayUi.statTile(this, "游戏内存");
        gameMemValue = memTile.value;
        col.addView(memTile.root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        addGap(col, 8);
        OverlayUi.StatTile sysTile = OverlayUi.statTile(this, "系统可用内存");
        sysMemValue = sysTile.value;
        col.addView(sysTile.root, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
        addGap(col, 14);

        LinearLayout limitRow = new LinearLayout(this);
        limitRow.setOrientation(LinearLayout.HORIZONTAL);
        limitRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView limitLabel = OverlayUi.label(this, "占分配上限", 12, OverlayTheme.TEXT2, false);
        limitValue = OverlayUi.label(this, "—", 12, OverlayTheme.TEXT, true);
        limitValue.setGravity(Gravity.END);
        limitRow.addView(limitLabel, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        limitRow.addView(limitValue, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        col.addView(limitRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(16)));
        addGap(col, 6);
        meter = new MeterView(this);
        col.addView(meter, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6)));
        return col;
    }

    /** 右栏：操作方式切换 + 功能入口。 */
    private LinearLayout buildActionColumn(SharedPreferences prefs) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        col.addView(OverlayUi.label(this, "移动方式", 12, OverlayTheme.TEXT2, false),
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(16)));
        addGap(col, 6);
        SegmentedView moveSeg = new SegmentedView(this);
        moveSeg.setLabels(new String[]{"按键", "摇杆"}, gameView.getControls().isJoystickMode() ? 1 : 0);
        moveSeg.setOnSelectedListener(index ->
                gameView.getControls().applyMovementMode(index == 1 ? "joystick" : "buttons"));
        col.addView(moveSeg, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));

        addGap(col, 12);
        col.addView(OverlayUi.label(this, "鼠标控制", 12, OverlayTheme.TEXT2, false),
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(16)));
        addGap(col, 6);
        SegmentedView mouseSeg = new SegmentedView(this);
        boolean absolute = "absolute".equals(gameView.getMouseMode());
        mouseSeg.setLabels(new String[]{"相对滑动", "直接定位"}, absolute ? 1 : 0);
        mouseSeg.setOnSelectedListener(index -> {
            String mode = index == 1 ? "absolute" : "relative";
            gameView.applyMouseMode(mode);
            prefs.edit().putString("mouse_mode", mode).apply();
        });
        col.addView(mouseSeg, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));

        addGap(col, 14);
        TextView edit = OverlayUi.button(this, "编辑按键位置", OverlayUi.SECONDARY);
        edit.setOnClickListener(v -> {
            closeControlCenter();
            enterEditMode();
        });
        col.addView(edit, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        addGap(col, 8);
        TextView terracotta = OverlayUi.button(this, "陶瓦联机", OverlayUi.SECONDARY);
        terracotta.setOnClickListener(v -> openLauncherPage("multiplayer"));
        col.addView(terracotta, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));

        addGap(col, 14);
        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        TextView back = OverlayUi.button(this, "返回启动器", OverlayUi.SECONDARY);
        back.setOnClickListener(v -> openLauncher());
        quitBtn = OverlayUi.button(this, "结束游戏", OverlayUi.DANGER);
        quitBtn.setOnClickListener(v -> onQuitClicked());
        footer.addView(back, new LinearLayout.LayoutParams(0, dp(44), 1f));
        LinearLayout.LayoutParams quitLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        quitLp.leftMargin = dp(10);
        footer.addView(quitBtn, quitLp);
        col.addView(footer, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        return col;
    }

    private void addGap(LinearLayout parent, int gapDp) {
        View gap = new View(this);
        parent.addView(gap, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(gapDp)));
    }

    private void refreshStats() {
        if (fpsValue == null) return;
        long pssKb = 0;
        long availMb = 0;
        long totalMb = 0;
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                availMb = mi.availMem / 1048576L;
                totalMb = mi.totalMem / 1048576L;
                Debug.MemoryInfo[] pmi = am.getProcessMemoryInfo(new int[]{Process.myPid()});
                if (pmi != null && pmi.length > 0) pssKb = pmi[0].getTotalPss();
            }
        } catch (Throwable ignored) {}

        float pssMb = pssKb / 1024f;
        int limitMb = request != null ? request.getMemoryMb() : 0;
        fpsValue.setText(String.format(Locale.US, "%.0f", fps));
        gameMemValue.setText(formatSize(pssMb));
        sysMemValue.setText(formatSize(availMb) + " / " + formatSize(totalMb));
        limitValue.setText(limitMb > 0 ? formatSize(limitMb) : "—");
        float fraction = limitMb > 0 ? pssMb / limitMb : 0f;
        meter.setFraction(fraction);
        meter.setColor(fraction > 0.9f ? OverlayTheme.DANGER
                : fraction > 0.75f ? OverlayTheme.WARNING : OverlayTheme.ACCENT);
    }

    /** MB 转成「1.2 GB / 512 MB」，整数不带小数。 */
    private static String formatSize(float mb) {
        if (mb >= 1024f) {
            float gb = mb / 1024f;
            String num = Math.abs(gb - Math.round(gb)) < 0.05f
                    ? String.format(Locale.US, "%.0f", gb)
                    : String.format(Locale.US, "%.1f", gb);
            return num + " GB";
        }
        return Math.round(mb) + " MB";
    }

    /** 结束游戏要点两次：第一次只把按钮改成确认文案，避免误触丢进度。 */
    private void onQuitClicked() {
        long now = SystemClock.elapsedRealtime();
        if (quitArmedAt != 0 && now - quitArmedAt < QUIT_CONFIRM_MS) {
            uiHandler.removeCallbacks(quitDisarm);
            quitArmedAt = 0;
            quitGame("已结束游戏");
            return;
        }
        quitArmedAt = now;
        quitBtn.setText("再点一次确认退出");
        uiHandler.removeCallbacks(quitDisarm);
        uiHandler.postDelayed(quitDisarm, QUIT_CONFIRM_MS);
    }

    // ── 按键布局编辑 ──

    private void enterEditMode() {
        if (editBar == null) {
            editBar = buildEditBar();
            rootLayout.addView(editBar, editBarLp());
        }
        gameView.setEditMode(true);
        handle.setVisibility(View.GONE);
        editBar.setVisibility(View.VISIBLE);
        editBar.setAlpha(0f);
        editBar.animate().alpha(1f).setDuration(160).start();
    }

    private void leaveEditMode() {
        gameView.getControls().savePositions();
        gameView.setEditMode(false);
        if (editBar != null) editBar.setVisibility(View.GONE);
        handle.setVisibility(View.VISIBLE);
    }

    private LinearLayout buildEditBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(OverlayUi.shape(this, 0xF00E0E18, 22, 0x1FFFFFFF, 1));
        bar.setPadding(dp(18), dp(6), dp(6), dp(6));
        bar.setElevation(dp(8));

        TextView hint = OverlayUi.label(this, "拖动按键调整位置", 13, OverlayTheme.TEXT2, false);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        hintLp.rightMargin = dp(14);
        bar.addView(hint, hintLp);

        TextView reset = OverlayUi.chip(this, "重置", OverlayUi.SECONDARY);
        reset.setOnClickListener(v -> gameView.getControls().resetPositions());
        bar.addView(reset, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)));
        TextView done = OverlayUi.chip(this, "完成", OverlayUi.PRIMARY);
        done.setOnClickListener(v -> leaveEditMode());
        LinearLayout.LayoutParams doneLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        doneLp.leftMargin = dp(8);
        bar.addView(done, doneLp);
        return bar;
    }

    private int dp(int v) {
        return OverlayUi.dp(this, v);
    }

    @Override
    public void onBackPressed() {
        if (ccOpen) {
            closeControlCenter();
        } else if (gameView != null && gameView.getControls().getEditMode()) {
            leaveEditMode();
        } else {
            quitGame("已结束游戏");
        }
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
        uiHandler.removeCallbacksAndMessages(null);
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

    /** 高度有上限的滚动容器：屏幕很矮时卡片内容可以滚动，而不是被裁掉。 */
    private static class MaxHeightScrollView extends ScrollView {
        private final int maxHeight;

        MaxHeightScrollView(android.content.Context context, int maxHeight) {
            super(context);
            this.maxHeight = Math.max(0, maxHeight);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
        }
    }
}
