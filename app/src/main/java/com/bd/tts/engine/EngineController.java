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

/** 引擎生命周期：规则代数 → 资源根 → 引擎实例 → 后端选择 / 自动降级。 */
public final class EngineController {
    private static volatile EngineController sInstance;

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
    // 规则内容签名：规则是引擎 init 时读的，签名变了必须重建引擎 / 重启 daemon。
    // 进程内与 host2 分开记，避免后端切换时误判为「已加载」。
    private volatile String appliedRuleShaNative = "";
    private volatile String appliedRuleShaHost2 = "";
    /** 听书合成期间为 true：规则内容切到「无规则」，发音只靠 .tts 内联注音。 */
    private volatile boolean bookMode = false;
    // host2 是独立进程，但仍串行执行：它和所有调用方共用同一个 rig 目录。
    // 用独立锁而不是 this，是为了让 invalidate() / status() 不被几十秒的合成堵住。
    private final Object host2Lock = new Object();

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
            status = "进程内 JNI 上次触发 SIGSEGV，已自动禁用；AUTO 改用 host2 兼容后端";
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

    public String status() { return status; }
    public String[] voices() { return voices; }
    public String lastBackend() { return lastBackend; }
    public long lastSynthMs() { return lastSynthMs; }
    public String lastOptions() { return lastOptions; }

    /** 规则 / 音色 / 语音源变了就调用，下一次合成会重新 materialize + 重建引擎。 */
    public synchronized void invalidate() {
        appliedGeneration = -1;
        destroyNative();
        status = "已失效，等待下一次合成重建";
    }

    private static final String TAG = "EngineController";

    /** 按当前场景选择规则内容：引擎恒为空规则（发音由前端接管）；
        merged 规则作为注音前端的增量输入，听书模式 / 规则总开关关闭时不启用。 */
    private RuleManager.Report applyRules() throws Exception {
        RuleManager.Report rep = RuleManager.apply(app, bookMode);
        TextFrontend.setRules(app, !bookMode && !rep.disabled,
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

    /**
     * 进入听书模式：整段朗读期间保持「无规则」，发音完全由 .tts 里的
     * [[字词|拼音]] 决定。规则内容签名变化时只重建一次引擎，之后连续合成不再重启。
     */
    public void enterBookMode() throws Exception {
        synchronized (host2Lock) {
            if (bookMode) return;
            bookMode = true;
            refreshRulesForMode();
        }
    }

    /** 退出听书模式，恢复用户三份规则的合并结果（同样只重建一次引擎）。 */
    public void exitBookMode() throws Exception {
        synchronized (host2Lock) {
            if (!bookMode) return;
            bookMode = false;
            refreshRulesForMode();
        }
    }

    public boolean inBookMode() { return bookMode; }

    /** 规则内容变了：进程内引擎销毁重建、常驻 daemon 停掉冷启，二者都只认 init 时读的规则。 */
    private void refreshRulesForMode() throws Exception {
        RuleManager.Report rep = applyRules();
        if (!rep.sha.equals(appliedRuleShaNative)) {
            destroyNative();
            appliedGeneration = -1;
            appliedRuleShaNative = rep.sha;
        }
        if (!rep.sha.equals(appliedRuleShaHost2)) {
            Host2Daemon.stop(app);
            appliedRuleShaHost2 = rep.sha;
        }
    }

    /** 听书合成：调用方在整段播放前 enterBookMode()、停止时 exitBookMode()。 */
    public byte[] synthesizeForBook(String text, SoundProfile profile,
                                    int ratePercent, int pitchPercent) throws Exception {
        if (!bookMode) enterBookMode();
        return synthesize(text, profile, ratePercent, pitchPercent);
    }

    /**
     * 规则应用后的预热（异步，不阻塞 UI）：空闲时立即用新规则重启常驻引擎，
     * 把 ~25s 的模型加载藏进两次朗读之间，下一次朗读零等待。
     * 正在合成（host2Lock 被占）时本线程会等锁，重启自然推迟到句界之后，
     * 朗读位置不丢、自动恢复。失败只记日志——下一次合成的 ensureRulesReloaded 会兜底。
     * 一次性处理，重复调用无害（代数一致或 daemon 没在跑时都是空操作）。
     */
    public void prewarmHost2() {
        Thread t = new Thread(() -> {
            try {
                synchronized (host2Lock) {
                    Prefs p = Prefs.get(app);
                    applyRules();   // 按当前场景落盘规则内容（听书期间不会被 prewarm 抢到锁）
                    int gen = p.generation();
                    if (gen <= 0 || p.host2DaemonGeneration() == gen) return;
                    if (Prefs.BACKEND_INPROCESS.equals(p.backend())) return;   // 不用常驻引擎
                    boolean wasRunning = Host2Daemon.reachable(app);
                    if (!wasRunning && !Prefs.BACKEND_HOST2.equals(p.backend())) {
                        // daemon 本来就没在跑：AUTO 用户下次合成会按需冷启（自然带新规则），
                        // 不主动拉起白占内存。显式 host2 用户才值得预热。
                        return;
                    }
                    Host2Daemon.ensureRulesReloaded(app, gen);   // 在跑则停掉
                    Host2Daemon.ensureStarted(app, p.voice());   // 冷启 + 等端口就绪（bind 在模型加载前）
                    status = "规则已重载（代数 " + gen + "）· " + p.voice();
                }
            } catch (Throwable err) {
                Log.w(TAG, "规则预热失败（下次合成兜底重试）：" + err.getMessage());
            }
        }, "bd-tts-prewarm");
        t.setDaemon(true);
        t.start();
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
            // Cronet PLT hook 实验：默认开，替代 LD_PRELOAD 在进程内抢占初始化符号。
            // 必须在 init (dlopen 引擎) 之前设置。关闭则退回旧 shim 路径做 A/B 对比。
            NativeEngine.setCronetHook(p.inprocessHook());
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
     * host2 后端除了 speed 没有别的专用参数通道，基础 pitch / volume 会被丢掉
     * （C 侧 synth_one 把 tts_volume 写死 100、tts_pitch 只留启动时的 10）。
     * 把这两项补进选项列表，常驻 daemon v2 的 O 快照会逐条 setOption 覆盖它们；
     * 进程内 JNI 走自己的专用参数，不要加，避免同一键重复 setOption。
     * 一次性 exec 后端没有对应 env，会静默忽略（见 Host2ShellBackend.synthOnce）。
     */
    private static List<EngineOption> withBaseOptions(List<EngineOption> options,
                                                      int pitch, int volume) {
        List<EngineOption> out = new ArrayList<>(
                options == null ? Collections.<EngineOption>emptyList() : options);
        out.add(new EngineOption("tts_pitch", String.valueOf(pitch), EngineOption.INT));
        out.add(new EngineOption("tts_volume", String.valueOf(volume), EngineOption.INT));
        return out;
    }

    /**
     * 内联拼音 / 整段 SSML 需要本句把 tts_text_type 切到指定值。引擎没有
     * clearOption，setOption 同键是覆盖语义：键已存在就替换值，而不是再追加
     * 一条（重复键会让 host2 的 O 快照与进程内 setOption 各自依赖「最后一条生效」，
     * 显式替换掉更可读）。tts_text_type 不在 RESERVED_KEYS / SVO_RESERVED 名单里，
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

    // 注意：这里刻意不是 synchronized。host2 一次合成可能几十秒，而 RulesPage 在
    // 主线程调 applyRules → invalidate()（synchronized(this)）；方法级锁会让主页
    // 在这几十秒里直接 ANR。只把「操作 native handle」的几步锁住即可。
    private byte[] synthesizeInternal(String text, int speed, int pitch, int volume,
                                      List<EngineOption> options) throws Exception {
        // 所有合成串行化：规则模式（普通 / 听书无规则）是进程级状态，
        // 不能让两条路径交错写入引擎规则路径并各建各的引擎。
        synchronized (host2Lock) {
            return doSynthesize(text, speed, pitch, volume, options);
        }
    }

    private byte[] doSynthesize(String text, int speed, int pitch, int volume,
                                List<EngineOption> options) throws Exception {
        // 注音前端（../txt 移植）：裸文本先转成 [[字词|pin1]] 全注音。已注音片段 /
        // SSML 原样放行；前端未就绪或失败返回 null，按原文走引擎自带 g2p + 规则。
        String annotated = TextFrontend.annotate(app, text);
        if (annotated != null) text = annotated;
        // mtts 内嵌引擎原生识别 [[字词|pin1 yin2]] 注音标记（tts_text_type=plain），
        // 真好按数字调朗读；SSML 转换是给 host2/g2p 后端用的。留一份 convert 前的
        // 注音原文供 mtts 分支使用，避免把 <phoneme> 标签当文字念（时长暴涨 10 倍）。
        String plainAnnotated = text;
        // 内联拼音 [[词|pin1 yin1]] → SSML phoneme；调用方直接传 <speak> 也放行。
        PinyinInline.Result py = PinyinInline.convert(text);
        if (py.ssml) {
            text = py.text;
            options = withTextType(options, "ssml");
        }
        // 纯标点 / 空白片段会让离线引擎 frontend 报错且不给结束标记，
        // 常驻 daemon 会一直空等并堵住后续所有请求（Legado 连续朗读实测）。
        if (!Speakable.hasReadable(text)) return Speakable.shortSilence();
        Prefs p = Prefs.get(app);
        String mode = p.backend();
        Exception first = null;
        long t0 = System.currentTimeMillis();
        lastOptions = options == null || options.isEmpty() ? "（无扩展选项）" : options.toString();

        // 崩溃守护：AUTO 下只要上次死在 native，就不再尝试进程内后端。
        // 本次启动以来已确认进程内引擎不可用（加载失败 / 冒烟 0 字节）时同理，
        // 别再进去撞一次 SIGSEGV。用户显式强选 inprocess 时仍可重试。
        boolean guarded = mode.equals(Prefs.BACKEND_AUTO)
                && (p.inprocessCrashed() || !nativeUsable);
        if (guarded) status = "进程内 JNI 已禁用（上次崩溃/初始化失败），AUTO 直接走 host2"
                + "（诊断页可强选 inprocess 重试）";

        if (!guarded && (mode.equals(Prefs.BACKEND_AUTO) || mode.equals(Prefs.BACKEND_INPROCESS))) {
            try {
                p.inprocessInflight(true);      // 同步落盘，崩了下次启动能看见
                byte[] pcm = null;
                synchronized (this) {           // handle 与 appliedGeneration 的临界区
                    ensureNative();
                    pcm = NativeEngine.synthWithOptions(handle, text, speed, pitch, volume,
                            90000, options == null ? Collections.emptyList() : options);
                }
                if (pcm == null || pcm.length == 0)
                    throw new IllegalStateException("合成无 PCM：" + NativeEngine.lastError());
                p.inprocessInflight(false);
                if (p.inprocessCrashed()) p.inprocessCrashed(false);
                lastBackend = "inprocess";
                lastSynthMs = System.currentTimeMillis() - t0;
                return pcm;
            } catch (Exception e) {
                p.inprocessInflight(false);     // 能进 catch 说明没崩，标记必须清掉
                first = e;
                if (mode.equals(Prefs.BACKEND_INPROCESS)) {
                    status = "进程内失败：" + e.getMessage();
                    throw e;
                }
                status = "进程内失败，尝试 host2 兼容后端：" + e.getMessage();
            }
        }

        // 嫁接链路：内嵌 MultiTTS 运行时 + patch so，用 ART 真 JNIEnv 出声，免 Shizuku/LD_PRELOAD。
        // 显式强选 mtts 直接走；AUTO 下若进程内失败/被禁用也优先试它，再降级 host2。
        boolean tryMtts = mode.equals(Prefs.BACKEND_MTTS)
                || (mode.equals(Prefs.BACKEND_AUTO) && (guarded || first != null));
        if (tryMtts) {
            try {
                ResourceRoot.Prepare prep = ResourceRoot.prepare(app, p.voice());
                voices = prep.voices;
                byte[] pcm = MttsRuntime.get(app).synth(plainAnnotated, prep.root.getAbsolutePath(), 90000);
                if (pcm == null || pcm.length == 0)
                    throw new IllegalStateException("mtts 合成无 PCM：" + MttsRuntime.get(app).lastError());
                lastBackend = "mtts";
                lastSynthMs = System.currentTimeMillis() - t0;
                status = "mtts 真 JNIEnv（内嵌 dex + patch so，免 Shizuku）· " + prep.sourceId;
                return pcm;
            } catch (Exception e) {
                if (first == null) first = e;
                if (mode.equals(Prefs.BACKEND_MTTS)) {
                    status = "mtts 失败：" + e.getMessage();
                    throw e;
                }
                status = "mtts 失败，降级 host2：" + e.getMessage();
            }
        }

        if (mode.equals(Prefs.BACKEND_AUTO) || mode.equals(Prefs.BACKEND_HOST2)) {
            try {
                synchronized (host2Lock) {
                    RuleManager.Report rep = applyRules();
                    // 规则内容变了（含切进 / 切出听书无规则）：常驻引擎 init 时读规则，
                    // 必须停掉让它按新内容冷启；ensureStarted 会用刚落盘的 merged 文件。
                    if (!rep.sha.equals(appliedRuleShaHost2)) {
                        Host2Daemon.stop(app);
                        appliedRuleShaHost2 = rep.sha;
                    }
                    // 规则代数变了就停掉旧 daemon（规则 init 时读，无法热重载）；
                    // 锁内调用保证不会打断进行中的流式合成，重启落在句界。
                    Host2Daemon.ensureRulesReloaded(app, p.generation());
                    List<EngineOption> host2Opts = withBaseOptions(options, pitch, volume);
                    lastOptions = host2Opts.toString();
                    byte[] pcm = Host2ShellBackend.synth(app, text, p.voice(), speed, host2Opts);
                    lastBackend = "host2_shell";
                    lastSynthMs = System.currentTimeMillis() - t0;
                    status = "host2 兼容后端就绪 · " + p.voice();
                    voices = p.voice().isEmpty() ? voices : new String[]{p.voice()};
                    return pcm;
                }
            } catch (Exception e) {
                status = "host2 失败：" + e.getMessage();
                if (first != null) e.addSuppressed(first);
                throw e;
            }
        }
        if (first != null) throw first;
        throw new IllegalStateException("未知后端：" + mode);
    }

    /**
     * 流式合成入口：host2 后端每来一帧 PCM 就回调一次，系统 TTS / Legado 可以
     * 边收边播，不必等整章合成完。进程内 JNI 后端暂不支持流式，退化为整段回调。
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
        List<EngineOption> opts = p.toOptions();
        int speed = p.speedFor(ratePercent);
        // 注音前端：同 doSynthesize，先转全注音再进 PinyinInline / 兜底路径。
        // （synthesizeStream 之后的 fallback 会进 doSynthesize，那里再调一次无害：
        // 全注音文本在适配层走无汉字快速直通。）
        String annotated = TextFrontend.annotate(app, text);
        if (annotated != null) text = annotated;
        // host2 流式路径不经过 synthesizeInternal，内联拼音在这里先转换一次；
        // 兜底再进 synthesizeInternal 时 <speak> 前缀直通，选项键替换不重复。
        PinyinInline.Result py = PinyinInline.convert(text);
        if (py.ssml) {
            text = py.text;
            opts = withTextType(opts, "ssml");
        }
        Prefs prefs = Prefs.get(app);
        String mode = prefs.backend();
        lastOptions = opts == null || opts.isEmpty() ? "（无扩展选项）" : opts.toString();
        // 只有显式 BACKEND_HOST2 才强制走这里；AUTO（含 guarded）交给 synthesizeInternal
        // 统一裁决：它先试 inprocess，再试嫁接的 mtts 真 JNIEnv，最后才降级 host2，
        // 这样系统 TTS / Legado 的流式路径也能用上免 Shizuku 的 mtts 后端。
        // mtts 不支持逐帧流式，会整段返回后由下方一次性 sink.onPcm 回调。
        boolean host2Path = mode.equals(Prefs.BACKEND_HOST2);
        if (host2Path) {
            long t0 = System.currentTimeMillis();
            synchronized (host2Lock) {
                RuleManager.Report rep = applyRules();
                if (!rep.sha.equals(appliedRuleShaHost2)) {
                    Host2Daemon.stop(app);
                    appliedRuleShaHost2 = rep.sha;
                }
                // 规则代数变了就停掉旧 daemon（规则 init 时读，无法热重载）；
                // 锁内调用保证不会打断进行中的流式合成，重启落在句界。
                Host2Daemon.ensureRulesReloaded(app, prefs.generation());
                List<EngineOption> host2Opts = withBaseOptions(opts,
                        p.pitchFor(pitchPercent), p.volume());
                lastOptions = host2Opts.toString();
                Host2ShellBackend.stream(app, text, prefs.voice(), speed, host2Opts, sink);
                // 直接读后端刚记录的实际通路，不再为一句状态展示多开一次 TCP 连接探测
                // （reachable() 在 daemon 忙时要等 300ms 超时，句间累积很明显）。
                lastBackend = Host2ShellBackend.lastUsedDaemon() ? "host2_daemon" : "host2_shell";
                lastSynthMs = System.currentTimeMillis() - t0;
                status = "host2 流式就绪 · " + prefs.voice();
                return;
            }
        }
        byte[] pcm = synthesizeInternal(text, speed, p.pitchFor(pitchPercent), p.volume(), opts);
        sink.onPcm(pcm, pcm.length);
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
