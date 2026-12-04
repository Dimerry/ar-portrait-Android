#!/usr/bin/env bash
# 幂等安装 Android 编译工具链到固定目录。已存在的部分全部跳过。
# 用法：bash tools/setup-android-build.sh
set -euo pipefail

TOOLCHAIN="${ANDROID_TOOLCHAIN:-$HOME/android-toolchain}"
ROOT="$TOOLCHAIN/android-build"
mkdir -p "$ROOT" "$TOOLCHAIN/gradle-home" "$TOOLCHAIN"

JDK_URL="https://api.adoptium.net/v3/binary/latest/17/ga/linux/x64/jdk/hotspot/normal/eclipse"
CMDTOOLS_URL="https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
GRADLE_URLS=("https://mirrors.cloud.tencent.com/gradle/gradle-8.13-bin.zip"
             "https://services.gradle.org/distributions/gradle-8.13-bin.zip")

say() { printf '\033[1m==> %s\033[0m\n' "$*"; }

# ---------- 1. JDK 17 ----------
JDK_DIR="$(ls -d "$ROOT"/jdk-17.0.21.1+2 2>/dev/null | head -1 || true)"
[ -n "$JDK_DIR" ] || JDK_DIR="$(ls -d "$ROOT"/jdk-17* 2>/dev/null | head -1 || true)"
if [ -n "$JDK_DIR" ] && [ -x "$JDK_DIR/bin/javac" ]; then
  say "JDK 已存在：$JDK_DIR"
else
  say "下载 JDK 17"
  curl -fL --retry 3 -o "$ROOT/jdk17.tar.gz" "$JDK_URL"
  tar -xzf "$ROOT/jdk17.tar.gz" -C "$ROOT"
  rm -f "$ROOT/jdk17.tar.gz"
  JDK_DIR="$(ls -d "$ROOT"/jdk-17* | head -1)"
fi
export JAVA_HOME="$JDK_DIR"

# ---------- 2. Android SDK ----------
export ANDROID_HOME="$ROOT/sdk"
if [ -x "$ANDROID_HOME/platform-tools/adb" ] && [ -d "$ANDROID_HOME/platforms/android-34" ]; then
  say "Android SDK 已存在：$ANDROID_HOME"
else
  say "安装 cmdline-tools + platform 34"
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  if [ ! -d "$ANDROID_HOME/cmdline-tools/latest" ]; then
    curl -fL --retry 3 -o "$ROOT/cmdtools.zip" "$CMDTOOLS_URL"
    rm -rf "$ROOT/cmdtools-tmp"
    mkdir -p "$ROOT/cmdtools-tmp"
    unzip -q "$ROOT/cmdtools.zip" -d "$ROOT/cmdtools-tmp"
    mv "$ROOT/cmdtools-tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    rm -rf "$ROOT/cmdtools-tmp" "$ROOT/cmdtools.zip"
  fi
  SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
  yes | "$SDKM" --sdk_root="$ANDROID_HOME" --licenses >/dev/null 2>&1 || true
  "$SDKM" --sdk_root="$ANDROID_HOME" --install \
    "platform-tools" "platforms;android-34" "build-tools;34.0.0"
fi

# ---------- 3. Gradle ----------
export GRADLE_USER_HOME="$TOOLCHAIN/gradle-home"
if [ -x "$TOOLCHAIN/gradle-8.13/bin/gradle" ]; then
  say "Gradle 已存在：$TOOLCHAIN/gradle-8.13"
else
  say "下载 Gradle 8.13"
  for u in "${GRADLE_URLS[@]}"; do
    if curl -fL --retry 2 -o "$ROOT/gradle.zip" "$u"; then break; fi
  done
  unzip -q "$ROOT/gradle.zip" -d "$TOOLCHAIN"
  rm -f "$ROOT/gradle.zip"
fi

say "环境就绪"
echo "  JAVA_HOME       = $JAVA_HOME"
echo "  ANDROID_HOME    = $ANDROID_HOME"
echo "  GRADLE_USER_HOME= $GRADLE_USER_HOME"
du -sh "$ROOT" "$GRADLE_USER_HOME" 2>/dev/null || true
