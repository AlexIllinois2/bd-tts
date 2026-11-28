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
        final String textType = intent.getStringExtra("texttype");
        final boolean raw = intent.getBooleanExtra("raw", false);
        final boolean stream = intent.getBooleanExtra("stream", false);
        final Context app = context.getApplicationContext();
        log(app, "START text=" + text + " texttype=" + textType + " raw=" + raw
                + " stream=" + stream);
        HandlerThread ht = new HandlerThread("MiniSynth");
        ht.start();
        new Handler(ht.getLooper()).post(() -> synth(app,
                text == null ? "今天天气不错。" : text, textType, raw, stream));
    }

    private static void synth(Context ctx, String rawText, String textType,
                              boolean raw, boolean stream) {
        try {
            // 清空状态文件
            new FileOutputStream(STATUS, false).close();

            // bd-tts 注音前端（全注音 [[字词|pin1]] → 引擎按数字调朗读）
            // raw=true 时直通（用于对照实验：手动喂 SSML / 注音原文）
            String annotated = raw ? rawText : TextFrontend.annotate(ctx, rawText);
            String text = annotated == null ? rawText : annotated;
            if (!raw && textType == null) {
                // 正式路径：注音原文 → SSML phoneme，走引擎 SsmlPhonemeNode 解析
                com.bd.tts.engine.PinyinInline.Result py =
                        com.bd.tts.engine.PinyinInline.convert(text);
                if (py.ssml) { text = py.text; textType = "ssml"; }
            }
            log(ctx, "annotated=" + text + " type=" + textType);

            // 资源根：midu_effective（含 licbag + ptl.dat），确保就位
            String voice = Prefs.get(ctx).voice();
            ResourceRoot.Prepare prep = ResourceRoot.prepare(ctx, voice);
            String voiceRoot = prep.root.getAbsolutePath();
            log(ctx, "voiceRoot=" + voiceRoot + " source=" + prep.sourceId);

            MttsRuntime rt = MttsRuntime.get(ctx);
            long t0 = android.os.SystemClock.elapsedRealtime();
            if (stream) {
                // 流式验证：逐块记录「第 n 块 / 距开始 ms / 字节数」，能直接看出
                // 首块延迟与生成节奏（听书播放路径用的就是这条）。
                final int[] n = {0};
                java.util.List<byte[]> all = new java.util.ArrayList<>();
                rt.stream(text, voiceRoot, voice, 30000, textType, (buf, len) -> {
                    n[0]++;
                    all.add(java.util.Arrays.copyOf(buf, len));
                    log(ctx, "chunk#" + n[0] + " t=" + (android.os.SystemClock.elapsedRealtime() - t0)
                            + "ms bytes=" + len);
                });
                int total = 0;
                for (byte[] b : all) total += b.length;
                log(ctx, "streamDone chunks=" + n[0] + " total=" + total);
                if (total > 0) {
                    byte[] out = new byte[total];
                    int off = 0;
                    for (byte[] b : all) { System.arraycopy(b, 0, out, off, b.length); off += b.length; }
                    try (OutputStream os = new FileOutputStream(PCM, false)) { os.write(out); }
                }
            } else {
                byte[] pcm = rt.synth(text, voiceRoot, voice, 30000, textType);
                log(ctx, "pcmBytes=" + (pcm == null ? -1 : pcm.length) + " ready=" + rt.isReady());
                if (pcm != null && pcm.length > 0) {
                    try (OutputStream os = new FileOutputStream(PCM, false)) { os.write(pcm); }
                }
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
