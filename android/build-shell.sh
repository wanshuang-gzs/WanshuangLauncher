#!/usr/bin/env bash
# 套壳版打包脚本：ZalithLauncher2 2.8.2 底包（apktool 解码于 ../.work/zdec）
#   + 万双启动器 WebView UI / 功能层 Java（编译为 classes4.dex）
# 用法：./build-shell.sh
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
BASE="$(cd "$ROOT/.." && pwd)"
SDK="${ANDROID_SDK:-$BASE/build-env/sdk}"
JAVA_HOME="${JAVA_HOME:-$BASE/build-env/jdk17}"
export JAVA_HOME
export PATH="$JAVA_HOME/bin:$SDK/build-tools/34.0.0:$PATH"

PLATFORM="$SDK/platforms/android-34/android.jar"
BT="$SDK/build-tools/34.0.0"
SRC="$ROOT/app/src/main/java/com/wanshuang/launcher"
LIBS="$ROOT/app/libs"
ZDEC="$BASE/.work/zdec"
WORK="$BASE/.work/ourbuild"
OUT="$ROOT/build"
VERSION_NAME="v1.3.5-android.4"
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
javac -source 8 -target 8 -encoding UTF-8 -nowarn \
  -bootclasspath "$PLATFORM:$BT/core-lambda-stubs.jar" \
  -classpath "$PLATFORM:$LIBS/*" \
  -d "$WORK/classes" \
  "$SRC/Api.java" "$SRC/ApkProvider.java" "$SRC/Auth.java" "$SRC/Core.java" "$SRC/Http.java" "$SRC/DownloadCenter.java" \
  "$SRC/JavaRuntime.java" "$SRC/Launch.java" "$SRC/Loaders.java" "$SRC/LoginActivity.java" \
  "$SRC/MainActivity.java" "$SRC/Modpack.java" "$SRC/Skins.java" "$SRC/Shell.java" \
  "$SRC/Threads.java" "$SRC/Updater.java" "$SRC/Versions.java" "$SRC/XzTar.java" \
  "$SRC/NetFeatures.java" "$SRC/MpRelay.java" "$SRC/TerracottaBridge.java" "$SRC/WslTerracottaVpnService.java" \
  "$SRC/InstallerJvm.java" "$SRC/WslJvm.java" "$SRC/WslJvmService.java" "$SRC/PluginAudit.java" "$SRC/WslCrash.java" "$SRC/WslCrashActivity.java" "$SRC/WslGameProcessProbe.java" 2>&1 \
  | grep -v "bootstrap class path" || exit 1

echo "▸ 2/6 生成 classes4.dex（含 xz 解压库）"
(cd "$WORK/libs" && unzip -o -q "$LIBS/xz-1.10-android.jar" 'org/*' -x 'META-INF/*')
find "$WORK/classes" "$WORK/libs" -name '*.class' > "$WORK/classes.txt"
"$BT/d8" --lib "$PLATFORM" --min-api 26 --output "$WORK/dex" @"$WORK/classes.txt"
mv "$WORK/dex/classes.dex" "$WORK/classes4.dex"

echo "▸ 3/6 同步 WebView 前端资源到套壳底包"
rm -rf "$ZDEC/assets/ui"
mkdir -p "$ZDEC/assets/ui"
cp -r "$ROOT/app/src/main/assets/ui/." "$ZDEC/assets/ui/"

echo "▸ 4/6 apktool 重建底包（Zalith 2.8.2 + 新 Manifest）"
rm -f "$BASE/.work/shell-unsigned.apk"
java -Xmx3g -jar "$APKTOOL" b "$ZDEC" -o "$BASE/.work/shell-unsigned.apk"

echo "▸ 5/6 追加 classes4.dex + zipalign"
cp "$BASE/.work/shell-unsigned.apk" "$WORK/unsigned.apk"
(cd "$WORK" && zip -q -0 "$WORK/unsigned.apk" classes4.dex)
"$BT/zipalign" -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"

echo "▸ 6/6 签名 (apksigner)"
"$BT/apksigner" sign --ks "$KS" --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" \
  --v1-signing-enabled true --v2-signing-enabled true \
  --out "$OUT/$APK_NAME" "$WORK/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT/$APK_NAME" | head -4
ls -lh "$OUT/$APK_NAME"
echo "✔ 完成: $OUT/$APK_NAME"
