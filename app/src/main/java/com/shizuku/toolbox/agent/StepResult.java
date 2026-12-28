package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * 单步执行记录（APERT Runtime P2）：
 * 由 ActionBatchExecutor 在每一步生命周期结束后写入 BatchExecutionContext.stepResults，
 * 并同步到 Trace/Audit（step_id / action_digest / 起止时间 / 结果 / 失败原因 / state_version / trace_id）。
 *
 * 纯 Java，可 JVM 单测。
 */
public final class StepResult {

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String SUCCEEDED = "SUCCEEDED";
    public static final String FAILED = "FAILED";
    public static final String UNCERTAIN = "UNCERTAIN";
    public static final String SKIPPED = "SKIPPED";

    public final String stepId;
    public final String actionType;

    public int stepIndex = -1;
    public String traceId = "";
    public String actionDigest = "";
    /** PENDING / RUNNING / SUCCEEDED / FAILED / UNCERTAIN / SKIPPED */
    public String status = PENDING;

    /** 兼容保留：墙上时钟起止（仅展示/关联，不参与耗时计算） */
    public long startedAtMs;
    public long endedAtMs;
    /** APERT Runtime P3：单调时钟起止（耗时计算的唯一来源，单位毫秒） */
    public long startedAtMonotonicMs;
    public long endedAtMonotonicMs;
    /** 墙上时钟时间戳（仅用于日志展示/跨系统关联） */
    public long wallClockTimestamp;
    /** 本步耗时（毫秒，= endedAtMonotonicMs - startedAtMonotonicMs，不小于 0） */
    public long durationMs;

    public long dispatchLatencyMs;
    public long waitLatencyMs;
    public long verificationLatencyMs;

    public long beforeStateVersion;
    public long afterStateVersion;

    /** 失败/不确定时的错误码（如 TIMEOUT / POSTCONDITION_FAILED / CANCELLED / TOTAL_TIMEOUT） */
    public String errorCode = "";
    public String errorMessage = "";

    /** APERT Runtime P4：本步执行的策略（native / semantic / vision / recovery）与选择原因 */
    public String strategy = "";
    public String strategyReason = "";
    /** APERT Runtime P2：实际执行的适配器名称（NativeActionAdapter / SemanticActionAdapter / VisionActionAdapter / RecoveryCoordinator） */
    public String adapter = "";
    /** APERT Runtime P2：由真实失败路径填充的失败类型（TARGET_NOT_FOUND / POSTCONDITION_FAILED / UNCERTAIN 等） */
    public String failureKind = "";
    /** APERT Runtime P2：恢复结果（RECOVERED / REPLAN_REQUIRED / BLOCKED_UNCERTAIN_SIDE_EFFECT / DENIED_LIMIT / DENIED_DEADLINE 等） */
    public String recoveryResult = "";
    public int recoveryCount;

    public StepResult(String stepId, String actionType) {
        this.stepId = stepId == null ? "" : stepId;
        this.actionType = actionType == null ? "" : actionType;
    }

    public boolean isTerminal() {
        return SUCCEEDED.equals(status) || FAILED.equals(status) || UNCERTAIN.equals(status)
                || SKIPPED.equals(status);
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("step_id", stepId);
            o.put("step_index", stepIndex);
            o.put("action_type", actionType);
            o.put("status", status);
            if (actionDigest != null && !actionDigest.isEmpty()) {
                o.put("action_digest", RiskPolicy.shortDigest(actionDigest));
            }
            if (traceId != null && !traceId.isEmpty()) {
                o.put("trace_id", traceId);
            }
            o.put("started_at_ms", startedAtMs);
            o.put("ended_at_ms", endedAtMs);
            o.put("started_at_monotonic_ms", startedAtMonotonicMs);
            o.put("ended_at_monotonic_ms", endedAtMonotonicMs);
            if (wallClockTimestamp > 0) {
                o.put("wall_clock_timestamp", wallClockTimestamp);
            }
            o.put("duration_ms", Math.max(0L, durationMs));
            o.put("dispatch_latency_ms", dispatchLatencyMs);
            o.put("wait_latency_ms", waitLatencyMs);
            o.put("verification_latency_ms", verificationLatencyMs);
            o.put("before_state_version", beforeStateVersion);
            o.put("after_state_version", afterStateVersion);
            if (errorCode != null && !errorCode.isEmpty()) {
                o.put("error_code", errorCode);
            }
            if (errorMessage != null && !errorMessage.isEmpty()) {
                o.put("error_message", PrivacySanitizer.redactFreeText(errorMessage));
            }
            if (strategy != null && !strategy.isEmpty()) {
                o.put("strategy", strategy);
            }
            if (strategyReason != null && !strategyReason.isEmpty()) {
                o.put("strategy_reason", strategyReason);
            }
            if (adapter != null && !adapter.isEmpty()) {
                o.put("adapter", adapter);
            }
            if (failureKind != null && !failureKind.isEmpty()) {
                o.put("failure_kind", failureKind);
            }
            if (recoveryResult != null && !recoveryResult.isEmpty()) {
                o.put("recovery_result", recoveryResult);
                if (recoveryCount > 0) {
                    o.put("recovery_count", recoveryCount);
                }
            }
        } catch (Exception ignored) {
        }
        return o;
    }
}
