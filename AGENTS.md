# 接手说明（Android 自研启动内核）

> 这份文件写给下一个接手这个仓库的 agent。先读这一页，再改代码。

## 一句话现状

晚霜启动器 Android 版正在从「ZalithLauncher2 2.8.2 套壳」迁移到**自研启动内核**。
迁移工作在本地分支 `feat/self-kernel`，**未推送 GitHub**（机主明确要求：推送/合并前先问他）。
当前状态：1.20.1 可在真机启动到标题界面；1.21.11 仍因渲染层限制起不来（见「已知问题」）。

## 分支与提交

- 工作分支：`feat/self-kernel`（相对 `origin/main` 领先 6 个提交）
  - `90fa829` 游戏内 UI 重做：去顶栏、玻璃键帽虚拟按键、居中中控卡片（编译通过，未装机验证，见下文）
  - `93d10a3` AGENTS.md 交接说明
  - `2e3a024` 中控中心、摇杆/按键切换、鼠标模式、陶瓦快捷入口；渲染器可切 gl4es/LTW
  - `853a8d9` wslcore 接管 JREUtils 基础桥（chdir/dlopen/setLdLibraryPath），补齐 libterracotta.so
  - `d111c50` 自研 `libwslcore.so` JVM 宿主（替换 pojavexec 的 launchJVM）
  - `448bdc5` 接入运行层 runtime 模块，自研内核首批编译打通
  - `76a8b8d` 合并 origin/main（v1.3.5-android.7 文件夹浏览器等）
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
  → libpojavexec.so (Surface 绑定 / GLFW 桩 / Logger / CallbackBridge 输入队列)
```

- 渲染器：启动器设置的 `renderer` 字段 → `gl4es` 用 `libgl4es_114.so`，`nggl4es`(Krypton) 用 `libltw.so`；
  没有打包 mobileglues 的 `.so`，设置成 `mobileglues` 时现在按 gl4es 处理。
- `libpojavexec.so` 等第三方运行层原生库以本地预编译件形式存在，不入库。

## 目录速查（都在 `android/` 下）

| 路径 | 说明 |
|---|---|
| `app/src/main/java/com/wanshuang/launcher/` | 功能层 Java（下载、版本、加载器、整合包、账号、联机、中控等） |
| `app/src/main/java/com/wanshuang/launcher/GameActivity.java` | `:game` 进程界面：Surface + 虚拟按键层 + 右上角 Logo 入口 + **中控中心卡片** |
| `app/src/main/java/com/wanshuang/launcher/ui/` | 游戏内覆盖层控件：`OverlayUi`（按钮/胶囊/标签/统计条工厂）、`SegmentedView`、`MeterView`、`LogoMarkView`、`CloseIconView` |
| `app/src/main/assets/ui/` | WebView 前端（首页、版本、资源中心、联机等），由主进程加载 |
| `runtime/src/main/java/com/wanshuang/runtime/` | 自研运行层 Kotlin：GameLauncher/JreInstaller/NativeEnv/VirtualControlsView/GameContainerView/OverlayTheme… |
| `runtime/src/main/java/com/oracle/dalvik/VMLauncher.java` | JVM 启动入口，加载 `wslcore`，支持 `-jar` 展开 |
| `runtime/src/main/java/net/kdt/pojavlaunch/`、`org/lwjgl/glfw/CallbackBridge.java` | 开源运行层 JNI 签名桥接桩 |
| `runtime/src/main/cpp/wslcore.c` | 自研 JNI：launchJVM（JNI_CreateJavaVM）、JREUtils.chdir/dlopen/setLdLibraryPath |
| `runtime/src/main/cpp/compat.c` | 堆标签兼容（mallopt） |
| `runtime/src/main/assets/components/` | 内置 JRE(8/17/21)、lwjgl-glfw-classes.jar（**不入库**，本机 141MB） |
| `runtime/src/main/jniLibs/arm64-v8a/` | 原生 .so（pojavexec/gl4es/ltw/terracotta/wslcore…，**不入库**） |
| `build-shell.sh` | 本地 Gradle 构建包装脚本（离线） |
| `README.md` | 面向机主的说明 |

## 本机构建（Windows / Git Bash）

工程路径含中文（`C:\Users\Admin（无密码）\...`），已做两处适配：`gradle.properties` 里
`android.overridePathCheck=true`；Gradle 的 CMake/Ninja 在中文路径会失败，所以原生库改用 NDK clang 手编。

```bash
cd android
export JAVA_HOME='D:/jdk17'
export ANDROID_HOME='D:/android-sdk'
export GRADLE_USER_HOME='D:/gradle'
'D:/Android/gradle-8.9/bin/gradle.bat' --offline -p . :app:assembleDebug --console=plain
# 产物: android/app/build/outputs/apk/debug/app-debug.apk (~130MB)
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

## 真机测试（这台机器上有一台 iQOO 15，Android 16，arm64）

- adb：`D:/android-sdk/platform-tools/adb.exe`。设备偶尔掉线（"shenruiyan is offline"），重新 `adb devices` 等它回来。
- 已安装包的 `versionName=v3.0.0`，包名 `com.wanshuang.launcher`。
- **安装会被 vivo 超级守护拦截**：`adb install -r` 会弹 `PackageInterceptActivity`，需要点「授权本次安装」→ 进入 vivo 账号验证页输入机主账号密码 → 点「验证」。密码向机主索取，**不要写进仓库或脚本**。
  自动化步骤：`adb shell input tap 500 1305`（授权链接）→ 等 `AccountVerifyActivity` → 点 (656,2173) 输入密码 → uiautomator dump 找 `text="验证"` 的 bounds，点其中心上方 40px。
- 已开启 WebView 远程调试（`MainActivity` 里 `WebView.setWebContentsDebuggingEnabled(true)`，正式发版前应去掉）。
  调试桥：`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>`，用 Node 22 的 WebSocket 发 CDP
  `Runtime.evaluate`（本机草稿脚本：`C:/Users/Admin（无密码）/.capy/work/cdp.js`，不属于仓库）。
  可以用它直接调前端函数：`await loadVersions(); $('verSelect').value='1.20.1'; doLaunch()` 等。
- 游戏内日志：`/sdcard/Android/data/com.wanshuang.launcher/files/.minecraft/logs/wsl-launcher.log`
  崩溃报告：同目录 `crash-reports/crash-*.txt`。

## 已完成并验证

- 自研 `libwslcore.so` 的 `VMLauncher.launchJVM`：真机 1.20.1 启动到标题画面（资源重载、贴图图集、音频都过）。
- 1.20.1 通过启动器自身「安装 → 启动」正常（用 CDP 触发 `window.wsl.installVersion('1.20.1')` 验证过）。
- 中控中心（GameActivity 右上角 Logo 按钮）：
  - 左侧：游戏内存 PSS、分配上限、系统可用/总内存、FPS、编辑按键位置、关闭；
  - 右侧：移动方式（按键/摇杆）、鼠标控制方式（相对滑动/直接定位）、陶瓦联机（跳到启动器「联机」页）、返回启动器。
- 摇杆模式：拖动底部摇杆按方向发 W/A/S/D（`VirtualControlsView` + `GameContainerView.updateJoystick`），设置存 `virtual_controls` SharedPreferences；鼠标模式存 `wsl_runtime_settings`。
- 渲染器选择已接：gl4es / nggl4es(LTW)。

## 游戏内 UI 重做（2027-01-01，编译通过，尚未装机验证）

设计基线对齐启动器 WebView 的「深空紫」主题：面板 `#0e0e18`、强调 `#a78bfa`、文字 `#f0f0f5` / `#a0a0b0`、危险 `#f87171`、圆角 12dp。

- **去掉常驻顶栏**：原左上角三个系统默认按钮（结束游戏 / 返回启动器 / 按键）已移除——它们常驻且会挡住默认位置的 Esc / T 键。
  现在入口只有右上角 Logo 悬浮按钮（`LogoMarkView`）：点按开合中控，中控展开时带强调环。
- **虚拟按键层**（`runtime/.../VirtualControlsView.kt`，整体重写）：
  - 键帽 = 深色玻璃圆 + 紫色强调按压态（缩小 6% + 外发光，0.09s）；跳 / 潜 / 攻 / 用改图标（双上箭头 / 下箭头加底线 / 鼠标左键 / 鼠标右键），其余保留字母；
  - 默认位置按 dp 锚点相对安全区计算（不同宽高比疏密一致）；保存仍写 `virtual_controls` 的 `pos_<label>` 比例，旧存档直接可用；
  - 按键避开安全区（挖孔 / 系统栏）：`GameActivity.applyWindowInsets` → `GameContainerView.setSafeInsets`；
  - 摇杆：方向点亮；命中半径 1.6×、死区 0.30、方向阈值 0.38（手感参数沿用旧值）。
- **中控中心**（`GameActivity.buildSheet`，居中玻璃卡片，宽 `min(620dp, 可用宽 − 32)`）：
  - 左栏 236dp：FPS、游戏内存、系统可用内存、占分配上限进度条（`MeterView`）；
  - 右栏：移动方式（按键 / 摇杆）与鼠标控制（相对滑动 / 直接定位）两个分段开关（`SegmentedView`）、编辑按键位置、陶瓦联机、返回启动器、结束游戏（危险色）；
  - 右上角 ×（`CloseIconView`）；点遮罩或系统返回键也可关闭。
- **随之而来的行为变更**：
  - 「结束游戏」需 3 秒内连点两次确认（第一次按钮文案变成「再点一次确认」）；
  - 系统返回键分层：先关中控 → 再退出按键编辑 → 才是结束游戏；
  - 编辑模式下 Logo 入口隐藏，顶部出现「拖动按键调整位置 [重置][完成]」胶囊条，选中按键带十字参考线；「重置」清掉保存位置回到默认；
  - 默认键位与旧版不同（用户手动保存过的位置仍按 label 保留）。
- **新增文件**：`runtime/.../OverlayTheme.kt`（设计令牌）；`app/.../ui/{OverlayUi,SegmentedView,MeterView,LogoMarkView,CloseIconView}.java`。
- **验证状态**：`:app:assembleDebug` 离线编译通过；**未装机**（当时 iQOO 15 离线、`adb devices` 为空）。
  界面只做过与代码同数值的 HTML 预览（8 个状态：按键 / 洞穴 / 菜单 / 按压 / 摇杆 / 编辑 / 编辑条 / 中控），按键手感与安全区仍需真机确认。

## 已知问题 / 待办

1. **1.21.11 仍不能进游戏**（最高优先级）：
   - gl4es（`libgl4es_114.so`，GL 2.1）：资源重载时崩 `java.lang.IllegalStateException: Can't map buffer, opengl error 0`。
     该问题在自研内核之前就存在（旧构建的 crash report 一模一样），不是内核引入的。
   - LTW（`libltw.so`）已能跑起来（`LTW: Running on OpenGL ES 3.2`，env 需 `POJAV_RENDERER=opengles3_ltw`、
     `POJAVEXEC_EGL=libltw.so`、`LIBGL_ES=3`，已在 `NativeEnv.setup` 中处理），但编译 1.21.11 shader 失败：
     `'Fog' : redefinition` 等 9 个错误 → `Failed to load required shader programs`。
   - 下一步建议：接 MobileGlues（`libmobileglues.so`，arm64，从 `MobileGL-Dev/MobileGlues-release` 的 APK 里取）。
     本机到 GitHub 下载几次都中途断流，没拿到文件；拿到后放 `runtime/src/main/jniLibs/arm64-v8a/`，
     设置 `POJAV_RENDERER=opengles3_mobileglues`、`POJAVEXEC_EGL=libmobileglues.so`、
     `-Dorg.lwjgl.opengl.libname=libmobileglues.so`，再在 `GameLauncher` 里接上。
2. `libpojavexec.so` 还提供 Surface→ANativeWindow 绑定、GLFW 桩、Logger、CallbackBridge 输入队列的 native 实现，
   尚未自研替换（`VMLauncher.launchJVM` 与 `JREUtils` 的 chdir/dlopen/setLdLibraryPath 已是自研）。
3. FPS 目前用 `Choreographer` 回调估算（接近屏幕刷新率），不是游戏渲染线程真实帧率。
4. 启动日志里 JNA 版本提示（期望 7.0.4，实际内置 libjnidispatch.so 6.1.6）是历史问题，不影响进游戏。
5. `MainActivity` 的 WebView 调试开关 `setWebContentsDebuggingEnabled(true)` 发正式版前要移除。
6. 提交规范：改动先留在本地分支，**不要 push / 不要开 PR**，机主确认后才发布。

## 快速自测清单

- [ ] `adb install -r android/app/build/outputs/apk/debug/app-debug.apk`（处理 vivo 拦截）
- [ ] 启动器选 1.20.1（渲染器选 gl4es 或默认即可）→ 启动 → 能看到 Minecraft 标题界面
- [ ] 右上角 Logo 按钮 → 居中卡片出现，FPS / 内存有数值
- [ ] 中控「摇杆」→ 左下出现摇杆；「按键」→ 变回 W/A/S/D
- [ ] 中控「编辑按键位置」→ 顶部出现胶囊条；拖动按键后点「完成」，重进游戏位置还在；「重置」回到默认
- [ ] 中控「结束游戏」单点只提示、3 秒内再点一次才退出；中控打开时系统返回键只关中控
- [ ] 挖孔 / 系统栏一侧的按键不被遮挡（横屏左右两侧）
- [ ] 中控「陶瓦联机」→ 跳到启动器「联机」页
