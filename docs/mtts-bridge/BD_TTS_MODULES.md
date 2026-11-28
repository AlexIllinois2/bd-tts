# bd-tts 模块清单（嫁接目标）

源路径均相对主仓库 `../app/src/main/`。按嫁接优先级分组。

## P2 文本前端与规则（先做）
| 模块 | 文件 | 说明/风险 |
|---|---|---|
| 注音前端 | `python/annotate_tts.py`、`decide_pinyin.py`、`frontend_adapter.py`、`frontend_rules.py`、`large_pinyin_digits.tsv`、`jieba/**` | 27 轮人工校对成果，必须原样打包；Chaquopy Python 3.14 |
| Java 适配 | `java/com/bd/tts/engine/PinyinInline.java` | `[[字词|pin1 yin2]]` 标记正则，任何代理层必须逐字符一致 |
| 规则 | `java/com/bd/tts/rules/{Rules,RuleManager,RuleUpdateService}.java`、`kotlin/.../rules/{RuleFiles,PronunciationEditor}.kt`、`assets/rules/vendor_unified_rule.txt` | 规则只作前端覆写，不再喂引擎；外挂 `frontend_extra.py` 热改 |

## P3 业务功能
| 模块 | 文件 | 说明/风险 |
|---|---|---|
| 听书 | `kotlin/.../audiobook/{AudiobookService,AudiobookState,AudiobookText,BookPrefs,SleepTimer,TtsBooks,TtsNative}.kt` | 队列/章节/睡眠定时；依赖 TTS 接口，需改接 MultiTTS 内部合成 |
| Legado | `kotlin/.../legado/{LegadoHttpServer,LegadoHttpService,LegadoImport,LegadoState,WavEncoder}.kt` | HTTP 导入与 WAV 输出；注意端口/权限 |
| 音效 | `java/com/bd/tts/sound/{Knob,Knobs,SoundProfile,SoundProfiles,StereoWiden}.java` | 纯算法，低风险 |
| UI | `kotlin/.../ui/**`、`Theme.kt`、`Components.kt`、`Actions.kt`、`SettingsActivity.java` | Compose 资源与 MultiTTS 的 res 合并有 ID 冲突风险 |
| 工具 | `java/com/bd/tts/util/{Io,Prefs,Diagnostics}.java` | 基础设施；`Io.writeIfChanged` 有性能意义 |

## P3/P4 语音源与授权
| 模块 | 文件 | 说明/风险 |
|---|---|---|
| 语音源 | `java/com/bd/tts/source/{VoiceSource,VoiceSources,BundledVoiceSource,LocalZipSource,MultiTts,Provisioner,ResourceRoot,ShizukuVoiceSource}.java` | 选中优先 + 内置兜底；不入库大文件 |
| 授权 | `assets/midu/speech_license.licbag`、`../.tmp/字节跳动v2.zip` | licbag 可能绑签名/包名，需实测 |
| Shizuku | `java/com/bd/tts/shizuku/{ShizukuClient,RemoteFileService}.java` | 仅 host2 兜底路径需要，非默认 |

## P4 引擎与 host2（本壳里部分被替代）
| 模块 | 文件 | 说明/风险 |
|---|---|---|
| 引擎 JNI | `jni/{midu_bridge.c,fake_jni.c,cronet_hook.c,cronet_hook.h,jnienv_stub.h,jni_local.h,CMakeLists.txt}` | 假 JNI 路线已证伪；**不移植**，改走 MultiTTS 真 JNI |
| 引擎封装 | `java/com/bd/tts/engine/{EngineController,EngineOption,NativeEngine,PcmSink,Speakable}.java` | 保留语义/接口，底层换 MultiTTS 桥 |
| TTS 服务 | `java/com/bd/tts/{BdTtsService,TtsIntents}.java` | 与 MultiTTS `TTSService` 二选一或桥接 |
| host2 | `engine/{Host2Daemon,Host2ShellBackend}.java`、`jni/tts_lines.c`、`assets/bin/host2_serve` | 兜底后端；不做默认路径 |

## 不移植/待定
- `LocalZipSource` 与 `ShizukuVoiceSource` 的重复逻辑可在合并时收敛。
- `fake_jni.*` / `cronet_hook.*` 保留在主仓库作历史，不进本壳。
