package com.bd.tts.engine;

import android.content.Context;
import android.util.Log;

import com.bd.tts.frontend.TextFrontend;
import com.bd.tts.rules.RuleManager;
import com.bd.tts.sound.SoundProfile;
import com.bd.tts.sound.SoundProfiles;
import com.bd.tts.source.Provisioner;
import com.bd.tts.source.ResourceRoot;
import com.bd.tts.util.Prefs;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** 引擎生命周期：规则代数 → 资源根 → 引擎实例 → 后端选择 / 自动降级。 */
public final class EngineController {
    private static volatile EngineController sInstance;
    // 互斥而不是「只跑一次」：常驻自检会周期性复查，引擎 handle 因超时/报错被销毁后
    // 还能重新预热；并发调用仍只跑一条 warmup 线程。
    private static final AtomicBoolean engineWarmupRunning = new AtomicBoolean(false);

    private final Context app;
    private long handle = 0;
    private int appliedGeneration = -1;
    // 这几个状态会被首页运行状态读取。native 合成可能在同一把锁里卡几十秒，
    // getter 不能再抢锁，否则主页重组会被拖住甚至 ANR；用 volatile 保证可见性。
    private volatile String[] voices = new String[0];
    private volatile String status = "未初始化";
    private volatile String lastBackend = "";
    private volatile long lastSynthMs = 0;
    private volatile String lastOptions = "";
    private volatile boolean nativeUsable = true;
    // 规则内容签名：规则是引擎 init 时读的，签名变了必须重建引擎。
    private volatile String appliedRuleShaNative = "";
    /** 听书合成期间为 true：规则按 bookNoRules 切换（.tts 免规则 / .txt 跟随规则页）。 */
    private volatile boolean bookMode = false;
    /** 听书时前端是否套规则：.tts 注音书不套（发音全靠内联注音），.txt 原文书套。 */
    private volatile boolean bookNoRules = false;
    // 合成串行锁：用独立锁而不是 this，是为了让 invalidate() / status() 不被长合成堵住。
    private final Object synthLock = new Object();

    private EngineController(Context c) {
        app = c.getApplicationContext();
        // 注音前端（../txt 移植）：后台启动内嵌 Python + 装词典，就绪后立即经
        // applyRules 下发增量规则；就绪前合成按原文兜底。
        TextFrontend.warmup(app, this::applyRulesQuiet);
        // 上次进程死在 native 里时 inflight 来不及清除：据此禁用进程内后端，
        // 避免每次点「合成并播放」都把整个 app 干掉（SIGSEGV 不是 Java 异常，兜不住）。
        Prefs p = Prefs.get(app);
        if (p.inprocessInflight()) {
            p.inprocessInflight(false);
            p.inprocessCrashed(true);
            nativeUsable = false;
            status = "进程内 JNI 上次触发 SIGSEGV，已自动禁用";
        }
    }

    public static EngineController get(Context c) {
        if (sInstance == null) {
            synchronized (EngineController.class) {
                if (sInstance == null) sInstance = new EngineController(c);
            }
        }
        return sInstance;
    }

    /**
     * 合成引擎启动预热（与 [TextFrontend] 注音前端并列，由 BdTtsApp.onCreate 触发）：
     * 资源根解析/语音包镜像 → dex 释放 + PrepareEnvironment → createEngine + initEngine
     * （模型加载），一次性在后台做完。别的 app（系统 TTS / Legado）首次合成直接命中
     * 已就绪的引擎与资源根缓存，不再等 ~5s 冷启动。
     *
     * 并发调用只跑一条预热线程；失败或 handle 被销毁后可再次调用重试，常驻服务
     * 就靠这个做周期自检。失败只记日志、status 标未就绪，合成路径仍按原样重试。
     */
    public void warmupEngine() {
        if (!engineWarmupRunning.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try {
                Prefs p = Prefs.get(app);
                String voice = p.voice();
                ResourceRoot.Prepare prep = ResourceRoot.prepare(app, voice);
                voices = prep.voices;
                MttsRuntime.get(app).warmup(prep.root.getAbsolutePath(), voice);
                status = "引擎预热就绪 · " + prep.sourceId;
            } catch (Throwable t2) {
                status = "引擎预热未就绪（首次合成将重试）：" + t2.getMessage();
                Log.w(TAG, "引擎预热失败：" + t2.getMessage());
            } finally {
                engineWarmupRunning.set(false);
            }
        }, "tts-engine-warmup");
        t.setDaemon(true);
        t.start();
    }

    public String status() { return status; }
    public String[] voices() { return voices; }
    public String lastBackend() { return lastBackend; }
    public long lastSynthMs() { return lastSynthMs; }
    public String lastOptions() { return lastOptions; }

    /** 规则 / 音色 / 语音源变了就调用，下一次合成会重新 materialize + 重建引擎。 */
    public synchronized void invalidate() {
        // 语音包解析缓存也一并丢弃：换了 zip / 文件夹 / 音色都要重新镜像。
        com.bd.tts.source.ResourceRoot.invalidate();
        appliedGeneration = -1;
        destroyNative();
        status = "已失效，等待下一次合成重建";
    }

    private static final String TAG = "EngineController";

    /** 按当前场景选择规则内容：引擎恒为空规则（发音由前端接管）；
        merged 规则作为注音前端的增量输入，.tts 听书 / 规则总开关关闭时不启用。 */
    private RuleManager.Report applyRules() throws Exception {
        boolean noRules = bookMode && bookNoRules;
        RuleManager.Report rep = RuleManager.apply(app, noRules);
        TextFrontend.setRules(app, !noRules && !rep.disabled,
                RuleManager.mergedFile(app).getAbsolutePath());
        return rep;
    }

    /** warmup 就绪回调（后台线程）：第一时间把 merged 规则喂给前端。 */
    private void applyRulesQuiet() {
        try {
            applyRules();
        } catch (Throwable t) {
            Log.w(TAG, "前端增量规则初始化失败（下次合成重试）：" + t.getMessage());
        }
    }

    /** 规则文件更新广播入口：只刷新注音前端的增量读音，不动引擎实例。 */
    public void refreshRules() { applyRulesQuiet(); }

    /**
     * 进入听书模式。noRules 按书的格式定：.tts 注音书传 true（不套规则，发音完全
     * 由 [[字词|拼音]] 决定）；.txt 原文书传 false（走正常规则合并，跟随规则页总开关）。
     * 模式没变时直接返回，连续合成不重建；变化时只重建一次。
     */
    public void enterBookMode(boolean noRules) throws Exception {
        synchronized (synthLock) {
            if (bookMode && bookNoRules == noRules) return;
            bookMode = true;
            bookNoRules = noRules;
            refreshRulesForMode();
        }
    }

    /** 退出听书模式，恢复用户规则的合并结果（同样只重建一次引擎）。 */
    public void exitBookMode() throws Exception {
        synchronized (synthLock) {
            if (!bookMode) return;
            bookMode = false;
            bookNoRules = false;
            refreshRulesForMode();
        }
    }

    public boolean inBookMode() { return bookMode; }

    /** 规则内容变了：进程内引擎销毁重建，它只认 init 时读的规则。 */
    private void refreshRulesForMode() throws Exception {
        RuleManager.Report rep = applyRules();
        if (!rep.sha.equals(appliedRuleShaNative)) {
            destroyNative();
            appliedGeneration = -1;
            appliedRuleShaNative = rep.sha;
        }
    }

    /**
     * 听书流式合成：引擎每产出一块 PCM 就经 sink.onPcm 转发（引擎回调线程，
     * 实现方须线程安全）。注音链路与 {@link #doSynthesize} 的 mtts 分支完全一致。
     * 逐块转发让播放与生成重叠，句间隔只剩引擎出首块的延迟（几百毫秒）。
     */
    public void synthesizeForBookStream(String text, SoundProfile profile,
                                        int ratePercent, int pitchPercent,
                                        boolean noRules, PcmSink sink) throws Exception {
        if (!Speakable.hasReadable(text)) {
            byte[] silence = Speakable.shortSilence();
            sink.onPcm(silence, silence.length);
            return;
        }
        if (!bookMode || bookNoRules != noRules) enterBookMode(noRules);
        SoundProfile p = profile == null ? SoundProfiles.active(app) : profile;
        synchronized (synthLock) {
            String annotated = TextFrontend.annotate(app, text);
            if (annotated != null) text = annotated;
            else text = TextFrontend.fallbackNormalize(text);   // 未就绪：括号注音→引擎格式，防拼音被当正文朗读
            PinyinInline.Result py = PinyinInline.convert(text);
            String plainAnnotated = text;
            if (py.ssml) text = py.text;
            Prefs prefs = Prefs.get(app);
            long t0 = System.currentTimeMillis();
            try {
                ResourceRoot.Prepare prep = ResourceRoot.prepare(app, prefs.voice());
                voices = prep.voices;
                String mttsText = py.ssml ? text : plainAnnotated;
                String mttsType = py.ssml ? "ssml" : "plain";
                android.util.Log.i(TAG, "mtts 流式送引擎 type=" + mttsType
                        + " text=" + (mttsText.length() > 80 ? mttsText.substring(0, 80) + "…" : mttsText));
                MttsRuntime.get(app).stream(mttsText, prep.root.getAbsolutePath(),
                        prefs.voice(), 90000, mttsType, sink);
                lastBackend = "mtts";
                lastSynthMs = System.currentTimeMillis() - t0;
                status = "mtts 流式 · " + prep.sourceId;
            } catch (Exception e) {
                status = "mtts 流式失败：" + e.getMessage();
                throw e;
            }
        }
    }

    private void destroyNative() {
        if (handle != 0) {
            try { NativeEngine.destroy(handle); } catch (Throwable ignored) {}
            handle = 0;
        }
    }

    /** 准备进程内引擎：规则生效 → 资源根 → dlopen → init → 冒烟一发。 */
    private synchronized void ensureNative() throws Exception {
        Prefs p = Prefs.get(app);
        RuleManager.Report rep = applyRules();
        if (rep.changed) RuleManager.generationAfterChange(app, true);
        int gen = p.generation();

        if (handle != 0 && appliedGeneration == gen && rep.sha.equals(appliedRuleShaNative)) return;

        destroyNative();
        ResourceRoot.Prepare prep = ResourceRoot.prepare(app, p.voice());
        voices = prep.voices;
        status = "资源根=" + prep.sourceId + " · " + rep.summary();

        // so 搜索路径：files/midu_native（厂商 so，由 Provisioner 镜像）: nativeLibraryDir（shim）。
        // 厂商 so 来自用户目录，/sdcard 与 /data/local/tmp 都不能 dlopen。
        String libDir = Provisioner.libDir(app);
        try {
            handle = NativeEngine.init(libDir, prep.root.getAbsolutePath(),
                    p.voice(), ResourceRoot.BASE, 24000);
        } catch (Throwable t) {
            nativeUsable = false;
            throw new IllegalStateException("进程内引擎加载失败（厂商 so 未就位？"
                    + "检查诊断页 midu_native 与语音来源目录）：" + t.getMessage(), t);
        }
        if (handle == 0) {
            nativeUsable = false;
            throw new IllegalStateException("进程内引擎 init 返回 0：" + NativeEngine.lastError());
        }

        // 冒烟：证明这套符号/资源组合真能出声，避免把「init 成功但 0 字节」当可用。
        byte[] pcm = NativeEngine.synth(handle, "你好。", 10, 10, 100, 20000);
        if (pcm == null || pcm.length < 64) {
            String e = NativeEngine.lastError();
            destroyNative();
            nativeUsable = false;
            throw new IllegalStateException("进程内引擎冒烟 0 字节：" + e);
        }
        nativeUsable = true;
        appliedGeneration = gen;
        appliedRuleShaNative = rep.sha;
        status = "进程内 JNI 就绪 · " + rep.summary() + " · 冒烟 " + pcm.length + " B";
    }

    /** 旧调用点兼容：三参数已经算好，额外选项取当前预设。 */
    public byte[] synthesize(String text, int speed, int pitch, int volume)
            throws Exception {
        return synthesizeInternal(text, speed, pitch, volume,
                SoundProfiles.active(app).toOptions());
    }

    /** 全功能入口：指定预设 + 系统速率百分数（Legado HTTP 与系统 TTS 都走这里）。 */
    public byte[] synthesize(String text, SoundProfile profile,
                             int ratePercent, int pitchPercent)
            throws Exception {
        SoundProfile p = profile == null ? SoundProfiles.active(app) : profile;
        List<EngineOption> opts = p.toOptions();
        return synthesizeInternal(text, p.speedFor(ratePercent), p.pitchFor(pitchPercent),
                p.volume(), opts);
    }

    /**
     * 内联拼音 / 整段 SSML 需要本句把 tts_text_type 切到指定值。引擎没有
     * clearOption，setOption 同键是覆盖语义：键已存在就替换值，而不是再追加
     * 一条。tts_text_type 不在 RESERVED_KEYS / SVO_RESERVED 名单里，
     * 每句切换已实测可行（2026-11-13 真机）。
     */
    private static List<EngineOption> withTextType(List<EngineOption> options, String value) {
        List<EngineOption> out = new ArrayList<>(
                options == null ? Collections.<EngineOption>emptyList() : options);
        for (int i = 0; i < out.size(); i++) {
            if ("tts_text_type".equals(out.get(i).key)) {
                out.set(i, new EngineOption("tts_text_type", value, EngineOption.STRING));
                return out;
            }
        }
        out.add(new EngineOption("tts_text_type", value, EngineOption.STRING));
        return out;
    }

    // 注意：这里刻意不是 synchronized。一次合成可能几十秒，而 RulesPage 在
    // 主线程调 applyRules → invalidate()（synchronized(this)）；方法级锁会让主页
    // 在这几十秒里直接 ANR。只用独立锁串行化合成本身。
    private byte[] synthesizeInternal(String text, int speed, int pitch, int volume,
                                      List<EngineOption> options) throws Exception {
        // 所有合成串行化：规则模式（普通 / 听书无规则）是进程级状态，
        // 不能让两条路径交错写入引擎规则路径并各建各的引擎。
        synchronized (synthLock) {
            return doSynthesize(text, speed, pitch, volume, options);
        }
    }

    private byte[] doSynthesize(String text, int speed, int pitch, int volume,
                                List<EngineOption> options) throws Exception {
        // 注音前端（../txt 移植）：裸文本先转成 [[字词|pin1]] 全注音。已注音片段 /
        // SSML 原样放行；前端未就绪或失败返回 null，按原文走引擎自带 g2p + 规则。
        String annotated = TextFrontend.annotate(app, text);
        if (annotated != null) text = annotated;
        else text = TextFrontend.fallbackNormalize(text);   // 未就绪：括号注音→引擎格式，防拼音被当正文朗读
        // 内联拼音 [[词|pin1 yin1]] → SSML phoneme；调用方直接传 <speak> 也放行。
        // 关键：mtts 引擎必须收到 SSML + tts_text_type=ssml，引擎自带的 SsmlPhonemeNode
        // 才会按 ph 数字调朗读。若把 [[...]] 原文按 plain 送进去，方括号/竖线会被当
        // 字面字符念出来（听感就是「把注音符号都读出来」）。此前实测 plain+注音原文
        // 102080B vs SSML+ssml 39200B，多出的 60KB 就是符号朗读。
        String plainAnnotated = text;   // 前端未热 / 无注音时的原文，mtts 按 plain 送
        PinyinInline.Result py = PinyinInline.convert(text);
        if (py.ssml) {
            text = py.text;
            options = withTextType(options, "ssml");
        }
        // 纯标点 / 空白片段直接给静音，避免引擎 frontend 报错。
        if (!Speakable.hasReadable(text)) return Speakable.shortSilence();
        Prefs p = Prefs.get(app);
        long t0 = System.currentTimeMillis();
        lastOptions = options == null || options.isEmpty() ? "（无扩展选项）" : options.toString();

        // 唯一的合成链路：内嵌 dex + patch so + ART 真 JNIEnv。
        // 旧的 fake_jni.c 假 JNIEnv 已证伪必 SIGSEGV；历史后端设置值也统一走这里，
        // 整个 app 不依赖外部应用或提权服务。
        try {
            ResourceRoot.Prepare prep = ResourceRoot.prepare(app, p.voice());
            voices = prep.voices;
            // 有 SSML 注音就送 SSML+ssml；否则退回原文+plain（引擎自带 g2p）
            String mttsText = py.ssml ? text : plainAnnotated;
            String mttsType = py.ssml ? "ssml" : "plain";
            android.util.Log.i(TAG, "mtts 送引擎 type=" + mttsType
                    + " text=" + (mttsText.length() > 80 ? mttsText.substring(0, 80) + "…" : mttsText));
            byte[] pcm = MttsRuntime.get(app).synth(mttsText, prep.root.getAbsolutePath(),
                    p.voice(), 90000, mttsType);
            if (pcm == null || pcm.length == 0)
                throw new IllegalStateException("mtts 合成无 PCM：" + MttsRuntime.get(app).lastError());
            lastBackend = "mtts";
            lastSynthMs = System.currentTimeMillis() - t0;
            status = "mtts 真 JNIEnv（内嵌 dex + patch so）· " + prep.sourceId;
            return pcm;
        } catch (Exception e) {
            status = "mtts 失败：" + e.getMessage();
            throw e;
        }
    }

    /**
     * 流式合成（系统 TTS / Legado 用）：真流式——引擎每产出一块 PCM 就经 sink 转发
     * （引擎 native 回调线程），调用方拿到第一块即可开播，合成与播放重叠。
     * 此前本方法是「整句收集完一次性回调」：Legado 逐句发 utterance、系统播完一句
     * 才合成下一句，整句合成时间（实测长句 ~1.2x 实时）全部暴露成句间隔；
     * 真流式把间隔压到引擎出首块的延迟。注音链路与 doSynthesize 的 mtts 分支一致。
     */
    public void synthesizeStream(String text, SoundProfile profile,
                                 int ratePercent, int pitchPercent,
                                 PcmSink sink) throws Exception {
        if (!Speakable.hasReadable(text)) {
            byte[] silence = Speakable.shortSilence();
            sink.onPcm(silence, silence.length);
            return;
        }
        SoundProfile p = profile == null ? SoundProfiles.active(app) : profile;
        synchronized (synthLock) {
            // 注音前端：裸文本先转全注音再进 PinyinInline；前端未热 / 失败返回 null 走原文。
            String annotated = TextFrontend.annotate(app, text);
            if (annotated != null) text = annotated;
            else text = TextFrontend.fallbackNormalize(text);   // 未就绪：括号注音→引擎格式
            PinyinInline.Result py = PinyinInline.convert(text);
            String plainAnnotated = text;
            if (py.ssml) text = py.text;
            Prefs prefs = Prefs.get(app);
            long t0 = System.currentTimeMillis();
            try {
                ResourceRoot.Prepare prep = ResourceRoot.prepare(app, prefs.voice());
                voices = prep.voices;
                String mttsText = py.ssml ? text : plainAnnotated;
                String mttsType = py.ssml ? "ssml" : "plain";
                android.util.Log.i(TAG, "mtts 系统TTS流式送引擎 type=" + mttsType
                        + " text=" + (mttsText.length() > 80 ? mttsText.substring(0, 80) + "…" : mttsText));
                MttsRuntime.get(app).stream(mttsText, prep.root.getAbsolutePath(),
                        prefs.voice(), 90000, mttsType, sink);
                lastBackend = "mtts";
                lastSynthMs = System.currentTimeMillis() - t0;
                status = "mtts 系统TTS流式 · " + prep.sourceId;
            } catch (Exception e) {
                status = "mtts 系统TTS流式失败：" + e.getMessage();
                throw e;
            }
        }
    }

    /** 给首页「运行状态」用：进程内 JNI 是否已被崩溃守护挡住。 */
    public String inprocessGuard() {
        if (Prefs.get(app).inprocessCrashed()) return "已禁用（上次 SIGSEGV）";
        return nativeUsable ? "正常" : "已禁用（本次初始化失败）";
    }

    /** 手动解除守护：只在换设备 / 修好 shim 注入后才该用，否则下次合成还会崩。 */
    public synchronized void resetInprocessGuard() {
        Prefs p = Prefs.get(app);
        p.inprocessInflight(false);
        p.inprocessCrashed(false);
        nativeUsable = true;
        destroyNative();
        appliedGeneration = -1;
        status = "已清除进程内引擎崩溃守护，下次合成会重新尝试 JNI";
    }

    public synchronized void stop() {
        if (handle != 0) {
            try { NativeEngine.stop(handle); } catch (Throwable ignored) {}
        }
        // 系统 TTS 的取消入口（onStop）：内嵌引擎也要停，否则客户端 stop 后
        // 旧句仍在引擎里生成，下一个 utterance 会被 synchronized 卡到它结束。
        try { MttsRuntime.get(app).cancelCurrent(); } catch (Throwable ignored) {}
    }

    /** 给设置页用的自检（不抛异常）。 */
    public String smoke() {
        try {
            SoundProfile prof = SoundProfiles.active(app);
            byte[] pcm = synthesize("今天天气不错。", prof, 100, 100);
            return "冒烟成功：" + pcm.length + " B PCM（" + (pcm.length / 2 / 24000.0)
                    + " s @24k）· 后端=" + lastBackend + " · " + prof.describe();
        } catch (Throwable t) {
            return "冒烟失败：" + t.getMessage();
        }
    }
}
