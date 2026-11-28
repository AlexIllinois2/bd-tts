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
 * 会因两套 C++ runtime 混用而 SIGSEGV。MultiTTS 本身不需要 Shizuku 就能出声，靠的是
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

    /** 合成一整段，返回 PCM（16bit/24k）。默认 plain（兼容旧的 [[...]] 注音调用）。 */
    public byte[] synth(final String text, final String voiceRoot, int timeoutMs) throws Exception {
        return synth(text, voiceRoot, timeoutMs, "plain");
    }

    /** textType: plain / ssml / json（见 SpeechEngineDefines.TTS_TEXT_TYPE_*）。 */
    public byte[] synth(final String text, final String voiceRoot, int timeoutMs,
                        final String textType) throws Exception {
        if (!init()) throw new IllegalStateException("MttsRuntime 未就绪: " + lastError);

        final List<byte[]> chunks = new ArrayList<>();
        final int[] state = {0, 0}; // 0=end, 1=error
        Object cb = java.lang.reflect.Proxy.newProxyInstance(mttsLoader, new Class<?>[]{cbClass},
                (proxy, method, args) -> {
                    if ("onSpeechMessage".equals(method.getName()) && args != null && args.length >= 2) {
                        int type = (Integer) args[0];
                        byte[] data = (byte[]) args[1];
                        if (type == 1400 && data != null && data.length > 0) chunks.add(data);
                        else if (type == 1409) state[0] = 1;
                        else if (type == 1003 && chunks.isEmpty()) state[1] = 1;
                    }
                    return null;
                });

        Object loader = mGetInstance.invoke(null);
        Object bridge = mCreateBridge.invoke(loader);
        long handle = -1;
        try {
            String ver = (String) mGetVersion.invoke(bridge);
            Log.i(TAG, "bridge version=" + ver);
            handle = (Long) mCreateEngine.invoke(bridge, cb);
            Log.i(TAG, "handle=" + handle);

            mSetInt.invoke(bridge, handle, "tts_work_mode", 2048);
            mSetStr.invoke(bridge, handle, "engine_name", "tts");
            mSetStr.invoke(bridge, handle, "authenticate_type", "pre_bind");
            mSetStr.invoke(bridge, handle, "license_directory", voiceRoot);
            mSetStr.invoke(bridge, handle, "tts_scenario", "novel");
            mSetStr.invoke(bridge, handle, "tts_text_type", textType == null ? "plain" : textType);
            mSetBool.invoke(bridge, handle, "tts_enable_progress", true);
            mSetBool.invoke(bridge, handle, "prevent_player_creation", true);
            mSetStr.invoke(bridge, handle, "tts_voice_offline", "other");
            mSetStr.invoke(bridge, handle, "tts_voice_type_offline", VOICE);
            mSetStr.invoke(bridge, handle, "tracking_data_path", voiceRoot);
            mSetStr.invoke(bridge, handle, "settings_file_dir", voiceRoot);
            mSetInt.invoke(bridge, handle, "tts_rate", 24000);
            mSetInt.invoke(bridge, handle, "sample_rate", 24000);
            mSetInt.invoke(bridge, handle, "custom_sample_rate", 24000);
            mSetInt.invoke(bridge, handle, "tts_pitch", 10);
            mSetInt.invoke(bridge, handle, "tts_with_frontend", 0);
            mSetStr.invoke(bridge, handle, "tts_frontend_type", "tnSimple");
            mSetInt.invoke(bridge, handle, "tts_data_callback_mode", 2);
            mSetBool.invoke(bridge, handle, "tts_enable_player", false);
            mSetBool.invoke(bridge, handle, "use_async", false);
            mSetBool.invoke(bridge, handle, "tts_enable_dump", false);
            mSetBool.invoke(bridge, handle, "enable_ws_reconnect", false);
            mSetBool.invoke(bridge, handle, "tts_limit_cpu_usage", false);
            // 关键：volume/speed 必须为有效值，否则全零静音。
            mSetInt.invoke(bridge, handle, "tts_speed", 10);
            mSetInt.invoke(bridge, handle, "tts_volume", 100);
            mSetStr.invoke(bridge, handle, "log_level", "WARN");

            String resJson = "{\"base\":\"" + voiceRoot + "/" + ResourceRootLike.BASE
                    + "\",\"voice\":[{\"" + VOICE + "\":\"" + voiceRoot + "/" + VOICE + "\"}]}";
            mSetStr.invoke(bridge, handle, "tts_off_resource_path", resJson);

            int initRet = (Integer) mInitEngine.invoke(bridge, handle, null);
            Log.i(TAG, "initRet=" + initRet);
            if (initRet != 0) throw new IllegalStateException("initEngineToNative=" + initRet);

            mSetStr.invoke(bridge, handle, "tts_text", text);
            mSendDirective.invoke(bridge, handle, 1000, "");
            mSendDirective.invoke(bridge, handle, 1400, "");

            long deadline = System.currentTimeMillis() + timeoutMs;
            while (state[0] == 0 && state[1] == 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(10);
            }
            Log.i(TAG, "wait: end=" + state[0] + " err=" + state[1] + " chunks=" + chunks.size());

            int total = 0;
            for (byte[] b : chunks) total += b.length;
            byte[] out = new byte[total];
            int off = 0;
            for (byte[] b : chunks) { System.arraycopy(b, 0, out, off, b.length); off += b.length; }
            if (state[1] == 1 && out.length == 0) throw new IllegalStateException("引擎报错且无 PCM");
            return out;
        } finally {
            if (handle > 0) {
                try { mDestroyEngine.invoke(bridge, handle); } catch (Throwable ignored) {}
            }
        }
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
