# 嫁接计划：MultiTTS 最小环境 ← bd-tts 完整功能

## 路线选择

以 apktool 反编译出的 MultiTTS（smali/dex + res + assets + 5 so）为**可构建壳**，
以 JADX 导出的 Java 源码为**可读基底和改动参考**。
理由：逆向 Java 全量重编译会撞上大量外部依赖与混淆引用，不能稳定产出 APK；
smali 壳可原样重建并保留 MultiTTS 真 ART + licbag 授权链路。
每阶段改动以 smali patch/JNI/资源增量形式落库，Java 基底用于定位与对照。

## 阶段

### P0 基线固化（进行中）
- [x] 剪裁版修掉 `libspeexdsp.so` 缺失闪退并装机
- [ ] `tools/build_min.sh` 从原版 APK 一键重建 5-so 签名包
- [ ] `tools/export_java.sh` 导出 Java 基底并提交
- [ ] 基线 APK 命令行验证（广播/host2，零 UI）

### P1 关键链路标注
- 在 Java 基底里定位并记录：
  - `org.nobody.multitts.service.TTSService.onSynthesizeText` — 文本入口
  - `SpeechEngineLoader` / `n4/a.d` / `R6/p` / `R6/q` / `SpeexBridge` — 合成链
  - `AppContext` — 全局 Context
  - 语音/授权/assets 路径
- 产出 `docs/HOOKS.md`：注入点、调用约定、数据流。

### P2 文本前端嫁接（最高价值）
- 把 bd-tts 注音前端（`annotate_tts.py` / `decide_pinyin.py` /
  `large_pinyin_digits.tsv` / `frontend_rules.py`，Chaquopy Python 3.14 + jieba）
  塞进 MultiTTS 壳，凡进入引擎的文本先过一遍全注音。
- 方案待定：A) assets 释放 + JNI 内嵌 Python；B) Java 侧等价实现（风险高，
  会偏离 27 轮校对的前端，不优先）。
- 增量规则（`merged_unified_rule.txt` / 外挂 `frontend_extra.py`）沿用现有语义。

### P3 功能嫁接
- 书籍导入/章节切分/书架、听书服务与播放队列、偏好设置、诊断页面、
  host2 后端选择与自动部署。
- 资源合并风险：bd-tts 的 `res` 与 MultiTTS 的 `res` 类型/ID 冲突，
  需在 apktool 工作目录内做增量合并后统一重编译，避免直接覆盖 `public.xml`。

### P4 自包含与打包
- 内置授权 zip / 语音包兜底（不入库，由本地脚本注入）。
- 内置 `host2_serve` 二进制（仅作兜底后端，非默认路径）。
- 最终 APK 体积/ABI 校验、签名、安装回归。

### P5 真机验证
- 全程命令行：`am broadcast` 触发内部合成入口 + logcat + 输出 PCM 校验。
- 对照：剪裁基线 vs 嫁接版，确认无新增 so 缺失、无闪退、音频有效。

## 合并技术方案（候选，需 P1 验证）

1. 壳：`tools/build_min.sh` 产出 `.work/apktool/`（apktool 反编译目录，5 so）。
2. bd-tts 侧：主仓库 Gradle 产物里的 `classes*.dex` 用 baksmali 展开为
   `smali_classes5/` 等，直接塞进壳目录；避免逆向 Java 全量重编译。
   - 类冲突（Kotlin stdlib / OkHttp 等）需先做类名集合对比，冲突类保留 MultiTTS 版本。
   - 前端 Python 脚本/词典作为 assets 注入，不走 dex。
3. 资源：`bridge/bdtts/res/` 只有 5 个文件，优先手工合并进壳的 `res/values/`，
   不整体替换 `public.xml`；Compose 依赖的类随 dex 一起带入。
4. Manifest：把 bd-tts 的 Service/Activity/权限条目增量加到壳的 `AndroidManifest.xml`。
5. 输出：apktool b → zipalign → debug 签名 → 装机 → 命令行验证。

## 已知风险
- `libspeechengine.so` 的 licbag 可能绑定签名/包名：重签后授权需实测。
- `libspeexdsp.so` 之后可能还有按需加载的 JNI 桥（Ner/Ngr/RNNoise），
  触发到再补，不盲目全量加回。
- APK 内同时存在两套构建链（apktool smali + Chaquopy Python）时的
  nativeLibraryDir 冲突需实测。
