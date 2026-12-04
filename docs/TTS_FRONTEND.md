# TTS 前端（内嵌 Python 注音管线）

> 2026-11-22 起，**所有进引擎的文本一律先经注音前端处理成 `[[字词|pin1 yin2]]`
> 全注音文本**，再交给 `PinyinInline` → SSML phoneme 合成。发音不再依赖引擎
> 自带的拼音预测。

## 1）来源与搬运方式

前端源项目 `txt-to-tts` 现作为**本仓库的 git submodule**（路径 `txt-to-tts/`，
远程 `git@github.com:AlexIllinois2/txt-to-tts.git`；含 `annotate_tts.py` +
`decide_pinyin.py` + `large_pinyin_digits.tsv`，jieba 分词 + pypinyin + 41.3 万条
大词表 + 语境决策层 + 一/不/三声连读变调，27 轮人工校对沉淀出来的管线）。
**发音/词典只改 submodule 项目，本工程不维护副本**。submodule 锁定 commit，
可复现构建。首次拉取本工程需带 `--recursive`，或执行
`git submodule update --init --recursive`。

集成方式：**Chaquopy 17.2 内嵌 CPython 3.13**，`app/build.gradle` 的
`syncFrontend` task 挂在 `preBuild`，构建前把 3 个核心文件从 submodule 原样复制进
`app/src/main/python/`（零移植、零改写，发音行为与源项目完全一致），因此这 3 个
副本不入库、由 `.gitignore` 排除：

```
txt-to-tts/annotate_tts.py          → app/src/main/python/annotate_tts.py
txt-to-tts/decide_pinyin.py         → app/src/main/python/decide_pinyin.py
txt-to-tts/large_pinyin_digits.tsv  → app/src/main/python/large_pinyin_digits.tsv
（本工程）frontend_adapter.py        → 适配层：warmup / annotate / status
```

**改发音的标准流程**：在 `txt-to-tts/` 内改词典/规则 → 在 submodule 里
commit + push → 回本工程执行 `git submodule update --remote txt-to-tts` 更新
gitlink → 提交本工程。想即时验证可跑 `scripts/sync_frontend.sh`（从 submodule
复制 + 冒烟），正常构建无需手动跑。

## 2）数据流与接入点

```
系统 TTS (BdTtsService) ─┐
Legado HTTP /tts        ─┼→ EngineController.doSynthesize ─┐
听书 synthesizeForBook  ─┤                                 ├→ PinyinInline → SSML → 引擎
设置页冒烟              ─┘   EngineController.synthesizeStream ┘
                                     ▲
                        TextFrontend.annotate（两个汇聚点各一次）
```

- `frontend_adapter.annotate(text)` 语义：
  - 裸汉字 run → 全注音；
  - **已有 `[[字词|拼音]]` 标记 → 原样保留**（部分/全部注音的输入都支持；
    全注音文本再次进入走「无裸汉字」快速直通，幂等且近零开销）；
  - SSML（`<speak>`/`<phoneme>`）原样放行；
  - 未就绪 / 失败 → 返回 null，Kotlin 侧按原文朗读兜底（引擎自带 g2p + 规则仍在）。
- 适配层的 `[[...]]` 正则与 `PinyinInline.java` 的 TAG 逐字符一致，杜绝两边
  语法漂移。

## 3）生命周期与开销

- **启动**：`EngineController` 构造时 `TextFrontend.warmup()`（后台线程）。
  最慢两步：jieba 349k 词条加载（有磁盘 cache，首次最慢）、41.3 万条大词表
  解析装载。就绪前所有句子按原文合成，不堵朗读；就绪后自动切到全注音。
- **每句**：短句（≤120 字）注音约几十 ms，与 host2 合成耗时可忽略；适配层
  全程持锁串行，与引擎串行合成模型一致。
- **内存**：内嵌解释器 + jieba + 大词表 Python 堆峰值约 200~300MB，与 host2
  daemon（模型）分属两个进程。低端机若吃紧，可撤掉 `large_pinyin_digits.tsv`
  降级为「无大词表」模式（管线自带 `os.path.exists` 兜底，仍能用）。
- **APK 体积**：CPython 运行时 + jieba（vendor 19M 源码）/pypinyin + TSV ≈ +35~40MB（arm64-v8a）。

## 4）构建要求

- `build.gradle`（根）声明 `com.chaquo.python` 17.2.0（官方兼容 AGP 7.3~9.5、
  Python 3.10~3.14、minSdk 24+；本项目 AGP 9.5.3 / minSdk 26 / arm64-v8a 可用）。
- `app/build.gradle`：`chaquopy { defaultConfig { version = "3.13"; pip {
  install("pypinyin==0.55.0") } } }`。
- **jieba 不走 pip**：Chaquopy 的 pip 只认 Android wheel，jieba 在 PyPI 只有
  sdist、chaquo.com 预编译索引也没有，会报
  `No matching distribution found for jieba==0.42.1 (from versions: none)`。
  已 vendor 到 `src/main/python/jieba/`（0.42.1，纯 Python；裁掉 analyse/ 与
  lac_small/，42M → 19M）。注意 `prob_*.py` / `char_state_tab.py` 是非 Jython
  平台的真实数据源（模块顶层 import），不能删；升级 jieba 时对照上游手工同步。
- 构建机 Python 大小版本必须等于 app 版本（当前构建机 python3 = 3.13.12 ✓），且要有
  pip；构建时联网从 PyPI 拉 pypinyin（纯 Python 包，universal wheel）。
- 运行时无 setuptools / pkg_resources：jieba `_compat.py` 自带 ImportError
  兜底（`get_module_res` 退化为 `__file__` 相对寻址），已模拟验证全链路可用。
- Chaquopy 会把源码目录里的数据文件（TSV）随代码一起打进 APK 并在运行时解包，
  `annotate_tts.py` 里 `os.path.dirname(__file__)` 相对寻址天然可用。

## 5）增量规则：unified_rule 不再进引擎，改为前端覆写

原先 merged 规则原子写进引擎资源根、随引擎 init 加载。前端接管发音后**引擎恒为
空规则**（`RuleManager.apply` 恒写 `NO_RULES_TEXT`，`rep.sha` 恒为
`NO_RULES_SHA` → 规则变化不再换代数、不再重建引擎 / daemon），merged 规则改为
**前端的增量读音覆写**：

```
RuleManager.apply（三层合并照旧）→ files/rules/merged_unified_rule.txt
        ↓ EngineController.applyRules → TextFrontend.setRules（每次合成前）
frontend_adapter.set_rules（mtime+size 指纹缓存）→ frontend_rules.load
        ↓ annotate 时逐段套用
frontend_rules.apply(原文, 注音输出) → 读音覆写后的注音文本
```

- 覆写语义：文件顺序逐条套用、后条覆盖前条；显式 `hua4` 直接覆写音节、
  `*n` 只改前端预测音节的声调、`NONE`=无条件。
- 条件支持（vendor 1270 条实测 99.7%）：`TEXT(...)` 上下文正则（内层组定目标，
  `[a|b]` 备选转 `(?:a|b)`）、`!TEXT`、`WORD_INSIDE(0/-1)`（jieba 近似词位，
  两者同真=单字词）、无条件。PINYIN/POS 共 4 条跳过并计数（其中「不/一」变调
  前端已原生处理）；`*6` 等非法声调在应用时自然失效。
- 儿化：消费端 `[[词|拼音]]` 逐字对应，无法表达合并式儿化 → `none5` 与
  r-尾音节统一转成「去 r + 儿标 er5」（`片儿 pianr1` → `pian1 er5`）。
- 安全性：覆写前校验「标签字序列 == 原文汉字投影」，对不上就整段放弃，绝不硬改；
  单段失败只影响该段，按未覆写结果继续。
- 听书模式 / 规则总开关短路：前端不套规则（`set_rules(None)`），发音完全由
  .tts 注音决定，与原听书语义一致。

### 5.1）外挂 py 规则（最高权重，免重打包热改）

少量规则改动不用重打包安装，两种放法（任选其一）：

**方式 A：规则页「添加规则文件」导入 .py（推荐）。** 与 .txt 规则同一入口、同一列表
管理（启停 / 拖动排序 / 移除），本地 SAF 导入和网络下载（URL 以 .py 结尾）都支持。
py 来源**不进文本合并**（py 是代码，merge 会毁掉它），由 `RuleManager.apply`
物化到 `files/rules/frontend_extra.py`：多个启用的 py 来源按列表**反序拼接**
（列表越靠上越后定义 → 胜出，与文本层「越靠上优先级越高」体感一致）；一个启用
来源都没有就删掉物化文件。列表行会标「外挂 py（最高权重）」，编辑只提供文本编辑器
（表单编辑会往文件追加 unified_rule 文本，塞进 LINES 外会破坏模块，已屏蔽）。

**方式 B：adb push 到外部存储（手工）。**
`Android/data/<包名>/files/rules/frontend_extra.py`。

`TextFrontend.extraRulesPath` 的取用优先级：内部物化文件（方式 A）> 外部文件
（方式 B）> 都不存在时给外部路径当 push 落点。想用方式 B 的文件，在规则页禁用
py 来源即可。

改完保存、下一次合成自动生效（指纹含 mtime，热重载，不用重启 app / 引擎 / daemon）。

文件支持两种形态（可只用其一），由 `frontend_rules.load_extra_py` 装载：

```python
# 形态一：LINES —— 与 unified_rule 完全同格式的规则文本（复用同一解析器，零新语义）。
# 追加在 merged 规则之后，本层「后条覆盖前条」语义使它天然压过 vendor/upstream/user。
LINES = """
行    hang2    TEXT(雪中悍刀(行))
漂   piao3    NONE
"""

# 形态二：override 钩子 —— 文本格式表达不了的任意加工（每段注音输出调用一次）。
def override(raw, annotated):
    # raw: 本段原文；annotated: 全注音文本（[[词|pin1 yin2]]）
    return annotated          # 返回非字符串视为放弃本次加工
```

- 权重：merged（user > upstream > vendor 合并结果）先套，外挂后套 → **外挂最高**；
  override 钩子最后执行，可改写一切。
- 容错：坏 py 只丢外挂、merged 规则保留（logcat 有 traceback）；override 抛异常 /
  返回非字符串按未加工处理。均不阻断朗读。
- 听书模式 / 规则总开关短路时外挂同样不生效（与 merged 一致）。
- 诊断：`TextFrontend.describe()` 会显示 `外挂 py +N 条` / `外挂 override 钩子`；
  `merge_report.txt` 记 `外挂py=N`。
- 注意：exec 的是用户自己的文件 = 任意代码执行，与 root / Shizuku 授权同一信任级别。

## 6）边界与已知取舍

- 听书模式（全注音 .tts）几乎零开销直通；普通模式（用户规则开启）下，全注音
  意味着发音由 phoneme 覆写主导，规则对已注音的字不再生效——这正是
  「前端统一发音」的设计意图，规则层继续兜住前端没覆盖到的文本规范化。
- 前端只在 app 进程可用（arm64-v8a；x86_64 模拟器如 MuMu 走 houdini 转译，
  与其余 so 的处理方式相同）。
- `TextFrontend.describe()` 供诊断展示：`未就绪(重试 n/3)` /
  `内嵌 Python · ready|loading|failed: ...`。
