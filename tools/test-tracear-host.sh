#!/usr/bin/env bash
# Desktop smoke test for the TraceAR JNI bridge (no Android device needed).
#   bash tools/test-tracear-host.sh
set -euo pipefail
cd "$(dirname "$0")/.."
source tools/env.sh

if ! command -v cc >/dev/null 2>&1; then
  if [ -x "$HOME/opt/gcc12/bin/cc" ]; then
    export PATH="$HOME/opt/gcc12/bin:$PATH"
  else
    echo "找不到 host C 工具链（cc/gcc）" >&2
    exit 1
  fi
fi
export PATH="$HOME/.cargo/bin:$PATH"

echo "==> cargo build (host)"
cargo build --release --manifest-path native/Cargo.toml

OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
echo "==> javac + java"
javac -d "$OUT" \
  app/src/main/java/com/dimerry/artrack/TracearNative.java \
  native/tests/com/dimerry/artrack/TracearHostSmoke.java
java -Djava.library.path="$PWD/native/target/release" \
  -cp "$OUT" com.dimerry.artrack.TracearHostSmoke
