#!/usr/bin/env bash
# 编译并运行离线基准。core/ 与 App 共用同一份追踪内核，所以这里测的行为就是真机行为。
#
#   ./run.sh                                  # 跑默认参数组合
#   ./run.sh --profile=legacy,full --frames=360
#   ./run.sh --selftest                       # 只跑旋转预测的数学自检
set -euo pipefail
cd "$(dirname "$0")"

JAR="lib/opencv-4.9.0-0.jar"
if [ ! -f "$JAR" ]; then
  echo "缺少 $JAR，先跑 ./setup.sh" >&2
  exit 1
fi

OUT="build/classes"
rm -rf "$OUT"
mkdir -p "$OUT"

source "$(dirname "$0")/../tools/env.sh" >/dev/null 2>&1 || true
if ! command -v javac >/dev/null 2>&1; then
  echo "找不到 javac，请先 source ~/opt/env.sh" >&2
  exit 1
fi

javac -nowarn -d "$OUT" -cp "$JAR" \
  $(find ../core/src/main/java src -name '*.java')

case "${1:-}" in
  --real)
    shift
    java -cp "$OUT:$JAR" bench.RealPrint "$@"
    ;;
  --mru)
    shift
    java -cp "$OUT:$JAR" bench.MruTest "$@"
    ;;
  *)
    java -cp "$OUT:$JAR" bench.BenchMain "$@"
    ;;
esac