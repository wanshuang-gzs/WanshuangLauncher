#!/usr/bin/env bash
# 晚霜启动器安卓版构建脚本（自研内核，独立 Gradle 构建，无 apktool / 无底包）。
#
# 用法：
#   ./build-shell.sh              # 构建正式签名 APK（需要 WSL_KEYSTORE_PASS 环境变量）
#   WSL_KEYSTORE_PASS= ./build-shell.sh  # 未提供口令时回退 debug 签名
#   ./build-shell.sh debug        # 构建 debug APK
set -euo pipefail

# Git Bash 下用 pwd -W 取 Windows 风格路径（D:/...），避免 gradle.bat 拿到 /d/... 路径
if pwd -W >/dev/null 2>&1; then
  ROOT="$(cd "$(dirname "$0")" && pwd -W)"
else
  ROOT="$(cd "$(dirname "$0")" && pwd)"
fi
BASE="$(cd "$ROOT/.." && pwd)"

# 本地工具链：JDK17 + Gradle 8.9（也可用环境变量覆盖）
export JAVA_HOME="${JAVA_HOME:-D:/jdk17}"
export PATH="$JAVA_HOME/bin:$PATH"
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-D:/gradle}"
if [ -n "${ANDROID_SDK_ROOT:-}" ]; then export ANDROID_HOME="${ANDROID_HOME:-$ANDROID_SDK_ROOT}"; fi

GRADLE_BIN="${GRADLE_BIN:-D:/Android/gradle-8.9/bin/gradle.bat}"
if [ ! -f "$GRADLE_BIN" ]; then
  GRADLE_BIN="$(command -v gradle || true)"
fi
if [ -z "$GRADLE_BIN" ]; then
  echo "找不到 Gradle（默认 D:/Android/gradle-8.9/bin/gradle.bat），请用 GRADLE_BIN 指定" >&2
  exit 1
fi

MODE="${1:-release}"
KS="$ROOT/keystore/wanshuang.jks"
if [ "$MODE" = "release" ]; then
  if [ -f "$KS" ] && [ -z "${WSL_KEYSTORE_PASS:-}" ]; then
    echo "缺少 WSL_KEYSTORE_PASS：本次回退 debug 签名；正式发布请传入口令重跑。" >&2
  fi
fi

echo "▸ Gradle 离线构建（$MODE）"
if [ "$MODE" = "debug" ]; then
  "$GRADLE_BIN" --offline -p "$ROOT" :app:assembleDebug --console=plain
else
  "$GRADLE_BIN" --offline -p "$ROOT" :app:assembleRelease --console=plain
fi

echo "▸ 产物："
ls -lh "$ROOT/app/build/outputs/apk/$MODE/" 2>/dev/null || true
echo "✔ 完成"
