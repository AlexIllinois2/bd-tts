#!/usr/bin/env bash
# 把 ../txt-to-tts（注音前端源项目）的三个核心文件同步进 app/src/main/python/，
# 并跑一次适配层冒烟，确认新词典/规则仍能正常出全注音。
#
# 用法：scripts/sync_frontend.sh [源目录]    # 默认 ../txt
set -euo pipefail
cd "$(dirname "$0")/.."

SRC="${1:-../txt-to-tts}"
DST="app/src/main/python"
FILES=(annotate_tts.py decide_pinyin.py large_pinyin_digits.tsv)

for f in "${FILES[@]}"; do
  if [[ ! -f "$SRC/$f" ]]; then
    echo "错误：$SRC/$f 不存在" >&2
    exit 1
  fi
done

for f in "${FILES[@]}"; do
  if cmp -s "$SRC/$f" "$DST/$f"; then
    echo "未变化：$f"
  else
    cp -v "$SRC/$f" "$DST/$f"
  fi
done

echo "---- 冒烟 ----"
python3 - <<'EOF'
import sys
sys.path.insert(0, "app/src/main/python")
import frontend_adapter as fa
fa.warmup()
st = fa.status()
assert st.startswith("ready"), st  # 可能带增量规则后缀，如 "ready · 无规则"
out = fa.annotate("崔瀺重重关上玄都观的大门，说好了的事，你小子休想反悔。")
assert out and out.count("[[") >= 6, out
print("冒烟通过：", out)
EOF
