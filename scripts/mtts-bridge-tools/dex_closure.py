#!/usr/bin/env python3
"""从 apktool smali 目录建类级调用图，按种子做可达闭包，输出保留/删除清单。

用法: python3 dex_closure.py <smali-root> [seed-file] [--keep-all-ifaces]
输出:
  dex_closure_keep.txt   保留类(smali FQN, L...;)
  dex_closure_drop.txt   拟删除类
"""
import os, re, sys, collections

ROOTS = [os.path.join(sys.argv[1], d) for d in os.listdir(sys.argv[1])
         if d.startswith('smali') and os.path.isdir(os.path.join(sys.argv[1], d))]
SEED_FILE = sys.argv[2] if len(sys.argv) > 2 else None

CLASS_RE = re.compile(r'^\.class\s+(?:\S+\s+)*(L[^;]+;)')
SUPER_RE = re.compile(r'^\.super\s+(L[^;]+;)')
IMPL_RE = re.compile(r'^\.implements\s+(L[^;]+;)')
REF_RE = re.compile(r'(L[a-zA-Z_$][a-zA-Z0-9_$]*/[a-zA-Z0-9_$/]+;)')
STR_RE = re.compile(r'^\s*const-string(?:/jumbo)?\s+[^,]+,\s*"([^"]+)"')

# 类 -> 依赖类
deps = collections.defaultdict(set)
# 类 -> 父类/接口
parents = collections.defaultdict(set)
# 接口/父类 -> 实现类
children = collections.defaultdict(set)
classes = set()
# 字符串常量（供反射种子）
strings = collections.defaultdict(set)

files = {}
for root_dir in ROOTS:
    for base, _, names in os.walk(root_dir):
        for n in names:
            if n.endswith('.smali'):
                p = os.path.join(base, n)
                files[p] = n

for p, n in files.items():
    text = open(p, encoding='utf-8', errors='replace').read()
    cm = CLASS_RE.search(text)
    if not cm:
        continue
    cls = cm.group(1)
    classes.add(cls)
    sm = SUPER_RE.search(text)
    if sm:
        parents[cls].add(sm.group(1))
        children[sm.group(1)].add(cls)
    for im in IMPL_RE.findall(text):
        parents[cls].add(im)
        children[im].add(cls)
    for ref in REF_RE.findall(text):
        if ref != cls:
            deps[cls].add(ref)
    for s in STR_RE.findall(text):
        strings[cls].add(s)

# 种子
seeds = set()
if SEED_FILE and os.path.exists(SEED_FILE):
    for line in open(SEED_FILE, encoding='utf-8'):
        line = line.strip()
        if line and not line.startswith('#'):
            seeds.add(line if line.startswith('L') else 'L' + line.replace('.', '/') + ';')

# 反射字符串 -> 类名
for cls, ss in strings.items():
    for s in ss:
        if re.fullmatch(r'[a-zA-Z_$][a-zA-Z0-9_$]*(?:\.[a-zA-Z_$][a-zA-Z0-9_$]*)+', s):
            cand = 'L' + s.replace('.', '/') + ';'
            if cand in classes:
                deps[cls].add(cand)

# BFS 闭包
keep = set()
queue = list(seeds)
while queue:
    c = queue.pop()
    if c in keep or c not in classes:
        continue
    keep.add(c)
    for d in deps.get(c, ()):
        if d not in keep:
            queue.append(d)
    # 保留接口/父类的所有实现（运行时注入）
    for p in parents.get(c, ()):
        for ch in children.get(p, ()):
            if ch not in keep:
                queue.append(ch)

drop = classes - keep
out = os.path.dirname(os.path.abspath(__file__)) + '/../.work'
os.makedirs(out, exist_ok=True)
open(out + '/dex_closure_keep.txt', 'w').write('\n'.join(sorted(keep)) + '\n')
open(out + '/dex_closure_drop.txt', 'w').write('\n'.join(sorted(drop)) + '\n')
print('classes=%d seeds=%d keep=%d drop=%d' % (len(classes), len(seeds), len(keep), len(drop)))
print('drop top packages:')
cnt = collections.Counter()
for c in drop:
    parts = c[1:-1].split('/')
    cnt['/'.join(parts[:2])] += 1
for k, v in cnt.most_common(20):
    print('  %5d %s' % (v, k))
