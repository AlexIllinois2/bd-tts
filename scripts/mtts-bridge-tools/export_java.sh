#!/usr/bin/env bash
# 从最小运行环境 APK 导出逆向 Java 源码到 base/java/。
# 用法: tools/export_java.sh [input.apk]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JADX_JAR="${JADX_JAR:-/home/v/.local/share/rea/android/jadx-headless-mcp-0.7.1-all.jar}"
JAVA_HOME_DIR="${JAVA_HOME_DIR:-/nix/store/74icc1j3bvsjqs51mih1qh9gafawpdq2-openjdk-21.0.13.0.2+1}"
JAVA_BIN="${JAVA_BIN:-$JAVA_HOME_DIR/bin/java}"
JAVAC_BIN="${JAVAC_BIN:-$JAVA_HOME_DIR/bin/javac}"
SRC_APK="${1:-${MTTS_MIN_APK:-/tmp/multitts-min-speex-aligned.apk}}"
OUT_DIR="${ROOT}/base/java"
WORK_DIR="${ROOT}/.work/export-java"

if [[ ! -f "$SRC_APK" ]]; then
  echo "找不到输入 APK: $SRC_APK" >&2
  echo "用法: tools/export_java.sh <apk>  或设置 MTTS_MIN_APK" >&2
  exit 1
fi
for f in "$JADX_JAR" "$JAVA_BIN" "$JAVAC_BIN"; do
  [[ -e "$f" ]] || { echo "找不到工具: $f" >&2; exit 1; }
done

mkdir -p "$WORK_DIR" "$OUT_DIR"
"$JAVAC_BIN" -cp "$JADX_JAR" -d "$WORK_DIR" "${ROOT}/tools/ExportJava.java"
"$JAVA_BIN" -cp "$JADX_JAR:$WORK_DIR" ExportJava "$SRC_APK" "$OUT_DIR"
echo "Java 基底已导出: $OUT_DIR"
