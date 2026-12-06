package com.bd.tts.engine;

import android.content.Context;
import android.content.res.AssetManager;
import android.util.Log;

import com.bd.tts.util.Io;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * 嫁接的 MultiTTS 引擎运行时：用 ART 真 JNIEnv 调用 patch 过的 libspeechengine.so。
 *
 * <p>为什么需要它：bd-tts 原有的进程内 fake_jni.c 用「假 JNIEnv」模拟宿主，走到合成线程
 * 会因两套 C++ runtime 混用而 SIGSEGV。引擎本体在普通 app 里就能出声，靠的是
 * ART 真 JNIEnv + 类名匹配的 JNI 符号（{@code Java_com_bytedance_speech_speechengine_bridge_
 * SpeechEngineBridge_*}），与 applicationId 无关。本类复刻这套机制：
 * <ol>
 *   <li>把 assets/mtts_runtime/*.dex（MultiTTS 本体 3 dex）释放到 files；</li>
 *   <li>{@link DexClassLoaderHolder} 用 bd-tts 的 PathClassLoader 作父加载这些 dex；
 *       引擎类（com.bytedance.* / p125s2.* / org.chromium.ttnet.*）父里没有，会从子 dex 加载；
 *       共有的 androidx/kotlin 类父优先，用 bd-tts 的新版，避免两套类冲突；</li>
 *   <li>反射调 SpeechEngineGenerator.PrepareEnvironment + SpeechEngineLoader.createBridge()，
 *       全走真 JNIEnv；回调接口用动态代理实现（1400=PCM，1409=end）；</li>
 *   <li>so 由 ART 按 System.loadLibrary 真加载（jniLibs 里已放 patch 版 + 4 枚依赖）。</li>
 * </ol>
 *
 * <p>本类编译期不 import 任何 com.bytedance.* 类，全部反射，故与 bd-tts 自身依赖零冲突。
 */
public final class MttsRuntime {
    private static final String TAG = "MttsRuntime";
    private static final String ASSET_DEX_DIR = "mtts_runtime";
    private static final String[] DEX_NAMES = {"classes.dex", "classes2.dex", "classes3.dex"};
    public static final String VOICE = "BV001_24k_streaming";

    private static volatile MttsRuntime sInstance;

    private final Context app;
    private ClassLoader mttsLoader;
    private Class<?> cbClass;
    private Method mPrepare;
    private Method mGetInstance;
    private Method mCreateBridge;
    private Method mCreateEngine;
    private Method mInitEngine;
    private Method mSetStr;
    private Method mSetInt;
    private Method mSetBool;
    private Method mSendDirective;
    private Method mDestroyEngine;
    private Method mGetVersion;
    private volatile boolean ready;
    private String lastError = "";
    /** PrepareEnvironment 返回的 TTNet/Cronet adapter：常驻持有，避免被 GC 后引擎失联。 */
    private Object preparedEnv;

    // 常驻 engine：模型加载很慢（实测每次 create+init 约 0.5~3.5s），逐句重建
    // 就是句间隔的主要来源。同一音色 / 资源根复用 handle，只重设文本再 sendDirective。
    // 音色变化（或资源根变化）时销毁重建，保证用户选的音色真的生效。
    private Object cachedBridge;
    private volatile long cachedHandle = -1L;
    private String cachedVoice = "";
    private String cachedVoiceRoot = "";
    private String cachedTextType = "";
    // 回调可能来自引擎 native 线程；每次 synth / stream 用新容器，字段被 handler 读取。
    // 收集模式（synth）写 currentChunks；流式模式（stream）写 currentSink（逐块转发）。
    private volatile List<byte[]> currentChunks;
    private volatile PcmSink currentSink;
    private volatile int[] currentState;
    // 取消信号：cancelCurrent() 由任意线程置位，waitDone 提前返回，handler 停止转发。
    // sink 异常也转成这个信号——sink 在引擎 native 回调线程里被调用，异常若穿过
    // JNI 边界回 native（native 不检查 pending exception）行为未定义，可能直接崩；
    // 必须由 stream()/synth() 的调用线程统一抛出。
    private volatile boolean currentCancelled = false;
    private volatile Throwable currentSinkError = null;

    private MttsRuntime(Context c) { this.app = c.getApplicationContext(); }

    public static MttsRuntime get(Context c) {
        if (sInstance == null) {
            synchronized (MttsRuntime.class) {
                if (sInstance == null) sInstance = new MttsRuntime(c);
            }
        }
        return sInstance;
    }

    public String lastError() { return lastError; }
    public boolean isReady() { return ready; }
    /** 常驻健康自检：dex/环境已就绪且引擎 handle 仍在（超时/报错会置 -1）。 */
    public boolean isEngineWarm() { return ready && cachedHandle > 0; }

    /** 取消当前合成（收集 / 流式皆可）：waitDone 提前返回，剩余块不再转发，
     *  已转发的前缀块由调用方决定去留。无活跃合成时无害（下次调用会复位）。 */
    public void cancelCurrent() { currentCancelled = true; }

    /** 幂等初始化：释放 dex → DexClassLoader → 反射拿方法 → 环境准备。 */
    public synchronized boolean init() {
        if (ready) return true;
        try {
            File dexDir = releaseDex();
            List<File> dexFiles = new ArrayList<>();
            for (String n : DEX_NAMES) {
                File f = new File(dexDir, n);
                if (!f.isFile() || f.length() == 0) throw new IllegalStateException("dex 未就位: " + f);
                dexFiles.add(f);
            }

            // 父用 bd-tts 的 classloader：共有库类复用新版，引擎类从子 dex 加载。
            ClassLoader parent = MttsRuntime.class.getClassLoader();
            StringBuilder cp = new StringBuilder();
            for (int i = 0; i < dexFiles.size(); i++) {
                if (i > 0) cp.append(File.pathSeparator);
                cp.append(dexFiles.get(i).getAbsolutePath());
            }
            File optDir = new File(app.getCodeCacheDir(), "mtts_dexopt");
            if (!optDir.isDirectory() && !optDir.mkdirs()) throw new IllegalStateException("建 dexopt 目录失败");
            // DexClassLoader(String dexPath, String optimizedDir, String libSearchPath, ClassLoader parent)
            // 注意第二参数是 String 不是 File，反射类型写错会 NoSuchMethodException。
            Class<?> dcl = Class.forName("dalvik.system.DexClassLoader");
            Constructor<?> ctor = dcl.getConstructor(String.class, String.class, String.class, ClassLoader.class);
            String libDir = app.getApplicationInfo().nativeLibraryDir;
            mttsLoader = (ClassLoader) ctor.newInstance(cp.toString(), optDir.getAbsolutePath(), libDir, parent);
            Log.i(TAG, "DexClassLoader 就绪: " + dexFiles.size() + " dex, libDir=" + libDir);

            // 反射绑定引擎 API（类名用真实混淆前的包，MultiTTS dex 里就是这些名字）。
            Class<?> gen = mttsLoader.loadClass("com.bytedance.speech.speechengine.SpeechEngineGenerator");
            mPrepare = gen.getMethod("PrepareEnvironment", Context.class, android.app.Application.class);
            Class<?> loader = mttsLoader.loadClass("com.bytedance.speech.speechengine.SpeechEngineLoader");
            mGetInstance = loader.getMethod("getInstance");

            cbClass = mttsLoader.loadClass("com.bytedance.speech.speechengine.bridge.SpeechBridgeCallback");
            Class<?> bridgeIface = mttsLoader.loadClass("com.bytedance.speech.speechengine.bridge.SpeechBridge");
            mCreateBridge = loader.getMethod("createBridge");
            mCreateEngine = bridgeIface.getMethod("createEngineToNative", cbClass);
            mInitEngine = bridgeIface.getMethod("initEngineToNative", long.class, AssetManager.class);
            mSetStr = bridgeIface.getMethod("setOptionStringToNative", long.class, String.class, String.class);
            mSetInt = bridgeIface.getMethod("setOptionIntToNative", long.class, String.class, int.class);
            mSetBool = bridgeIface.getMethod("setOptionBooleanToNative", long.class, String.class, boolean.class);
            mSendDirective = bridgeIface.getMethod("sendDirectiveToNative", long.class, int.class, String.class);
            mDestroyEngine = bridgeIface.getMethod("destroyEngineToNative", long.class);
            mGetVersion = bridgeIface.getMethod("getVersionToNative");

            // 环境准备（真 ART 下必需，否则 initEngineToNative 阻塞）：TTNet/Cronet adapter。
            android.app.Application application = (app instanceof android.app.Application)
                    ? (android.app.Application) app : null;
            Object env = mPrepare.invoke(null, app, application);
            preparedEnv = env;   // 强引用常驻：adapter 被回收会让后续引擎初始化失效
            Log.i(TAG, "PrepareEnvironment=" + env);

            ready = true;
            lastError = "";
            return true;
        } catch (Throwable t) {
            lastError = describe(t);
            Log.e(TAG, "init 失败: " + lastError, t);
            ready = false;
            return false;
        }
    }

    /**
     * 启动预热：dex 释放 + DexClassLoader + PrepareEnvironment + createEngine/initEngine。
     * 与首次合成走同一套 init/ensureEngine，命中 cachedHandle 后首次合成直接复用，
     * 省掉别的 app 冷启动首次开播最费时的 dex 装载 + 模型加载（实测 ~5s 的主因）。
     * 失败只记日志并销毁半建的 handle，不影响正常合成路径重试。
     * 注意：回调代理读的是 currentChunks/currentSink/currentState 这些 volatile 字段，
     * 预热时它们为 null，newCb 内部会安全返回，不会产生 PCM 副作用。
     */
    public synchronized void warmup(String voiceRoot, String voice) {
        if (!init()) {
            Log.w(TAG, "引擎预热跳过：init 未就绪 " + lastError);
            return;
        }
        String useVoice = (voice == null || voice.trim().isEmpty()) ? VOICE : voice.trim();
        try {
            ensureEngine(newCb(), voiceRoot, useVoice, "plain");
            Log.i(TAG, "引擎预热完成 handle=" + cachedHandle + " voice=" + useVoice
                    + " root=" + voiceRoot);
        } catch (Throwable t) {
            destroyCached();
            Log.w(TAG, "引擎预热失败（首次合成会重试）：" + describe(t));
        }
    }

    /** 合成一整段，返回 PCM（16bit/24k）。默认 plain + 默认音色（兼容旧调用）。 */
    public byte[] synth(final String text, final String voiceRoot, int timeoutMs) throws Exception {
        return synth(text, voiceRoot, VOICE, timeoutMs, "plain");
    }

    /** textType: plain / ssml / json（见 SpeechEngineDefines.TTS_TEXT_TYPE_*）。 */
    public byte[] synth(final String text, final String voiceRoot, int timeoutMs,
                        final String textType) throws Exception {
        return synth(text, voiceRoot, VOICE, timeoutMs, textType);
    }

    /** 完整入口：voice 是用户选择的音色目录名（如 BV001_24k_streaming）。 */
    public synchronized byte[] synth(final String text, final String voiceRoot,
                                     final String voice, int timeoutMs,
                                     final String textType) throws Exception {
        if (!init()) throw new IllegalStateException("MttsRuntime 未就绪: " + lastError);
        final String useVoice = (voice == null || voice.trim().isEmpty()) ? VOICE : voice.trim();
        final String type = textType == null ? "plain" : textType;

        // 每次合成独立收集 PCM / 结束标志；handler 读字段，换 handle 时旧回调已随 destroy 失效。
        final List<byte[]> chunks = new ArrayList<>();
        final int[] state = new int[3]; // 0=end, 1=error, 2=已收 PCM 块数
        currentChunks = chunks;
        currentSink = null;
        currentCancelled = false;   // 复位上一次取消的残留，别误伤本次合成
        currentSinkError = null;
        currentState = state;
        Object cb = newCb();

        boolean rebuilt;
        try {
            rebuilt = ensureEngine(cb, voiceRoot, useVoice, type);

            // 复用 handle 时只需同步文本类型（plain/ssml 可能随句子变化）与文本。
            if (!rebuilt && !type.equals(cachedTextType)) {
                mSetStr.invoke(cachedBridge, cachedHandle, "tts_text_type", type);
                cachedTextType = type;
            }
            mSetStr.invoke(cachedBridge, cachedHandle, "tts_text", text);
            mSendDirective.invoke(cachedBridge, cachedHandle, 1000, "");
            mSendDirective.invoke(cachedBridge, cachedHandle, 1400, "");

            waitDone(state, timeoutMs);
            Log.i(TAG, "wait: end=" + state[0] + " err=" + state[1] + " chunks=" + state[2]
                    + " reused=" + !rebuilt);

            int total = 0;
            for (byte[] b : chunks) total += b.length;
            byte[] out = new byte[total];
            int off = 0;
            for (byte[] b : chunks) { System.arraycopy(b, 0, out, off, b.length); off += b.length; }
            if (state[1] == 1 && out.length == 0) throw new IllegalStateException("引擎报错且无 PCM");
            // 超时 / 报错的 handle 不可信，下次合成强制重建，避免卡在坏实例上。
            if (state[0] == 0 || state[1] == 1) destroyCached();
            return out;
        } finally {
            currentChunks = null;
            currentSink = null;
            currentState = null;
        }
    }

    /**
     * 流式合成：引擎每产出一块 PCM 就通过 sink.onPcm 转发（引擎回调线程调用，
     * 实现方须自行保证线程安全 / 背压），不等整句合成完。听书播放用这个：
     * 引擎生成长句只有 ~1.2x 实时，整段收集式流水线注定追不上播放，句间隔就出在这里。
     * 正常结束时方法返回；报错 / 超时抛异常（已转发的前缀块由调用方决定去留）。
     */
    public synchronized void stream(final String text, final String voiceRoot,
                                    final String voice, int timeoutMs,
                                    final String textType, final PcmSink sink) throws Exception {
        if (!init()) throw new IllegalStateException("MttsRuntime 未就绪: " + lastError);
        final String useVoice = (voice == null || voice.trim().isEmpty()) ? VOICE : voice.trim();
        final String type = textType == null ? "plain" : textType;

        final int[] state = new int[3];
        currentChunks = null;
        currentSink = sink;
        currentCancelled = false;   // 复位上一次取消的残留，别误伤本次合成
        currentSinkError = null;
        currentState = state;
        Object cb = newCb();

        boolean rebuilt;
        try {
            rebuilt = ensureEngine(cb, voiceRoot, useVoice, type);
            if (!rebuilt && !type.equals(cachedTextType)) {
                mSetStr.invoke(cachedBridge, cachedHandle, "tts_text_type", type);
                cachedTextType = type;
            }
            mSetStr.invoke(cachedBridge, cachedHandle, "tts_text", text);
            mSendDirective.invoke(cachedBridge, cachedHandle, 1000, "");
            mSendDirective.invoke(cachedBridge, cachedHandle, 1400, "");

            waitDone(state, timeoutMs);
            Log.i(TAG, "stream: end=" + state[0] + " err=" + state[1] + " chunks=" + state[2]
                    + " reused=" + !rebuilt);
            if (currentCancelled) {
                // 被取消（cancelCurrent 或 sink 抛异常）：handle 可能还在生成，弃用。
                // sink 的异常在调用线程还原抛出，保持原有 catch 语义。
                destroyCached();
                Throwable t = currentSinkError;
                if (t instanceof RuntimeException) throw (RuntimeException) t;
                if (t instanceof Exception) throw (Exception) t;
                throw new java.util.concurrent.CancellationException("合成已取消");
            }
            if (state[1] == 1) throw new IllegalStateException("引擎报错（已转发 " + state[2] + " 块）");
            if (state[0] == 0) {
                destroyCached();   // 超时的 handle 不可信
                throw new java.util.concurrent.TimeoutException("引擎 " + timeoutMs + "ms 未结束");
            }
        } catch (InterruptedException ie) {
            destroyCached();       // 被打断：handle 可能还在生成，弃用
            throw ie;
        } finally {
            currentChunks = null;
            currentSink = null;
            currentState = null;
        }
    }

    /** 等引擎结束：end / err / 取消 置位或超时。被打断时抛 InterruptedException。 */
    private void waitDone(final int[] state, int timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (state[0] == 0 && state[1] == 0 && !currentCancelled
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(10);
        }
    }

    /** 回调代理：读 volatile 容器，收集模式存 chunks，流式模式转发 sink。 */
    private Object newCb() {
        return java.lang.reflect.Proxy.newProxyInstance(mttsLoader, new Class<?>[]{cbClass},
                (proxy, method, args) -> {
                    if ("onSpeechMessage".equals(method.getName()) && args != null && args.length >= 2) {
                        int msgType = (Integer) args[0];
                        byte[] data = (byte[]) args[1];
                        List<byte[]> sink = currentChunks;
                        PcmSink streamSink = currentSink;
                        int[] st = currentState;
                        if (st == null) return null;
                        if (msgType == 1400 && data != null && data.length > 0) {
                            st[2]++;
                            if (streamSink != null) {
                                if (currentCancelled) return null;   // 已取消：剩余块丢弃
                                // sink 在引擎 native 回调线程里被调用：异常绝不能穿过
                                // JNI 边界（native 不检查 pending exception），转成
                                // 取消信号，由 stream() 的调用线程统一抛出。
                                try {
                                    streamSink.onPcm(data, data.length);
                                } catch (Throwable t) {
                                    currentSinkError = t;
                                    currentCancelled = true;
                                }
                            }
                            else if (sink != null) sink.add(data);
                        } else if (msgType == 1409) {
                            st[0] = 1;
                        } else if (msgType == 1003 && st[2] == 0) {
                            st[1] = 1;
                        }
                    }
                    return null;
                });
    }

    private void destroyCached() {
        if (cachedBridge != null && cachedHandle > 0) {
            try { mDestroyEngine.invoke(cachedBridge, cachedHandle); } catch (Throwable ignored) {}
        }
        cachedHandle = -1L;
    }

    /**
     * 确保 cachedHandle 可用（音色 / 资源根 / 首次调用时重建），返回是否新建。
     * 新建时全量设置选项并 initEngineToNative（模型加载 0.5~3.5s，能复用就复用）。
     */
    private boolean ensureEngine(Object cb, String voiceRoot, String useVoice,
                                 String type) throws Exception {
        if (cachedBridge != null && cachedHandle > 0
                && useVoice.equals(cachedVoice) && voiceRoot.equals(cachedVoiceRoot)) {
            return false;
        }
        destroyCached();
        Object loader = mGetInstance.invoke(null);
        cachedBridge = mCreateBridge.invoke(loader);
        cachedHandle = (Long) mCreateEngine.invoke(cachedBridge, cb);
        Log.i(TAG, "create engine handle=" + cachedHandle + " voice=" + useVoice);

        mSetInt.invoke(cachedBridge, cachedHandle, "tts_work_mode", 2048);
        mSetStr.invoke(cachedBridge, cachedHandle, "engine_name", "tts");
        mSetStr.invoke(cachedBridge, cachedHandle, "authenticate_type", "pre_bind");
        mSetStr.invoke(cachedBridge, cachedHandle, "license_directory", voiceRoot);
        mSetStr.invoke(cachedBridge, cachedHandle, "tts_scenario", "novel");
        mSetStr.invoke(cachedBridge, cachedHandle, "tts_text_type", type);
        mSetBool.invoke(cachedBridge, cachedHandle, "tts_enable_progress", true);
        mSetBool.invoke(cachedBridge, cachedHandle, "prevent_player_creation", true);
        mSetStr.invoke(cachedBridge, cachedHandle, "tts_voice_offline", "other");
        mSetStr.invoke(cachedBridge, cachedHandle, "tts_voice_type_offline", useVoice);
        mSetStr.invoke(cachedBridge, cachedHandle, "tracking_data_path", voiceRoot);
        mSetStr.invoke(cachedBridge, cachedHandle, "settings_file_dir", voiceRoot);
        mSetInt.invoke(cachedBridge, cachedHandle, "tts_rate", 24000);
        mSetInt.invoke(cachedBridge, cachedHandle, "sample_rate", 24000);
        mSetInt.invoke(cachedBridge, cachedHandle, "custom_sample_rate", 24000);
        mSetInt.invoke(cachedBridge, cachedHandle, "tts_pitch", 10);
        mSetInt.invoke(cachedBridge, cachedHandle, "tts_with_frontend", 0);
        mSetStr.invoke(cachedBridge, cachedHandle, "tts_frontend_type", "tnSimple");
        mSetInt.invoke(cachedBridge, cachedHandle, "tts_data_callback_mode", 2);
        mSetBool.invoke(cachedBridge, cachedHandle, "tts_enable_player", false);
        mSetBool.invoke(cachedBridge, cachedHandle, "use_async", false);
        mSetBool.invoke(cachedBridge, cachedHandle, "tts_enable_dump", false);
        mSetBool.invoke(cachedBridge, cachedHandle, "enable_ws_reconnect", false);
        mSetBool.invoke(cachedBridge, cachedHandle, "tts_limit_cpu_usage", false);
        // 关键：volume/speed 必须为有效值，否则全零静音。
        mSetInt.invoke(cachedBridge, cachedHandle, "tts_speed", 10);
        mSetInt.invoke(cachedBridge, cachedHandle, "tts_volume", 100);
        mSetStr.invoke(cachedBridge, cachedHandle, "log_level", "WARN");

        String resJson = "{\"base\":\"" + voiceRoot + "/" + ResourceRootLike.BASE
                + "\",\"voice\":[{\"" + useVoice + "\":\"" + voiceRoot + "/" + useVoice + "\"}]}";
        mSetStr.invoke(cachedBridge, cachedHandle, "tts_off_resource_path", resJson);

        int initRet = (Integer) mInitEngine.invoke(cachedBridge, cachedHandle, null);
        Log.i(TAG, "initRet=" + initRet);
        if (initRet != 0) throw new IllegalStateException("initEngineToNative=" + initRet);
        cachedVoice = useVoice;
        cachedVoiceRoot = voiceRoot;
        cachedTextType = type;
        return true;
    }

    /** 避免为拿一个 "zh-cn" 常量而编译期依赖 ResourceRoot（这里只是字符串）。 */
    private static final class ResourceRootLike { static final String BASE = "zh-cn"; }

    private File releaseDex() throws Exception {
        File dir = new File(app.getFilesDir(), ASSET_DEX_DIR);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("建 dex 目录失败");
        AssetManager am = app.getAssets();
        for (String n : DEX_NAMES) {
            File out = new File(dir, n);
            // 已释放过就跳过（ dex 是固定素材，内容不会变；体积大避免每次 IO）。
            if (out.isFile() && out.length() > 0) {
                // Android 14+ 拒绝加载「可写」dex（SecurityException: Writable dex file ...）。
                // 老版本释放的文件可能带写权限，这里幂等置只读。
                if (!out.setWritable(false, false)) throw new IllegalStateException("dex 置只读失败: " + n);
                continue;
            }
            // 写临时文件再 rename：中途失败不会留下半个 dex 被下次误当作已释放。
            File tmp = new File(dir, n + ".dl");
            try (InputStream in = am.open(ASSET_DEX_DIR + "/" + n);
                 FileOutputStream fos = new FileOutputStream(tmp, false)) {
                Io.copy(in, fos);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(out)) throw new IllegalStateException("rename dex 失败: " + n);
            // 必须在 DexClassLoader 加载前去掉所有写权限位，否则 ART 直接拒绝。
            if (!out.setWritable(false, false)) throw new IllegalStateException("dex 置只读失败: " + n);
        }
        return dir;
    }

    private static String describe(Throwable t) {
        Throwable r = t;
        while (r instanceof InvocationTargetException && r.getCause() != null) r = r.getCause();
        String m = r.getMessage();
        return r.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }
}
