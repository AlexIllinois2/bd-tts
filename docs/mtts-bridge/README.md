# mtts-bridge

以 **MultiTTS 最小运行环境**（剪裁版 APK，5 枚 so）+ **逆向 Java 源码**为基底，
把 `../` 的 **bd-tts 完整功能嫁接**进来：注音前端、增量规则、书籍导入/听书服务、
语音包管理、诊断界面，以及 host2 独立进程能力。目标是产出一个自包含 APK，
在真 ART 环境里用字节引擎出声，尽量摆脱 Shizuku/LD_PRELOAD 依赖。

本目录是**独立 git 仓库**，与主仓库分开提交；主仓库源码不做破坏性修改。

## 基底与现状（2026-11-26）

- 剪裁基线：`/tmp/multitts-min-speex-aligned.apk`（49MB，5 so），已装机。
- so 集合：`libspeechengine.so`、`libsscronet.so`、`libttboringssl.so`、
  `libttcrypto.so`、`libspeexdsp.so`。
  - 前 4 枚是引擎 `DT_NEEDED` 闭包；第 5 枚是 MultiTTS 自己的
    `SpeexBridge` 独立 `loadLibrary`，缺它会在合成线程 `UnsatisfiedLinkError` 闪退。
- 已验证：5 so + 真 ART/licbag 授权 + 语音包 = 可合成；host2 用其中 4 枚
  零 shim 可出有效 PCM。
- 已证伪：本 app 进程内 fake JNI / 真 JNI + ByteHook / ICU shim 路线均崩溃；
  所以改走「直接以 MultiTTS 为壳」的嫁接路线。

## 目录

- `base/java/` — JADX 从最小 APK 导出的逆向 Java 源码（编译参考基底，非最终构建源）
- `tools/` — 可重复构建/导出脚本
- `work/`（不入库）— apktool 反编译工作目录、dex/资源合并中间产物
- `dist/`（不入库）— 生成的 APK
- `docs/PLAN.md` — 嫁接阶段计划

## 常用命令

```bash
# 从原版 MultiTTS 重建最小运行环境 APK（apktool + zipalign + debug 签名）
tools/build_min.sh

# 从最小 APK 导出逆向 Java 源码到 base/java/
tools/export_java.sh dist/multitts-min.apk

# 装机（需 adb）
adb install -r dist/multitts-min.apk
```

工具路径/env 覆盖见各脚本头部：`APKTOOL_JAR`、`JADX_JAR`、`JAVA_HOME_DIR`、
`BT_DIR`、`KEYSTORE`、`MTTS_SOURCE_APK`、`MTTS_MIN_APK`。

## 约束

- 禁止模拟人操作界面做验证；所有验证走命令行（广播 / host2 一次性合成 / logcat）。
- 引擎 so / 授权 / 语音包来自用户本地 MultiTTS 与 `../.tmp/字节跳动v2.zip`，
  大二进制不入库，由脚本从本地原版 APK 提取。
- 语音包选择逻辑沿用 bd-tts 现状：用户选中的优先，内置兜底次之。
