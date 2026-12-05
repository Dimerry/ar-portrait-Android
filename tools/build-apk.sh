#!/usr/bin/env bash
# 一键构建签名 APK。签名口令从环境变量读，不落盘。
#   export AR_STORE_PASSWORD=xxx
#   bash tools/build-apk.sh
set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=tools/env.sh
source tools/env.sh

KS_FILE="keystore/arportrait-release.jks"
if [ ! -f "$KS_FILE" ]; then
  echo "缺少签名文件 $KS_FILE" >&2
  exit 1
fi
: "${AR_STORE_PASSWORD:=$(grep -m1 '^storePassword=' keystore/keystore.properties 2>/dev/null | cut -d= -f2- || true)}"
: "${AR_STORE_PASSWORD:?请先 export AR_STORE_PASSWORD（keystore 口令）}"
: "${AR_KEY_PASSWORD:=$(grep -m1 '^keyPassword=' keystore/keystore.properties 2>/dev/null | cut -d= -f2- || true)}"

FEED_ARGS=()
if [ -n "${AR_UPDATE_FEED_URL:-}" ]; then
  FEED_ARGS+=("-PAR_UPDATE_FEED_URL=$AR_UPDATE_FEED_URL")
fi

# TraceAR 原生内核（Rust → .so）。SKIP_TRACEAR=1 可跳过（例如复用已有 jniLibs）。
if [ "${SKIP_TRACEAR:-0}" != "1" ]; then
  bash tools/build-tracear.sh
fi

"$GRADLE_BIN" assembleRelease --no-daemon --console=plain \
  -PAR_STORE_FILE="$KS_FILE" \
  -PAR_STORE_PASSWORD="$AR_STORE_PASSWORD" \
  -PAR_KEY_ALIAS="${AR_KEY_ALIAS:-arportrait}" \
  -PAR_KEY_PASSWORD="${AR_KEY_PASSWORD:-$AR_STORE_PASSWORD}" \
  "${FEED_ARGS[@]}"

VERSION=$(grep -oP 'versionName\s+"\K[^"]+' app/build.gradle | head -1)
OUT="ar-portrait-${VERSION}.apk"
cp app/build/outputs/apk/release/app-release.apk "$OUT"
echo "OK -> $OUT ($(du -h "$OUT" | cut -f1))"
