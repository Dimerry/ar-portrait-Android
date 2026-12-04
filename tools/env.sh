#!/usr/bin/env bash
# 固定工具链位置——只要这个目录还在，编译环境就不会随会话消失。
# 用法：source tools/env.sh

export ANDROID_TOOLCHAIN="${ANDROID_TOOLCHAIN:-$HOME/android-toolchain}"
export ANDROID_TOOLCHAIN_ROOT="$ANDROID_TOOLCHAIN/android-build"

# JDK 17（优先用新版，回退到旧版）
if [ -d "$ANDROID_TOOLCHAIN_ROOT/jdk-17.0.21.1+2" ]; then
  export JAVA_HOME="$ANDROID_TOOLCHAIN_ROOT/jdk-17.0.21.1+2"
else
  export JAVA_HOME="$ANDROID_TOOLCHAIN_ROOT/jdk-17.0.13+11"
fi

export ANDROID_HOME="$ANDROID_TOOLCHAIN_ROOT/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"

# Gradle 用户目录：绝对不要用 $HOME/.gradle，那下面的 native 目录已损坏，
# 会报 "Failed to load native library 'libnative-platform.so'"。
export GRADLE_USER_HOME="$ANDROID_TOOLCHAIN/gradle-home"

export GRADLE_BIN="$ANDROID_TOOLCHAIN/gradle-8.13/bin/gradle"
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/34.0.0:$PATH"
export PATH="$(dirname "$GRADLE_BIN"):$PATH"
