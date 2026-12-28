package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * 任务级指标上下文（APERT Runtime P3）：每个 taskInstanceId / traceId 拥有独立实例。
 *
 * <p>感知、截图、OCR、UI Tree、动作、等待、验证、重规划、恢复与不确定副作用在**发生时**
 * 由 {@link RuntimeMetrics} 直接记入当前线程绑定的上下文，不再用全局计数器前后差值反推任务级统计，
 * 并发任务之间互不串扰。
 *
 * <p>线程模型：
 * - 任务线程通过 {@code RuntimeMetrics.beginTask(traceId, taskInstanceId, taskId, taskType)} 自动绑定；
 * - 跨线程/异步执行必须**显式**传递上下文：{@link #runWith(MetricsContext, Runnable)}、
 *   {@link #callWith(MetricsContext, Callable)}、{@link #wrap(MetricsContext, Runnable)}；
 * - 未显式传递的线程只影响全局总览指标，不会写入任何任务级统计；
 * - 任务结束后上下文关闭，迟到写入被忽略，避免已定稿的任务摘要被污染。
 *
 * <p>纯 Java，可 JVM 单测。
 */
public final class MetricsContext {

    private static final ThreadLocal<MetricsContext> CURRENT = new ThreadLocal<>();

    public final String traceId;
    public final String taskInstanceId;
    public final String taskId;
    public final String taskType;
    public final String deviceModel;
    public final String androidVersion;
    public final int sdkInt;
    /** 任务开始的单调时钟毫秒值（仅用于耗时差，不用于绝对时间） */
    public final long startMonotonicMs;
    /** 任务开始的墙上时钟毫秒值（仅用于展示/跨系统关联） */
    public final long startWallClockMs;

    volatile boolean closed;
    String finalStatus = "";
    long totalLatencyMs;
    long endMonotonicMs;

    boolean planningRecorded;
    long planningMs;
    int modelCalls;
    int replanCount;
    int recoveryCount;
    int uncertainCount;

    long snapshotCount;
    long snapshotMs;
    long uiTreeCount;
    long uiTreeMs;
    long screenshotCount;
    long ocrCount;
    long ocrMs;
    long cacheHits;
    long cacheMisses;

    int dispatchCount;
    long dispatchMs;
    int eventWaitCount;
    long eventWaitMs;
    int verifyCount;
    long verifyMs;
    int stepCount;
    final Map<String, Integer> stepStatus = new HashMap<>();
    final Map<String, Integer> strategyCounts = new HashMap<>();
    final List<JSONObject> steps = new ArrayList<>();

    MetricsContext(String traceId, String taskInstanceId, String taskId, String taskType,
                   String deviceModel, String androidVersion, int sdkInt,
                   long startMonotonicMs, long startWallClockMs) {
        this.traceId = traceId == null ? "" : traceId;
        this.taskInstanceId = taskInstanceId == null ? "" : taskInstanceId;
        this.taskId = taskId == null ? "" : taskId;
        this.taskType = taskType == null ? "" : taskType;
        this.deviceModel = deviceModel == null ? "" : deviceModel;
        this.androidVersion = androidVersion == null ? "" : androidVersion;
        this.sdkInt = sdkInt;
        this.startMonotonicMs = startMonotonicMs;
        this.startWallClockMs = startWallClockMs;
    }

    // ------------------------------------------------------------ 线程绑定与显式传递

    /** 当前线程绑定的任务上下文；未绑定（非任务线程/未显式传递）返回 null */
    public static MetricsContext current() {
        return CURRENT.get();
    }

    static void bind(MetricsContext ctx) {
        if (ctx == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(ctx);
        }
    }

    static void unbind(MetricsContext ctx) {
        if (ctx != null && CURRENT.get() == ctx) {
            CURRENT.remove();
        }
    }

    static void clearCurrent() {
        CURRENT.remove();
    }

    /** 显式携带上下文在工作线程执行（执行期间绑定 ctx，结束后恢复线程原绑定） */
    public static <T> T callWith(MetricsContext ctx, Callable<T> task) throws Exception {
        MetricsContext prev = CURRENT.get();
        if (ctx != null) {
            CURRENT.set(ctx);
        } else {
            CURRENT.remove();
        }
        try {
            return task.call();
        } finally {
            if (prev != null) {
                CURRENT.set(prev);
            } else {
                CURRENT.remove();
            }
        }
    }

    /** 显式携带上下文执行（错误以 RuntimeException 原样抛出） */
    public static void runWith(MetricsContext ctx, Runnable task) {
        if (task == null) {
            return;
        }
        MetricsContext prev = CURRENT.get();
        if (ctx != null) {
            CURRENT.set(ctx);
        } else {
            CURRENT.remove();
        }
        try {
            task.run();
        } finally {
            if (prev != null) {
                CURRENT.set(prev);
            } else {
                CURRENT.remove();
            }
        }
    }

    /** 包装为可提交给线程池/异步任务的 Runnable（执行时显式绑定 ctx） */
    public static Runnable wrap(MetricsContext ctx, final Runnable task) {
        return () -> runWith(ctx, task);
    }

    /** 包装为可提交给线程池/异步任务的 Callable（执行时显式绑定 ctx） */
    public static <T> Callable<T> wrap(MetricsContext ctx, final Callable<T> task) {
        return () -> callWith(ctx, task);
    }

    public boolean isClosed() {
        return closed;
    }

    // ------------------------------------------------------------ 发生时直接记账

    public synchronized void recordPlanning(long ms, int calls) {
        if (closed) return;
        if (ms >= 0) {
            planningMs += ms;
            planningRecorded = true;
        }
        if (calls > 0) {
            modelCalls += calls;
        }
    }

    public synchronized void recordSnapshot(long ms) {
        if (closed) return;
        snapshotCount++;
        snapshotMs += Math.max(0L, ms);
    }

    public synchronized void recordUiTree(long ms) {
        if (closed) return;
        uiTreeCount++;
        uiTreeMs += Math.max(0L, ms);
    }

    public synchronized void recordScreenshot() {
        if (closed) return;
        screenshotCount++;
    }

    public synchronized void recordOcr(long ms) {
        if (closed) return;
        ocrCount++;
        ocrMs += Math.max(0L, ms);
    }

    public synchronized void recordCache(boolean hit) {
        if (closed) return;
        if (hit) {
            cacheHits++;
        } else {
            cacheMisses++;
        }
    }

    public synchronized void recordDispatch(long ms) {
        if (closed) return;
        dispatchCount++;
        dispatchMs += Math.max(0L, ms);
    }

    public synchronized void recordEventWait(long ms) {
        if (closed) return;
        eventWaitCount++;
        eventWaitMs += Math.max(0L, ms);
    }

    public synchronized void recordVerify(long ms) {
        if (closed) return;
        verifyCount++;
        verifyMs += Math.max(0L, ms);
    }

    public synchronized void recordReplan() {
        if (closed) return;
        replanCount++;
    }

    public synchronized void recordRecovery(int count) {
        if (closed) return;
        if (count > 0) {
            recoveryCount += count;
        }
    }

    public synchronized void recordUncertain() {
        if (closed) return;
        uncertainCount++;
    }

    public synchronized void recordStep(StepResult sr) {
        if (closed || sr == null) return;
        stepCount++;
        String st = sr.status == null ? "" : sr.status;
        stepStatus.merge(st, 1, Integer::sum);
        String strat = sr.strategy == null || sr.strategy.isEmpty() ? "none" : sr.strategy;
        strategyCounts.merge(strat, 1, Integer::sum);
        if (steps.size() < RuntimeMetrics.MAX_STEPS_PER_TASK) {
            JSONObject s = new JSONObject();
            try {
                s.put("trace_id", traceId);
                s.put("step_id", sr.stepId);
                s.put("step_index", sr.stepIndex);
                s.put("action_type", sr.actionType);
                s.put("status", st);
                if (sr.strategy != null && !sr.strategy.isEmpty()) s.put("strategy", sr.strategy);
                s.put("dispatch_latency_ms", sr.dispatchLatencyMs);
                s.put("verification_latency_ms", sr.verificationLatencyMs);
                if (sr.durationMs > 0 || sr.endedAtMonotonicMs > 0) {
                    s.put("duration_ms", Math.max(0L, sr.durationMs));
                }
                if (sr.errorCode != null && !sr.errorCode.isEmpty()) s.put("error_code", sr.errorCode);
            } catch (Exception ignored) {
            }
            steps.add(s);
        }
    }

    /** 结束任务：冻结上下文，计算单调时钟总耗时（只调用一次） */
    synchronized void close(String status, long endMs) {
        if (closed) return;
        finalStatus = status == null ? "" : status;
        endMonotonicMs = endMs;
        totalLatencyMs = Math.max(0L, endMs - startMonotonicMs);
        closed = true;
    }
}
