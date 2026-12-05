#!/usr/bin/env bash
# 手动把注音前端核心文件从 git submodule txt-to-tts 同步进 app/src/main/python/，
# 并跑一次适配层冒烟，确认新词典/规则仍能正常出全注音。
#
# 正常构建无需手动跑：app/build.gradle 的 syncFrontend task 已挂在 preBuild 上，
# 每次 assemble/install 都会自动按内容变化刷新。本脚本用于改完拼音后的即时验证。
#
# 用法：scripts/sync_frontend.sh [源目录]    # 默认仓库内 submodule txt-to-tts
set -euo pipefail
cd "$(dirname "$0")/.."

SRC="${1:-txt-to-tts}"
DST="app/src/main/python"
FILES=(annotate_tts.py decide_pinyin.py large_pinyin_digits.tsv frontend_adapter.py frontend_rules.py tts_pipeline.py)

if [[ ! -d "$SRC/.git" && ! -f "$SRC/.git" ]]; then
  echo "错误：$SRC 不是 git submodule/仓库；请先 git submodule update --init --recursive" >&2
  exit 1
fi

for f in "${FILES[@]}"; do
  if [[ ! -f "$SRC/$f" ]]; then
    echo "错误：$SRC/$f 不存在（submodule 未 checkout 到含该文件的 commit？）" >&2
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
