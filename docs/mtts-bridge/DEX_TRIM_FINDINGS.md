# REA 调用链分析 + dex 剪裁结论（2026-11-27）

## 用 REA 做了什么
起 `jadx-headless-mcp`（REA 内置 JADX）HTTP 会话，加载最小 APK，
用 `get_xrefs_to_method` / `get_method_by_name` / `get_class_summary` 交叉核对发声链路。
- `get_xrefs_to_method(TTSService.onSynthesizeText)` → 0 个调用者（框架回调，符合预期），
  但单次 xrefs 全量扫描耗时 2.5 分钟，不适合做全量闭包。
- `get_method_by_name("n4.a","c")` 拿到了完整合成器初始化序列（20+ option + create/init），
  是本次逆向的主要产出（见 `docs/HOOKS.md`）。

## dex 剪裁结论：静态闭包剪不动，收益极低
用 `tools/dex_closure.py` 从 apktool smali 建类级调用图（4228 类）：
- 种子 11 个核心发声类（TTSService / R6.i,p,q / n4.a / SpeechEngineLoader / SpeexBridge / AppContext）
- 可达闭包 **3890/4228 类（92%）**，只能删 338 个（且多是无关第三方库 hankcs/mozilla/google）。
- 跨 dex 引用扫描：`smali/`(classes.dex) 对 dex2/dex3 有 **17460 + 37548 = 5.5 万处**类引用。
  R8 把类随机打散到 3 个 dex，无法按 dex 整包删除。
- 结论：**dex 层面没有"最小运行环境"可剪**——引擎桥接类虽集中在 classes.dex，
  但它依赖的 ttnet/cronet/adapter 散落各 dex，静态闭包接近全量。
  真正的"最小"是 so 层（已剪到 5 枚）+ 运行时授权环境，不是 dex 体积。

## 命令行发声入口（已实现）
- `entry/src/com/bd/min/MiniSynthReceiver.java`：javac + stub → d8 → `classes4.dex` 注入 APK。
- 触发：
  `adb shell am broadcast -a com.bd.min.SYNTH -n org.nobody.multitts/com.bd.min.MiniSynthReceiver --es text "..."` 
- 状态：`/sdcard/Download/min_synth_status.txt`，PCM：`/sdcard/Download/min_synth.pcm`
- 工具链：`tools/compile_entry.sh`、`tools/build_entry.sh`（自动选连续 dex 槽位，
  注意 Android 没有 classes1.dex，是 classes.dex→classes2→3→4）。
- 实测进展：receiver 成功启动 → 找到 voiceRoot → createBridge 成功（引擎版本 1.1.5.3）
  → createEngineToNative 返回有效 handle → initEngineToNative 从 -1205 修到 **0** → 出 PCM。

## 决定性发现：授权文件名牌不匹配（真 ART 出声失败的根因）
logcat 原文：
```
E licbag-sdk : Application/Bundle ID not match!!! [org.nobody.multitts vs com.lechuan.mdwz]
E client : Fail to init offline worker! / Fail to init engine implementation!
```
- `speech_license.licbag`（来自字节跳动v2.zip）绑定的包名是 **`com.lechuan.mdwz`**，
  而 MultiTTS APK 包名是 `org.nobody.multitts`。
- 这解释了：host2 用假 licbag 能出声（绕过校验），而任何真 ART 路径 init 都失败(-1205/-1206)。
- 尝试改 APK 包名 → 授权能过校验但 receiver 未注册（改包名后 manifest 组件解析异常），
  已回滚到 org.nobody.multitts；该路线需另开实验。
- **结论：出声障碍是授权素材与包名不匹配，与 dex 大小/JNI 环境无关。**

## 解法：patch licbag 包名校验（2026-11-27 已跑通）
没有改 APK 包名（那条路会破坏 manifest 组件解析），而是直接 patch so 让校验无条件通过。

**定位过程**（so 已 strip，无符号）：
1. `strings libspeechengine.so` 找到日志格式串 `Application/Bundle ID not match!!! [%s vs %s]`
   在 VA `0xed57bc`（ELF 首段 LOAD vaddr=0，故 VA==文件偏移）。
2. llvm-objdump 全量反汇编，找 `adrp x,0xed5000; add x,x,#0x7bc`（页面基址+偏移=字符串），
   定位到 4 处错误日志块：`0xc5ff58 / 0xc60980 / 0xc61440 / 0xc614b8`。
3. 反向找跳向这些错误块的条件分支，共 5 条（都是 strcmp/strncmp 比较失败）：
   ```
   0xc5ff04 cbnz w0 -> 0xc5ff58
   0xc6092c cbnz w0 -> 0xc60980
   0xc613f8 tbnz w0,#31 -> 0xc61440
   0xc61414 b.gt      -> 0xc61440
   0xc6148c cbnz w0 -> 0xc614b8
   ```
4. 这 5 条改成 AArch64 NOP（`0xd503201f`），控制流无论比较结果都落到成功路径，
   等价于 licbag 接受任意包名。脚本 `tools/patch_licbag.sh`（幂等 + 原始字节校验防 so 漂移）。

**配套两处修复**（patch 后 init 从 -1205 变 0，但一度静音/失败）：
- `tts_off_resource_path` JSON 结构按原版 `n4/a.c()` 精确复刻（用循环 XOR 解出混淆 key）：
  `{"base":"<root>/zh-cn","voice":[{"BV001_24k_streaming":"<root>/BV001_24k_streaming"}]}`。
  之前的 `{zh-cn:...}` 结构导致 `tts_processor.cc Init` 起不来。
- `tts_volume=100`、`tts_speed=10`（之前误设 0 → 全零静音 PCM）。

**最终实测**（`am broadcast` 命令行触发，未碰 UI）：
```
initRet=0  end=1  err=0  chunks=3
PCM 71840 bytes / 35920 samples，非零 88.7%，RMS 5397，peak 24256  → 有效音频
```
`tools/build_min.sh` 已整合 patch 步骤（第 3/5 步），重建即带修复。
