# 关键链路与注入点（smali + JADX Java 基底对照）

Java 基底位于 `base/java/sources/`，共 7671 个 .java（JADX 从最小 APK 导出）。
注意 JADX 为避免包名冲突会重命名数字开头的包：`n4` → `p094n4`，`n6` → `p096n6`，
查类时按实际目录找。

## 文本入口

`smali_classes3/org/nobody/multitts/service/TTSService.smali:4087`
`.method public final onSynthesizeText(Landroid/speech/tts/SynthesisRequest;Landroid/speech/tts/SynthesisCallback;)V`

Java 基底对应：`base/java/sources/org/nobody/multitts/service/TTSService.java:440`，
注入点在第 444 行 `String strC = S6.b.c(...)` 之后。

1. `SynthesisRequest.getCharSequenceText().toString()` → v7
2. `S6/b.c(v7)` 规范化 → v7（**注入点**：v7 之后、任何业务逻辑之前）
3. `S6/b.b(v7)` 判断是否静音/跳过
4. 语言/国家/变体 → `onLoadLanguage`、WakeLock
5. `R6/i.g = 文本`，最后 `R6/i.f(Z I F I)V` 启动异步合成

PoC 已验证：在步骤 2 之后插 `Inject.process(String)` 可以让任意文本钩子生效。
这是注音前端接入的首选位置（vm 内、真 ART、合成线程之前）。

## 合成链与 so 依赖

```
TTSService.onSynthesizeText
  -> R6/i.f(ZIFI)V
  -> R6/m / R6/n  (协程调度)
  -> R6/p.b
  -> R6/q.<clinit>  -> SpeexBridge.<clinit>
  -> System.loadLibrary("speexdsp")   [libspeexdsp.so]
  -> libspeechengine.so (SpeechEngineLoader clinit loadLibrary("speechengine"))
```

`libspeexdsp.so` 是这条链上**唯一**由 App 自己 `loadLibrary` 而不是引擎 `DT_NEEDED`
引入的库（缺失即 `UnsatisfiedLinkError` 闪退，2026-11-26 已修）。
`R6` 包对 `Ner/Ngr/RNNoise` 零引用，暂不需加回。

## 其它定位

- 全局 Context：`org/nobody/multitts/AppContext.c()`，反射 `ActivityThread` 取
  `Application` 后 `getApplicationContext()`（Java 基底 `AppContext.java:45`）
- 引擎桥：`SpeechEngineLoader.SDK_LIB_ARRAY = {"speechengine"}`（COMMON/PLUGIN 为空），
  `createBridge()` 返回 `SpeechEngineBridge`；标准 JNI 导出
  `Java_com_bytedance_speech_speechengine_bridge_SpeechEngineBridge_*`
- 内部合成入口候选：`p094n4/a.d(float,float,String,R6/g)`（原 `n4/a.d`），
  第 4 参实际是 `p020c2.a` 回调适配器；直接调用需构造回调，优先仍走 TTSService 文本钩子
- 音频回写：`SynthesisCallback.start/write/done` 由 TTSService 持有 p2 完成

## 验证方式（禁止 UI 模拟）

- 标准 `TextToSpeech.synthesizeToFile` 在本机**不触发** `onSynthesizeText`
  （full-so 对照版也一样，0 字节、无 onStart），不能用它验证出声。
- 可用：`am broadcast` 触发显式 receiver 调内部 API，或 host2 一次性合成 + PCM 校验；
  logcat 过滤 `AndroidRuntime|SpeexBridge|SpeechEngine` 观察崩溃/加载。
