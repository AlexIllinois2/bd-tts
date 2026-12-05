package com.bd.tts.rules;

import android.content.Context;

import com.bd.tts.source.ResourceRoot;
import com.bd.tts.util.Io;
import com.bd.tts.util.Prefs;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 三份规则文件的落点、合并、原子生效与回滚。 */
public final class RuleManager {
    private RuleManager() {}

    public static final String ACTION_RULES_UPDATED = "com.bd.tts.RULES_UPDATED";

    public static File dir(Context c) { return new File(c.getFilesDir(), "rules"); }
    public static File vendorFile(Context c)   { return new File(dir(c), "vendor_unified_rule.txt"); }
    public static File upstreamFile(Context c) { return new File(dir(c), "upstream_unified_rule.txt"); }
    public static File userFile(Context c)     { return new File(dir(c), "user_rules.txt"); }
    public static File mergedFile(Context c)   { return new File(dir(c), "merged_unified_rule.txt"); }

    /** 外挂 py 规则的物化产物（TextFrontend.extraRulesPath 的首选路径）。 */
    public static File frontendExtraFile(Context c) {
        return new File(dir(c), "frontend_extra.py");
    }

    private static final String USER_HEADER =
            "# 用户自定义发音规则（优先级最高）\n" +
            "# 格式：字词<Tab>读音<Tab>条件...<Tab># 注释    例：行\thang2\tTEXT(雪中悍刀(行))\n" +
            "# 读音支持 hua4 / *5（只改声调） / none5（儿化占位）\n" +
            "# 删除低层规则：-<空格>规则行  或 用 移除: 区块；整词清空：@删除 字词\n\n";

    public static void ensureSeed(Context c) throws Exception {
        File d = Io.ensureDir(dir(c));
        File v = new File(d, "vendor_unified_rule.txt");
        if (!v.isFile() || v.length() == 0) {
            byte[] seed = Io.readAll(c.getAssets().open("rules/vendor_unified_rule.txt"));
            Io.atomicWrite(v, seed);
        }
        File u = new File(d, "user_rules.txt");
        if (!u.isFile()) Io.atomicWrite(u, USER_HEADER);
    }

    private static String textOrEmpty(File f) throws Exception {
        return f.isFile() ? Io.readUtf8(f) : "";
    }

    public static String userText(Context c) throws Exception {
        ensureSeed(c);
        return textOrEmpty(userFile(c));
    }
    public static void setUserText(Context c, String text) throws Exception {
        ensureSeed(c);
        Io.atomicWrite(userFile(c), text == null ? "" : text);
    }
    public static String vendorText(Context c) throws Exception {
        ensureSeed(c);
        return textOrEmpty(vendorFile(c));
    }
    public static String mergedText(Context c) throws Exception {
        return textOrEmpty(mergedFile(c));
    }

    /** 下载产物的唯一写入口：保留上一版用于回滚。 */
    public static void installUpstream(Context c, String rules) throws Exception {
        ensureSeed(c);
        File r = upstreamFile(c);
        if (r.isFile()) Io.atomicWrite(new File(dir(c), "upstream_unified_rule.prev"), Io.readUtf8(r));
        if (rules != null) Io.atomicWrite(r, rules);
    }

    public static boolean rollbackUpstream(Context c) throws Exception {
        File prev = new File(dir(c), "upstream_unified_rule.prev");
        if (!prev.isFile()) return false;
        Io.atomicWrite(upstreamFile(c), Io.readUtf8(prev));
        return true;
    }

    public static final String NO_RULES_SHA = "audiobook-no-rules";
    /** 听书专用：注释-only 的规则文件，引擎加载后等于没有任何发音规则。
        引擎恒为空规则（发音全交给前端），故 public 供设置页/诊断展示。 */
    public static final String NO_RULES_TEXT =
            "# 听书模式：不使用任何规则文件，发音完全由 .tts 中的 [[字词|拼音]] 决定\n";

    public static final class Report {
        public final Rules.Result result;
        public final String sha;
        public final boolean changed;
        public final String enginePath;
        public final boolean disabled;
        public final int sourceCount;
        Report(Rules.Result r, String sha, boolean changed, String enginePath,
               boolean disabled, int sourceCount) {
            result = r; this.sha = sha; this.changed = changed; this.enginePath = enginePath;
            this.disabled = disabled; this.sourceCount = sourceCount;
        }
        public String summary() {
            if (disabled) return "规则已整体禁用（短路）· 引擎恒为空规则";
            return Rules.summary(result) + " → 注音前端增量 · 引擎空规则"
                    + " · 规则文件 " + sourceCount + " 份";
        }
    }

    /** 合并「用户自定义规则层」→ merged 文件给前端，引擎恒为空规则。读音唯一出处 = 内嵌注音引擎。 */
    public static synchronized Report apply(Context c) throws Exception {
        return apply(c, false);
    }

    /**
     * 规则合并与生效（2026-11-22 起语义变更；2026-12-05 收敛为单一出处）：
     *  - {@link #mergedFile}：用户自定义规则的合并结果，**只作为注音前端的增量规则输入**
     *    （TextFrontend.setRules 下发给 Rust 引擎增量规则层，用户自定义 = 最高优先级）；
     *    用户自定义 = 最高优先级）；远程(midu_unified_rule)与 vendor 层已舍弃——
     *    读音唯一出处是内嵌注音引擎(txt-to-tts)；
     *  - 引擎真正读的规则路径（进程内资源根）：恒写「无规则」内容——发音已由前端
     *    全注音接管，规则在 SSML 文本上瞎匹配没有意义。
     * 因此 rep.sha 恒为 NO_RULES_SHA：规则内容变化不再触发引擎重建，
     * 前端在每次合成前的 applyRules 里经指纹比对感知新规则。
     */
    public static synchronized Report apply(Context c, boolean noRules) throws Exception {
        ensureSeed(c);
        Prefs prefs = Prefs.get(c);
        boolean disabled = !prefs.rulesEnabled();
        Rules.Result r;
        byte[] frontendBytes;
        int sourceCount = 0;
        int pyCount = 0;

        if (noRules) {
            r = Rules.mergeOrdered(Collections.<String>emptyList());
            frontendBytes = NO_RULES_TEXT.getBytes(StandardCharsets.UTF_8);
        } else if (disabled) {
            // 一键短路：不碰任何规则文件自己的 enabled，前端也不套增量规则。
            r = Rules.mergeOrdered(Collections.<String>emptyList());
            frontendBytes = "# 发音规则已整体禁用（短路），各规则文件开关保持不变\n"
                    .getBytes(StandardCharsets.UTF_8);
        } else {
            List<RuleFiles.Source> sources = RuleFiles.list(c);
            List<String> layers = new ArrayList<>();   // 越靠前优先级越高
            StringBuilder py = new StringBuilder();    // 外挂 py 来源（反序拼接：后定义者胜）
            for (RuleFiles.Source s : sources) {
                if (!s.getEnabled()) continue;
                if (isPySource(s)) {
                    pyCount++;
                    py.insert(0, "# ---- 外挂 py 规则：" + s.getName() + " ----\n"
                            + RuleFiles.text(c, s).trim() + "\n\n");
                    continue;                           // py 是代码，不进文本合并
                }
                layers.add(RuleFiles.text(c, s));
            }
            sourceCount = layers.size();
            materializeExtra(c, pyCount == 0 ? null : py.toString());
            // 2026-12-05 起：远程(midu_unified_rule)与 vendor 规则层舍弃——读音的唯一出处是
            // 内嵌注音引擎(txt-to-tts)，其 PHRASES/语境规则已吸收两套规则的有效部分；
            // 残余条目与本项目口径冲突（个 ge4/着 zhao1/了 liao3/病假 jia3 等，实测净 -8~-14）。
            // 仅保留用户自定义规则层（RulesPage/外挂 py，最高优先级）。
            r = Rules.mergeOrdered(layers);
            frontendBytes = r.text().getBytes(StandardCharsets.UTF_8);
        }

        // 每句合成前都会走到这里。内容没变时必须原样保留文件：
        //  - atomicWrite 每次 fsync，稳态下纯属浪费；
        //  - merged 的 mtime 一变，注音前端的 (mtime_ns,size) 指纹缓存就失效，
        //    每句重解析上千条规则（真正的句间停顿大头）。
        Io.writeIfChanged(mergedFile(c), frontendBytes);
        Io.writeIfChanged(new File(dir(c), "merge_report.txt"),
                (noRules ? "听书模式：前端不套规则（发音只来自 .tts 注音）"
                        : disabled ? "规则已整体禁用（短路）"
                        : Rules.summary(r) + " · 规则作为注音前端的增量输入")
                        + "\n文件数=" + sourceCount + "\n外挂py=" + pyCount + "\n\n"
                        + String.join("\n", r.conflicts) + "\n");

        // 引擎恒为空规则（发音由前端全注音接管）。
        File engine = new File(ResourceRoot.dir(c), ResourceRoot.RULE_REL);
        Io.ensureDir(engine.getParentFile());
        Io.writeIfChanged(engine, NO_RULES_TEXT);

        File shaFile = new File(dir(c), "applied.sha");
        String old = shaFile.isFile() ? Io.readUtf8(shaFile).trim() : "";
        boolean changed = !old.equals(NO_RULES_SHA);
        Io.writeIfChanged(shaFile, NO_RULES_SHA);
        return new Report(r, NO_RULES_SHA, changed, engine.getAbsolutePath(), disabled, sourceCount);
    }

    /** 名字以 .py 结尾（不分大小写）的规则来源 = 外挂规则：不进文本合并，
     *  物化后由 TextFrontend 抽取 LINES 文本传给 Rust 增量规则层，最高权重
     *  （override 钩子自全 Rust 化起不再支持，检测到即跳过）。 */
    private static boolean isPySource(RuleFiles.Source s) {
        String n = s.getName();
        return n != null && n.toLowerCase(java.util.Locale.ROOT).endsWith(".py");
    }

    /** 启用的 py 来源物化为 frontend_extra.py；一个都没有就删掉（内部文件只可能是
     *  本方法的产物）。Content null/空白 = 删除。 */
    private static void materializeExtra(Context c, String content) throws Exception {
        File f = frontendExtraFile(c);
        if (content == null || content.trim().isEmpty()) {
            if (f.isFile()) f.delete();
            return;
        }
        Io.ensureDir(f.getParentFile());
        // 外挂 py 同理：内容不变就不动 mtime，否则前端每句都重新 exec 这份 py。
        Io.writeIfChanged(f, content);
    }

    /** 更新任务/用户保存后调用：规则变了就换代数，EngineController 据此重建引擎。 */
    public static int generationAfterChange(Context c, boolean changed) {
        Prefs p = Prefs.get(c);
        return changed ? p.bumpGeneration() : p.generation();
    }
}
