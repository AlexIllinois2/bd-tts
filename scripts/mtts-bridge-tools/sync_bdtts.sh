#!/usr/bin/env bash
# 把 bd-tts 主仓库当前工作区源码同步到子项目，作为嫁接工作副本。
# 用法: tools/sync_bdtts.sh [bd-tts/app/src/main 路径]
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SRC="${1:-$ROOT/../app/src/main}"
DST="${ROOT}/bridge/bdtts"

[[ -d "$SRC" ]] || { echo "找不到 bd-tts 源目录: $SRC" >&2; exit 1; }
mkdir -p "$DST"
for d in java kotlin python jni aidl res assets; do
  if [[ -d "$SRC/$d" ]]; then
    mkdir -p "$DST/$d"
    cp -a "$SRC/$d/." "$DST/$d/"
    echo "synced: $d"
  fi
done
printf '%s\n' "$(date -Is) <- $SRC" > "$DST/SYNCED_FROM.txt"
echo "工作副本: $DST"
