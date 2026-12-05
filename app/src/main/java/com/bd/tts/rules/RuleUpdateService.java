package com.bd.tts.rules;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.bd.tts.util.Prefs;

/**
 * 2026-12-05 起：远程规则源（midu_unified_rule）停用——读音的唯一出处是内嵌注音引擎
 * （txt-to-tts submodule），其 PHRASES/语境规则已吸收远程与 vendor 规则的有效部分，
 * 残余条目与本项目口径冲突。用户自定义规则（RulesPage / 外挂 py）不受影响，仍最高优先级。
 *
 * 保留 JobService 壳与 schedule()（改为仅清理已注册任务）以兼容既有调用方
 * （BdTtsService.onCreate、RulesPage 手动检查），不再发起任何网络请求。
 */
public class RuleUpdateService extends JobService {

    private static final String TAG = "BdRuleUpdate";
    public static final int JOB_ID = 4201;
    /** 停用远程规则后对 UI 的统一提示。 */
    public static final String DISABLED_NOTICE =
            "读音规则已内置于注音引擎（txt-to-tts），远程规则源已停用；用户自定义规则仍最高优先级";

    public interface Callback { void done(String message); }

    public static void schedule(Context c) {
        // 历史上是定时拉取任务；停用后只负责清掉可能残留的已注册任务。
        try {
            android.app.job.JobScheduler js =
                    (android.app.job.JobScheduler) c.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (js != null) js.cancel(JOB_ID);
            Prefs.get(c).autoUpdate(false);
        } catch (Throwable t) {
            Log.w(TAG, "清理旧定时任务失败，已忽略", t);
        }
    }

    @Override public boolean onStartJob(JobParameters params) {
        jobFinished(params, false);   // 无网络工作，立即结束
        return false;
    }

    @Override public boolean onStopJob(JobParameters params) { return false; }

    public static void checkNowAsync(Context c, Callback cb) {
        schedule(c.getApplicationContext());   // 顺手清理残留任务
        new Handler(Looper.getMainLooper()).post(() -> cb.done(DISABLED_NOTICE));
    }
}
