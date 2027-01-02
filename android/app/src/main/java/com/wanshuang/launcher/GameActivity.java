package com.wanshuang.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Debug;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import com.wanshuang.launcher.ui.CloseIconView;
import com.wanshuang.launcher.ui.LogoMarkView;
import com.wanshuang.launcher.ui.MeterView;
import com.wanshuang.launcher.ui.OverlayUi;
import com.wanshuang.launcher.ui.SegmentedView;
import com.wanshuang.launcher.ui.ToggleView;
import com.wanshuang.runtime.GameContainerView;
import com.wanshuang.runtime.GameLauncher;
import com.wanshuang.runtime.InputSender;
import com.wanshuang.runtime.LaunchRequest;
import com.wanshuang.runtime.NativeCompat;
import com.wanshuang.runtime.OverlayTheme;
import com.wanshuang.runtime.RuntimeAssets;
import com.wanshuang.runtime.SurfaceResizer;
import com.wanshuang.runtime.VirtualControlsView;

import org.json.JSONObject;
import org.lwjgl.glfw.CallbackBridge;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 游戏进程（android:process=":game"）。
 * HotSpot 在同一进程只能创建一次 JVM，所以游戏必须独立进程；
 * 退出时结束本进程，保证下次启动是全新的 JVM。
 *
 * 界面：GameContainerView（Surface + 虚拟按键）+ 可拖动的悬浮球 + FPS/内存悬浮窗 + 中控中心卡片 + 按键编辑栏。
 * 平时只有虚拟按键、悬浮球和（可选的）悬浮窗可见，其余都收进中控中心，尽量不挡游戏画面。
 * 中控中心的配色跟随启动器里设置的主题。
 */
public class GameActivity extends Activity {

    /** 游戏退出广播，启动器据此恢复“启动游戏”按钮。 */
    public static final String ACTION_GAME_EXITED = "com.wanshuang.launcher.GAME_EXITED";

    private static final int GLFW_VISIBLE = 0x20004;
    private static final int GLFW_HOVERED = 0x2000B;

    /** 「结束游戏」需要连续点两次才生效的间隔。 */
    private static final long QUIT_CONFIRM_MS = 3000L;
    private static final int REQ_VPN = 2001;

    private static final int PAGE_HOME = 0;
    private static final int PAGE_TUNE = 1;
    private static final int PAGE_KEYS = 2;
    private static final int PAGE_TERRA = 3;
    private static final int PAGE_ADD = 4;

    private static final int HANDLE_SIZE_DP = 44;
    private static final int HUD_WIDTH_DP = 196;
    private static final int HUD_HEIGHT_DP = 26;

    /** 卡片顶栏 56dp + 上下各 10dp 边距：屏幕高度扣掉它就是内容区可用高度。 */
    private static final int SHEET_RESERVE_DP = 76;
    /** JVM 启动后补发缩放分辨率的时机（毫秒）：native 建 GL 窗口时会重置 buffer 尺寸。 */
    private static final long[] RESOLUTION_REAPPLY_MS = {1500L, 3500L, 6000L, 9000L, 13000L, 18000L};
    /** 新建按键页里除候选按键区以外的固定高度：内边距 18 + 顶行 36 + 两个间距 20 + 底行 40。 */
    private static final int ADD_FIXED_DP = 114;

    /** 新建按键：键盘候选（标签, GLFW 键码）。 */
    private static final Object[][] KEY_CHIPS = {
            {"1", 49}, {"2", 50}, {"3", 51}, {"4", 52}, {"5", 53},
            {"6", 54}, {"7", 55}, {"8", 56}, {"9", 57}, {"0", 48},
            {"F1", 290}, {"F2", 291}, {"F3", 292}, {"F4", 293}, {"F5", 294},
            {"F6", 295}, {"F7", 296}, {"F8", 297}, {"F9", 298}, {"F10", 299},
            {"F11", 300}, {"F12", 301}, {"Tab", 258}, {"Enter", 257}, {"Esc", 256},
            {"Shift", 340}, {"Ctrl", 341}, {"Alt", 342}, {"空格", 32}, {"退格", 259},
            {"↑", 265}, {"↓", 264}, {"←", 263}, {"→", 262},
            {"A", 65}, {"B", 66}, {"C", 67}, {"D", 68}, {"E", 69}, {"F", 70}, {"G", 71},
            {"H", 72}, {"I", 73}, {"J", 74}, {"K", 75}, {"L", 76}, {"M", 77}, {"N", 78},
            {"O", 79}, {"P", 80}, {"Q", 81}, {"R", 82}, {"S", 83}, {"T", 84}, {"U", 85},
            {"V", 86}, {"W", 87}, {"X", 88}, {"Y", 89}, {"Z", 90}
    };

    /** 新建按键：鼠标候选（标签, 鼠标键或 -1, 滚轮方向）。 */
    private static final Object[][] MOUSE_CHIPS = {
            {"左键", 0, 0}, {"右键", 1, 0}, {"中键", 2, 0}, {"滚轮上", -1, 1}, {"滚轮下", -1, -1}
    };

    private LaunchRequest request;
    private boolean jvmExited = false;
    private GameContainerView gameView;
    private SharedPreferences prefs;

    private FrameLayout rootLayout;
    private LogoMarkView handle;
    private TextView hud;
    private boolean hudVisible = false;
    /** 悬浮球：中心 x、上边 y，相对安全区的比例；小于 0 表示还没放过（用默认位置）。 */
    private float handleRx = -1f;
    private float handleRy = -1f;
    /** 悬浮窗：右边缘 x、上边 y，相对安全区的比例。 */
    private float hudRx = -1f;
    private float hudRy = -1f;

    private View sheetOverlay;
    private View sheetCard;
    private ScrollView sheetScroll;
    /** 内容区可用高度（屏幕高度扣掉安全区、卡片边距和顶栏；键盘弹出时再扣掉键盘）。 */
    private int maxContentH = 0;
    /** 键盘占用的高度；输入房间码、键码时用来把卡片顶到键盘上方。 */
    private int imeInset = 0;
    private SegmentedView tabs;
    private final View[] pages = new View[5];
    private int currentPage = PAGE_HOME;
    private boolean ccOpen = false;

    private LinearLayout editBar;
    private boolean editing = false;

    // 操控页 / 运行设置
    private boolean showHandle = true;
    private int resPercent = 100;
    private int padDeadzone = 15;
    private int padLookSens = 100;
    private ToggleView handleToggle;
    private ToggleView cursorToggle;
    private ToggleView padToggle;
    private GameTextInput textInput;
    private boolean resolutionAppliedOnce = false;
    private int surfaceW = 0;
    private int surfaceH = 0;

    // 真实帧率（读取游戏侧 FPS 钩子写出的 wsl_stats.bin）
    private File fpsStatsFile;
    private long fpsPrevFrames = -1;
    private long fpsPrevNanos = 0;
    private boolean fpsValid = false;

    // 主页
    private TextView fpsValue;
    private TextView gameMemValue;
    private TextView sysMemValue;
    private TextView limitValue;
    private MeterView meter;
    private TextView quitBtn;
    private ToggleView hudToggle;
    private ToggleView keysToggle;
    private long quitArmedAt = 0;

    // 按键页
    private SeekBar scaleBar;
    private TextView scaleValue;
    private LinearLayout keyList;

    // 新建 / 修改按键页
    private int addEditIndex = -1;
    private int addType = 0;
    private int addKey = -1;
    private int addMouse = -1;
    private int addScroll = 0;
    private String addLabel = "";
    private float addScale = 1f;
    private TextView addTitle;
    private TextView addConfirm;
    private SegmentedView addTypeSeg;
    private TextView addSizeValue;
    private LinearLayout addChipBox;
    private ScrollView addChipScroll;
    private EditText addCodeInput;
    private TextView selectedChip;

    // 陶瓦联机页
    private TerracottaClient terra;
    private JSONObject terraState = new JSONObject();
    private boolean terraWorking = false;
    private TextView terraStatus;
    private TextView terraRoom;
    private TextView terraBusy;
    private TextView terraHostBtn;
    private TextView terraJoinBtn;
    private TextView terraStopBtn;
    private TextView terraCopyBtn;
    private EditText terraCode;

    private int safeLeft = 0;
    private int safeTop = 0;
    private int safeRight = 0;
    private int safeBottom = 0;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private double fps = 0;
    /** 中控中心打开或悬浮窗显示时，每秒刷新一次数据。 */
    private final Runnable statsTicker = new Runnable() {
        @Override
        public void run() {
            if (!ccOpen && !hudVisible) return;
            pollIme();
            refreshStats();
            uiHandler.postDelayed(this, 1000);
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
        try {
            CallbackBridge.init(this);
        } catch (Throwable ignored) {}
        // 输入桥的 native 在 libpojavexec.so 里，必须先于任何 CallbackBridge 调用加载。
        // 否则 onStart / surfaceChanged 里的 nativeSetWindowAttrib、nativeSendScreenSize 会抛
        // UnsatisfiedLinkError（被 try/catch 吞掉），游戏窗口尺寸就停在默认值，触控坐标随之错位。
        com.wanshuang.runtime.InputSender.ensureBridgeLoaded();
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        // 游戏画面不随软键盘缩放（联机页输入房间码时）
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING);
        applyImmersiveFullscreen();

        prefs = getSharedPreferences("wsl_runtime_settings", MODE_PRIVATE);
        OverlayTheme.apply(readLauncherTheme());
        // 启动器「性能与操控」里保存的新配置随启动参数带进来，作为本次运行的初始设置
        applyLauncherExtras();
        resPercent = clamp(prefs.getInt("game_resolution", 100), 50, 100);
        showHandle = prefs.getBoolean("show_handle", true);
        padDeadzone = clamp(prefs.getInt("gamepad_deadzone", 15), 5, 40);
        padLookSens = clamp(prefs.getInt("gamepad_sensitivity", 100), 50, 300);

        String versionName = getIntent().getStringExtra("versionId");
        if (versionName == null || versionName.isEmpty()) versionName = "unknown";
        String mainClass = getIntent().getStringExtra("mainClass");
        if (mainClass == null || mainClass.isEmpty()) mainClass = "net.minecraft.client.main.Main";
        String gameDirPath = getIntent().getStringExtra("gameDirPath");
        File gameDir = gameDirPath == null || gameDirPath.isEmpty()
                ? Core.mcDir() : new File(gameDirPath);
        if (!gameDir.isDirectory()) gameDir.mkdirs();
        fpsStatsFile = new File(gameDir, "wsl_stats.bin");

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
                versionName, mainClass, classpath, jvmArgs, gameArgs,
                gameDir, Core.assetsDir(),
                getIntent().getIntExtra("javaMajor", 17), memoryMb, width, height, renderer);

        hudVisible = prefs.getBoolean("hud_visible", false);
        handleRx = prefs.getFloat("handle_rx", -1f);
        handleRy = prefs.getFloat("handle_ry", -1f);
        hudRx = prefs.getFloat("hud_rx", -1f);
        hudRy = prefs.getFloat("hud_ry", -1f);

        buildUi();
    }

    /** 把启动器传来的新配置写进运行设置（本次启动生效）。 */
    private void applyLauncherExtras() {
        Intent it = getIntent();
        SharedPreferences.Editor ed = prefs.edit();
        boolean changed = false;
        if (it.hasExtra("resolutionScale")) {
            ed.putInt("game_resolution", clamp(it.getIntExtra("resolutionScale", 100), 50, 100));
            changed = true;
        }
        if (it.hasExtra("overlayOpacity")) {
            ed.putFloat("overlay_alpha", clamp(it.getIntExtra("overlayOpacity", 100), 15, 100) / 100f);
            changed = true;
        }
        if (it.hasExtra("cursorScale")) {
            ed.putFloat("cursor_scale", clamp(it.getIntExtra("cursorScale", 100), 50, 200) / 100f);
            changed = true;
        }
        if (it.hasExtra("mouseSensitivity")) {
            ed.putFloat("mouse_sensitivity", clamp(it.getIntExtra("mouseSensitivity", 100), 20, 300) / 100f);
            changed = true;
        }
        if (it.hasExtra("cursorHidden")) {
            ed.putBoolean("cursor_hidden", it.getBooleanExtra("cursorHidden", false));
            changed = true;
        }
        if (it.hasExtra("showHandle")) {
            ed.putBoolean("show_handle", it.getBooleanExtra("showHandle", true));
            changed = true;
        }
        if (it.hasExtra("gamepadEnabled")) {
            ed.putBoolean("gamepad_enabled", it.getBooleanExtra("gamepadEnabled", false));
            changed = true;
        }
        if (it.hasExtra("gamepadDeadzone")) {
            ed.putInt("gamepad_deadzone", clamp(it.getIntExtra("gamepadDeadzone", 15), 5, 40));
            changed = true;
        }
        if (it.hasExtra("gamepadSensitivity")) {
            ed.putInt("gamepad_sensitivity", clamp(it.getIntExtra("gamepadSensitivity", 100), 50, 300));
            changed = true;
        }
        if (changed) ed.apply();
    }

    /** 读取启动器里设置的主题名（主进程通过 ui:theme 通道同步到 SharedPreferences）。 */
    private String readLauncherTheme() {
        try {
            SharedPreferences launcherPrefs = getSharedPreferences("wsl", MODE_PRIVATE);
            String name = launcherPrefs.getString("uiTheme", null);
            return name == null ? "light" : name;
        } catch (Throwable t) {
            return "default";
        }
    }

    /** 全屏沉浸 + 允许延伸进挖孔区：和启动器界面保持一致，游戏画面不会被挖孔挤出一块黑边。 */
    private void applyImmersiveFullscreen() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                getWindow().setAttributes(lp);
                getWindow().setDecorFitsSystemWindows(false);
                WindowInsetsController controller = getWindow().getInsetsController();
                if (controller != null) {
                    controller.hide(WindowInsets.Type.systemBars());
                    controller.setSystemBarsBehavior(
                            WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                }
            } else {
                getWindow().getDecorView().setSystemUiVisibility(
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                                | View.SYSTEM_UI_FLAG_FULLSCREEN
                                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            }
        } catch (Throwable ignored) {}
    }

    private void onSurfaceReady(android.view.Surface surface) {
        LaunchRequest req = request;
        if (req == null) return;
        if (GameLauncher.isRunning()) {
            // 切回游戏时 Surface 已重建：重新绑定即可。
            // 窗口尺寸由 surfaceChanged 按真实尺寸上报；这里不能再用启动参数里的尺寸覆盖，
            // 否则光标坐标和画面比例对不上（触控偏移）。
            GameLauncher.rebindSurface(surface);
            return;
        }
        if (jvmExited) return;
        int sw = gameView.getSurfaceView().getWidth();
        int sh = gameView.getSurfaceView().getHeight();
        if (sw > 0 && sh > 0) {
            surfaceW = sw;
            surfaceH = sh;
            InputSender.setSurfaceSize(sw, sh);
            // 让游戏窗口从第一帧起就是缩放后的分辨率，光标坐标随之折算
            int[] gameSize = scaledSize(sw, sh);
            req = request = req.copy(req.getVersionName(), req.getMainClass(), req.getClasspath(),
                    req.getJvmArgs(), req.getGameArgs(), req.getGameDir(), req.getAssetsDir(),
                    req.getJavaMajor(), req.getMemoryMb(), gameSize[0], gameSize[1], req.getRenderer());
        }
        // 新开一局：清空上一局的帧率统计文件，FpsHook 第一次换帧时会重建
        fpsPrevFrames = -1;
        fpsPrevNanos = 0;
        fpsValid = false;
        fps = 0;
        try {
            if (fpsStatsFile != null && fpsStatsFile.exists()) fpsStatsFile.delete();
        } catch (Throwable ignored) {}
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
        // JVM 起来后 native 会在建 GL 窗口时重设一次 buffer 尺寸，这里多补几次把缩放后的分辨率压回去
        for (long delay : RESOLUTION_REAPPLY_MS) {
            uiHandler.postDelayed(this::applyResolution, delay);
        }
    }

    /** 游戏窗口分辨率按百分比缩放（对齐到偶数像素）。 */
    private int[] scaledSize(int sw, int sh) {
        int pct = clamp(resPercent, 50, 100);
        int gw = Math.max(320, Math.round(sw * pct / 100f)) & ~1;
        int gh = Math.max(240, Math.round(sh * pct / 100f)) & ~1;
        return new int[]{gw, gh};
    }

    /** Surface 尺寸变化（视图坐标基准）：换算成缩放后的游戏分辨率并下发给游戏。 */
    private void onSurfaceSizeChanged(int w, int h) {
        if (w <= 0 || h <= 0) return;
        surfaceW = w;
        surfaceH = h;
        InputSender.setSurfaceSize(w, h);
        applyResolution();
    }

    /** 应用当前「游戏分辨率」百分比：改 Surface 缓冲区几何尺寸（SurfaceFlinger 拉伸铺满）+ 通知游戏新窗口尺寸。 */
    private void applyResolution() {
        if (gameView == null || surfaceW <= 0 || surfaceH <= 0) return;
        int[] size = scaledSize(surfaceW, surfaceH);
        try {
            android.view.Surface surface = gameView.getSurfaceView().getHolder().getSurface();
            if (surface != null && surface.isValid()) {
                SurfaceResizer.setGeometry(surface, size[0], size[1]);
            }
        } catch (Throwable t) {
            Core.log("[game] 设置渲染分辨率失败: " + t);
        }
        InputSender.sendScreenSize(size[0], size[1]);
        Core.log("[game] 渲染分辨率 " + clamp(resPercent, 50, 100) + "% -> " + size[0] + "x" + size[1]
                + "（视图 " + surfaceW + "x" + surfaceH + "）");
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        gameView = new GameContainerView(this);
        gameView.getSurfaceView().requestFocus();
        gameView.getSurfaceView().setOnLog(text -> { Core.log("[game] " + text); return kotlin.Unit.INSTANCE; });
        gameView.getSurfaceView().setOnSurfaceReady(surface -> { onSurfaceReady(surface); return kotlin.Unit.INSTANCE; });
        // 视图尺寸变化 → 按百分比换算游戏分辨率；物理键盘按 T 也自动拉起软键盘
        gameView.getSurfaceView().setOnSurfaceSizeChanged((w, h) -> { onSurfaceSizeChanged(w, h); return kotlin.Unit.INSTANCE; });
        gameView.getSurfaceView().setOnKeyDown(keyCode -> {
            if (keyCode == KeyEvent.KEYCODE_T && !editing) uiHandler.post(this::showSoftKeyboard);
            return kotlin.Unit.INSTANCE;
        });
        gameView.getControls().setOnGlfwKeyDown(glfwKey -> {
            if (glfwKey == 84 && !editing) uiHandler.post(this::showSoftKeyboard);
            else if (glfwKey == 256 && textInput != null && textInput.isShowing()) uiHandler.post(this::hideSoftKeyboard);
            return kotlin.Unit.INSTANCE;
        });
        gameView.setOnThreeFingerTap(() -> {
            if (!ccOpen && !editing) openControlCenter();
            return kotlin.Unit.INSTANCE;
        });
        gameView.setThreeFingerTapEnabled(!showHandle);
        root.addView(gameView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 游戏内文本输入（隐藏 EditText + 输入法桥）：按 T 聊天、中控「软键盘」按钮都会用它
        textInput = new GameTextInput(this, root);
        textInput.setListener(() -> uiHandler.postDelayed(this::hideSoftKeyboard, 140));

        // FPS / 内存悬浮窗：可拖动，位置会记住
        hud = new TextView(this);
        hud.setSingleLine(true);
        hud.setGravity(Gravity.CENTER);
        hud.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hud.setTextColor(OverlayTheme.TEXT);
        hud.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        hud.setBackground(OverlayUi.shape(this, OverlayTheme.withAlpha(OverlayTheme.PANEL, 0.8f), 13,
                OverlayTheme.PANEL_BORDER, 1));
        hud.setText("FPS — · 内存 —");
        hud.setVisibility(hudVisible ? View.VISIBLE : View.GONE);
        // 按已保存的开关把数据刷新任务排上，否则悬浮窗会一直停在“—”，要手动开关一次才动
        scheduleStats();
        FrameLayout.LayoutParams hudLp = new FrameLayout.LayoutParams(dp(HUD_WIDTH_DP), dp(HUD_HEIGHT_DP));
        hudLp.gravity = Gravity.TOP | Gravity.START;
        hud.setOnTouchListener(new DragTouchListener() {
            @Override
            void onDrag(FrameLayout.LayoutParams lp, int left, int top) {
                int w = rootLayout.getWidth();
                int h = rootLayout.getHeight();
                int hw = dp(HUD_WIDTH_DP);
                int x = clamp(left, safeLeft, w - safeRight - hw);
                int y = clamp(top, safeTop + dp(2), h - safeBottom - dp(HUD_HEIGHT_DP));
                lp.leftMargin = x;
                lp.topMargin = y;
                hudRx = (x + hw - safeLeft) / safeWidth();
                hudRy = (y - safeTop) / safeHeight();
            }

            @Override
            void onTap(View v) {}

            @Override
            void onDrop() {
                saveFloating();
            }
        });
        root.addView(hud, hudLp);

        // 悬浮球：默认在屏幕中顶部，可拖动；轻点打开 / 收起中控中心
        handle = new LogoMarkView(this);
        handle.setContentDescription("中控中心");
        FrameLayout.LayoutParams handleLp = new FrameLayout.LayoutParams(dp(HANDLE_SIZE_DP), dp(HANDLE_SIZE_DP));
        handleLp.gravity = Gravity.TOP | Gravity.START;
        handle.setOnTouchListener(new DragTouchListener() {
            @Override
            void onDrag(FrameLayout.LayoutParams lp, int left, int top) {
                int w = rootLayout.getWidth();
                int h = rootLayout.getHeight();
                int size = dp(HANDLE_SIZE_DP);
                int x = clamp(left, safeLeft, w - safeRight - size);
                int y = clamp(top, safeTop + dp(2), h - safeBottom - size);
                lp.leftMargin = x;
                lp.topMargin = y;
                handleRx = (x + size / 2f - safeLeft) / safeWidth();
                handleRy = (y - safeTop) / safeHeight();
            }

            @Override
            void onTap(View v) {
                toggleControlCenter();
            }

            @Override
            void onDrop() {
                saveFloating();
            }
        });
        root.addView(handle, handleLp);
        handle.setVisibility(showHandle ? View.VISIBLE : View.GONE);

        rootLayout = root;
        setContentView(root);
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            applyWindowInsets(insets);
            return insets;
        });
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol) || (b - t) != (ob - ot)) placeFloating();
        });
        root.requestApplyInsets();
    }

    /** 悬浮元素的拖动：移动超过系统滑动阈值才算拖动，否则算轻点。 */
    private abstract class DragTouchListener implements View.OnTouchListener {
        private final int slop = ViewConfiguration.get(GameActivity.this).getScaledTouchSlop();
        private float downX;
        private float downY;
        private int startLeft;
        private int startTop;
        private boolean dragging;

        abstract void onDrag(FrameLayout.LayoutParams lp, int left, int top);

        abstract void onTap(View v);

        abstract void onDrop();

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) v.getLayoutParams();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = e.getRawX();
                    downY = e.getRawY();
                    startLeft = lp.leftMargin;
                    startTop = lp.topMargin;
                    dragging = false;
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(90).start();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    float dx = e.getRawX() - downX;
                    float dy = e.getRawY() - downY;
                    if (!dragging && Math.hypot(dx, dy) > slop) dragging = true;
                    if (dragging) {
                        onDrag(lp, startLeft + (int) dx, startTop + (int) dy);
                        v.setLayoutParams(lp);
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                    if (dragging) onDrop();
                    else onTap(v);
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                    if (dragging) onDrop();
                    return true;
                default:
                    return false;
            }
        }
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private float safeWidth() {
        return Math.max(1f, rootLayout.getWidth() - safeLeft - safeRight);
    }

    private float safeHeight() {
        return Math.max(1f, rootLayout.getHeight() - safeTop - safeBottom);
    }

    /** 按保存的比例摆放悬浮球和悬浮窗；没保存过时用默认位置（悬浮球在屏幕中顶部，悬浮窗在右上角）。 */
    private void placeFloating() {
        int w = rootLayout.getWidth();
        int h = rootLayout.getHeight();
        if (w <= 0 || h <= 0) return;
        float sw = safeWidth();
        float sh = safeHeight();

        int size = dp(HANDLE_SIZE_DP);
        FrameLayout.LayoutParams hl = (FrameLayout.LayoutParams) handle.getLayoutParams();
        if (handleRx < 0f) {
            handleRx = 0.5f;
            handleRy = 0f;
        }
        hl.gravity = Gravity.TOP | Gravity.START;
        hl.leftMargin = clamp(safeLeft + Math.round(handleRx * sw) - size / 2,
                safeLeft, w - safeRight - size);
        hl.topMargin = clamp(safeTop + dp(6) + Math.round(handleRy * sh),
                safeTop + dp(2), h - safeBottom - size);
        handle.setLayoutParams(hl);

        int hudW = dp(HUD_WIDTH_DP);
        int hudH = dp(HUD_HEIGHT_DP);
        FrameLayout.LayoutParams pl = (FrameLayout.LayoutParams) hud.getLayoutParams();
        if (hudRx < 0f) {
            hudRx = 1f;
            hudRy = 0f;
        }
        pl.gravity = Gravity.TOP | Gravity.START;
        pl.leftMargin = clamp(safeLeft + Math.round(hudRx * sw) - hudW,
                safeLeft, w - safeRight - hudW);
        pl.topMargin = clamp(safeTop + dp(8) + Math.round(hudRy * sh),
                safeTop + dp(2), h - safeBottom - hudH);
        hud.setLayoutParams(pl);

        if (editBar != null) editBar.setLayoutParams(editBarLp());
    }

    private void saveFloating() {
        prefs.edit()
                .putFloat("handle_rx", handleRx)
                .putFloat("handle_ry", handleRy)
                .putFloat("hud_rx", hudRx)
                .putFloat("hud_ry", hudRy)
                .apply();
    }

    private void setHudVisible(boolean visible) {
        hudVisible = visible;
        hud.setVisibility(visible ? View.VISIBLE : View.GONE);
        prefs.edit().putBoolean("hud_visible", visible).apply();
        if (hudToggle != null && hudToggle.isChecked() != visible) hudToggle.setChecked(visible, false);
        scheduleStats();
        if (visible) refreshStats();
    }

    private void scheduleStats() {
        uiHandler.removeCallbacks(statsTicker);
        if (ccOpen || hudVisible) uiHandler.postDelayed(statsTicker, 1000);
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
        if (rootLayout != null && rootLayout.getWidth() > 0) placeFloating();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            int ime = insets.getInsets(WindowInsets.Type.ime()).bottom;
            if (ime != imeInset) {
                imeInset = ime;
                applyImeLayout();
            }
        }
    }

    private FrameLayout.LayoutParams editBarLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.topMargin = safeTop + dp(12);
        return lp;
    }

    // ── 键盘弹出时的避让 ──

    /** 内容区可用高度：屏幕高度扣掉安全区、卡片边距和顶栏，键盘弹出时再扣掉键盘。 */
    private int currentMaxContentH() {
        return Math.max(dp(120), getResources().getDisplayMetrics().heightPixels
                - safeTop - safeBottom - dp(SHEET_RESERVE_DP) - imeInset);
    }

    /** 键盘弹出 / 收起：卡片整体挪到键盘上方，内容区相应变矮。 */
    private void applyImeLayout() {
        if (sheetCard == null || sheetScroll == null) return;
        if (sheetScroll instanceof MaxHeightScrollView) {
            ((MaxHeightScrollView) sheetScroll).setMaxHeight(currentMaxContentH());
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) sheetCard.getLayoutParams();
        if (lp.bottomMargin != imeInset) {
            lp.bottomMargin = imeInset;
            sheetCard.setLayoutParams(lp);
        }
        applyAddChipsHeight();
    }

    /** 读取键盘占用的高度；窗口不随键盘缩放，所以这里只取 inset，不改布局。 */
    private void pollIme() {
        if (!ccOpen || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return;
        WindowInsets wi = getWindow() == null ? null : getWindow().getDecorView().getRootWindowInsets();
        if (wi == null) return;
        int ime = wi.getInsets(WindowInsets.Type.ime()).bottom;
        if (ime != imeInset) {
            imeInset = ime;
            applyImeLayout();
        }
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
        // 卡片打开时把悬浮球收起来：默认位置就在中顶部，会压住卡片上沿
        handle.animate().cancel();
        if (showHandle) {
            handle.animate().alpha(0f).setDuration(140).withEndAction(() -> {
                if (ccOpen || !showHandle) handle.setVisibility(View.INVISIBLE);
            }).start();
        } else {
            handle.setVisibility(View.GONE);
        }
        showPage(currentPage == PAGE_ADD ? PAGE_KEYS : currentPage);
        refreshStats();
        scheduleStats();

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
        handle.animate().cancel();
        if (showHandle) {
            handle.setVisibility(View.VISIBLE);
            handle.animate().alpha(1f).setDuration(140).start();
        } else {
            handle.setAlpha(1f);
            handle.setVisibility(View.GONE);
        }
        scheduleStats();
        if (currentPage == PAGE_TERRA) unbindTerra();
        sheetOverlay.animate().cancel();
        sheetOverlay.animate().alpha(0f).setDuration(140).withEndAction(() -> {
            if (!ccOpen) sheetOverlay.setVisibility(View.GONE);
        }).start();
    }

    private View buildSheet() {
        FrameLayout overlay = new FrameLayout(this);
        overlay.setBackgroundColor(0x73000000);
        overlay.setClickable(true);
        overlay.setOnClickListener(v -> closeControlCenter());

        int available = getResources().getDisplayMetrics().widthPixels - safeLeft - safeRight;
        int cardW = Math.min(dp(680), available - dp(32));
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(OverlayUi.shape(this, OverlayTheme.PANEL, 24, OverlayTheme.PANEL_BORDER, 1));
        card.setElevation(dp(16));
        card.setClickable(true); // 吞掉点击，避免点到卡片上就关闭
        FrameLayout.LayoutParams cardLp = new FrameLayout.LayoutParams(cardW,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.gravity = Gravity.CENTER;
        overlay.addView(card, cardLp);

        // 顶栏：Logo + 标题 + 页面切换 + 关闭
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setPadding(dp(18), dp(12), dp(14), dp(8));
        LogoMarkView logo = new LogoMarkView(this);
        logo.setShowPlate(false);
        header.addView(logo, new LinearLayout.LayoutParams(dp(22), dp(22)));
        TextView title = OverlayUi.label(this, "中控中心", 16, OverlayTheme.TEXT, true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.leftMargin = dp(10);
        header.addView(title, titleLp);
        View spacer = new View(this);
        header.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        tabs = new SegmentedView(this);
        tabs.setLabels(new String[]{"主页", "操控", "按键", "联机"}, 0);
        tabs.setOnSelectedListener(index -> showPage(index));
        header.addView(tabs, new LinearLayout.LayoutParams(dp(292), dp(36)));
        CloseIconView close = new CloseIconView(this);
        close.setContentDescription("关闭");
        close.setOnClickListener(v -> closeControlCenter());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        closeLp.leftMargin = dp(8);
        header.addView(close, closeLp);
        card.addView(header, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 内容区：四个页面共用一个可滚动容器。
        // 横屏手机只有 360dp 左右高，卡片上下各留 10dp、顶栏 56dp，剩下的才是内容高度
        int maxContentH = currentMaxContentH();
        this.maxContentH = maxContentH;
        MaxHeightScrollView scroll = new MaxHeightScrollView(this, maxContentH);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        // 内容超出时上下边缘渐隐，提示还能继续滑
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(18));
        FrameLayout holder = new FrameLayout(this);
        pages[PAGE_HOME] = buildHomePage();
        pages[PAGE_TUNE] = buildTunePage();
        pages[PAGE_KEYS] = buildKeysPage();
        pages[PAGE_TERRA] = buildTerraPage();
        pages[PAGE_ADD] = buildAddPage();
        for (View page : pages) {
            page.setVisibility(View.GONE);
            holder.addView(page, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        scroll.addView(holder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        sheetScroll = scroll;
        sheetCard = card;
        return overlay;
    }

    /** 切换中控中心的页面；0 主页 / 1 操控 / 2 按键 / 3 联机 / 4 新建或修改按键（从按键页进入）。 */
    private void showPage(int page) {
        if (page < 0 || page >= pages.length || pages[page] == null) return;
        if (currentPage == PAGE_TERRA && page != PAGE_TERRA) unbindTerra();
        currentPage = page;
        for (int i = 0; i < pages.length; i++) {
            pages[i].setVisibility(i == page ? View.VISIBLE : View.GONE);
        }
        int tab = page == PAGE_ADD ? PAGE_KEYS : page;
        if (tabs != null && tabs.getSelected() != tab) tabs.setSelected(tab, true);
        if (sheetScroll != null) sheetScroll.scrollTo(0, 0);
        if (page == PAGE_KEYS) rebuildKeyList();
        if (page == PAGE_ADD) rebuildAddChips();
        if (page == PAGE_TERRA) bindTerra();
    }

    private LinearLayout newPage() {
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setPadding(dp(18), dp(4), dp(18), dp(14));
        return page;
    }

    /** 主页：左栏运行状态，右栏操作方式与功能入口。 */
    private View buildHomePage() {
        LinearLayout cols = new LinearLayout(this);
        cols.setOrientation(LinearLayout.HORIZONTAL);
        cols.setPadding(dp(18), dp(4), dp(18), dp(14));
        int cardW = Math.min(dp(680), getResources().getDisplayMetrics().widthPixels
                - safeLeft - safeRight - dp(32));
        int statusW = clamp(Math.round(cardW * 0.34f), dp(176), dp(236));
        cols.addView(buildStatusColumn(), new LinearLayout.LayoutParams(statusW,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        View divider = new View(this);
        divider.setBackgroundColor(OverlayTheme.DIVIDER);
        cols.addView(divider, new LinearLayout.LayoutParams(dp(1),
                LinearLayout.LayoutParams.MATCH_PARENT));
        LinearLayout actions = buildActionColumn();
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        actionsLp.leftMargin = dp(18);
        cols.addView(actions, actionsLp);
        return cols;
    }

    /** 左栏：运行状态。 */
    private LinearLayout buildStatusColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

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

    /**
     * 右栏：两列四行——操作方式、悬浮开关、功能入口、退出。
     * 横屏手机只有 360dp 左右高，单列排不下，所以排成 2×4 网格。
     */
    private LinearLayout buildActionColumn() {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        SegmentedView moveSeg = new SegmentedView(this);
        moveSeg.setLabels(new String[]{"按键", "摇杆"}, gameView.getControls().isJoystickMode() ? 1 : 0);
        moveSeg.setOnSelectedListener(index -> {
            gameView.releaseInputs();
            gameView.getControls().applyMovementMode(index == 1 ? "joystick" : "buttons");
        });
        SegmentedView mouseSeg = new SegmentedView(this);
        boolean absolute = "absolute".equals(gameView.getMouseMode());
        mouseSeg.setLabels(new String[]{"相对滑动", "直接定位"}, absolute ? 1 : 0);
        mouseSeg.setOnSelectedListener(index -> {
            String mode = index == 1 ? "absolute" : "relative";
            gameView.applyMouseMode(mode);
            prefs.edit().putString("mouse_mode", mode).apply();
        });
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(modeCell("移动方式", moveSeg), cellLp(false));
        row1.addView(modeCell("鼠标控制", mouseSeg), cellLp(true));
        col.addView(row1, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(62)));

        addGap(col, 10);
        hudToggle = new ToggleView(this);
        hudToggle.setChecked(hudVisible, false);
        hudToggle.setOnCheckedListener(this::setHudVisible);
        keysToggle = new ToggleView(this);
        keysToggle.setChecked(gameView.getControls().getKeysEnabled(), false);
        keysToggle.setOnCheckedListener(checked -> {
            gameView.releaseInputs();
            gameView.getControls().setKeysEnabled(checked);
        });
        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(OverlayUi.switchRow(this, "帧率与内存悬浮窗", hudToggle), cellLp(false));
        row2.addView(OverlayUi.switchRow(this, "显示虚拟按键", keysToggle), cellLp(true));
        col.addView(row2, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(32)));

        addGap(col, 10);
        TextView keys = OverlayUi.button(this, "按键映射", OverlayUi.SECONDARY);
        keys.setOnClickListener(v -> showPage(PAGE_KEYS));
        TextView terracotta = OverlayUi.button(this, "陶瓦联机", OverlayUi.SECONDARY);
        terracotta.setOnClickListener(v -> showPage(PAGE_TERRA));
        TextView softKb = OverlayUi.button(this, "软键盘", OverlayUi.SECONDARY);
        softKb.setOnClickListener(v -> {
            closeControlCenter();
            uiHandler.postDelayed(this::showSoftKeyboard, 220);
        });
        LinearLayout row3 = new LinearLayout(this);
        row3.setOrientation(LinearLayout.HORIZONTAL);
        row3.addView(keys, cellLp(false));
        row3.addView(terracotta, cellLp(true));
        LinearLayout.LayoutParams kbLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        kbLp.leftMargin = dp(12);
        row3.addView(softKb, kbLp);
        col.addView(row3, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));

        addGap(col, 10);
        TextView back = OverlayUi.button(this, "返回启动器", OverlayUi.SECONDARY);
        back.setOnClickListener(v -> openLauncher());
        quitBtn = OverlayUi.button(this, "结束游戏", OverlayUi.DANGER);
        quitBtn.setOnClickListener(v -> onQuitClicked());
        col.addView(buttonRow(back, quitBtn), new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));
        return col;
    }

    /** 「小标题 + 分段控件」一格。 */
    private LinearLayout modeCell(String title, SegmentedView seg) {
        LinearLayout cell = new LinearLayout(this);
        cell.setOrientation(LinearLayout.VERTICAL);
        TextView label = OverlayUi.label(this, title, 12, OverlayTheme.TEXT2, false);
        label.setSingleLine(true);
        cell.addView(label, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(16)));
        addGap(cell, 6);
        cell.addView(seg, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));
        return cell;
    }

    /** 两列网格里的一格：等宽，第二个带左间距。 */
    private LinearLayout.LayoutParams cellLp(boolean second) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f);
        if (second) lp.leftMargin = dp(12);
        return lp;
    }

    private LinearLayout buttonRow(TextView left, TextView right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(left, cellLp(false));
        row.addView(right, cellLp(true));
        return row;
    }

    private void addGap(LinearLayout parent, int gapDp) {
        View gap = new View(this);
        parent.addView(gap, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(gapDp)));
    }

    // ── 操控页：画面 / 映射 / 手柄 ──

    private View buildTunePage() {
        LinearLayout page = newPage();

        LinearLayout display = OverlayUi.groupCard(this, "画面与显示");
        OverlayUi.SliderRow resRow = OverlayUi.sliderRow(this, "游戏分辨率", 50, 100, 5, resPercent, "%",
                v -> resPercent = v,
                v -> {
                    resPercent = clamp(v, 50, 100);
                    prefs.edit().putInt("game_resolution", resPercent).apply();
                    applyResolution();
                });
        addGroupRow(display, resRow.root, 2);

        handleToggle = new ToggleView(this);
        handleToggle.setChecked(showHandle, false);
        handleToggle.setOnCheckedListener(this::setShowHandle);
        addGroupRow(display, OverlayUi.switchRow(this, "显示中控按钮", handleToggle), 4);

        final VirtualControlsView controls = gameView.getControls();
        cursorToggle = new ToggleView(this);
        cursorToggle.setChecked(!controls.getCursorHidden(), false);
        cursorToggle.setOnCheckedListener(checked -> controls.setCursorHidden(!checked));
        addGroupRow(display, OverlayUi.switchRow(this, "显示虚拟鼠标", cursorToggle), 2);

        int curSize = Math.round(controls.getCursorScale() * 100f);
        OverlayUi.SliderRow sizeRow = OverlayUi.sliderRow(this, "虚拟鼠标大小", 50, 200, 10, curSize, "%",
                v -> controls.setCursorScale(v / 100f), null);
        addGroupRow(display, sizeRow.root, 0);

        int curSens = Math.round(gameView.getMouseSensitivity() * 100f);
        OverlayUi.SliderRow sensRow = OverlayUi.sliderRow(this, "虚拟鼠标灵敏度", 20, 300, 10, curSens, "%",
                v -> gameView.configureMouseSensitivity(v), null);
        addGroupRow(display, sensRow.root, 0);
        page.addView(display, matchWrap());

        addGap(page, 10);

        LinearLayout mapping = OverlayUi.groupCard(this, "按键映射");
        int alphaPct = Math.round(controls.getOverlayAlpha() * 100f);
        OverlayUi.SliderRow alphaRow = OverlayUi.sliderRow(this, "映射透明度", 20, 100, 5, alphaPct, "%",
                v -> controls.setOverlayAlpha(v / 100f), null);
        addGroupRow(mapping, alphaRow.root, 2);
        TextView mapHint = OverlayUi.label(this,
                "在「按键」页点按任意按键条目，可修改它发送的键值（改键），也可以单独隐藏或删除。",
                12, OverlayTheme.TEXT3, false);
        mapHint.setLineSpacing(dp(3), 1f);
        addGroupRow(mapping, mapHint, 2);
        page.addView(mapping, matchWrap());

        addGap(page, 10);

        LinearLayout pad = OverlayUi.groupCard(this, "手柄控制");
        padToggle = new ToggleView(this);
        padToggle.setChecked(gameView.getGamepadEnabled(), false);
        padToggle.setOnCheckedListener(checked -> {
            prefs.edit().putBoolean("gamepad_enabled", checked).apply();
            gameView.configureGamepad(checked, padDeadzone, padLookSens);
            toast(checked ? "已启用手柄控制" : "已关闭手柄控制");
        });
        addGroupRow(pad, OverlayUi.switchRow(this, "启用外接手柄", padToggle), 2);

        OverlayUi.SliderRow dzRow = OverlayUi.sliderRow(this, "手柄死区", 5, 40, 1, padDeadzone, "%",
                v -> {
                    padDeadzone = v;
                    gameView.configureGamepad(gameView.getGamepadEnabled(), padDeadzone, padLookSens);
                },
                v -> prefs.edit().putInt("gamepad_deadzone", v).apply());
        addGroupRow(pad, dzRow.root, 0);

        OverlayUi.SliderRow padSensRow = OverlayUi.sliderRow(this, "手柄视角灵敏度", 50, 300, 10, padLookSens, "%",
                v -> {
                    padLookSens = v;
                    gameView.configureGamepad(gameView.getGamepadEnabled(), padDeadzone, padLookSens);
                },
                v -> prefs.edit().putInt("gamepad_sensitivity", v).apply());
        addGroupRow(pad, padSensRow.root, 0);

        TextView padHint = OverlayUi.label(this,
                "左摇杆移动 · 右摇杆转视角/光标 · 十字键方向\nA 跳跃 · B 潜行 · X 攻击 · Y 使用 · LB 丢弃 · RB 背包\nLT 使用 · RT 攻击 · Start 菜单 · Back 聊天",
                12, OverlayTheme.TEXT3, false);
        padHint.setLineSpacing(dp(3), 1f);
        addGroupRow(pad, padHint, 2);
        page.addView(pad, matchWrap());
        return page;
    }

    private void addGroupRow(LinearLayout group, View row, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (topDp > 0) lp.topMargin = dp(topDp);
        group.addView(row, lp);
    }

    private LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    /** 显示 / 隐藏悬浮球（中控按钮）；隐藏后三指轻点屏幕重新唤出中控。 */
    private void setShowHandle(boolean show) {
        showHandle = show;
        prefs.edit().putBoolean("show_handle", show).apply();
        if (handleToggle != null && handleToggle.isChecked() != show) handleToggle.setChecked(show, false);
        if (gameView != null) gameView.setThreeFingerTapEnabled(!show);
        if (!ccOpen && !editing && handle != null) {
            handle.setVisibility(show ? View.VISIBLE : View.GONE);
        }
        if (!show) toast("中控按钮已隐藏，三指轻点屏幕可重新唤出中控");
    }

    private void showSoftKeyboard() {
        if (textInput == null || editing) return;
        textInput.show();
    }

    private void hideSoftKeyboard() {
        if (textInput != null && gameView != null) {
            textInput.hideAndRefocusSurface(gameView.getSurfaceView());
        }
    }

    // ── 按键映射页 ──

    private View buildKeysPage() {
        LinearLayout page = newPage();

        LinearLayout sizeRow = new LinearLayout(this);
        sizeRow.setOrientation(LinearLayout.HORIZONTAL);
        sizeRow.setGravity(Gravity.CENTER_VERTICAL);
        sizeRow.addView(OverlayUi.label(this, "按键大小", 14, OverlayTheme.TEXT, false),
                new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        scaleValue = OverlayUi.label(this, "100%", 13, OverlayTheme.TEXT2, true);
        sizeRow.addView(scaleValue, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        page.addView(sizeRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(24)));
        addGap(page, 2);

        scaleBar = new SeekBar(this);
        scaleBar.setMax(Math.round((VirtualControlsView.MAX_SCALE - VirtualControlsView.MIN_SCALE) * 100));
        scaleBar.setProgressTintList(ColorStateList.valueOf(OverlayTheme.ACCENT));
        scaleBar.setThumbTintList(ColorStateList.valueOf(OverlayTheme.ACCENT));
        scaleBar.setProgressBackgroundTintList(ColorStateList.valueOf(OverlayTheme.TILE_BORDER));
        scaleBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float scale = VirtualControlsView.MIN_SCALE + progress / 100f;
                if (fromUser) gameView.getControls().setGlobalScale(scale);
                scaleValue.setText(Math.round(scale * 100) + "%");
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        page.addView(scaleBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(32)));

        addGap(page, 10);
        LinearLayout tools = new LinearLayout(this);
        tools.setOrientation(LinearLayout.HORIZONTAL);
        TextView add = OverlayUi.chip(this, "新建按键", OverlayUi.PRIMARY);
        add.setOnClickListener(v -> openAddKeyPage());
        TextView move = OverlayUi.chip(this, "调整位置", OverlayUi.SECONDARY);
        move.setOnClickListener(v -> {
            closeControlCenter();
            enterEditMode();
        });
        TextView reset = OverlayUi.chip(this, "恢复默认", OverlayUi.SECONDARY);
        reset.setOnClickListener(v -> {
            gameView.releaseInputs();
            gameView.getControls().resetDefaults();
            rebuildKeyList();
            toast("已恢复默认按键");
        });
        tools.addView(add, new LinearLayout.LayoutParams(0, dp(36), 1f));
        LinearLayout.LayoutParams moveLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        moveLp.leftMargin = dp(8);
        tools.addView(move, moveLp);
        LinearLayout.LayoutParams resetLp = new LinearLayout.LayoutParams(0, dp(36), 1f);
        resetLp.leftMargin = dp(8);
        tools.addView(reset, resetLp);
        page.addView(tools, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(36)));

        addGap(page, 4);
        TextView keyHint = OverlayUi.label(this, "点按任意按键条目可修改它发送的键值（改键）",
                12, OverlayTheme.TEXT3, false);
        page.addView(keyHint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(18)));

        addGap(page, 4);
        keyList = new LinearLayout(this);
        keyList.setOrientation(LinearLayout.VERTICAL);
        page.addView(keyList, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        rebuildKeyList();
        return page;
    }

    /** 按当前按键列表重建按键页的列表（新增 / 删除 / 重置之后调用）。 */
    private void rebuildKeyList() {
        if (keyList == null) return;
        keyList.removeAllViews();
        VirtualControlsView controls = gameView.getControls();
        float scale = controls.getGlobalScale();
        scaleValue.setText(Math.round(scale * 100) + "%");
        scaleBar.setProgress(Math.round((scale - VirtualControlsView.MIN_SCALE) * 100));

        List<VirtualControlsView.Button> buttons = controls.getButtons();
        if (buttons.isEmpty()) {
            keyList.addView(OverlayUi.label(this, "还没有按键。点「新建按键」添加，或点「恢复默认」还原。",
                    13, OverlayTheme.TEXT2, false), new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(48)));
            return;
        }
        for (int i = 0; i < buttons.size(); i++) {
            keyList.addView(buildKeyRow(i), new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        }
    }

    private View buildKeyRow(int index) {
        VirtualControlsView controls = gameView.getControls();
        VirtualControlsView.Button button = controls.getButtons().get(index);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setClickable(true);
        row.setContentDescription("修改按键 " + button.getLabel());
        // 点整行进入改键页（右侧的开关 / 加减 / 删除按钮会自己消费点击，不冲突）
        row.setOnClickListener(v -> openEditKey(index));

        TextView badge = OverlayUi.label(this, button.getLabel(), 12, OverlayTheme.TEXT, true);
        badge.setGravity(Gravity.CENTER);
        badge.setSingleLine(true);
        badge.setBackground(OverlayUi.shape(this, OverlayTheme.TILE, 10, OverlayTheme.TILE_BORDER, 1));
        row.addView(badge, new LinearLayout.LayoutParams(dp(44), dp(30)));

        TextView name = OverlayUi.label(this, TextUtils.isEmpty(button.getDesc())
                ? button.getLabel() : button.getDesc(), 13, OverlayTheme.TEXT, false);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.leftMargin = dp(12);
        row.addView(name, nameLp);

        ToggleView visible = new ToggleView(this);
        visible.setChecked(button.getVisible(), false);
        visible.setOnCheckedListener(checked -> {
            gameView.releaseInputs();
            controls.setButtonVisible(index, checked);
        });
        row.addView(visible, new LinearLayout.LayoutParams(dp(44), dp(24)));

        TextView size = OverlayUi.label(this, Math.round(button.getScale() * 100) + "%",
                12, OverlayTheme.TEXT2, true);
        size.setGravity(Gravity.CENTER);
        TextView minus = OverlayUi.chip(this, "-", OverlayUi.SECONDARY);
        minus.setContentDescription("缩小");
        minus.setOnClickListener(v -> {
            controls.setButtonScale(index, button.getScale() - 0.1f);
            size.setText(Math.round(controls.getButtons().get(index).getScale() * 100) + "%");
        });
        LinearLayout.LayoutParams minusLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        minusLp.leftMargin = dp(10);
        row.addView(minus, minusLp);
        row.addView(size, new LinearLayout.LayoutParams(dp(44), dp(32)));
        TextView plus = OverlayUi.chip(this, "+", OverlayUi.SECONDARY);
        plus.setContentDescription("放大");
        plus.setOnClickListener(v -> {
            controls.setButtonScale(index, button.getScale() + 0.1f);
            size.setText(Math.round(controls.getButtons().get(index).getScale() * 100) + "%");
        });
        row.addView(plus, new LinearLayout.LayoutParams(dp(32), dp(32)));

        TextView delete = OverlayUi.chip(this, "删除", OverlayUi.DANGER);
        delete.setOnClickListener(v -> {
            gameView.releaseInputs();
            controls.removeButton(index);
            rebuildKeyList();
        });
        LinearLayout.LayoutParams deleteLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32));
        deleteLp.leftMargin = dp(10);
        row.addView(delete, deleteLp);
        return row;
    }

    // ── 新建按键页 ──

    private View buildAddPage() {
        LinearLayout page = newPage();

        // 顶行：返回 + 标题 + 类型切换
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView back = OverlayUi.chip(this, "‹ 返回", OverlayUi.SECONDARY);
        back.setOnClickListener(v -> showPage(PAGE_KEYS));
        top.addView(back, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)));
        addTitle = OverlayUi.label(this, "新建按键", 15, OverlayTheme.TEXT, true);
        addTitle.setSingleLine(true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.leftMargin = dp(10);
        top.addView(addTitle, titleLp);
        View spacer = new View(this);
        top.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));
        addTypeSeg = new SegmentedView(this);
        addTypeSeg.setLabels(new String[]{"键盘", "鼠标"}, 0);
        addTypeSeg.setOnSelectedListener(index -> {
            addType = index;
            addKey = -1;
            addMouse = -1;
            addScroll = 0;
            addLabel = "";
            rebuildAddChips();
        });
        top.addView(addTypeSeg, new LinearLayout.LayoutParams(dp(168), dp(36)));
        page.addView(top, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(36)));

        addGap(page, 10);

        // 候选按键：单独滚动，占满中间剩下的高度
        addChipScroll = new ScrollView(this);
        addChipScroll.setVerticalScrollBarEnabled(false);
        addChipScroll.setOverScrollMode(View.OVER_SCROLL_NEVER);
        addChipScroll.setVerticalFadingEdgeEnabled(true);
        addChipScroll.setFadingEdgeLength(dp(14));
        addChipBox = new LinearLayout(this);
        addChipBox.setOrientation(LinearLayout.VERTICAL);
        addChipScroll.addView(addChipBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        page.addView(addChipScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)));
        applyAddChipsHeight();

        addGap(page, 10);

        // 底行：自定义键码 + 大小 + 添加
        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        bottom.addView(OverlayUi.label(this, "键码", 13, OverlayTheme.TEXT2, false),
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));
        addCodeInput = OverlayUi.input(this, "自定义 GLFW 键码，可留空");
        addCodeInput.setInputType(InputType.TYPE_CLASS_NUMBER);
        LinearLayout.LayoutParams codeLp = new LinearLayout.LayoutParams(0, dp(40), 1f);
        codeLp.leftMargin = dp(8);
        bottom.addView(addCodeInput, codeLp);

        TextView sizeLabel = OverlayUi.label(this, "大小", 13, OverlayTheme.TEXT2, false);
        LinearLayout.LayoutParams sizeLabelLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sizeLabelLp.leftMargin = dp(14);
        bottom.addView(sizeLabel, sizeLabelLp);
        TextView minus = OverlayUi.chip(this, "-", OverlayUi.SECONDARY);
        minus.setContentDescription("缩小");
        addSizeValue = OverlayUi.label(this, "100%", 13, OverlayTheme.TEXT, true);
        addSizeValue.setGravity(Gravity.CENTER);
        TextView plus = OverlayUi.chip(this, "+", OverlayUi.SECONDARY);
        plus.setContentDescription("放大");
        minus.setOnClickListener(v -> {
            addScale = Math.max(VirtualControlsView.MIN_SCALE, addScale - 0.1f);
            addSizeValue.setText(Math.round(addScale * 100) + "%");
        });
        plus.setOnClickListener(v -> {
            addScale = Math.min(VirtualControlsView.MAX_SCALE, addScale + 0.1f);
            addSizeValue.setText(Math.round(addScale * 100) + "%");
        });
        LinearLayout.LayoutParams minusLp = new LinearLayout.LayoutParams(dp(32), dp(32));
        minusLp.leftMargin = dp(8);
        bottom.addView(minus, minusLp);
        bottom.addView(addSizeValue, new LinearLayout.LayoutParams(dp(48), dp(32)));
        bottom.addView(plus, new LinearLayout.LayoutParams(dp(32), dp(32)));

        addConfirm = OverlayUi.button(this, "添加", OverlayUi.PRIMARY);
        addConfirm.setOnClickListener(v -> confirmAddKey());
        LinearLayout.LayoutParams confirmLp = new LinearLayout.LayoutParams(dp(96), dp(40));
        confirmLp.leftMargin = dp(14);
        bottom.addView(addConfirm, confirmLp);
        page.addView(bottom, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));
        return page;
    }

    /** 候选按键区占满内容区剩下的高度；键盘弹出后地方不够就先收起来。 */
    private void applyAddChipsHeight() {
        if (addChipScroll == null) return;
        int h = currentMaxContentH() - dp(ADD_FIXED_DP);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) addChipScroll.getLayoutParams();
        if (h < dp(56)) {
            if (addChipScroll.getVisibility() != View.GONE) addChipScroll.setVisibility(View.GONE);
        } else {
            if (addChipScroll.getVisibility() != View.VISIBLE) addChipScroll.setVisibility(View.VISIBLE);
            if (lp.height != h) {
                lp.height = h;
                addChipScroll.setLayoutParams(lp);
            }
        }
    }

    /** 按当前类型（键盘 / 鼠标）重建候选按键。 */
    private void rebuildAddChips() {
        if (addChipBox == null) return;
        addChipBox.removeAllViews();
        selectedChip = null;
        Object[][] chips = addType == 0 ? KEY_CHIPS : MOUSE_CHIPS;
        int perRow = addType == 0 ? 12 : 5;
        LinearLayout row = null;
        for (int i = 0; i < chips.length; i++) {
            if (i % perRow == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, dp(30));
                if (i > 0) rowLp.topMargin = dp(4);
                addChipBox.addView(row, rowLp);
            }
            final Object[] spec = chips[i];
            TextView chip = new TextView(this);
            chip.setText((String) spec[0]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setTextColor(OverlayTheme.TEXT);
            chip.setBackground(OverlayUi.shape(this, OverlayTheme.TILE, 9, OverlayTheme.TILE_BORDER, 1));
            chip.setOnClickListener(v -> selectAddChip(chip, spec));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            if (i % perRow != 0) lp.leftMargin = dp(5);
            row.addView(chip, lp);
        }
        if (addChipScroll != null) addChipScroll.scrollTo(0, 0);
    }

    private void selectAddChip(TextView chip, Object[] spec) {
        if (selectedChip != null) {
            selectedChip.setBackground(OverlayUi.shape(this, OverlayTheme.TILE, 9,
                    OverlayTheme.TILE_BORDER, 1));
            selectedChip.setTextColor(OverlayTheme.TEXT);
        }
        selectedChip = chip;
        chip.setBackground(OverlayUi.shape(this, OverlayTheme.ACCENT, 9, 0, 0));
        chip.setTextColor(OverlayTheme.ACCENT_ON);
        addLabel = (String) spec[0];
        if (addType == 0) {
            addKey = (Integer) spec[1];
            addMouse = -1;
            addScroll = 0;
        } else {
            addMouse = (Integer) spec[1];
            addScroll = (Integer) spec[2];
            addKey = -1;
        }
    }

    private void openAddKeyPage() {
        addEditIndex = -1;
        addType = 0;
        addKey = -1;
        addMouse = -1;
        addScroll = 0;
        addLabel = "";
        addScale = 1f;
        if (addTitle != null) addTitle.setText("新建按键");
        if (addConfirm != null) addConfirm.setText("添加");
        if (addTypeSeg != null) addTypeSeg.setSelected(0, false);
        if (addSizeValue != null) addSizeValue.setText("100%");
        if (addCodeInput != null) addCodeInput.setText("");
        rebuildAddChips();
        showPage(PAGE_ADD);
    }

    /** 修改已有按键发送的键值：打开新建页并带回填原来的类型、大小。 */
    private void openEditKey(int index) {
        List<VirtualControlsView.Button> list = gameView.getControls().getButtons();
        if (index < 0 || index >= list.size()) return;
        VirtualControlsView.Button b = list.get(index);
        addEditIndex = index;
        addType = (b.getMouseButton() >= 0 || b.getScroll() != 0) ? 1 : 0;
        addKey = b.getGlfwKey();
        addMouse = b.getMouseButton();
        addScroll = b.getScroll();
        addLabel = b.getLabel();
        addScale = b.getScale();
        if (addTitle != null) addTitle.setText("修改按键");
        if (addConfirm != null) addConfirm.setText("保存");
        if (addTypeSeg != null) addTypeSeg.setSelected(addType, false);
        if (addSizeValue != null) addSizeValue.setText(Math.round(addScale * 100) + "%");
        if (addCodeInput != null) addCodeInput.setText("");
        rebuildAddChips();
        showPage(PAGE_ADD);
    }

    private void confirmAddKey() {
        int key = -1;
        int mouse = -1;
        int scroll = 0;
        String label;
        String desc;
        boolean editingKey = addEditIndex >= 0 && addEditIndex < gameView.getControls().getButtons().size();
        if (addType == 0) {
            String codeText = addCodeInput.getText().toString().trim();
            if (!codeText.isEmpty()) {
                try {
                    key = Integer.parseInt(codeText);
                } catch (NumberFormatException e) {
                    toast("键码必须是数字");
                    return;
                }
                if (key < 0 || key > 511) {
                    toast("键码范围 0 ~ 511");
                    return;
                }
                label = "K" + key;
                desc = "键盘 · 键码 " + key;
            } else if (addKey >= 0) {
                key = addKey;
                label = addLabel;
                desc = "键盘 · " + addLabel;
            } else if (editingKey && gameView.getControls().getButtons().get(addEditIndex).getGlfwKey() >= 0) {
                // 改键时没重新选，保留原来的键值
                VirtualControlsView.Button old = gameView.getControls().getButtons().get(addEditIndex);
                key = old.getGlfwKey();
                label = old.getLabel();
                desc = old.getDesc();
            } else {
                toast("请先选择一个按键");
                return;
            }
        } else {
            if (addMouse < 0 && addScroll == 0) {
                if (editingKey) {
                    VirtualControlsView.Button old = gameView.getControls().getButtons().get(addEditIndex);
                    if (old.getMouseButton() >= 0 || old.getScroll() != 0) {
                        mouse = old.getMouseButton();
                        scroll = old.getScroll();
                        label = old.getLabel();
                        desc = old.getDesc();
                    } else {
                        toast("请先选择一个鼠标按键");
                        return;
                    }
                } else {
                    toast("请先选择一个鼠标按键");
                    return;
                }
            } else {
                mouse = addMouse;
                scroll = addScroll;
                label = addLabel;
                desc = "鼠标 · " + addLabel;
            }
        }
        VirtualControlsView.Glyph glyph = mouse == 0 ? VirtualControlsView.Glyph.MOUSE_LEFT
                : mouse == 1 ? VirtualControlsView.Glyph.MOUSE_RIGHT
                : VirtualControlsView.Glyph.LETTER;
        gameView.releaseInputs();
        if (editingKey) {
            gameView.getControls().updateButton(addEditIndex, label, desc, key, mouse, scroll, glyph);
            gameView.getControls().setButtonScale(addEditIndex, addScale);
            addEditIndex = -1;
            addCodeInput.setText("");
            addCodeInput.clearFocus();
            toast("已修改「" + label + "」");
        } else {
            VirtualControlsView.Button button = new VirtualControlsView.Button(
                    "c" + System.currentTimeMillis(), label, desc, 24f, key, mouse, scroll, glyph);
            button.setScale(addScale);
            gameView.getControls().addButton(button);
            addCodeInput.setText("");
            addCodeInput.clearFocus();
            toast("已添加「" + label + "」，在「调整位置」里拖动摆放");
        }
        hideSoftKeyboard();
        showPage(PAGE_KEYS);
    }

    // ── 陶瓦联机页 ──

    private View buildTerraPage() {
        LinearLayout page = newPage();

        LinearLayout statusRow = new LinearLayout(this);
        statusRow.setOrientation(LinearLayout.HORIZONTAL);
        statusRow.setGravity(Gravity.CENTER_VERTICAL);
        statusRow.addView(OverlayUi.label(this, "联机状态", 13, OverlayTheme.TEXT2, false),
                new LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT));
        terraStatus = OverlayUi.label(this, "未连接", 15, OverlayTheme.TEXT, true);
        statusRow.addView(terraStatus, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        page.addView(statusRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(28)));

        LinearLayout roomRow = new LinearLayout(this);
        roomRow.setOrientation(LinearLayout.HORIZONTAL);
        roomRow.setGravity(Gravity.CENTER_VERTICAL);
        roomRow.addView(OverlayUi.label(this, "房间码", 13, OverlayTheme.TEXT2, false),
                new LinearLayout.LayoutParams(dp(64), LinearLayout.LayoutParams.WRAP_CONTENT));
        terraRoom = OverlayUi.label(this, "—", 15, OverlayTheme.ACCENT, true);
        terraRoom.setSingleLine(true);
        terraRoom.setEllipsize(TextUtils.TruncateAt.MIDDLE);
        roomRow.addView(terraRoom, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        terraCopyBtn = OverlayUi.chip(this, "复制", OverlayUi.SECONDARY);
        terraCopyBtn.setOnClickListener(v -> copyRoomCode());
        roomRow.addView(terraCopyBtn, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(32)));
        page.addView(roomRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(40)));

        TextView hint = OverlayUi.label(this,
                "房主先创建房间并进入世界，好友输入房间码即可加入。联机期间请保持游戏在前台。",
                12, OverlayTheme.TEXT2, false);
        hint.setLineSpacing(dp(3), 1f);
        page.addView(hint, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        addGap(page, 14);
        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setOrientation(LinearLayout.HORIZONTAL);
        terraHostBtn = OverlayUi.button(this, "创建房间", OverlayUi.PRIMARY);
        terraHostBtn.setOnClickListener(v -> onTerraHost());
        terraStopBtn = OverlayUi.button(this, "断开连接", OverlayUi.DANGER);
        terraStopBtn.setOnClickListener(v -> onTerraStop());
        hostRow.addView(terraHostBtn, new LinearLayout.LayoutParams(0, dp(44), 1f));
        LinearLayout.LayoutParams stopLp = new LinearLayout.LayoutParams(0, dp(44), 1f);
        stopLp.leftMargin = dp(10);
        hostRow.addView(terraStopBtn, stopLp);
        page.addView(hostRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));

        addGap(page, 10);
        LinearLayout joinRow = new LinearLayout(this);
        joinRow.setOrientation(LinearLayout.HORIZONTAL);
        joinRow.setGravity(Gravity.CENTER_VERTICAL);
        terraCode = OverlayUi.input(this, "输入房间码");
        joinRow.addView(terraCode, new LinearLayout.LayoutParams(0, dp(44), 1f));
        terraJoinBtn = OverlayUi.button(this, "加入房间", OverlayUi.SECONDARY);
        terraJoinBtn.setOnClickListener(v -> onTerraJoin());
        LinearLayout.LayoutParams joinLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, dp(44));
        joinLp.leftMargin = dp(10);
        joinRow.addView(terraJoinBtn, joinLp);
        page.addView(joinRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));

        addGap(page, 10);
        terraBusy = OverlayUi.label(this, "", 12, OverlayTheme.TEXT3, false);
        page.addView(terraBusy, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(18)));
        renderTerra();
        return page;
    }

    private void bindTerra() {
        if (terra == null) {
            terra = new TerracottaClient(this, new TerracottaClient.Listener() {
                @Override
                public void onServiceState(boolean connected) {
                    if (!connected) {
                        terraWorking = false;
                        terraBusy.setText("联机服务未连接，请返回启动器后重试");
                        renderTerra();
                    } else {
                        terraBusy.setText("");
                    }
                }

                @Override
                public void onStatus(JSONObject status) {
                    terraState = status;
                    renderTerra();
                }

                @Override
                public void onVpnRequest() {
                    requestVpn();
                }

                @Override
                public void onResult(int action, JSONObject result) {
                    terraWorking = false;
                    String error = result.optString("error", "");
                    if (!error.isEmpty()) {
                        terraBusy.setText("失败：" + error);
                        toast(error);
                    } else if (action == TerracottaService.MSG_HOST) {
                        terraBusy.setText("房间已创建，把房间码发给好友即可");
                    } else if (action == TerracottaService.MSG_JOIN) {
                        terraBusy.setText("已加入房间");
                        terraCode.setText("");
                        terraCode.clearFocus();
                    } else {
                        terraBusy.setText("已断开");
                    }
                    terra.requestStatus();
                    renderTerra();
                }
            });
        }
        terra.bind();
    }

    private void unbindTerra() {
        if (terra != null) terra.unbind();
    }

    private void onTerraHost() {
        if (terra == null || !terra.isConnected()) {
            toast("联机服务未连接");
            return;
        }
        terraWorking = true;
        terraBusy.setText("正在创建房间…");
        renderTerra();
        terra.host(playerName());
    }

    private void onTerraJoin() {
        String code = terraCode.getText().toString().trim();
        if (code.isEmpty()) {
            toast("请输入房间码");
            return;
        }
        if (terra == null || !terra.isConnected()) {
            toast("联机服务未连接");
            return;
        }
        terraWorking = true;
        terraBusy.setText("正在加入房间…");
        renderTerra();
        terra.join(code, playerName());
    }

    private void onTerraStop() {
        if (terra == null || !terra.isConnected()) return;
        terraWorking = true;
        terraBusy.setText("正在断开…");
        renderTerra();
        terra.stop();
    }

    /** 房间创建 / 加入需要 VPN 授权时，在游戏界面上直接弹授权框，不把用户切回启动器。 */
    private void requestVpn() {
        try {
            Intent prepare = VpnService.prepare(this);
            if (prepare == null) {
                terra.vpnResult(true);
            } else {
                startActivityForResult(prepare, REQ_VPN);
            }
        } catch (Throwable t) {
            terra.vpnResult(false);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN && terra != null) {
            terra.vpnResult(resultCode == RESULT_OK);
        }
    }

    private void renderTerra() {
        if (terraStatus == null) return;
        boolean running = terraState.optBoolean("running", false);
        boolean connected = terraState.optBoolean("connected", false);
        String state = terraState.optString("state", "idle");
        String room = terraState.optString("room", "");
        String text;
        if ("exception".equals(state)) text = "连接异常";
        else if ("host-ok".equals(state)) text = "房间已创建";
        else if ("guest-ok".equals(state)) text = "已加入房间";
        else if ("scanning".equals(state)) text = "正在创建房间…";
        else if (running) text = "正在连接…";
        else text = "未连接";
        terraStatus.setText(text);
        terraStatus.setTextColor("exception".equals(state) ? OverlayTheme.DANGER
                : connected ? OverlayTheme.SUCCESS : OverlayTheme.TEXT);
        terraRoom.setText(room.isEmpty() ? "—" : room);
        terraCopyBtn.setVisibility(room.isEmpty() ? View.GONE : View.VISIBLE);
        setButtonEnabled(terraHostBtn, !terraWorking);
        setButtonEnabled(terraJoinBtn, !terraWorking);
        setButtonEnabled(terraStopBtn, !terraWorking && running);
    }

    private static void setButtonEnabled(TextView button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.45f);
    }

    private void copyRoomCode() {
        String room = terraState.optString("room", "");
        if (room.isEmpty()) return;
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("room", room));
                toast("房间码已复制");
            }
        } catch (Throwable ignored) {}
    }

    /** 联机用的玩家名：取游戏启动参数里的 --username。 */
    private String playerName() {
        if (request == null) return "";
        List<String> args = request.getGameArgs();
        for (int i = 0; i + 1 < args.size(); i++) {
            if ("--username".equals(args.get(i))) return args.get(i + 1);
        }
        return "";
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    // ── 运行数据 ──

    /**
     * 真实帧率：FpsHook 在游戏每次 glfwSwapBuffers 后把「累计帧数 + nanoTime」写进 wsl_stats.bin，
     * 这里每次刷新时读出来按两次采样的差值算 FPS；游戏没出帧（加载完 / 切后台）就显示「—」。
     */
    private void updateRealFps() {
        if (fpsStatsFile == null || !fpsStatsFile.isFile() || fpsStatsFile.length() < 16) {
            fpsValid = false;
            fps = 0;
            return;
        }
        try (RandomAccessFile raf = new RandomAccessFile(fpsStatsFile, "r")) {
            long frames = raf.readLong();
            long nanos = raf.readLong();
            if (frames < 0 || nanos <= 0) {
                fpsValid = false;
                return;
            }
            if (fpsPrevFrames >= 0 && frames > fpsPrevFrames && nanos > fpsPrevNanos) {
                double dt = (nanos - fpsPrevNanos) / 1e9;
                if (dt > 0.05) {
                    double inst = (frames - fpsPrevFrames) / dt;
                    // 轻度平滑，避免一秒钟里帧数抖动导致数字乱跳
                    fps = fps > 0 && fpsValid ? fps * 0.35 + inst * 0.65 : inst;
                    fpsValid = true;
                }
            } else if (fpsPrevFrames >= 0 && frames == fpsPrevFrames) {
                // 这一段没有任何新帧：游戏暂停 / 卡住 / 已退到后台
                fpsValid = false;
                fps = 0;
            }
            fpsPrevFrames = frames;
            fpsPrevNanos = nanos;
        } catch (Throwable t) {
            fpsValid = false;
            fps = 0;
        }
    }

    private void refreshStats() {
        updateRealFps();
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
        String fpsText = fpsValid ? String.format(Locale.US, "%.0f", fps) : "—";
        if (ccOpen && fpsValue != null) {
            fpsValue.setText(fpsText);
            gameMemValue.setText(formatSize(pssMb));
            sysMemValue.setText(formatSize(availMb) + " / " + formatSize(totalMb));
            limitValue.setText(limitMb > 0 ? formatSize(limitMb) : "—");
            float fraction = limitMb > 0 ? pssMb / limitMb : 0f;
            meter.setFraction(fraction);
            meter.setColor(fraction > 0.9f ? OverlayTheme.DANGER
                    : fraction > 0.75f ? OverlayTheme.WARNING : OverlayTheme.ACCENT);
        }
        if (hudVisible) {
            hud.setText(String.format(Locale.US, "FPS %s · 内存 %s / %s", fpsText, formatSize(pssMb),
                    formatSize(limitMb > 0 ? limitMb : totalMb)));
        }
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
        editing = true;
        handle.setVisibility(View.GONE);
        if (hud != null) hud.setVisibility(View.GONE);
        editBar.setVisibility(View.VISIBLE);
        editBar.setAlpha(0f);
        editBar.animate().alpha(1f).setDuration(160).start();
    }

    private void leaveEditMode() {
        gameView.getControls().savePositions();
        gameView.setEditMode(false);
        editing = false;
        if (editBar != null) editBar.setVisibility(View.GONE);
        handle.setVisibility(showHandle ? View.VISIBLE : View.GONE);
        if (hud != null) hud.setVisibility(hudVisible ? View.VISIBLE : View.GONE);
    }

    private LinearLayout buildEditBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackground(OverlayUi.shape(this, OverlayTheme.PANEL, 22, OverlayTheme.PANEL_BORDER, 1));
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
        if (textInput != null && textInput.isShowing()) {
            hideSoftKeyboard();
        } else if (ccOpen) {
            if (currentPage == PAGE_ADD) showPage(PAGE_KEYS);
            else closeControlCenter();
        } else if (editing) {
            leaveEditMode();
        } else {
            quitGame("已结束游戏");
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // 外接手柄按键：开启手柄控制时转成 GLFW 键 / 鼠标键发给游戏
        if (gameView != null && gameView.handleGamepadKeyEvent(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent ev) {
        // 外接手柄摇杆 / 扳机
        if (gameView != null && gameView.handleGamepadMotionEvent(ev)) return true;
        return super.dispatchGenericMotionEvent(ev);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersiveFullscreen();
    }

    @Override
    protected void onStart() {
        super.onStart();
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_VISIBLE, 1); } catch (Throwable ignored) {}
    }

    @Override
    protected void onResume() {
        super.onResume();
        applyImmersiveFullscreen();
        // 从启动器切回游戏时恢复窗口焦点，否则触控/鼠标事件会被游戏忽略
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_HOVERED, 1); } catch (Throwable ignored) {}
        // 回到前台重新采样真实帧率
        fpsPrevFrames = -1;
        fpsPrevNanos = 0;
    }

    @Override
    protected void onPause() {
        try { CallbackBridge.nativeSetWindowAttrib(GLFW_HOVERED, 0); } catch (Throwable ignored) {}
        if (gameView != null) gameView.releaseInputs();
        if (textInput != null) textInput.hide();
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
        unbindTerra();
        try { sendBroadcast(new Intent(ACTION_GAME_EXITED)); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    /** 不结束游戏，只把启动器任务切回前台。 */
    private void openLauncher() {
        try {
            Intent it = new Intent(this, MainActivity.class);
            // MainActivity 与 GameActivity 同在该任务栈中：用 reorder 把它提到前台，保留游戏不被销毁
            it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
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
        private int maxHeight;

        MaxHeightScrollView(android.content.Context context, int maxHeight) {
            super(context);
            this.maxHeight = Math.max(0, maxHeight);
        }

        void setMaxHeight(int value) {
            int v = Math.max(0, value);
            if (v != maxHeight) {
                maxHeight = v;
                requestLayout();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(maxHeight, MeasureSpec.AT_MOST));
        }
    }
}
