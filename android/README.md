# 晚霜启动器 Android 版

> 开发/接手说明见仓库根目录 `AGENTS.md`（构建、真机测试、已知问题、待办）。

本目录存放晚霜自研内核的安卓版源码与构建脚本。包名 `com.wanshuang.launcher`，
不再依赖 ZalithLauncher2 底包（无 apktool 重打包、无 Zalith dex/smali/VMActivity）。

## 目录结构

- `app/src/main/java/com/wanshuang/launcher/`：启动器功能层 Java 源码（下载、版本、加载器、资源中心、整合包导入、账号与联机等）。
- `runtime/src/main/java/com/wanshuang/runtime/`：自研启动内核的运行层（JRE 解包、native 环境、JVM 拉起、游戏 Surface/触摸控件）。
- `runtime/src/main/java/net/kdt/pojavlaunch/...`、`com/oracle/dalvik/...`、`org/lwjgl/glfw/...`：与开源运行层（PojavExec）JNI 签名对应的桥接类。
- `runtime/src/main/cpp/`：堆标签兼容库 `libwanshuang_compat.so`（NDK + CMake 构建）。
- `runtime/src/main/assets/components/`：内置 JRE（8/17/21）、LWJGL 类库与 log4j 配置。
- `runtime/src/main/jniLibs/`：开源运行时原生库（gl4es、LWJGL、OpenAL、pojavexec 等，arm64-v8a）。
- `app/src/main/assets/ui/`：WebView 横屏界面与毛玻璃样式。
- `app/libs/xz-1.10-android.jar`：tar.xz 解压库。
- `build-shell.sh`：本地 Gradle 离线构建脚本（编译 → 打包 → 签名）。

## 不入库的本地内容

以下文件属于密钥、预编译二进制或本地构建产物，已在仓库根目录 `.gitignore` 中排除：

- `android/keystore/`：签名密钥文件，禁止提交。
- `android/runtime/src/main/assets/`、`android/runtime/src/main/jniLibs/`：内置 JRE/LWJGL 与原生 .so（预编译件）。
- `android/build/`、`*.apk`、`*.idsig`：构建产物。
- `android/local.properties`：本地 SDK 路径。

## 本地构建前提

1. 准备 Android SDK（platforms android-34、build-tools 34.0.0）、JDK 17、Gradle 8.9。
2. 放入本地签名密钥 `android/keystore/wanshuang.jks`，通过环境变量传口令（不写进脚本）：

```bash
export WSL_KEYSTORE_PASS='<本地签名密钥口令>'
cd android
./build-shell.sh          # 正式签名 APK（缺口令时回退 debug 签名）
./build-shell.sh debug    # 调试 APK
```

## 说明

- 启动链路：`Launch → Shell（组装 LaunchRequest）→ GameActivity(:game 进程) → GameLauncher → VMLauncher → libwslcore.so（自研 JVM 宿主，JNI_CreateJavaVM 拉起内置 libjvm.so 并调用主类）`。
- 渲染阶段统一走 gl4es（`POJAV_RENDERER=opengles3`），MobileGlues/zink 等后端在后续阶段接入。
- 自研 `libwslcore.so` 提供 JVM 拉起（`VMLauncher.launchJVM`）与 JREUtils 的 `chdir` / `dlopen` / `setLdLibraryPath`；`libpojavexec.so` 仍提供 Surface 绑定、Logger、GLFW 桩与 CallbackBridge 输入队列的 native 实现，后续逐步替换。

## 原生库（libwslcore / libwanshuang_compat）

源码在 `runtime/src/main/cpp/`，`runtime/src/main/jniLibs/arm64-v8a/` 下是预编译产物（不入库）。
项目路径含中文时 Gradle 的 CMake/Ninja 步骤会失败，用 NDK clang 直接编译：

```bash
NDK=$ANDROID_HOME/ndk/25.2.9519653/toolchains/llvm/prebuilt/windows-x86_64
$NDK/bin/clang --target=aarch64-linux-android26 --sysroot=$NDK/sysroot   -shared -fPIC -O2 -o android/runtime/src/main/jniLibs/arm64-v8a/libwslcore.so   android/runtime/src/main/cpp/wslcore.c -llog -ldl
$NDK/bin/clang --target=aarch64-linux-android26 --sysroot=$NDK/sysroot   -shared -fPIC -O2 -o android/runtime/src/main/jniLibs/arm64-v8a/libwanshuang_compat.so   android/runtime/src/main/cpp/compat.c -llog
```
