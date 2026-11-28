package com.bd.min;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

import com.bd.tts.engine.EngineController;
import com.bd.tts.engine.PcmSink;
import com.bd.tts.util.Prefs;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;

/**
 * 命令行验证「系统 TTS / Legado 的流式路径」在不同后端模式下的表现。
 * 与 MiniSynthReceiver（直调 MttsRuntime）不同，这里走的是 BdTtsService.onSynthesizeText
 * 实际调用的 EngineController.synthesizeStream → doSynthesize → 后端裁决，
 * 覆盖注音前端 / PinyinInline / 崩溃守护 / 自动降级 / lastBackend 状态。
 *
 * <pre>
 * # 1) 显式强选 mtts（验证完自动恢复原设置）
 * adb shell am broadcast -a com.bd.min.STREAM -n com.bd.tts/com.bd.min.StreamSynthReceiver \
 *   --es text "今天天气不错。" --es backend mtts
 *
 * # 2) AUTO + 模拟上次进程内崩溃（guarded）→ 应跳过 inprocess 直接走 mtts
 * adb shell am broadcast -a com.bd.min.STREAM -n com.bd.tts/com.bd.min.StreamSynthReceiver \
 *   --es text "今天天气不错。" --es backend auto --ez crash true
 *
 * # 3) AUTO + guarded + 破坏音色让 mtts 失败 → 应降级 host2
 * adb shell am broadcast -a com.bd.min.STREAM -n com.bd.tts/com.bd.min.StreamSynthReceiver \
 *   --es text "今天天气不错。" --es backend auto --ez crash true --es voice __nonexistent__
 *
 * # 不带参数则使用当前设置原样合成。
 * </pre>
 * 结果: /sdcard/Download/stream_status.txt 与 stream.pcm。所有临时改动验证后恢复。
 */
public final class StreamSynthReceiver extends BroadcastReceiver {
    public static final String TAG = "StreamSynth";
    public static final String STATUS = "/sdcard/Download/stream_status.txt";
    public static final String PCM = "/sdcard/Download/stream.pcm";

    @Override
    public void onReceive(Context context, Intent intent) {
        final String text = intent.getStringExtra("text");
        final String backend = intent.getStringExtra("backend");
        final boolean crash = intent.getBooleanExtra("crash", false);
        final String voice = intent.getStringExtra("voice");
        final boolean setOnly = intent.getBooleanExtra("setonly", false);
        final Context app = context.getApplicationContext();
        if (setOnly) {
            Prefs prefs = Prefs.get(app);
            if (backend != null && !backend.isEmpty()) prefs.backend(backend);
            if (voice != null && !voice.isEmpty()) prefs.voice(voice);
            prefs.inprocessCrashed(false);   // 新裁决不再用假 JNI，清掉遗留守护标志
            EngineController.get(app).invalidate();
            log(app, "setonly: backend=" + prefs.backend()
                    + " voice=" + prefs.voice() + " crash=false");
            return;
        }
        HandlerThread ht = new HandlerThread("StreamSynth");
        ht.start();
        new Handler(ht.getLooper()).post(() -> synth(app,
                text == null ? "今天天气不错。" : text, backend, crash, voice));
    }

    private static void synth(Context ctx, String text, String backendOverride,
                              boolean crash, String voiceOverride) {
        Prefs prefs = Prefs.get(ctx);
        String original = prefs.backend();
        boolean originalCrash = prefs.inprocessCrashed();
        String originalVoice = prefs.voice();
        try {
            new FileOutputStream(STATUS, false).close();
            log(ctx, "START text=" + text + " backendOrig=" + original
                    + " backendOverride=" + backendOverride
                    + " crash=" + crash + " voiceOverride=" + voiceOverride);

            if (backendOverride != null && !backendOverride.isEmpty()) {
                prefs.backend(backendOverride);
                log(ctx, "backend set to " + backendOverride);
            }
            if (crash) {
                prefs.inprocessCrashed(true);
                log(ctx, "inprocessCrashed set true (simulate last SIGSEGV)");
            }
            if (voiceOverride != null && !voiceOverride.isEmpty()) {
                prefs.voice(voiceOverride);
                log(ctx, "voice set to " + voiceOverride);
            }

            EngineController ec = EngineController.get(ctx);
            ByteArrayOutputStream pcmBuf = new ByteArrayOutputStream();
            final int[] chunks = {0};
            // 系统 TTS 实际用的流式 sink：逐块收 PCM。buf 可能复用，必须 copy。
            PcmSink sink = (buf, len) -> {
                if (len > 0) { pcmBuf.write(buf, 0, len); chunks[0]++; }
            };
            // rate/pitch=100（正常），profile=null（用当前声音预设），
            // 与 BdTtsService.onSynthesizeText 默认参数一致。
            ec.synthesizeStream(text, null, 100, 100, sink);

            byte[] pcm = pcmBuf.toByteArray();
            log(ctx, "pcmBytes=" + pcm.length + " chunks=" + chunks[0]
                    + " lastBackend=" + ec.lastBackend()
                    + " status=" + ec.status()
                    + " synthMs=" + ec.lastSynthMs());
            if (pcm.length > 0) {
                try (OutputStream os = new FileOutputStream(PCM, false)) { os.write(pcm); }
            }
            log(ctx, "DONE");
        } catch (Throwable t) {
            log(ctx, "EXC " + t);
            t.printStackTrace();
        } finally {
            // 恢复所有临时改动，避免污染系统 TTS 的正式设置。
            if (backendOverride != null && !backendOverride.isEmpty())
                prefs.backend(original);
            if (crash) prefs.inprocessCrashed(originalCrash);
            if (voiceOverride != null && !voiceOverride.isEmpty())
                prefs.voice(originalVoice);
            log(ctx, "restored: backend=" + original + " crash=" + originalCrash
                    + " voice=" + originalVoice);
        }
    }

    private static void log(Context ctx, String msg) {
        Log.i(TAG, msg);
        try (FileOutputStream fos = new FileOutputStream(STATUS, true)) {
            fos.write((msg + "\n").getBytes("UTF-8"));
        } catch (Throwable ignored) {}
    }
}
