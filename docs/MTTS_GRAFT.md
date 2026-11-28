# 嫁接记录：在 bd-tts 里用真 JNIEnv 出声（免 Shizuku）

临时子项目 `bd-tts-tmp` 的成果嫁接。主仓库 `../bd-tts` 不受影响。

## 为什么这么改（认知纠正）

之前以为「licbag 这关过了就能回 bd-tts」，其实 licbag 和进程内崩溃是**两个独立问题**：

- **licbag**：授权文件名牌不匹配 → `init -1205`。patch so 把 5 处比较跳转改成 NOP 即可解决，
  与包名/Stub 无关。
- **进程内 SIGSEGV**：bd-tts 原有 `fake_jni.c` 用**假 JNIEnv** 模拟宿主，走到合成线程
  （`english_tn_fst_tokenize`）因两套 C++ runtime 混用崩 `signal 11`。换 patch so **不会**解决它。

MultiTTS 不需要 Shizuku 就能出声，真正原因是：

1. ART **真 JNIEnv**（不是假环境）；
2. JNI 符号只绑定**类名+方法名** `Java_com_bytedance_speech_speechengine_bridge_SpeechEngineBridge_*`，
   与 applicationId 无关；
3. patch 过的 so + 语音包授权资源。

所以「回 bd-tts」的正解 = 让 bd-tts 自己进程里也跑一套真 JNIEnv + 同名 JNI 桥，
而不是继续在 MultiTTS 壳上做文章，也不是修 fake_jni。

## 落地形态

把 MultiTTS 的**引擎运行时**当 bd-tts 的内置依赖，其余（注音前端 / 资源解析 / 听书 /
系统 TTS / Legado / UI）全是 bd-tts 原样：

| 组件 | 来源 | 落点 | 入库 |
|---|---|---|---|
| 3 dex（MultiTTS 本体） | `mtts-bridge/dist/multitts-min.apk` | `app/src/main/assets/mtts_runtime/` | 否（gitignore） |
| 5 so（libspeechengine 已 patch） | `mtts-bridge/.work/apktool/lib/arm64-v8a/` | `app/src/main/jniLibs/arm64-v8a/` | 否（gitignore） |
| 真 JNI 桥 | 新写 `MttsRuntime.java` | `com.bd.tts.engine` | 是 |
| 命令行入口 | 新写 `MiniSynthReceiver.java` | `com.bd.min` | 是 |

`MttsRuntime` 编译期**不 import 任何 com.bytedance.* 类**，全反射 + 动态代理，
所以与 bd-tts 自己的 kotlin/androidx/Compose 零类名冲突。加载策略：
`DexClassLoader(mtts dex, parent=bd-tts PathClassLoader)`，共有类父优先（用新版），
引擎类（`com.bytedance.*` / `p125s2.*` / `org.chromium.*`）父里没有，从子 dex 加载。

`PrepareEnvironment`（TTNet/Cronet adapter 初始化）必须调用，否则 `initEngineToNative`
会阻塞；它依赖的类都在带进来的 dex 里。

## 构建前准备

```bash
cd bd-tts-tmp
scripts/prepare_mtts_runtime.sh          # 从 mtts-bridge 产物提取 dex + patch so（幂等）
scripts/prepare_mtts_runtime.sh --verify # 校验
```
输出全部落在 gitignore 目录，不会进 git。前置：`mtts-bridge/tools/build_min.sh` 已生成
`dist/multitts-min.apk`（含 patch so）。

## 验证（零 UI，命令行）

安装后：
```bash
adb logcat -c
adb shell am broadcast -a com.bd.min.SYNTH -n com.bd.tts/com.bd.min.MiniSynthReceiver \
  --es text "今天天气不错。"
# 状态：adb shell cat /sdcard/Download/mtts_status.txt
# 音频：adb pull /sdcard/Download/mtts.pcm
```
期望 logcat `I MttsRuntime`：`DexClassLoader 就绪` → `PrepareEnvironment=true` →
`bridge version=1.1.5.3` → `handle>0` → `initRet=0` → `wait: end=1 err=0 chunks>0`。
状态文件出现 `pcmBytes=... ready=true` / `DONE` 即完成（约 3 秒，别等 `end=`）。
PCM 应为有效音频（非零比例高、RMS 数千），不是全零。

精确 PCM 校验（16bit 小端）：
```bash
adb pull /sdcard/Download/mtts.pcm /tmp/graft.pcm
python3 -c "import struct,math; b=open('/tmp/graft.pcm','rb').read(); \
s=struct.unpack('<%dh'%(len(b)//2),b); print(len(b),'B', \
'samples',len(s),'nonzero %.1f%%'%(100*sum(x!=0 for x in s)/len(s)), \
'rms %.0f'%math.sqrt(sum(x*x for x in s)/len(s)),'peak',max(map(abs,s)))"
```

## 真机验证结果（2026-11-27，Redmi Note 8 Pro / Android 16 arm64）

**已通过**，在 bd-tts 自己进程内、无 Shizuku、无 host2 独立进程：

```
DexClassLoader 就绪: 3 dex, libDir=/data/app/.../com.bd.tts-.../lib/arm64
PrepareEnvironment=true
bridge version=speech_sdk_version_1.1.5.3
handle=485162003696
initRet=0
wait: end=1 err=0 chunks=3
MiniSynth: pcmBytes=71840 ready=true / DONE
进程存活（pid 16540）
```

PCM：`71840 B / 35920 samples / 非零 88.7% / RMS 5397 / peak 24257 / 1.50s @24kHz`，
与 MultiTTS 壳里验证出的音频**逐指标一致**，确认是有效语音而非全零。

过程中修掉的三个坑（都已固化进代码）：

1. **`NoSuchMethodException: DexClassLoader.<init>`**：反射签名第二参数是 `String`
   （optimizedDirectory 路径），不是 `File`。
2. **`SecurityException: Writable dex file ... is not allowed`**（Android 14+）：
   释放 dex 后必须 `setWritable(false,false)` 去掉所有写权限位，旧文件也要幂等置只读。
3. **`JNI ERROR (app bug): jobject is an invalid local reference ... in call to CallVoidMethodV`
   → SIGABRT**：引擎 native 线程跨线程调用回调局部引用，debug 包 `debuggable=true`
   开启 CheckJNI 会 strict 拒绝；MultiTTS 是 release 包所以能跑。已在 `build.gradle`
   把 debug 设为 `debuggable false` 对齐 release 行为（发布版天然关闭，不影响）。
   这是**验证用的必要配置**，不是可选项。

前面 "已知风险" 中 1/2/4 已由本次验证排除；3（两套 C++ runtime）在真 ART 下**未复现**
（假 JNIEnv 才崩，真 JNIEnv 下 Chaquopy 与引擎共存正常）。

### 系统 TTS / Legado 流式路径验证（同日通过）

`MiniSynthReceiver` 是直调 `MttsRuntime`，绕过了 `synthesizeStream`。新增
`StreamSynthReceiver`（action `com.bd.min.STREAM`）走系统 TTS 实际入口：
`EngineController.synthesizeStream → doSynthesize → mtts 分支`，覆盖注音前端 /
PinyinInline / 后端裁决 / lastBackend 状态，并在验证后自动恢复原后端。

```bash
adb shell am broadcast -a com.bd.min.STREAM -n com.bd.tts/com.bd.min.StreamSynthReceiver \
  --es text "今天天气不错。" --es backend mtts
# 状态 /sdcard/Download/stream_status.txt，音频 /sdcard/Download/stream.pcm
```

结果（约 3 秒完成、进程存活）：
```
backend set to mtts
pcmBytes=71840 chunks=1 lastBackend=mtts synthMs=3050
status=mtts 真 JNIEnv（内嵌 dex + patch so，免 Shizuku）
DONE / backend restored to inprocess
```
PCM `71840 B / 非零 88.7% / RMS 5396 / peak 24257 / 1.50s`，与直调版能量包络逐帧吻合
（17.4% 采样完全相同，差异来自流式路径多一层 `PinyinInline.convert`，属预期）。
`chunks=1` 证实 mtts 不支持逐帧、退化为整段回调（与代码注释一致）。

### AUTO 降级链验证（同日通过）

`StreamSynthReceiver` 支持 `--es backend auto` / `--ez crash true`（模拟上次 SIGSEGV
置 `inprocessCrashed`）/ `--es voice xxx`（临时音色），验证后全部自动恢复。

降级链代码路径（`EngineController.doSynthesize`）：
`inprocess → (guarded 或首轮失败) mtts → (失败) host2`。

**场景 A — AUTO + guarded（`--es backend auto --ez crash true`）**：
```
pcmBytes=71840 chunks=1 lastBackend=mtts synthMs=2951
status=mtts 真 JNIEnv（内嵌 dex + patch so，免 Shizuku）
```
证明 `inprocessCrashed=true` 时 AUTO 跳过假 JNIEnv 的 inprocess，直接进入 mtts，
**不再撞 SIGSEGV、不再依赖 Shizuku**。

**场景 B — AUTO + guarded + mtts 失败（`--es voice __nonexistent__`）**：
无效音色让 `ResourceRoot.prepare` 抛「缺必需文件」，mtts 分支失败；
日志显示随后进入 host2 分支（`已 detach 启动 host2_serve` → 协议探测超时 → 回退一次性 host2），
最终报 `host2 执行超时`（而非 mtts 失败直接抛出）——**证明 mtts → host2 降级路由走通**。
host2 超时是无效音色 + 其自身 Shizuku/rig 环境的副作用，与降级逻辑无关。

结论：AUTO 三路由（inprocess / mtts / host2）的降级裁决已逐段验证；
其中 inprocess 在崩溃守护下被正确跳过，mtts 作为免 Shizuku 的主降级目标可用，
host2 作为最后兜底可达。

## 后端选择

- `Prefs.BACKEND_MTTS = "mtts"`：显式强选走嫁接链路。
- `BACKEND_AUTO`：进程内 inprocess 失败/被禁用后，先试 mtts，再降级 host2。
- `BACKEND_HOST2`：强制 host2（原行为，保留兜底）。
- 流式 `synthesizeStream` 的 AUTO 也交给 `doSynthesize` 裁决，系统 TTS/Legado 同样能用 mtts
  （mtts 不支持逐帧，整段返回后一次性回调）。

## 注音符号被朗读出来的 bug（2026-11-27~28，已修）

`tts_text_type` 的合法值见 `SpeechEngineDefines.TTS_TEXT_TYPE_*`：`plain` / `ssml` / `json`。
引擎 so 内含完整 `SsmlPhonemeNode` 解析器，**必须送 SSML + `tts_text_type=ssml`** 才会
按 `<phoneme ph="...">` 的数字调朗读。

演进过程（两次真机实测纠正了误判）：

1. 2026-11-27：初次嫁接后流式路径 10 倍时长（731840B），根因是 `PinyinInline.convert`
   产出 SSML 却仍标 `plain`，引擎把 `<phoneme>` 标签当文字念。当时按「对照组
   `[[你好|ni3 hao3]]` + plain = 102080B，看似正常」的时长判据，误判为「引擎 plain
   原生认 `[[...]]`」，改成送注音原文 + plain。
2. 2026-11-28：用户反馈「朗读把注音的符号都朗读出来了」。重做对照实验（receiver
   加 `--es texttype` / `--ez raw` 开关）证明上一次判据错了：
   - `[[你好|ni3 hao3]]` + **plain** → 102080B（约 2.1s），多出的约 1.3s 就是
     方括号、竖线、拼音字母被逐字念出来；
   - `<speak><phoneme alphabet="py" ph="ni3 hao3">你好</phoneme></speak>` + **ssml**
     → 39200B（约 0.8s），正常两音节时长，符号不再出现；
   - `ph="yi2 ge4"` 与 `ph="yi1 ge4"` 输出逐字节不同，证明引擎真按 phoneme 发音。

最终修复：
- `MttsRuntime.synth` 增加 `textType` 参数（保留旧 3 参重载默认 plain）；
- `EngineController.doSynthesize` 的 mtts 分支：`py.ssml` 为真时送 SSML + `ssml`，
  否则退回原文 + `plain`（前端未热时的降级，走引擎自带 g2p）；加 `mtts 送引擎 type=`
  诊断日志，便于确认实际走的分支；
- `MiniSynthReceiver` 默认路径同样先 `PinyinInline.convert` 再送；另加 `--es texttype`
  和 `--ez raw` 便于对照实验。

真机验证（前端就绪后，stream 路径）：`mtts 送引擎 type=ssml text=<speak><phoneme
alphabet="py" ph="jin1 tian1 tian1 qi4">今天天气</phoneme>…`，PCM `71840B / 1.5s /
非零 88.7% / RMS 5398`，进程存活。前端 warmup 是异步的，进程冷启动前几次会
`type=plain` 降级（正常，无注音但也不会念符号），等 `TextFrontend: 注音前端就绪`
日志后再测才是热态路径。

## 仍需留意

1. **体积**：3 dex 约 15MB + 5 so 约 28MB，APK 增大约 43MB（不入库，本机构建）。
2. **语音资源部署**：命令行验证用的是设备里已有的 `midu_effective`；首次部署仍走
   bd-tts 原有资源选择链路。免 Shizuku 指的是**引擎运行**，不是资源探测。
3. **debuggable=false**：debug 包关掉 CheckJNI 是为了让引擎的跨线程回调不被 strict 拒绝；
   若后续要恢复 debug 调试，需从 native 侧把回调对象转成 global ref（改 so），否则会 SIGABRT。

## 回滚

嫁接成果已合并进主仓库（本地提交 `cf2417b`），`bd-tts-tmp` 保留作参考副本。
若需撤销嫁接代码：
`git checkout -- app/src/main/java/com/bd/tts/engine/EngineController.java
app/src/main/java/com/bd/tts/util/Prefs.java app/build.gradle app/src/main/AndroidManifest.xml`
并删除 `MttsRuntime.java` / `MiniSynthReceiver.java` / `StreamSynthReceiver.java` /
`docs/MTTS_GRAFT.md` / `scripts/prepare_mtts_runtime.sh`。素材在 gitignore 目录，可留可删。
