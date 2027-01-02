# 晚霜启动器 Android（Wanshuang Launcher）

晚霜自研 Minecraft 安卓启动内核（v1.3.6-android.1）。包名 `com.wanshuang.launcher`，
不再依赖 ZalithLauncher2 底包，由 `libwslcore.so` 直接承载 JVM 启动与游戏运行层。

## 功能

- 自研运行层：JRE 解包、native 环境、JVM 拉起、Surface 与输入桥
- 启动器界面：版本管理、下载中心、资源中心、整合包导入、账号与陶瓦联机
- 游戏内中控：分页中控、悬浮球/悬浮窗、FPS 与内存显示、按键映射、虚拟鼠标、外接手柄
- 游戏适配：分辨率缩放、全屏挖孔适配、中文默认语言、`<版本>/wanshuang launcher` 版本标识

## 目录

- `android/app/`：启动器功能层与 WebView 界面
- `android/runtime/`：自研运行层源码（Kotlin/Java + C）
- `android/tools/`：GLFW FPS 统计钩子工具
- `AGENTS.md`：开发/接手说明（构建、真机测试、已知问题）

## 构建

详见 [`android/README.md`](android/README.md)。预编译的 JRE、LWJGL 与原生 `.so`
不随仓库提供，本地构建前需按说明放入对应目录。

## 说明

- 仅保留自研内核新版代码；旧 PC 端与旧安卓套壳代码已从当前版本移除（Git 历史中仍可查阅）。
