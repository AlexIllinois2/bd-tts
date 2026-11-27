package com.bd.min;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.bd.tts.engine.MttsRuntime;
import com.bd.tts.frontend.TextFrontend;
import com.bd.tts.source.ResourceRoot;
import com.bd.tts.util.Prefs;

import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * 命令行触发的最小发声入口（真 JNI 嫁接链路，零 UI）。
 *
 * <pre>
 * adb shell am broadcast -a com.bd.min.SYNTH -n com.bd.tts/com.bd.min.MiniSynthReceiver \
 *   --es text "今天天气不错。"
 * </pre>
 * 结果: /sdcard/Download/mtts_status.txt 与 mtts.pcm
 *
 * 走的是 bd-tts 自己的完整链路：注音前端 → 资源根 → 内嵌 MultiTTS dex + patch so 真 JNIEnv。
 */
public final class MiniSynthReceiver extends BroadcastReceiver {
    public static final String TAG = "MiniSynth";
    public static final String STATUS = "/sdcard/Download/mtts_status.txt";
    public static final String PCM = "/sdcard/Download/mtts.pcm";

    @Override
    public void onReceive(Context context, Intent intent) {
        final String text = intent.getStringExtra("text");
        final Context app = context.getApplicationContext();
        log(app, "START text=" + text);
        HandlerThread ht = new HandlerThread("MiniSynth");
        ht.start();
        new Handler(ht.getLooper()).post(() -> synth(app, text == null ? "今天天气不错。" : text));
    }

    private static void synth(Context ctx, String raw) {
        try {
            // 清空状态文件
            new FileOutputStream(STATUS, false).close();

            // bd-tts 注音前端（全注音 [[字词|pin1]] → 引擎按数字调朗读）
            String annotated = TextFrontend.annotate(ctx, raw);
            String text = annotated == null ? raw : annotated;
            log(ctx, "annotated=" + text);

            // 资源根：midu_effective（含 licbag + ptl.dat），确保就位
            String voice = Prefs.get(ctx).voice();
            ResourceRoot.Prepare prep = ResourceRoot.prepare(ctx, voice);
            String voiceRoot = prep.root.getAbsolutePath();
            log(ctx, "voiceRoot=" + voiceRoot + " source=" + prep.sourceId);

            MttsRuntime rt = MttsRuntime.get(ctx);
            byte[] pcm = rt.synth(text, voiceRoot, 30000);
            log(ctx, "pcmBytes=" + (pcm == null ? -1 : pcm.length) + " ready=" + rt.isReady());

            if (pcm != null && pcm.length > 0) {
                try (OutputStream os = new FileOutputStream(PCM, false)) { os.write(pcm); }
            }
            log(ctx, "DONE");
        } catch (Throwable t) {
            log(ctx, "EXC " + t);
            t.printStackTrace();
        }
    }

    private static void log(Context ctx, String msg) {
        Log.i(TAG, msg);
        try (FileOutputStream fos = new FileOutputStream(STATUS, true)) {
            fos.write((msg + "\n").getBytes("UTF-8"));
        } catch (Throwable ignored) {}
    }
}
