package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.Locale;

/**
 * TraceRecorder（方案第十章埋点 + 附录审计）：
 * 记录一次任务每步的动作耗时、等待耗时、验证耗时与级别、失败原因。
 * 只保留最近 N 个任务的轨迹（内存内），供 agent_get_trace 查询与性能对比。
 */
public final class TraceRecorder {

    private static final int KEEP = 5;
    private static final Deque<JSONObject> TRACES = new ArrayDeque<>();

    public static final class Step {
        final String actionId;
        final String type;
        long actionMs;    // 动作执行（含 shell 往返）
        long waitMs;      // wait_until / 轮询等待
        long verifyMs;    // postcondition 验证
        int verifyLevel = 1;
        String status;
        String error;
        int attempts = 1;
        // APERT Runtime P2：步级记录字段（trace_id / action_digest / 起止时间 / state_version / error_code）
        String traceId;
        String actionDigest;
        String errorCode;
        long startedAtMs = System.currentTimeMillis();
        long endedAtMs;
        long stateVersionBefore = -1;
        long stateVersionAfter = -1;
        // APERT Runtime P4：策略选择（native / semantic / vision / recovery）与原因
        String strategy;
        String strategyReason;
        // APERT Runtime P2：实际适配器名称 + 真实失败类型 + 恢复结果
        String adapter;
        String failureKind;
        String recoveryResult;
        int recoveryCount;

        Step(String actionId, String type) {
            this.actionId = actionId;
            this.type = type;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("action_id", actionId);
                o.put("type", type);
                o.put("action_ms", actionMs);
                o.put("wait_ms", waitMs);
                o.put("verify_ms", verifyMs);
                o.put("verify_level", verifyLevel);
                o.put("status", status);
                o.put("attempts", attempts);
                if (error != null && !error.isEmpty()) {
                    // 错误信息可能回显输入内容/目标文本：统一脱敏后才保留
                    o.put("error", PrivacySanitizer.redactFreeText(error));
                }
                if (traceId != null && !traceId.isEmpty()) {
                    o.put("trace_id", traceId);
                }
                if (actionDigest != null && !actionDigest.isEmpty()) {
                    o.put("action_digest", RiskPolicy.shortDigest(actionDigest));
                }
                if (errorCode != null && !errorCode.isEmpty()) {
                    o.put("error_code", errorCode);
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
                o.put("started_at_ms", startedAtMs);
                if (endedAtMs > 0) {
                    o.put("ended_at_ms", endedAtMs);
                }
                if (stateVersionBefore >= 0) {
                    o.put("state_version_before", stateVersionBefore);
                }
                if (stateVersionAfter >= 0) {
                    o.put("state_version_after", stateVersionAfter);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    public static final class TaskTrace {
        public final String taskId;
        public final String goal;
        public final long startedAt = System.currentTimeMillis();
        public final java.util.List<Step> steps = new java.util.ArrayList<>();
        public String finalStatus = "RUNNING";
        public int modelActionsPlanned;   // 计划中的动作数（模型输出）
        public long totalMs;
        public String summary = "";
        /** APERT Runtime P2：任务级 trace_id（关联模型调用/感知/派发/等待/验证/恢复/审计） */
        public String traceId = "";

        TaskTrace(String taskId, String goal) {
            this.taskId = taskId;
            // 任务目标（自然语言）不落原文：只保留长度 + 不可逆摘要
            this.goal = PrivacySanitizer.goalSummary(goal);
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("task_id", taskId);
                if (traceId != null && !traceId.isEmpty()) {
                    o.put("trace_id", traceId);
                }
                o.put("goal", goal);
                o.put("started_at", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                        .format(new Date(startedAt)));
                o.put("final_status", finalStatus);
                o.put("actions_planned", modelActionsPlanned);
                o.put("total_ms", totalMs);
                JSONArray arr = new JSONArray();
                for (Step s : steps) arr.put(s.toJson());
                o.put("steps", arr);
                if (!summary.isEmpty()) {
                    o.put("summary", PrivacySanitizer.redactFreeText(summary));
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    public static TaskTrace begin(String taskId, String goal) {
        return new TaskTrace(taskId == null || taskId.isEmpty()
                ? "task_" + System.currentTimeMillis() : taskId, goal == null ? "" : goal);
    }

    public static void finish(TaskTrace trace) {
        if (trace == null) {
            return;
        }
        trace.totalMs = System.currentTimeMillis() - trace.startedAt;
        synchronized (TRACES) {
            TRACES.addLast(trace.toJson());
            while (TRACES.size() > KEEP) {
                TRACES.removeFirst();
            }
        }
    }

    /** 取最近一次任务轨迹；找不到返回 null */
    public static JSONObject lastTrace() {
        synchronized (TRACES) {
            return TRACES.isEmpty() ? null : TRACES.getLast();
        }
    }

    /** 最近 N 条轨迹摘要 */
    public static JSONArray recentTraces(int limit) {
        JSONArray arr = new JSONArray();
        synchronized (TRACES) {
            java.util.Iterator<JSONObject> it = TRACES.descendingIterator();
            int i = 0;
            while (it.hasNext() && i < limit) {
                arr.put(it.next());
                i++;
            }
        }
        return arr;
    }
}
