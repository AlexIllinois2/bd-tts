package com.bd.min;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;

import com.bytedance.speech.speechengine.SpeechEngineGenerator;
import com.bytedance.speech.speechengine.SpeechEngineLoader;
import com.bytedance.speech.speechengine.bridge.SpeechBridge;
import com.bytedance.speech.speechengine.bridge.SpeechBridgeCallback;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 命令行触发的最小发声入口（注入 MultiTTS 进程）。
 *   adb shell am broadcast -a com.bd.min.SYNTH -n org.nobody.multitts/com.bd.min.MiniSynthReceiver --es text "你好"
 * 结果: /sdcard/Download/min_synth_status.txt 与 min_synth.pcm
 */
public final class MiniSynthReceiver extends BroadcastReceiver {
    public static final String TAG = "MiniSynth";
    public static final String STATUS = "/sdcard/Download/min_synth_status.txt";
    public static final String PCM = "/sdcard/Download/min_synth.pcm";
    public static final String VOICE = "BV001_24k_streaming";

    @Override
    public void onReceive(Context context, Intent intent) {
        final String text = intent.getStringExtra("text");
        final Context app = context.getApplicationContext();
        log(app, "START text=" + text);
        HandlerThread ht = new HandlerThread("MiniSynth");
        ht.start();
        new Handler(ht.getLooper()).post(new Runnable() {
            @Override public void run() { synth(app, text == null ? "今天天气不错。" : text); }
        });
    }

    private static void synth(Context ctx, String text) {
        long handle = -1;
        final List<byte[]> pcm = new ArrayList<byte[]>();
        final int[] state = {0, 0}; // 0=end, 1=error
        try {
            // 探测资源根：SpeechEngineLoader 已在 classes.dex
            String root = findVoiceRoot(ctx);
            log(ctx, "voiceRoot=" + root);

            // 关键：引擎 init 依赖 TTNet/Cronet 环境准备（否则 initEngineToNative 阻塞）
            android.app.Application app = (ctx.getApplicationContext() instanceof android.app.Application)
                    ? (android.app.Application) ctx.getApplicationContext() : null;
            boolean env = SpeechEngineGenerator.PrepareEnvironment(ctx, app);
            log(ctx, "PrepareEnvironment=" + env);

            SpeechBridge bridge = SpeechEngineLoader.getInstance().createBridge();
            log(ctx, "bridge=" + bridge + " version=" + bridge.getVersionToNative());

            SpeechBridgeCallback cb = new SpeechBridgeCallback() {
                @Override public void onSpeechMessage(int type, byte[] data, int extra) {
                    int len = data == null ? -1 : data.length;
                    android.util.Log.i(TAG, "msg type=" + type + " len=" + len + " extra=" + extra);
                    if (type == 1400 && data != null && data.length > 0) {
                        pcm.add(data);
                    } else if (type == 1409) {
                        state[0] = 1;
                    } else if (type == 1003 && pcm.size() == 0) {
                        state[1] = 1;
                    }
                }
            };

            handle = bridge.createEngineToNative(cb);
            log(ctx, "handle=" + handle);

            bridge.setOptionIntToNative(handle, "tts_work_mode", 2048);
            bridge.setOptionStringToNative(handle, "engine_name", "tts");
            bridge.setOptionStringToNative(handle, "authenticate_type", "pre_bind");
            bridge.setOptionStringToNative(handle, "license_directory", root);
            bridge.setOptionStringToNative(handle, "tts_scenario", "novel");
            bridge.setOptionStringToNative(handle, "tts_text_type", "plain");
            bridge.setOptionBooleanToNative(handle, "tts_enable_progress", true);
            bridge.setOptionBooleanToNative(handle, "prevent_player_creation", true);
            bridge.setOptionStringToNative(handle, "tts_voice_offline", "other");
            bridge.setOptionStringToNative(handle, "tts_voice_type_offline", VOICE);
            bridge.setOptionStringToNative(handle, "tracking_data_path", root);
            bridge.setOptionStringToNative(handle, "settings_file_dir", root);
            bridge.setOptionIntToNative(handle, "tts_rate", 24000);
            bridge.setOptionIntToNative(handle, "sample_rate", 24000);
            bridge.setOptionIntToNative(handle, "custom_sample_rate", 24000);
            bridge.setOptionIntToNative(handle, "tts_pitch", 10);
            bridge.setOptionIntToNative(handle, "tts_with_frontend", 0);
            bridge.setOptionStringToNative(handle, "tts_frontend_type", "tnSimple");
            bridge.setOptionIntToNative(handle, "tts_data_callback_mode", 2);
            bridge.setOptionBooleanToNative(handle, "tts_enable_player", false);
            bridge.setOptionBooleanToNative(handle, "use_async", false);
            bridge.setOptionBooleanToNative(handle, "tts_enable_dump", false);
            bridge.setOptionBooleanToNative(handle, "enable_ws_reconnect", false);
            bridge.setOptionBooleanToNative(handle, "tts_limit_cpu_usage", false);
            bridge.setOptionIntToNative(handle, "tts_speed", 10);
            bridge.setOptionIntToNative(handle, "tts_volume", 100);
            bridge.setOptionStringToNative(handle, "log_level", "WARN");
            // 复刻 n4/a.c(): {"base": root/zh-cn, "voice":[{"<VOICE>": root/<VOICE>}]}
            String zh = root + "/zh-cn";
            String resJson = "{\"base\":\"" + zh + "\",\"voice\":[{\""
                    + VOICE + "\":\"" + root + "/" + VOICE + "\"}]}";
            log(ctx, "resJson=" + resJson);
            bridge.setOptionStringToNative(handle, "tts_off_resource_path", resJson);

            int initRet = bridge.initEngineToNative(handle, null);
            log(ctx, "initRet=" + initRet);

            bridge.setOptionStringToNative(handle, "tts_text", text);
            bridge.sendDirectiveToNative(handle, 1000, "");
            bridge.sendDirectiveToNative(handle, 1400, "");
            log(ctx, "sendDirective done, waiting...");

            for (int i = 0; i < 2000 && state[0] == 0 && state[1] == 0; i++) {
                Thread.sleep(10);
            }
            log(ctx, "wait done: end=" + state[0] + " err=" + state[1] + " chunks=" + pcm.size());
        } catch (Throwable t) {
            log(ctx, "EXC " + t);
        } finally {
            int total = 0;
            for (byte[] b : pcm) total += b.length;
            try {
                OutputStream os = new FileOutputStream(PCM);
                for (byte[] b : pcm) os.write(b);
                os.close();
            } catch (Throwable t) { log(ctx, "write pcm EXC " + t); }
            log(ctx, "DONE pcmBytes=" + total + " end=" + state[0] + " err=" + state[1]);
            if (handle > 0) {
                try { SpeechEngineLoader.getInstance().createBridge().destroyEngineToNative(handle); }
                catch (Throwable ignored) {}
            }
        }
    }

    private static String findVoiceRoot(Context ctx) {
        List<File> cands = new ArrayList<File>();
        cands.add(new File(ctx.getFilesDir(), "midu"));
        cands.add(new File(ctx.getFilesDir(), "voice/bytedance/midu"));
        File ext = ctx.getExternalFilesDir(null);
        if (ext != null) {
            cands.add(new File(ext, "midu"));
            cands.add(new File(ext, "voice/bytedance/midu"));
            cands.add(new File(ext.getParentFile() == null ? ext : ext.getParentFile(), "midu"));
        }
        for (File d : cands) {
            if (d != null && new File(d, "speech_license.licbag").exists()) return d.getAbsolutePath();
        }
        return ctx.getFilesDir().getAbsolutePath();
    }

    private static void log(Context ctx, String msg) {
        android.util.Log.i(TAG, msg);
        try {
            FileOutputStream fos = new FileOutputStream(STATUS, true);
            fos.write((msg + "\n").getBytes("UTF-8"));
            fos.close();
        } catch (Throwable ignored) {}
    }
}
