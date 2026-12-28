package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * 批量执行上下文（APERT Runtime P2）：
 * 在 AgentRuntime.executePlan() 内、统一校验/风险/授权/防重放之后创建，
 * 由 ActionBatchExecutor 驱动每一步，并记录步级结果与副作用状态。
 *
 * 纯 Java（时间源与取消令牌可注入），可 JVM 单测。
 */
public final class BatchExecutionContext {

    public final String taskInstanceId;
    public final String planFingerprint;
    public final String traceId;
    public final long basedOnStateVersion;

    public int currentStepIndex = -1;
    /** 总 deadline（统一单调时钟毫秒，默认 RuntimeMetrics.nowMs()，0 表示不限制） */
    public long deadlineUptimeMs;
    /** 取消令牌：true 表示任务被取消或总超时 */
    public EventWaiter.CancellationToken cancellationToken = EventWaiter.CancellationToken.NONE;
    /** 最近一次已知状态（可选诊断用，不落敏感原文） */
    public JSONObject lastKnownState;
    /** 最近一次观测到的状态版本（单调递增，供步级 before/after 记录） */
    public long stateVersion;
    public final List<StepResult> stepResults = new ArrayList<>();
    /** 是否已派发过有副作用的动作 */
    public boolean dispatchedSideEffect;
    /** 是否进入需要在重新感知/规划后恢复的状态（失败、未知、页面偏离等） */
    public boolean recoveryRequired;
    /** 总步数（只读） */
    public int totalSteps;

    /** APERT Runtime P3：默认使用项目统一单调时钟（RuntimeMetrics.nowMs），可注入替身 */
    private LongSupplier uptimeMs = RuntimeMetrics::nowMs;
    private final AtomicBoolean executed = new AtomicBoolean(false);

    public BatchExecutionContext(String taskInstanceId, String planFingerprint, String traceId,
                                 long basedOnStateVersion) {
        this.taskInstanceId = taskInstanceId == null ? "" : taskInstanceId;
        this.planFingerprint = planFingerprint == null ? "" : planFingerprint;
        this.traceId = traceId == null ? "" : traceId;
        this.basedOnStateVersion = basedOnStateVersion;
        this.stateVersion = basedOnStateVersion;
    }

    public BatchExecutionContext withDeadline(long deadlineUptimeMs, LongSupplier uptimeMs) {
        this.deadlineUptimeMs = Math.max(0L, deadlineUptimeMs);
        if (uptimeMs != null) {
            this.uptimeMs = uptimeMs;
        }
        return this;
    }

    public BatchExecutionContext withCancellation(EventWaiter.CancellationToken token) {
        this.cancellationToken = token == null ? EventWaiter.CancellationToken.NONE : token;
        return this;
    }

    public long nowUptimeMs() {
        try {
            return uptimeMs.getAsLong();
        } catch (Throwable t) {
            return RuntimeMetrics.nowMs();
        }
    }

    public boolean isCancelled() {
        try {
            return cancellationToken != null && cancellationToken.isCancelled();
        } catch (Throwable t) {
            return false;
        }
    }

    public boolean isDeadlineExceeded() {
        return deadlineUptimeMs > 0 && nowUptimeMs() >= deadlineUptimeMs;
    }

    public long remainingMs() {
        if (deadlineUptimeMs <= 0) {
            return Long.MAX_VALUE;
        }
        return Math.max(0L, deadlineUptimeMs - nowUptimeMs());
    }

    /** 防止同一上下文被并发/重复执行 */
    boolean markExecuted() {
        return executed.compareAndSet(false, true);
    }
}
