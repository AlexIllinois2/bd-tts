#!/usr/bin/env bash
# 用 apktool 工作目录（.work/apktool，已注入入口 receiver）+ 入口 classes5.dex 打包。
# 前置: tools/compile_entry.sh 已生成 entry/dexout/classes.dex
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
W="$ROOT/.work/apktool"
OUT="${1:-$ROOT/dist/mtts-min-entry.apk}"
RAW="$ROOT/.work/entry-raw.apk"

APKTOOL_JAR="${APKTOOL_JAR:-/home/v/.local/share/apktool/apktool.jar}"
JH="${JAVA_HOME_DIR:-/nix/store/74icc1j3bvsjqs51mih1qh9gafawpdq2-openjdk-21.0.13.0.2+1}"
BT="${BT_DIR:-/nix/store/4m30dlfg4q3ls2k2vq0zckzprsx0vj4f-android-sdk-build-tools-35.0.0/libexec/android-sdk/build-tools/35.0.0}"
KEYSTORE="${KEYSTORE:-/home/v/.android/debug.keystore}"
export PATH="$JH/bin:$PATH"

echo "[1/4] apktool build ..."
java -jar "$APKTOOL_JAR" b "$W" -o "$RAW" --use-aapt2 -j 4 >/dev/null

echo "[2/4] inject entry dex (next consecutive slot) ..."
python3 - "$RAW" "$ROOT/entry/dexout/classes.dex" <<'PY'
import zipfile, shutil, sys, os, re
apk, dex = sys.argv[1], sys.argv[2]
tmp = apk + '.new'
with zipfile.ZipFile(apk) as zin:
    used = set()
    for n in zin.namelist():
        m = re.fullmatch(r'classes(\d+)\.dex', n)
        if m: used.add(int(m.group(1)))
        elif n == 'classes.dex': used.add(0)
# Android 多 dex 编号约定: classes.dex, classes2.dex, classes3.dex ...（无 classes1.dex）
slot = 2
while slot in used:
    slot += 1
name = 'classes%d.dex' % slot
with zipfile.ZipFile(apk) as zin, zipfile.ZipFile(tmp, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item, zin.read(item.filename))
    zout.write(dex, name)
shutil.move(tmp, apk)
print('injected', name, os.path.getsize(dex), 'bytes')
PY

echo "[3/4] zipalign ..."
"$BT/zipalign" -p -f 4 "$RAW" "$OUT"

echo "[4/4] sign ..."
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android "$OUT" 2>/dev/null
"$BT/apksigner" verify "$OUT" && ls -lh "$OUT"
