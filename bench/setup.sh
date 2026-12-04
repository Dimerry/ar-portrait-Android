#!/usr/bin/env bash
# 一次性准备：下载桌面版 OpenCV（只在本机缓存，不入库）
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p lib
JAR="lib/opencv-4.9.0-0.jar"
URL="https://repo1.maven.org/maven2/org/openpnp/opencv/4.9.0-0/opencv-4.9.0-0.jar"
if [ -f "$JAR" ]; then
  echo "已存在: $JAR"
else
  echo "下载 $URL"
  curl -fSL --max-time 600 -o "$JAR" "$URL"
fi
ls -lh "$JAR"