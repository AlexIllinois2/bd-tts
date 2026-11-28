package com.bd.tts.source;

import android.content.Context;
import android.net.Uri;
import android.util.Log;

import androidx.documentfile.provider.DocumentFile;

import com.bd.tts.util.Prefs;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 语音包供给器：只认用户自己选择的本地来源（SAF 目录 / 普通目录 / zip）。
 *
 * so 与 dex 已随 APK 内置（MttsRuntime 用 ART 真 JNIEnv 加载 patch 版 so），
 * 不再读取 MultiTTS 应用/apk，也不需要任何提权服务。
 */
public final class Provisioner {
    private Provisioner() {}

    private static final String TAG = "BdProvision";

    /** 一次供给的结果：来源 + 过程说明。失败抛异常。 */
    public static final class Provision {
        public VoiceSource source;
        public final List<String> notes = new ArrayList<>();
        Provision(VoiceSource s) { source = s; }
    }

    private static volatile long sLastEnsureMs = 0L;
    private static volatile String sLastKey = "";
    private static volatile Provision sLast = null;

    /** 供给缓存键：音色 + 用户选择的语音包路径，任一变化立即重新供给。 */
    private static String cacheKey(Context c, String voice) {
        Prefs p = Prefs.get(c);
        return voice + "|" + (p.customPath() == null ? "" : p.customPath());
    }

    /** 合成路径高频调用：60 秒内同键直接复用；锁定期间只做一次解析。 */
    public static Provision ensure(Context c, String voice) throws Exception {
        Provision cached = sLast;
        long now = System.currentTimeMillis();
        if (cached != null && cached.source != null && cacheKey(c, voice).equals(sLastKey)
                && now - sLastEnsureMs < 60_000L) return cached;
        synchronized (Provisioner.class) {
            cached = sLast;
            if (cached != null && cached.source != null && cacheKey(c, voice).equals(sLastKey)
                    && System.currentTimeMillis() - sLastEnsureMs < 60_000L) return cached;
            Provision p = new Provision(null);
            p.source = resolveVoiceLocal(c, Prefs.get(c), voice, p.notes);
            for (String n : p.notes) Log.i(TAG, n);
            sLast = p;
            sLastKey = cacheKey(c, voice);
            sLastEnsureMs = System.currentTimeMillis();
            return p;
        }
    }

    /** 进程内 JNI 的 so 搜索路径：厂商 so 已随 APK 打包，这里保留给旧调用点。 */
    public static String libDir(Context c) {
        return nativeDir(c).getAbsolutePath() + ":"
                + c.getApplicationInfo().nativeLibraryDir;
    }

    public static File nativeDir(Context c) {
        return new File(c.getFilesDir(), "midu_native");
    }

    /** 诊断 / 首页状态用：当前语音包来源类型。 */
    public static String describeSource(Context c) {
        String path = Prefs.get(c).customPath();
        if (path == null || path.isEmpty()) return "未选择语音包";
        if (path.startsWith("content://")) return "SAF 语音包（zip / 文件夹）";
        File f = new File(path);
        if (f.isDirectory()) return "本地语音包文件夹";
        if (f.isFile()) return "本地语音包 zip";
        return "语音包路径无效";
    }

    /** 本地语音包：SAF 树 / 普通目录 / 单个 zip / 普通目录里的 zip。 */
    private static VoiceSource resolveVoiceLocal(Context c, Prefs p, String voice,
                                                 List<String> notes) throws Exception {
        String custom = p.customPath() == null ? "" : p.customPath().trim();
        if (custom.isEmpty())
            throw new IllegalStateException("未选择语音包：请在首页选择语音包 zip 或解压好的文件夹");

        if (custom.startsWith("content://")) {
            Uri u = Uri.parse(custom);
            DocumentFile tree = null;
            try { tree = DocumentFile.fromTreeUri(c, u); } catch (Exception ignored) {}
            if (tree != null && tree.canRead() && tree.isDirectory()) {
                notes.add("语音包 = SAF 目录树");
                return new VoiceSources.Directory(c, custom);
            }
            LocalZipSource z = new LocalZipSource(c, custom, voice);
            z.ensureCore();
            notes.add("语音包 = 本地 zip（核心资源已解到 files/midu_pkg）");
            return z;
        }

        File f = new File(custom);
        if (f.isDirectory()) {
            if (new File(f, "speech_license.licbag").isFile()) {
                notes.add("语音包 = 本地资源根目录 " + f.getName());
                return new VoiceSources.Directory(c, custom);
            }
            File[] zips = f.listFiles((d, n) -> {
                String l = n.toLowerCase(Locale.ROOT);
                return l.endsWith(".zip") || l.endsWith(".apk");
            });
            if (zips != null && zips.length > 0) {
                LocalZipSource z = new LocalZipSource(c, zips[0].getAbsolutePath(), voice);
                z.ensureCore();
                notes.add("语音包 = " + zips[0].getName() + "（核心资源已解到 files/midu_pkg）");
                return z;
            }
            throw new IllegalStateException("目录里没找到语音包：需要 speech_license.licbag"
                    + "（解压好的资源根）或 zip 语音包：" + custom);
        }
        if (f.isFile()) {
            LocalZipSource z = new LocalZipSource(c, custom, voice);
            z.ensureCore();
            notes.add("语音包 = " + f.getName() + "（核心资源已解到 files/midu_pkg）");
            return z;
        }
        throw new IllegalStateException("语音包路径无效：" + custom);
    }
}
