#!/usr/bin/env bash
# 把 MultiTTS 的「引擎运行时」(3 dex + 5 so) 准备进 bd-tts 工程,供真 JNI 桥嫁接使用。
#
# 背景: JNI 符号只绑定类名 com.bytedance.speech.speechengine.bridge.SpeechEngineBridge,
#   与 applicationId 无关。MultiTTS 能出声靠的是 ART 真 JNIEnv + patch 过的 so,
#   而不是 dex 大小。这里把它的运行时整包带进来当 bd-tts 的内置引擎依赖:
#     - 3 个 dex 放到 assets/mtts_runtime/ (运行期释放后 DexClassLoader 加载)
#     - 5 枚 so 放到 jniLibs/arm64-v8a/  (ART 按 SYSTEM.loadLibrary 加载)
#
# dex 来源: MultiTTS 最小包里的 classes.dex / classes2.dex / classes3.dex
#   (这三个是 MultiTTS 本体; classes4.dex 是注入的命令行入口, 不要)
# so 来源: apktool 工作目录 lib/arm64-v8a/ (libspeechengine.so 已 patch licbag)
#
# 素材链路（mtts-bridge 实验仓库已于 2026-11-28 删除，工具与文档归档在
# scripts/mtts-bridge-tools/ 与 docs/mtts-bridge/）：
#   原版 MultiTTS APK → build_min.sh（apktool 重建 + patch_licbag.sh 5 处
#   NOP 0xc5ff04/0xc6092c/0xc613f8/0xc61414/0xc6148c）→ multitts-min.apk
#   → 本脚本抽 3 dex + 5 so 进 app。运行时素材已就位（assets/mtts_runtime
#   + jniLibs/arm64-v8a），只有换 MultiTTS 版本时才需要重跑这条链。
#
# 合规: 来自你设备上合法持有的 MultiTTS APK, 仅本机提取, 全部落入 gitignore 目录, 不入库。
# 用法: scripts/prepare_mtts_runtime.sh [--verify]
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
APP="$(dirname "$HERE")/app/src/main"
OUT_DEX="$APP/assets/mtts_runtime"
OUT_SO="$APP/jniLibs/arm64-v8a"
SRC_APK="${MTTS_MIN_APK:-$HERE/mtts-bridge-tools/multitts-min.apk}"
SRC_SO="${MTTS_MIN_SO_DIR:-$HERE/mtts-bridge-tools/multitts-min-lib/arm64-v8a}"
KEEP_SO="libspeechengine.so libsscronet.so libttboringssl.so libttcrypto.so libspeexdsp.so"
KEEP_DEX="classes.dex classes2.dex classes3.dex"

verify_only=0
[[ "${1:-}" == "--verify" ]] && verify_only=1

if [[ ! -f "$SRC_APK" ]]; then
  echo "× 找不到 MultiTTS 最小包: $SRC_APK" >&2
  echo "  运行时素材已在 app/src/main 就位则无需本脚本；" >&2
  echo "  确需重建: 用 build_min.sh 从原版 MultiTTS APK 生成" >&2
  echo "  （工具在 scripts/mtts-bridge-tools/，步骤见 docs/mtts-bridge/README.md），"
  echo "  或用 MTTS_MIN_APK / MTTS_MIN_SO_DIR 指定现成产物路径" >&2
  exit 1
fi
if [[ ! -d "$SRC_SO" ]]; then
  echo "× 找不到 patch so 目录: $SRC_SO" >&2
  exit 1
fi

echo "== 源: $SRC_APK"
if (( verify_only )); then
  echo "== 校验模式: 只比对, 不复制"
fi

if (( ! verify_only )); then
  mkdir -p "$OUT_DEX" "$OUT_SO"
fi

# --- dex: 从 apk 直接抽出到 assets/mtts_runtime/ ---
tmp=$(mktemp -d)
# 沙箱可能拦截 rm, 用 python 清理临时目录(失败不影响主流程)
trap 'python3 -c "import shutil,sys; shutil.rmtree(sys.argv[1], ignore_errors=True)" "$tmp" 2>/dev/null || true' EXIT
for d in $KEEP_DEX; do
  if ! unzip -p "$SRC_APK" "$d" > "$tmp/$d" 2>/dev/null || [[ ! -s "$tmp/$d" ]]; then
    echo "× APK 里缺 dex: $d" >&2; exit 1
  fi
  if (( verify_only )); then
    if [[ -f "$OUT_DEX/$d" ]] && cmp -s "$tmp/$d" "$OUT_DEX/$d"; then
      echo "✓ dex $d ($(stat -c%s "$tmp/$d") B) 一致"
    else
      echo "× dex $d 缺失或不一致" >&2; exit 1
    fi
  else
    cp "$tmp/$d" "$OUT_DEX/$d"
    echo "== dex → assets/mtts_runtime/$d ($(stat -c%s "$tmp/$d") B)"
  fi
done

# --- so: 5 枚引擎运行时(libspeechengine.so 已 patch licbag) ---
for s in $KEEP_SO; do
  src="$SRC_SO/$s"
  [[ -f "$src" ]] || { echo "× 缺 so: $src" >&2; exit 1; }
  if (( verify_only )); then
    if [[ -f "$OUT_SO/$s" ]] && cmp -s "$src" "$OUT_SO/$s"; then
      echo "✓ so $s ($(stat -c%s "$src") B) 一致"
    else
      echo "× so $s 缺失或不一致" >&2; exit 1
    fi
  else
    cp "$src" "$OUT_SO/$s"
    echo "== so → jniLibs/arm64-v8a/$s ($(stat -c%s "$src") B)"
  fi
done

# 校验 patch 真的在(5 处条件跳转应为 NOP d503201f, 小端 1f 20 03 d5)
if command -v python3 >/dev/null; then
  python3 - "$OUT_SO/libspeechengine.so" <<'PY'
import sys, struct
p = sys.argv[1]
data = open(p, 'rb').read()
NOP = 0xd503201f
pts = (0xc5ff04, 0xc6092c, 0xc613f8, 0xc61414, 0xc6148c)
bad = [hex(a) for a in pts if struct.unpack_from('<I', data, a)[0] != NOP]
if bad:
    print('× libspeechengine.so 未见 licbag patch @', ','.join(bad), file=sys.stderr)
    sys.exit(1)
print('✓ libspeechengine.so licbag patch 5/5 已生效')
PY
fi

echo "== 完成: 运行时素材已就位(全部在 gitignore 目录, 不入库)"
