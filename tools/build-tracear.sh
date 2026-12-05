#!/usr/bin/env bash
# Build the vendored TraceAR Rust tracking core as Android .so files.
#
#   bash tools/build-tracear.sh              # arm64-v8a + armeabi-v7a
#   TRACEAR_ABIS=arm64-v8a bash tools/build-tracear.sh
#
# Requires: Rust (cargo) with the matching `*-linux-android` targets installed,
# the Android NDK, and a host C toolchain (cargo needs one to link build
# scripts). tools/env.sh points at the repo's pinned toolchain.
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=tools/env.sh
source tools/env.sh

: "${ANDROID_HOME:?ANDROID_HOME is not set}"
NDK="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK" ]; then
  NDK="$(find "$ANDROID_HOME/ndk" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -1)"
fi
if [ -z "$NDK" ] || [ ! -d "$NDK" ]; then
  echo "找不到 Android NDK（\$ANDROID_HOME/ndk）" >&2
  exit 1
fi
HOST_TAG="linux-x86_64"
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG"
if [ ! -x "$TOOLCHAIN/bin/llvm-strip" ]; then
  echo "NDK toolchain 不完整：$TOOLCHAIN" >&2
  exit 1
fi

# cargo's host build scripts need a linker named `cc`/`gcc`. This machine keeps
# a rootless gcc-12 under ~/opt/gcc12; fall back to it when PATH has none.
if ! command -v cc >/dev/null 2>&1; then
  if [ -x "$HOME/opt/gcc12/bin/cc" ]; then
    export PATH="$HOME/opt/gcc12/bin:$PATH"
  else
    echo "找不到 host C 工具链（cc/gcc）。请先安装 gcc，或把编译器目录加到 PATH。" >&2
    exit 1
  fi
fi
export PATH="$HOME/.cargo/bin:$PATH"

API="${TRACEAR_API:-24}"
TARGETS="${TRACEAR_ABIS:-arm64-v8a armeabi-v7a}"
OUT_ROOT="app/src/main/jniLibs"

declare -A TRIPLE=(
  [arm64-v8a]="aarch64-linux-android"
  [armeabi-v7a]="armv7-linux-androideabi"
  [x86_64]="x86_64-linux-android"
)
declare -A CLANG=(
  [arm64-v8a]="aarch64-linux-android${API}-clang"
  [armeabi-v7a]="armv7a-linux-androideabi${API}-clang"
  [x86_64]="x86_64-linux-android${API}-clang"
)

installed="$(rustup target list --installed 2>/dev/null || true)"
for abi in $TARGETS; do
  triple="${TRIPLE[$abi]:-}"
  if [ -z "$triple" ]; then
    echo "未知 ABI：$abi" >&2
    exit 1
  fi
  if ! grep -qx "$triple" <<<"$installed"; then
    echo "缺少 Rust target $triple；先运行：rustup target add $triple" >&2
    exit 1
  fi
  linker="$TOOLCHAIN/bin/${CLANG[$abi]}"
  if [ ! -x "$linker" ]; then
    echo "缺少 NDK 链接器：$linker" >&2
    exit 1
  fi

  echo "==> tracear $abi ($triple)"
  env \
    "CARGO_TARGET_$(echo "$triple" | tr 'a-z-' 'A-Z_')_LINKER=$linker" \
    "CC_${triple//-/_}=$linker" \
    "AR_${triple//-/_}=$TOOLCHAIN/bin/llvm-ar" \
    cargo build --release --manifest-path native/Cargo.toml --target "$triple"

  mkdir -p "$OUT_ROOT/$abi"
  cp "native/target/$triple/release/libtracear.so" "$OUT_ROOT/$abi/libtracear.so"
  "$TOOLCHAIN/bin/llvm-strip" --strip-unneeded "$OUT_ROOT/$abi/libtracear.so"
  printf '    %s  %s\n' "$(du -h "$OUT_ROOT/$abi/libtracear.so" | cut -f1)" \
    "$OUT_ROOT/$abi/libtracear.so"
done

echo "OK：libtracear.so 已写入 $OUT_ROOT/{$(echo "$TARGETS" | tr ' ' ',')}"
