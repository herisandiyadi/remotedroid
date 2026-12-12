#!/usr/bin/env bash
# Uji JVM untuk WsCodec (murni, tanpa Android).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
KOTLIN_HOME="$HOME/workspace/tools/kotlin-1.9.24/kotlinc"
export JAVA_HOME="$HOME/workspace/jdk21"
export PATH="$JAVA_HOME/bin:$PATH"

OUT_DIR="$ROOT_DIR/app/build/test"
mkdir -p "$OUT_DIR"

"$KOTLIN_HOME/bin/kotlinc" -J-Xmx512m \
  "$ROOT_DIR/app/src/main/java/id/remotedroid/app/WsCodec.kt" \
  "$ROOT_DIR/test/WsCodecTest.kt" \
  -include-runtime \
  -d "$OUT_DIR/wscodec-test.jar"

"$JAVA_HOME/bin/java" -jar "$OUT_DIR/wscodec-test.jar"
