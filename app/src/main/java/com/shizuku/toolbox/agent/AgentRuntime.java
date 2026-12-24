package com.shizuku.toolbox.agent;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Agent Runtime 编排器（TaskManager + FailurePolicy 边界，方案第六章/第十三章）：
 * executePlan = 前置检查 → 动作循环（执行 → 后置验证 → 失败策略）→ completion 验证。
 *
 * 失败策略（第一阶段，方案第十五章）：
 * - 任何一步非 SUCCESS → 停止后续动作，返回状态差异与最新状态摘要，交给上游重新规划；
 * - 单步可按 retry.max_attempts 重试（仅 FAILED/TIMEOUT）；
 * - AMBIGUOUS_MATCH / NEED_CONFIRMATION / PRECONDITION_FAILED 不重试，直接停止。
 */
public final class AgentRuntime {

    private static final ConcurrentHashMap<String, AtomicBoolean> CANCEL_FLAGS =
            new ConcurrentHashMap<>();

    private final PerceptionProvider perception;
    private final ConditionEvaluator evaluator;
    private final ActionDispatcher dispatcher;
    private final Verifier verifier;

    public AgentRuntime(Context appContext) {
        this.perception = new PerceptionProvider(appContext);
        this.evaluator = new ConditionEvaluator(perception);
        this.dispatcher = new ActionDispatcher(appContext, evaluator);
        this.verifier = new Verifier(evaluator, perception);
    }

    // ------------------------------------------------------------ 任务取消

    /** 请求取消任务（幂等）；agent_cancel_task 调用 */
    public boolean requestCancel(String taskId) {
        if (taskId == null || taskId.isEmpty()) {
            return false;
        }
        AtomicBoolean f = CANCEL_FLAGS.get(taskId);
        return f != null && f.compareAndSet(false, true);
    }

    /** 当前是否有任务在执行 */
    public boolean isTaskRunning(String taskId) {
        AtomicBoolean f = CANCEL_FLAGS.get(taskId);
        return f != null && !f.get();
    }

    public PerceptionProvider perception() {
        return perception;
    }

    public ConditionEvaluator evaluator() {
        return evaluator;
    }

    // ------------------------------------------------------------ 主流程

    public JSONObject executePlan(AgentModels.ActionPlan plan) throws Exception {
        TraceRecorder.TaskTrace trace = TraceRecorder.begin(plan.taskId, plan.goal);
        String taskId = trace.taskId;
        plan.taskId = taskId;
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        CANCEL_FLAGS.put(taskId, cancelFlag);
        BooleanSupplier cancelled = cancelFlag::get;
        dispatcher.setCancelHook(cancelled);

        JSONArray results = new JSONArray();
        java.util.List<String> images = new java.util.ArrayList<>(); // capture_screen 产物
        String finalStatus = "SUCCESS";
        String finalError = null;
        try {
            // ---- 校验（Phase 1：非法计划不进入执行器）
            try {
                PlanValidator.validate(plan);
            } catch (PlanValidator.ValidationException e) {
                trace.finalStatus = "INVALID_PLAN";
                trace.summary = e.getMessage();
                JSONObject o = planResult(taskId, plan, "INVALID_PLAN", results, null);
                o.put("error", e.getMessage());
                return o;
            }

            // ---- 风险确认（Phase 6 轻量版：高风险动作需 plan.confirmed）
            List<AgentModels.Action> needConfirm = PlanValidator.unconfirmedHighRisk(plan);
            if (!needConfirm.isEmpty()) {
                JSONArray pending = new JSONArray();
                for (AgentModels.Action a : needConfirm) {
                    JSONObject p = new JSONObject();
                    p.put("action_id", a.id);
                    p.put("type", a.type);
                    p.put("reason", a.reason == null || a.reason.isEmpty()
                            ? a.argString("reason", "") : a.reason);
                    p.put("summary", a.summary == null || a.summary.isEmpty()
                            ? a.argString("summary", "") : a.summary);
                    p.put("risk", a.risk);
                    pending.put(p);
                }
                trace.finalStatus = "NEED_CONFIRMATION";
                JSONObject o = planResult(taskId, plan, "NEED_CONFIRMATION", results, null);
                o.put("pending_confirmations", pending);
                o.put("hint", "把计划原样重发并置 confirmed=true 可放行以上动作；"
                        + "或将 risk 降为 low（仅限无外部副作用的动作）");
                return o;
            }

            trace.modelActionsPlanned = plan.actions.size();
            PerceptionProvider.Snapshot s0 = perception.snapshotLight();
            trace.steps.add(newStep("state", "snapshot", "SUCCESS",
                    s0.captureMs, 0, 0, 1, null, 1));

            // ---- 动作循环
            for (int i = 0; i < plan.actions.size(); i++) {
                if (cancelled.getAsBoolean()) {
                    finalStatus = "TASK_CANCELLED";
                    finalError = "第 " + (i + 1) + " 步前任务被取消";
                    break;
                }
                AgentModels.Action a = plan.actions.get(i);
                TraceRecorder.Step step = new TraceRecorder.Step(a.id, a.type);

                // 前置条件：立即求值，不等待
                if (a.precondition != null && !a.precondition.isEmpty()) {
                    Verifier.VerifyResult pre = verifier.verifyNow(a.precondition);
                    if (!pre.success) {
                        step.status = "PRECONDITION_FAILED";
                        step.error = pre.detail;
                        trace.steps.add(step);
                        results.put(AgentModels.result(taskId, a, "PRECONDITION_FAILED",
                                System.currentTimeMillis(), pre.waitedMs, null, pre.detail));
                        finalStatus = "PRECONDITION_FAILED";
                        finalError = a.id + "：" + pre.detail;
                        break;
                    }
                }

                // 执行（含重试）
                ActionDispatcher.DispatchResult dr = null;
                int attempt = 0;
                while (attempt < a.retry.maxAttempts) {
                    attempt++;
                    if (cancelled.getAsBoolean()) {
                        break;
                    }
                    dr = dispatcher.dispatch(a, cancelled);
                    boolean retryable = "FAILED".equals(dr.status) || "TIMEOUT".equals(dr.status);
                    if (!retryable || attempt >= a.retry.maxAttempts) {
                        break;
                    }
                    if (a.retry.backoffMs > 0) {
                        Thread.sleep(a.retry.backoffMs);
                    }
                }
                step.actionMs = dr == null ? 0 : dr.durationMs;
                step.status = dr == null ? "CANCELLED" : dr.status;
                step.error = dr == null ? "cancelled" : dr.error;
                step.attempts = attempt;
                trace.steps.add(step);

                if (dr == null) {
                    finalStatus = "TASK_CANCELLED";
                    break;
                }
                JSONObject actionResult = AgentModels.result(taskId, a, dr.status,
                        System.currentTimeMillis(), dr.durationMs, dr.resolvedTarget, dr.error);
                if (dr.candidates != null) {
                    actionResult.put("candidates", dr.candidates);
                }
                if (dr.imageBase64 != null) {
                    actionResult.put("has_image", true);
                    images.add(dr.imageBase64);
                }
                results.put(actionResult);

                if (!"SUCCESS".equals(dr.status)) {
                    // 失败策略：停止并给出重规划依据（方案 Phase 5）
                    finalStatus = dr.status;
                    finalError = a.id + " (" + a.type + ")：" + (dr.error == null ? dr.status : dr.error);
                    if ("continue".equals(a.onFailure)) {
                        continue;
                    }
                    break;
                }

                // 后置条件验证（本地轮询 L1/L2）
                if (a.postcondition != null && !a.postcondition.isEmpty()) {
                    long v0 = android.os.SystemClock.uptimeMillis();
                    Verifier.VerifyResult post = verifier.verifyWait(
                            a.postcondition, a.timeoutMs, 250, cancelled);
                    step.verifyMs = android.os.SystemClock.uptimeMillis() - v0;
                    step.verifyLevel = post.level;
                    if (!post.success) {
                        step.status = "POSTCONDITION_FAILED";
                        step.error = post.detail;
                        results.put(AgentModels.result(taskId, a, "POSTCONDITION_FAILED",
                                System.currentTimeMillis(), post.waitedMs, dr.resolvedTarget,
                                "后置条件未满足：" + post.detail));
                        finalStatus = "POSTCONDITION_FAILED";
                        finalError = a.id + " 后置条件未满足：" + post.detail;
                        break;
                    }
                }
            }

            // ---- completion 验证
            if ("SUCCESS".equals(finalStatus) && plan.completion != null
                    && !plan.completion.isEmpty()) {
                Verifier.VerifyResult comp = verifier.verifyWait(plan.completion, 5000, 300, cancelled);
                if (!comp.success) {
                    finalStatus = "COMPLETION_UNVERIFIED";
                    finalError = "动作全部执行成功，但计划完成条件未满足：" + comp.detail;
                }
            }
        } finally {
            CANCEL_FLAGS.remove(taskId);
            if ("TASK_CANCELLED".equals(finalStatus)) {
                trace.finalStatus = finalStatus;
            } else {
                trace.finalStatus = finalStatus;
            }
            trace.summary = finalError == null ? "" : finalError;
            TraceRecorder.finish(trace);
        }

        JSONObject out = planResult(taskId, plan, finalStatus, results, null);
        if (finalError != null) {
            out.put("error", finalError);
        }
        out.put("final_status", finalStatus);
        if (!images.isEmpty()) {
            JSONArray imgArr = new JSONArray();
            for (String img : images) {
                imgArr.put(img);
            }
            out.put("images", imgArr);
        }
        if (!"SUCCESS".equals(finalStatus)) {
            // 给 Planner 的重规划依据：最新状态摘要
            try {
                PerceptionProvider.Snapshot s = perception.snapshotLight();
                out.put("current_state", s.toJson());
                out.put("replan_hint", "以上 current_state 为停止时刻的真实设备状态，"
                        + "请基于它重新规划，不要沿用旧计划里假设的页面。");
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static TraceRecorder.Step newStep(String id, String type, String status,
                                              long actionMs, long waitMs, long verifyMs,
                                              int level, String error, int attempts) {
        TraceRecorder.Step s = new TraceRecorder.Step(id, type);
        s.actionMs = actionMs;
        s.waitMs = waitMs;
        s.verifyMs = verifyMs;
        s.verifyLevel = level;
        s.status = status;
        s.error = error;
        s.attempts = attempts;
        return s;
    }

    private static JSONObject planResult(String taskId, AgentModels.ActionPlan plan,
                                         String status, JSONArray results,
                                         PerceptionProvider.Snapshot snapshot) {
        JSONObject o = new JSONObject();
        try {
            o.put("task_id", taskId);
            o.put("plan_id", plan.planId == null ? "" : plan.planId);
            o.put("status", status);
            o.put("results", results);
            if (snapshot != null) {
                o.put("state", snapshot.toJson());
            }
        } catch (Exception ignored) {
        }
        return o;
    }
}
