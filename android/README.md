# 晚霜启动器 Android 版

本目录存放套壳安卓版的源码与构建脚本。当前发布线对应 `v1.3.5-android.4`，包名保持底包 `com.movtery.zalithlauncher.v2`，功能层源码包名为 `com.wanshuang.launcher`。

## 目录结构

- `app/src/main/java/com/wanshuang/launcher/`：启动器功能层 Java 源码（下载、版本、加载器、资源中心、整合包导入、账号与联机等）。
- `app/src/main/java/com/movtery/...`、`org/lwjgl/...`、`com/bytedance/...`、`oracle/dalvik/...`：与原生库 JNI 签名对应的桥接桩类。
- `app/src/main/assets/ui/`：WebView 横屏界面与毛玻璃样式。
- `app/src/main/res/`：应用图标、主题、网络安全配置。
- `app/libs/xz-1.10-android.jar`：构建脚本解包进 DEX 的压缩库。
- `build-shell.sh`：在本地工具链中编译功能层、追加 `classes4.dex`、对齐并签名 APK。

## 不入库的本地内容

以下文件属于密钥、预编译二进制或本地构建产物，已在仓库根目录 `.gitignore` 中排除：

- `android/keystore/`：签名密钥文件，禁止提交。
- `android/app/libs-arm64/`：预打包原生 `.so`。
- `app/src/main/assets/jre/`、`lwjgl/`、`probe/`：内置运行时与探测类。
- `android/build/`、`*.apk`、`*.idsig`：历史安装包和临时构建产物。
- `.work/`：apktool 解包底包、重建 APK 的临时目录。

## 本地构建前提

1. 准备 Android SDK Platform/Build Tools 34.0.0、JDK 17、apktool 与 `d8/zipalign/apksigner`。
2. 将 ZalithLauncher2 2.8.2 底包解包到仓库根目录 `.work/zdec`，并放入本地签名密钥 `android/keystore/wanshuang.jks`。
3. 通过环境变量传入密钥口令，不要把口令写进脚本：

```bash
export WSL_KEYSTORE_PASS='<本地签名密钥口令>'
cd android
./build-shell.sh
```

## 说明

- 横屏左侧导航 + 右侧内容、毛玻璃卡片样式和既有启动流程保持不变。
- 内置 Java 运行时、LWJGL 原生库与底包 DEX 属于预编译组件，不在本源码目录内重新编译。
- GitHub Release 中的 APK 为独立构建产物；源码以本目录为准。
