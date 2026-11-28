import jadx.api.JadxArgs;
import jadx.api.JadxDecompiler;

import java.io.File;
import java.util.List;

/** 用 JADX API 把 APK 的 dex 批量反编译成 Java 源码（不导出资源）。 */
public final class ExportJava {
    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("usage: ExportJava <input.apk> <output-java-dir>");
            System.exit(2);
        }
        JadxArgs ja = new JadxArgs();
        ja.setInputFiles(List.of(new File(args[0])));
        ja.setOutDir(new File(args[1]));
        ja.setThreadsCount(4);
        ja.setSkipResources(true);
        JadxDecompiler decompiler = new JadxDecompiler(ja);
        try {
            decompiler.load();
            decompiler.save();
            System.out.println("exported classes=" + decompiler.getClasses().size());
        } finally {
            decompiler.close();
        }
    }
}
