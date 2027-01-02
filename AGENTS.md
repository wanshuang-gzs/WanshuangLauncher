# 接手说明（Android 自研启动内核）

> 这份文件写给下一个接手这个仓库的 agent。先读这一页，再改代码。

## 一句话现状

晚霜启动器 Android 版正在从「ZalithLauncher2 2.8.2 套壳」迁移到**自研启动内核**。
迁移工作在本地分支 `feat/self-kernel`，**未推送 GitHub**（机主明确要求：推送/合并前先问他）。
当前状态（2027-01-01 晚，真机 iQOO 15 验证过）：1.20.1 与 1.21.11 都能启动到标题界面、菜单点击正常、能进世界；
游戏内覆盖层（虚拟按键 / 悬浮球 / 中控中心）已重做并装机。**上面这些改动全部还没提交 git。**

## 分支与提交

- 工作分支：`feat/self-kernel`，相对 `origin/main` 领先 7 个提交：
  - `2ab6165` docs: AGENTS.md 补充游戏内 UI 重做说明与自测清单
  - `90fa829` 游戏内 UI 重做：去顶栏、玻璃键帽虚拟按键、居中中控卡片
  - `93d10a3` AGENTS.md 交接说明
  - `2e3a024` 中控中心、摇杆/按键切换、鼠标模式、陶瓦快捷入口；渲染器可切 gl4es/LTW
  - `853a8d9` wslcore 接管 JREUtils 基础桥（chdir/dlopen/setLdLibraryPath），补齐 libterracotta.so
  - `d111c50` 自研 `libwslcore.so` JVM 宿主（替换 pojavexec 的 launchJVM）
  - `448bdc5` 接入运行层 runtime 模块，自研内核首批编译打通
  - `76a8b8d` 合并 origin/main
- **未提交的工作区改动**（`git status` 可见）：`GameActivity.java`、`InputSender.kt`、`GameSurfaceView.kt`、
  `GameContainerView.kt`、`VirtualControlsView.kt`、`OverlayTheme.kt`、`GameLauncher.kt`、`NativeEnv.kt`、`wslcore.c`、
  `Shell.java`、`Api.java`、`renderer.js`、`TerracottaBridge.java`、新增 `TitleBranding.java` / `TerracottaService.java` /
  `TerracottaClient.java` / `ui/ToggleView.java` 等。
- `aa0b53a` 是之前 Capy 会话留下的孤儿检查点（无分支），`feat/self-kernel` 就是基于它恢复的。
- 桌面端（Electron，根目录 `main.js` / `src/`）没有动过。

## 架构与启动链路

```
MainActivity(WebView UI, 主进程)
  → Launch.start(cfg)                        [app/src/main/java/com/wanshuang/launcher/Launch.java]
  → Shell.launch() 组装参数与 classpath      [Shell.java]
  → Intent 拉起 GameActivity(:game 进程)     [GameActivity.java]
  → GameLauncher.start() (runtime 模块)      [runtime/.../GameLauncher.kt]
  → VMLauncher.launchJVM(args)               [runtime/.../com/oracle/dalvik/VMLauncher.java]
  → libwslcore.so (JNI_CreateJavaVM → 调用主类) [runtime/src/main/cpp/wslcore.c]
  → libpojavexec.so (Surface 绑定 / GLFW 桩 / Logger / CallbackBridge 输入桥)
```

- 渲染器：启动器设置的 `renderer` 字段 → `gl4es` 用 `libgl4es_114.so`，`nggl4es`(Krypton) 用 `libltw.so`，
  `mobileglues` 用 `libmobileglues.so`（`GameLauncher.kt` 分支 + `NativeEnv.kt` 里 `POJAVEXEC_EGL=libmobileglues.so`）。
  **1.20.1 与 1.21.11 现在都走 MobileGlues V2.0.1.1**（11,524,835 字节，
  sha256 `63dce6e928b4089f3efcac972bd930efe508fa7ea9ca8ead5d6900bcbd6f76a0`，从 MobileGL-Dev/MobileGlues-release 的 APK 里取）。
- `libpojavexec.so`、`libmobileglues.so` 等第三方运行层原生库以本地预编译件形式存在，不入库。

## 目录速查（都在 `android/` 下）

| 路径 | 说明 |
|---|---|
| `app/src/main/java/com/wanshuang/launcher/` | 功能层 Java（下载、版本、加载器、整合包、账号、联机、中控等） |
| `app/src/main/java/com/wanshuang/launcher/GameActivity.java` | `:game` 进程界面：Surface + 虚拟按键层 + 顶部居中悬浮球 + **中控中心** |
| `app/src/main/java/com/wanshuang/launcher/TitleBranding.java` | 标题页左下角品牌补丁（v2：`<版本>/wanshuang launcher`，去掉「已修改」后缀） |
| `app/src/main/java/com/wanshuang/launcher/ui/` | 游戏内覆盖层控件：`OverlayUi`、`SegmentedView`、`MeterView`、`LogoMarkView`、`CloseIconView`、`ToggleView` |
| `app/src/main/assets/ui/` | WebView 前端（首页、版本、资源中心、联机等），由主进程加载 |
| `runtime/src/main/java/com/wanshuang/runtime/` | 自研运行层 Kotlin：GameLauncher/JreInstaller/NativeEnv/VirtualControlsView/GameContainerView/GameSurfaceView/InputSender/OverlayTheme… |
| `runtime/src/main/java/com/oracle/dalvik/VMLauncher.java` | JVM 启动入口，加载 `wslcore`，支持 `-jar` 展开 |
| `runtime/src/main/java/net/kdt/pojavlaunch/`、`org/lwjgl/glfw/CallbackBridge.java` | 开源运行层 JNI 签名桥接桩 |
| `runtime/src/main/cpp/wslcore.c` | 自研 JNI：launchJVM（JNI_CreateJavaVM）、JREUtils.chdir/dlopen/setLdLibraryPath、CallbackBridge 输入桥覆盖 |
| `runtime/src/main/cpp/compat.c` | 堆标签兼容（mallopt） |
| `runtime/src/main/assets/components/` | 内置 JRE(8/17/21)、lwjgl-glfw-classes.jar（**不入库**，本机 141MB） |
| `runtime/src/main/jniLibs/arm64-v8a/` | 原生 .so（pojavexec/gl4es/ltw/mobileglues/terracotta/wslcore…，**不入库**） |
| `build-shell.sh` | 本地 Gradle 构建包装脚本（离线） |
| `README.md` | 面向机主的说明 |

## 本机构建（Windows）

工程路径含中文（`C:\Users\Admin（无密码）\...`），已做两处适配：`gradle.properties` 里
`android.overridePathCheck=true`；Gradle 的 CMake/Ninja 在中文路径会失败，所以原生库改用 NDK clang 手编。
本机没有 Bash 工具，命令行用 PowerShell（控制台先 `[Console]::OutputEncoding=[System.Text.Encoding]::UTF8`）。

```powershell
$env:JAVA_HOME='D:/jdk17'; $env:ANDROID_HOME='D:/android-sdk'; $env:GRADLE_USER_HOME='D:/gradle'
& 'D:/Android/gradle-8.9/bin/gradle.bat' --offline -p '<仓库>\android' :app:assembleDebug --console=plain
# 产物: android/app/build/outputs/apk/debug/app-debug.apk (~138MB)
```

原生库重编（改 `wslcore.c` / `compat.c` 后必须做，产物放回 jniLibs）：

```bash
NDK='D:/android-sdk/ndk/25.2.9519653/toolchains/llvm/prebuilt/windows-x86_64/bin'
SYS='D:/android-sdk/ndk/25.2.9519653/toolchains/llvm/prebuilt/windows-x86_64/sysroot'
$NDK/clang.exe --target=aarch64-linux-android26 --sysroot="$SYS" -shared -fPIC -O2 \
  -o android/runtime/src/main/jniLibs/arm64-v8a/libwslcore.so \
  android/runtime/src/main/cpp/wslcore.c -llog -ldl
$NDK/clang.exe --target=aarch64-linux-android26 --sysroot="$SYS" -shared -fPIC -O2 \
  -o android/runtime/src/main/jniLibs/arm64-v8a/libwanshuang_compat.so \
  android/runtime/src/main/cpp/compat.c -llog
```

注意：`libterracotta.so` 之前从 `D:/minecraft-launcher/android/app/src/main/jniLibs/arm64-v8a/` 拷来；
`D:/wanshuang-android`（旧 Kotlin 试验工程）已被机主移到回收站，runtime 源码已复制进本仓库。

## 真机测试（这台机器上有一台 iQOO 15 / V2505A，Android 16，arm64，3168×1440，density 4.0）

- adb：`D:/android-sdk/platform-tools/adb.exe`，序列号 `10AG2300HJ0063U`。设备偶尔掉线，重新 `adb devices` 等它回来。
- 已安装包的 `versionName=v1.3.6-android.1`，包名 `com.wanshuang.launcher`；主进程 `.MainActivity`，游戏 `.GameActivity`（`:game` 进程）。
- **安装会被 vivo 超级守护拦截**：`adb install -r` 可能弹 `PackageInterceptActivity` → 点「授权本次安装」(500,1305)
  → vivo 账号验证页输机主密码 → 点「验证」。密码向机主索取，**不要写进仓库或脚本**。
  短时间内连续安装（上一轮授权还没过期）不会弹窗，`adb install -r` 直接 `Success`。
- 已开启 WebView 远程调试（`MainActivity` 里 `WebView.setWebContentsDebuggingEnabled(true)`，正式发版前应去掉）。
  调试桥：`adb forward tcp:9222 localabstract:webview_devtools_remote_<主进程pid>`，再 `node cdp.mjs "<JS>"`
  （脚本不在仓库里；选版本 `$(''verSelect'').value='1.21.11'; dispatchEvent(new Event(''change''))`，启动 `doLaunchAnon()`）。
  **注意**：启动器页面起来后要十几秒才把版本列表填进 `verSelect`；列表还是空时 `doLaunchAnon()` 什么也不做。
- 游戏内日志：`/sdcard/Android/data/com.wanshuang.launcher/files/.minecraft/logs/wsl-launcher.log`、`logs/latest.log`；
  崩溃报告：同目录 `crash-reports/crash-*.txt`。
  这些路径用 `adb shell cat/tail/grep` 读，**不要加 `run-as`**（会 Permission denied）；
  `/proc/<pid>/maps`、`/proc/<pid>/mem` 和 `shared_prefs` 则必须 `run-as com.wanshuang.launcher`。
- 截图：`adb exec-out screencap -p > x.png`（3168×1440）；注入：`adb shell input tap|swipe|motionevent DOWN|MOVE|UP x y`。

## 已完成并验证（真机，2027-01-01）

- 自研 `libwslcore.so` 的 `VMLauncher.launchJVM`：1.20.1 / 1.21.11 都能到标题界面。
- **1.20.1 进世界崩溃已修**：原因是 `libpojavexec.so` 的 `nativeSetGrabbing` / `nativeClipboard` 在 JNI 栈里
  `DetachCurrentThread`；`wslcore.c` 用 `JNI_OnLoad` + `RegisterNatives` 覆盖了 ART 侧和游戏侧 `org/lwjgl/glfw/CallbackBridge`
  的这两个方法（日志 `game CallbackBridge natives overridden: 0`，0 = JNI_OK）。真机新建世界并进入，无新崩溃报告。
- **1.21.11 启动崩溃已修**：接 MobileGlues V2.0.1.1（gl4es 会 `Can't map buffer`，LTW 编译 shader 失败）。
  真机 1.21.11 标题 → 单人游戏 → 选择世界 → 进入世界 → 滑动转视角都正常。
- **菜单点击 / 鼠标映射错位已修**（见下一节）。
- 游戏内默认语言中文（`Shell.ensureDefaultLanguage`：`en_us` → `zh_cn`）。
- 标题页左下角统一为 `<版本>/wanshuang launcher`（`TitleBranding` 补丁 v2，两个版本真机都确认）。
- 日志品牌：`wslcore.c` 的 `LOG_TAG` 与 `Shell.java` 两行日志改成 wanshuang / 晚霜
  （库名 `libwslcore.so` 和 `ENGINE="wslcore"` 常量没动）。
- 中控中心（点顶部居中的悬浮球打开，打开时悬浮球隐藏）：
  - 主页：左栏 FPS / 游戏内存 / 系统可用内存 / 占分配上限；中间移动方式（按键 / 摇杆）、帧率与内存悬浮窗开关、
    按键映射、返回启动器；右侧鼠标控制（相对滑动 / 直接定位）、显示虚拟按键开关、陶瓦联机、结束游戏。
  - 「按键」页：大小滑条、按键显隐 / 删除、新建按键；「联机」页：陶瓦联机的独立页面（创建 / 加入 / 断开房间），
    **不再跳回启动器**。
  - 配色跟随启动器主题（`OverlayTheme` + `renderer.js setTheme` → `WslBridge.invoke('theme','ui:theme',…)`
    → `Api.java` → SharedPreferences `wsl` 的 `uiTheme`），默认主题下强调色是蓝色，不是紫色。
- 悬浮球可拖动、位置会记住，默认屏幕中顶部；FPS / 内存悬浮窗可拖动、可开关。
- 虚拟按键动态化（`VirtualControlsView`：`layout_v2`、`keysEnabled`、`globalScale`，可增删显隐）。
- 摇杆模式：拖动底部摇杆按方向发 W/A/S/D；鼠标模式存 `wsl_runtime_settings`。

## 关键坑：输入桥的加载顺序（菜单按钮点不中 / 鼠标映射错位）

现象：进游戏后点菜单按钮没反应，或者要点在屏幕另一处才生效；游戏内转视角正常。

原因：`CallbackBridge` 的 native 方法（`nativeSendScreenSize`、`nativeSetWindowAttrib`…）都在 `libpojavexec.so` 里，
而这个库以前是 JVM 服务启动时才加载的。`onStart` / `surfaceChanged` 更早就调用，抛 `UnsatisfiedLinkError`
又被 `try/catch` 静默吞掉（logcat 里是 `No implementation found … is the library loaded`）。
结果 native 的「屏幕尺寸已变化」标志从未置位 → 游戏侧 `GLFW.internalWindowSizeChanged` 从没被调用 →
1.21.11 / 1.20.1 的 `Window` 宽高一直停在 DisplayData 请求值 (480, 854)，而 framebuffer / guiScaled 是真实值
(3168,1440) / (528,240)，鼠标换算 `x * u / q` 因此错位。

修法（已实现）：
- `InputSender.ensureBridgeLoaded()`：任何输入调用前先 `System.loadLibrary("pojavexec")`；`GameActivity.onCreate` 里先调一次。
- `GameSurfaceView.surfaceChanged` 上报真实尺寸，并在 +1.5 / 4 / 8 / 15 秒各补发一次（`InputSender.resendScreenSize()`）。
  native 侧 `nativeSendScreenSize` 只记录尺寸并置标志，游戏线程下一次 `glfwPollEvents`（`pojavPumpEvents`）才会
  调 `internalWindowSizeChanged` 把尺寸推给窗口，所以必须保证窗口建好之后还有一次成功上报。
  游戏日志里每次生效会打印 `[STDOUT]: GLFW: Set size for window …, width=3168, height=1440`。

排查这类问题可用的取证手段：
- `run-as com.wanshuang.launcher sh -c 'dd if=/proc/<pid>/mem bs=1 skip=<十进制地址> count=N 2>/dev/null | od -An -tx1 -v'`
  （小端；游戏堆对象是零基压缩 oop，`narrow << 3`）。进程重启后 pid 和所有基址都要重新从 `/proc/<pid>/maps` 取。
- `libpojavexec.so` 输入桥全局结构（相对 `B = *(base + 0x118f8)` 指向的结构）：`+0x271C8` window、
  `+0x271D0` isInputReady、`+0x271D1` hasEntered、`+0x271D4` 屏幕尺寸已变化标志、`+0x271D8/0x271DC` 屏幕宽高、
  `+0x27170/0x27178/0x27180` 游戏侧 `glfwSetWindowAttrib` / `internalWindowSizeChanged` / `internalChangeMonitorSize` 的 methodID、
  `+0x27190` 游戏侧 `GLFW` 类、`+0x271B0` 游戏 JVM env、`+0x271C0` ART env。
  关键函数：`pojavInit` 0x8880、`updateMonitorSize` 0xbb1c、`updateWindowSize` 0xbb90、`pojavPumpEvents` 0xbbfc、
  `pojavStartPumping` 0xc060、`pojavStopPumping` 0xc154、`critical_send_screen_size` 0xd158、`nativeSetWindowAttrib` 0xd344。
- 反汇编用 NDK 自带的 `llvm-objdump.exe -d --section=.text`；读偏移常量时注意是 `mov xN,#0x71xx` + `movk #2,lsl #16`
  （= 0x271xx），十进制转十六进制要逐位核对。

## 真实 FPS 钩子 / 分辨率缩放 / 软键盘 / 手柄（2027-01-01 第二轮）

### 真实 FPS
- `android/tools/glfw-hook/`：`PatchGlfwJar.java` 用 ASM 给 `lwjgl-glfw-classes.jar` 的
  `org.lwjgl.glfw.GLFW.glfwSwapBuffers(long)` 开头插入 `invokestatic wsl/hook/FpsHook.onFrame()V`。
  `src/wsl/hook/FpsHook.java` 每帧把 `(累计帧数, System.nanoTime())` 16 字节大端写到 `-Dwsl.fps.file` 指定的文件
  （`GameLauncher` 传 `-Dwsl.fps.file=<gameDir>/wsl_stats.bin`）。
  **坑（fps-hook-1 → 3）**：最初用 `FileChannel.write(ByteBuffer, 0L)` 带位置写，在手机内置 JRE 上只成功写了第一帧
  （`wsl_stats.bin` 帧数永远停在 1，HUD 显示「FPS —」）；改用 `RandomAccessFile` 的 `seek(0)` + `writeLong(frames)` +
  `writeLong(System.nanoTime())`（方法内 `synchronized (FpsHook.class)`）后每帧都能更新，真机 1.21.11 世界内 HUD 显示 50–60。
  `GameActivity.updateRealFps()` 每秒读文件按两次采样差算真实 FPS，没有新帧显示「—」。
- **FPS 只有 60 左右 ≠ 数据假**：计数是每帧 `glfwSwapBuffers` 调用次数；当 `options.txt` 里 `enableVsync:true`、系统显示模式为 60Hz 时会被垂直同步锁在 60。真机对比验证（1.21.11 世界内）：`enableVsync:true, maxFps:120` → 约 50–60；改为 `enableVsync:false, maxFps:260`（260=不限）→ 约 200（后台同样在渲染）。要像其他启动器那样显示几百/上千的高帧需关闭垂直同步；若用户反馈帧数低先查这两项。
  调试钩子是否被调用时，可在 `onFrame` 前几次调用里往 `wsl_stats.bin.calls` 追加线程名和堆栈（已移除）。
- 补丁后的 jar 覆盖在 `runtime/src/main/assets/components/lwjgl3/lwjgl-glfw-classes.jar`，同目录 `hook_version`=`fps-hook-3`；
  `RuntimeAssets.ensureLwjgl` 比较游戏目录 `lwjgl3/.wsl_hook_version`，不一致就覆盖旧副本。
  更新 FpsHook 时不必重打 GLFW 字节码：javac `--release 8 -encoding UTF-8` 编译后 `jar --update` 替换 jar 里的
  `wsl/hook/FpsHook.class` 即可（并把 `HOOK_VERSION`/`hook_version` 同步加一）。重打 GLFW 补丁需要 ASM 9.6 jar
  （Gradle 缓存 `org.ow2.asm:asm:9.6`），原版 jar 备份在 `D:\wsl_tmp\lwjgl-glfw-classes.orig.jar`。

### 分辨率缩放（50%–100%）
- `libpojavexec` 的 `pojavInit` 与 `gl_swap_surface` 会调用 `ANativeWindow_setBuffersGeometry(win, w/h 或 0,0, fmt)`
  重置缓冲区尺寸，所以仅在 `surfaceChanged` 设一次无效。`wslcore.c` 新增 JNI
  `Java_com_wanshuang_runtime_SurfaceResizer_setGeometry(Surface, w, h)`（`ANativeWindow_fromSurface` +
  `ANativeWindow_setBuffersGeometry(win,w,h,1)` + release，链接需 `-landroid`）；
  `GameActivity.applyResolution()` 在 `surfaceChanged`、JVM 起来后 1.5/3.5/6/9/13/18 秒、以及用户拖动分辨率滑条时调用。
- 游戏坐标空间比视图小：`InputSender.setSurfaceSize(w,h)` + `mapX/mapY` 把触控/光标坐标折算到游戏坐标，
  `sendScreenSize(gw,gh)` 上报缩放后的尺寸。**该机制尚未真机验证**（EGL 运行中改 buffer 尺寸的兼容性）。

### 中控「操控」页与中控按钮
- 中控分页：主页(0) / 操控(1) / 按键(2) / 联机(3) / 新建按键(4)。「操控」页（`buildTunePage`）：
  游戏分辨率、显示中控按钮、显示虚拟鼠标、虚拟鼠标大小、虚拟鼠标灵敏度、映射透明度、外接手柄开关/死区/视角灵敏度。
- 中控按钮（带图标的小悬浮球）受 `showHandle` 控制；隐藏后三指轻点屏幕可重新打开中控（`threeFingerTapEnabled = !showHandle`）。
- 悬浮窗 FPS 占用 `updateRealFps()`，内存仍读进程 PSS。

### 按键改键
- 按键页点击任意条目 → `openEditKey(index)` 编辑键值/描述/图标；新建页用字段 `addTitle/addTypeSeg/addConfirm`。
  `confirmAddKey()` 同时处理新增与编辑（`updateButton` + `setButtonScale`）。

### 软键盘（T 呼出聊天）
- `GameSurfaceView.onKeyDown`：`KEYCODE_T` 调 `showSoftKeyboard()`；中控主页也有「软键盘」按钮。
- `GameTextInput`：1×1 透明 EditText + InputConnectionWrapper，`commitText` → `InputSender.sendChar(c)`，
  退格 → GLFW 259，回车 → 257 并回调隐藏键盘（延时 140ms）；`setComposingText` 忽略，其它按键经
  `glfwOfAndroidKey` 映射。显示键盘期间 `GameSurfaceView` 不抢焦点，隐藏后焦点还给 Surface。
- `InputSender` 所有供 Java 调用的方法都加了 `@JvmStatic`（`sendChar` / `sendGlfwKey` 等）。

### 手柄
- `GameContainerView`：`gamepadEnabled/gamepadDeadzone/gamepadLookSens`；`handleGamepadKeyEvent` /
  `handleGamepadMotionEvent` / `releaseGamepad`；A→32、B→340、X→左键、Y→右键、L1→81、R1→69、
  L2/R2→右键/左键、START→256、SELECT→84、十字键→262–265；左摇杆 WASD，右摇杆移动虚拟鼠标。
  `GameActivity.dispatchKeyEvent / dispatchGenericMotionEvent` 转发给 gameView。

### 启动器「性能与操控」新配置
- `index.html` 新 id：`renderScale/overlayOpacity/cursorScale/mouseSensitivity`（滑条+`*Val` 值标签）、
  `showCursor/showHandle/gamepadEnabled`（复选）、`gamepadDeadzone/gamepadSensitivity`（滑条）。
  旧 `resWidth/resHeight/joystickSize/joystickDeadzone/joystickLockThreshold/joystickCanLock/sustainedPerf` 已删除。
- `renderer.js` `readTuneConfig()` 统一产出 config；`Shell.launch` 转成 Intent extras：
  `resolutionScale/overlayOpacity/cursorScale/mouseSensitivity/cursorHidden/showHandle/gamepadEnabled/gamepadDeadzone/gamepadSensitivity`；
  `GameActivity.applyLauncherExtras()` 写入 `wsl_runtime_settings`。
- 相关 prefs key：`wsl_runtime_settings`（`game_resolution/overlay_alpha/cursor_scale/cursor_hidden/show_handle/mouse_sensitivity/gamepad_enabled/gamepad_deadzone/gamepad_sensitivity`），
  `virtual_controls`（`overlay_alpha/cursor_scale/cursor_hidden`）。

## 已知问题 / 待办

1. ~~FPS 不是游戏真实帧率~~ 已改为 GLFW 字节码钩子（见上），待真机确认显示真实值。
2. `libpojavexec.so` 还提供 Surface→ANativeWindow 绑定、GLFW 桩、Logger、输入桥的 native 实现，尚未自研替换。
3. 改动全部未提交；提交规范：先留在本地分支，**不要 push / 不要开 PR**，机主确认后才发布。
4. `libmobileglues.so`（11.5MB）没有入库。本机直连 GitHub 与多数镜像都拉不动（已试过 ghproxy.net 可用），
   换机器 / 换版本时要重新放一份到 `runtime/src/main/jniLibs/arm64-v8a/`。
5. `MainActivity` 的 WebView 调试开关 `setWebContentsDebuggingEnabled(true)` 发正式版前要移除。
6. 启动日志里 JNA 版本提示（期望 7.0.4，实际内置 libjnidispatch.so 6.1.6）是历史问题，不影响进游戏。
7. 设备上的测试世界：验证 1.21.11 时把原有的 `New World` 升到了 1.21.11；验证 1.20.1 进世界时新建了 `新的世界`。
   机主不需要的话可以在游戏里删掉。

## 快速自测清单

- [ ] `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`（处理 vivo 拦截）
- [ ] 启动器选 1.20.1 / 1.21.11 → 启动 → 标题界面，左下角 `<版本>/wanshuang launcher`，界面是中文
- [ ] 点「单人游戏」按钮本身的位置 → 菜单打开（点不中就是输入桥加载顺序回归了）
- [ ] 选世界 → 进入 → 滑动转视角正常；1.20.1 进世界不崩
- [ ] 顶部居中悬浮球 → 中控出现；FPS / 内存有数值（不是「—」），FPS 随场景变化（不是固定 60）
- [ ] 中控「操控」页：分辨率 50–100% 调整后画面被拉伸铺满且点击位置仍准确；透明度 / 虚拟鼠标大小 / 灵敏度即时生效
- [ ] 中控「操控」页关闭「显示中控按钮」→ 悬浮球消失，三指轻点重新打开中控
- [ ] 中控「按键映射」→ 点条目可改键值/描述/图标；大小滑条、显隐 / 删除 / 新建按键；「联机」→ 陶瓦页面在中控内
- [ ] 游戏内按 T → 系统软键盘弹出且聊天框打开，输入文字 / 退格 / 回车发送正常
- [ ] 外接手柄：左摇杆移动、右摇杆视角、A 跳跃、B 返回/X 攻击等映射正常
- [ ] 启动器「性能与操控」新配置 → 启动后游戏内对应设置已生效（新装或清数据后旧配置不报错）
- [ ] 中控「结束游戏」单点只提示、3 秒内再点一次才退出；中控打开时系统返回键只关中控
- [ ] 挖孔 / 系统栏一侧的按键不被遮挡（横屏左右两侧）
