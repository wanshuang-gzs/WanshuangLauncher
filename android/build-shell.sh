#!/usr/bin/env bash
# 套壳版打包脚本：ZalithLauncher2 2.8.2 底包（apktool 解码于 ../.work/zdec）
#   + 万双启动器 WebView UI / 功能层 Java（编译为 classes4.dex）
# 用法：./build-shell.sh
set -euo pipefail

# Git Bash 下用 pwd -W 取 Windows 风格路径（D:/...），避免原生工具拿到 /d/... 或分号 classpath 被改写
if pwd -W >/dev/null 2>&1; then
  ROOT="$(cd "$(dirname "$0")" && pwd -W)"
  BASE="$(cd "$(dirname "$0")/.." && pwd -W)"
else
  ROOT="$(cd "$(dirname "$0")" && pwd)"
  BASE="$(cd "$ROOT/.." && pwd)"
fi
SDK="${ANDROID_SDK:-$BASE/build-env/sdk}"
JAVA_HOME="${JAVA_HOME:-$BASE/build-env/jdk17}"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$SDK/build-tools/34.0.0:$PATH"

PLATFORM="$SDK/platforms/android-34/android.jar"
BT="$SDK/build-tools/34.0.0"

# Windows(Git Bash/MSYS) 下 javac 的 classpath 分隔符是 ; 而不是 :
SEP=":"
case "${OSTYPE:-}" in
  msys*|cygwin*|win32*) SEP=";" ;;
esac
# build-tools 34.0.0 的 d8 在部分环境下解析 javac 8 目标类会内部 NPE，优先用 35.0.0 的 d8
D8_BT="$BT"
if [ -d "$SDK/build-tools/35.0.0" ]; then D8_BT="$SDK/build-tools/35.0.0"; fi
D8="$D8_BT/d8"
APKSIGNER="$BT/apksigner"
if [ "$SEP" = ";" ]; then
  [ -f "$D8_BT/d8.bat" ] && D8="$D8_BT/d8.bat"
  [ -f "$BT/apksigner.bat" ] && APKSIGNER="$BT/apksigner.bat"
fi
SRC="$ROOT/app/src/main/java/com/wanshuang/launcher"
LIBS="$ROOT/app/libs"
ZDEC="$BASE/.work/zdec"
WORK="$BASE/.work/ourbuild"
OUT="$ROOT/build"
VERSION_NAME="v1.3.5-android.7"
VERSION_CODE="200085"
APK_NAME="WanshuangLauncher-${VERSION_NAME}.apk"
APKTOOL="$BASE/.work/apktool.jar"
KS="$ROOT/keystore/wanshuang.jks"
KS_PASS="${WSL_KEYSTORE_PASS:-}"
if [ -z "$KS_PASS" ]; then
  echo "缺少 WSL_KEYSTORE_PASS：请通过环境变量传入本地签名密钥口令，密钥文件本身不提交仓库。" >&2
  exit 1
fi

mkdir -p "$OUT"
rm -rf "$WORK"
mkdir -p "$WORK/classes" "$WORK/libs" "$WORK/dex"

echo "▸ 1/6 编译万双功能层 Java"
set +e
JAVAC_OUT=$(javac -source 8 -target 8 -encoding UTF-8 -nowarn \
  -bootclasspath "$PLATFORM${SEP}$BT/core-lambda-stubs.jar" \
  -classpath "$PLATFORM${SEP}$LIBS/*" \
  -d "$WORK/classes" \
  "$SRC/Api.java" "$SRC/ApkProvider.java" "$SRC/Auth.java" "$SRC/Core.java" "$SRC/Http.java" "$SRC/DownloadCenter.java" \
  "$SRC/JavaRuntime.java" "$SRC/Launch.java" "$SRC/Loaders.java" "$SRC/LoginActivity.java" \
  "$SRC/MainActivity.java" "$SRC/Modpack.java" "$SRC/Skins.java" "$SRC/Shell.java" \
  "$SRC/Threads.java" "$SRC/Updater.java" "$SRC/Versions.java" "$SRC/XzTar.java" \
  "$SRC/NetFeatures.java" "$SRC/MpRelay.java" "$SRC/TerracottaBridge.java" "$SRC/WslTerracottaVpnService.java" \
  "$SRC/InstallerJvm.java" "$SRC/WslJvm.java" "$SRC/WslJvmService.java" "$SRC/PluginAudit.java" "$SRC/WslCrash.java" "$SRC/WslCrashActivity.java" "$SRC/WslGameProcessProbe.java" \
  "$SRC/TilPatch.java" "$SRC/Assistant.java" 2>&1)
JAVAC_RC=$?
set -e
echo "$JAVAC_OUT" | grep -v "bootstrap class path" || true
if [ $JAVAC_RC -ne 0 ]; then echo "javac 编译失败" >&2; exit 1; fi

echo "▸ 2/6 生成 classes4.dex（含 xz 解压库）"
# Git Bash 通常没有 unzip，用 JDK 自带 jar 解包，保证 org/tukaani/xz 一定进 dex；
# 缺了它运行时会 NoClassDefFoundError: Lorg/tukaani/xz/XZInputStream;
(cd "$WORK/libs" && "$JAVA_HOME/bin/jar" xf "$LIBS/xz-1.10-android.jar")
rm -rf "$WORK/libs/META-INF"
if [ ! -d "$WORK/libs/org/tukaani/xz" ]; then
  echo "xz 解压库解包失败，拒绝打出会崩溃的 APK" >&2
  exit 1
fi
find "$WORK/classes" "$WORK/libs" -name '*.class' > "$WORK/classes.txt"
"$D8" --lib "$PLATFORM" --min-api 26 --output "$WORK/dex" @"$WORK/classes.txt"
mv "$WORK/dex/classes.dex" "$WORK/classes4.dex"

echo "▸ 3/6 同步 WebView 前端资源与 TIL 补丁资源到套壳底包"
rm -rf "$ZDEC/assets/ui" "$ZDEC/assets/public" "$ZDEC/assets/wsl-til"
mkdir -p "$ZDEC/assets/ui" "$ZDEC/assets/public" "$ZDEC/assets/wsl-til"
cp -r "$ROOT/app/src/main/assets/ui/." "$ZDEC/assets/ui/"
cp -r "$ROOT/app/src/main/assets/public/." "$ZDEC/assets/public/"
cp -r "$ROOT/app/src/main/assets/wsl-til/." "$ZDEC/assets/wsl-til/"
rm -f "$ZDEC/assets/wsl-agent.jar"

echo "▸ 4/6 apktool 重建底包（Zalith 2.8.2 + 新 Manifest）"
rm -f "$BASE/.work/shell-unsigned.apk"
if [ -f "$ZDEC/apktool.yml" ]; then
  sed -i "s/^  versionName:.*/  versionName: ${VERSION_NAME}/" "$ZDEC/apktool.yml"
  sed -i "s/^  versionCode:.*/  versionCode: ${VERSION_CODE}/" "$ZDEC/apktool.yml"
fi
java -Xmx3g -jar "$APKTOOL" b "$ZDEC" -o "$BASE/.work/shell-unsigned.apk"

echo "▸ 5/6 追加 classes4.dex + zipalign"
cp "$BASE/.work/shell-unsigned.apk" "$WORK/unsigned.apk"
if command -v zip >/dev/null 2>&1; then
  (cd "$WORK" && zip -q -0 "$WORK/unsigned.apk" classes4.dex)
else
  # Git Bash 默认不带 zip，用 7-Zip 以“仅存储”方式追加，避免二次压缩
  (cd "$WORK" && "/c/Program Files/7-Zip/7z.exe" a -tzip -mx=0 "$WORK/unsigned.apk" classes4.dex >/dev/null)
fi
"$BT/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "▸ 6/6 签名 (apksigner)"
"$APKSIGNER" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$OUT/$APK_NAME" "$WORK/aligned.apk"
"$APKSIGNER" verify --print-certs "$OUT/$APK_NAME" | head -4
ls -lh "$OUT/$APK_NAME"
echo "✔ 完成: $OUT/$APK_NAME"
