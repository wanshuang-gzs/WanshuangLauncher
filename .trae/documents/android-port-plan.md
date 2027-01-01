# 万双启动器安卓版（自研 App + 开源运行层）实施计划

## Context

桌面端是自研的 Electron 启动器：它本身不包含 Java，而是调用系统/内置 Java，下载 Mojang 的版本文件并拼启动参数。

Android 没有可用的系统 Java，必须自带 JVM 移植版和 LWJGL/OpenGL ES 适配层，这部分无法像桌面端那样“调系统 Java”。因此确认方案为：

- **App、UI、账号、下载、模组、皮肤、更新等全部自研**（Kotlin + Jetpack Compose）；
- **只复用开源的 JVM/LWJGL 运行层**（LGPL，来自 PojavLauncher / Amethyst 生态），不采用 FCL 的 UI 与产品代码；
- 安卓 App 可以开源，采用 **GPL-3.0**，便于与 LGPL 运行层组合并满足合规；
- 用安卓真机测试。

这样产品形态和代码主体都是我们自己的，只有“让 Java 版能在 Android 上跑”的底层运行时使用成熟开源实现。

## 总体架构

工程放在 `d:\wanshuang-android`（ASCII 路径，独立仓库，避免中文用户目录导致 NDK/CMake 失败）。

```
d:\wanshuang-android\
  app\        # Composable UI：首页/版本/下载/账号/模组/资源/皮肤/设置
  core\       # 纯 Kotlin 启动器逻辑：版本清单、库、资源、加载器、整合包、认证、镜像
  runtime\    # LGPL 运行层封装：JRE、JNI、GLFW/Surface、输入、音频
  keys\       # 本地签名，.gitignore
```

- `runtime` 以 Android Library 形式封装 PojavLauncher 的 JRE、`jre_lwjgl3glfw`、JNI 启动代码，**不包含其 UI**。
- `app` 和 `core` 为自研代码；桌面端只作为**逻辑参考**，JS 不能直接复用。
- 许可证：App 采用 GPL-3.0；`runtime` 保留 LGPL 声明、源码链接与修改说明。

## 阶段 0：环境准备

1. 安装 **JDK 17**（AGP 8.x 不支持 JDK 26）
   - `winget install EclipseAdoptium.Temurin.17.JDK`，或从清华 Adoptium 镜像下载到 `d:\tools\jdk17`；
   - `JAVA_HOME=d:\tools\jdk17`，PATH 前置。
2. Android 命令行工具
   - 下载 `commandlinetools-win-11076708_latest.zip`，解压到 `d:\android-sdk\cmdline-tools\latest`。
3. SDK/NDK 组件
   ```powershell
   sdkmanager "platform-tools" "platforms;android-35" "build-tools;35.0.0" "ndk;27.0.12077973" "cmake;3.22.1"
   sdkmanager --licenses
   ```
4. 环境变量
   - `ANDROID_HOME=ANDROID_SDK_ROOT=d:\android-sdk`
   - `GRADLE_USER_HOME=d:\gradle`
   - PATH 加入 `platform-tools`
5. 预留约 20 GB；所有路径保持 ASCII。

## 阶段 1：运行层原型（最高风险，先做可行性验证）

目标：在真机上用**最小自研 Activity + 开源运行层**启动一个原版 Minecraft，验证渲染、输入、音频链路。

1. 获取运行层组件（只取运行所需，不取 UI）
   - PojavLauncher 的预构建 JRE（arm64，Java 8/17/21/25 按版本选用）；
   - `jre_lwjgl3glfw` 的 GLFW/Surface native 适配；
   - `app_pojavlauncher` 中与启动相关的 JNI/Java 类（`JREUtils`、JVM 启动、Surface/输入桥接等），整理成独立 `runtime` 模块；
   - 保留 LGPL 头、许可证与上游链接。
2. 新建最小 `app`：一个 `SurfaceView` + 启动按钮 + 日志窗口。
3. 用自研 `core` 的版本下载/参数拼接逻辑驱动 `runtime`，离线启动 1.20.1。
4. 验收门槛：
   - 真机能进入游戏世界；
   - 触摸/按键可用；
   - 声音正常；
   - `adb logcat` 无 JNI/GL 致命错误。

**回退方案**：如果 Pojav 的启动代码与 UI 耦合过深、无法干净拆出，则退而求其次：
- 以 Amethyst/Pojav 的 **runtime/app 为宿主**，保留其底层，逐步把 UI 替换为我们的 Compose 页面；
- 产品仍是“我们的 App + 我们的核心逻辑”，但底层启动壳来自 LGPL 项目。
- FCL 不再作为方案。

## 阶段 2：自研核心逻辑（Kotlin）

把桌面端逻辑按规格重写为 Kotlin（不复制 JS）：

- 版本清单、BMCLAPI/官方镜像切换：参考 [main.js](file:///d:/minecraft-launcher/main.js) 顶部镜像配置；
- 版本 JSON、libraries、assets、natives、客户端 jar 下载与校验；
- Forge/NeoForge/Fabric/Quilt 安装与复用：参考 `main.js` 约 601–707 行；
- Java 版本选择与下载（8/17/21/25）：参考 `main.js` 约 180–295 行；
- 启动参数构造（classpath、natives、auth、分辨率）；
- 微软/离线认证：参考 [src/vendor/auth](file:///d:/minecraft-launcher/src/vendor/auth)；
- `.mrpack` 解析：参考 `main.js` 约 980–1076 行；
- Modrinth 查询：参考 `main.js` 约 1573–1620 行；
- 皮肤库：参考 `main.js` 约 1431–1530 行。

技术栈：Kotlin、kotlinx.serialization、OkHttp、Coroutines、WorkManager、Room/DataStore。

## 阶段 3：自研 App UI 与功能

Compose 页面：

- 首页：版本选择、启动、账号状态、公告；
- 版本列表/下载：原版与加载器、进度、取消、删除；
- 账号：微软登录、离线账号；
- 模组管理：启用/禁用、删除、导入；
- 资源中心：Modrinth 搜索/筛选/一键安装；
- 皮肤库：MineSkin 浏览、系统选图导入、微软上传、离线应用；
- 设置/关于：Java、内存、下载源、主题、更新检查、问题反馈、频道二维码。

Android 特有：

- SAF 文件选择、分区存储权限；
- `DownloadManager`/前台服务保证后台下载；
- 更新 APK 需 `REQUEST_INSTALL_PACKAGES` + FileProvider；
- 虚拟按键与触控映射；
- 渲染后端回退（Vulkan/Zink → GL4ES）。

## 阶段 4：构建、签名与发布

1. 生成自建 keystore（不进仓库，备份好；后续更新必须同一签名）。
2. 出包：`arm64-v8a` 为主，另出 universal。
3. 新建 GitHub 仓库 `wanshuang-gzs/WanshuangLauncher-Android`，GPL-3.0 源码 + Release APK。
4. 更新检查请求该仓库 `releases/latest`，按 `versionCode` 比较。
5. Release 附件命名：
   `WanshuangLauncher-Android-<版本>-arm64-v8a.apk`、`...-universal.apk`。

## 阶段 5：真机验证

```powershell
adb devices
adb install -r <apk>
adb logcat -s AndroidRuntime:E FCL:* ActivityManager:I
```

测试链：

1. 离线登录 → 下载 1.20.1 → 启动原版；
2. 安装 Fabric/Forge → 启动；
3. 安装/禁用模组；
4. 导入 `.mrpack`；
5. 微软登录；
6. 应用皮肤 → 进世界查看；
7. 检查更新、频道二维码、反馈链接；
8. Android 14 存储权限、低内存机型、渲染回退。

## 里程碑

| 里程碑 | 内容 | 验收 |
|---|---|---|
| M1 | 环境 + 运行层原型 | 真机能进原版世界 |
| M2 | 自研核心 + 基础 UI | 离线登录、下载并启动原版 |
| M3 | 加载器与模组 | Fabric/Forge 启动、模组生效 |
| M4 | 皮肤/资源/更新/反馈 | 对齐桌面主要功能 |
| M5 | 签名 Release | GitHub 发布 + 源码 + 更新可用 |

## 风险与回退

- **运行层拆解**是最大风险：Pojav 的启动代码与 UI 可能耦合较深。若无法干净拆分，按阶段 1 的回退方案，以 LGPL 宿主壳 + 自研 UI 逐步替换。
- **JDK/NDK**：必须 JDK 17、NDK 27；中文路径会导致原生构建失败，全部使用 `d:\` ASCII 路径。
- **GitHub 阻断**：源码拉取/推送使用可用 IP + Host 头，或 GitCode/Gitee 镜像。
- **许可**：App GPL-3.0；运行层 LGPL 保留声明与源码；不使用 Pojav/Amethyst 的商标与图标。
- **性能/兼容**：不同 GPU 渲染差异大，先 arm64 + GL4ES 跑通，再开 Vulkan/Zink。
- 桌面专属功能（AI 队友、Windows 音乐桥）不纳入安卓首版。
