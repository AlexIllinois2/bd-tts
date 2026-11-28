#!/usr/bin/env bash
# 让 licbag 的包名校验接受当前包名（org.nobody.multitts）。
#
# 原理：libspeechengine.so 里 licbag 校验把 JNI getPackageName() 得到的运行时包名
# 与 licbag 解密出的期望包名（com.lechuan.mdwz）做 strcmp，不等则跳错误块 →
# init 返回 -1205，引擎不出声。这里把这 5 条"比较失败→错误块"的条件跳转改成
# AArch64 NOP（0xd503201f），使控制流无论比较结果都落到成功路径，等价于无条件
# 接受当前包名。
#
# 修改点（VA==文件偏移，ELF 第一段 LOAD vaddr=0）：
#   0xc5ff04  cbnz w0 -> 0xc5ff58   strcmp 失败
#   0xc6092c  cbnz w0 -> 0xc60980   strcmp 失败
#   0xc613f8  tbnz w0,#31 -> 0xc61440  strncmp 负
#   0xc61414  b.gt -> 0xc61440      strncmp 正
#   0xc6148c  cbnz w0 -> 0xc614b8   strcmp 失败
#
# 用法：tools/patch_licbag.sh [so文件]
#   默认 so 路径为 .work/apktool/lib/arm64-v8a/libspeechengine.so
# 幂等：已 patch 会跳过；原始字节不匹配会报错退出（防止 so 版本漂移误改）。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SO="${1:-$ROOT/.work/apktool/lib/arm64-v8a/libspeechengine.so}"

python3 - "$SO" <<'PY'
import sys, struct

path = sys.argv[1]
data = bytearray(open(path, 'rb').read())

# (地址, 期望原始 word, 说明)
PATCHES = [
    (0xc5ff04, 0x350002a0, 'cbnz w0, 0xc5ff58  (strcmp 失败)'),
    (0xc6092c, 0x350002a0, 'cbnz w0, 0xc60980  (strcmp 失败)'),
    (0xc613f8, 0x37f80240, 'tbnz w0,#31, 0xc61440  (strncmp <0)'),
    (0xc61414, 0x5400016c, 'b.gt 0xc61440  (strncmp >0)'),
    (0xc6148c, 0x35000160, 'cbnz w0, 0xc614b8  (strcmp 失败)'),
]
NOP = 0xd503201f

# 先全部检查，避免改一半失败
status = []
for addr, expect, desc in PATCHES:
    cur = struct.unpack_from('<I', data, addr)[0]
    if cur == NOP:
        status.append((addr, desc, 'already'))
    elif cur == expect:
        status.append((addr, desc, 'patch'))
    else:
        sys.stderr.write(
            f'ERROR: {path} @0x{addr:x} 期望 0x{expect:08x} 或 NOP，'
            f'实际 0x{cur:08x}；so 版本可能已变，拒绝修改。\n')
        sys.exit(1)

changed = 0
for addr, desc, act in status:
    if act == 'patch':
        struct.pack_into('<I', data, addr, NOP)
        changed += 1
    print(f'  0x{addr:06x}  {act:8s}  {desc}')

if changed:
    open(path, 'wb').write(data)
    print(f'patched {changed} branch(es) -> NOP in {path}')
else:
    print(f'already patched, no change: {path}')
PY
