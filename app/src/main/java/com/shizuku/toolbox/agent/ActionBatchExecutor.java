package com.shizuku.toolbox.agent;

import java.util.List;

/**
 * ActionBatchExecutor（APERT Runtime P2）：本地连续执行编排器。
 *
 * 定位：不重写 AgentRuntime、不建立第二套执行入口或第二套状态机；仅作为 AgentRuntime.executePlan()
 * 在完成统一校验/风险/授权/防重放之后的「步级调度状态机」。每一步显式经过：
 *   步前取消/总 deadline 检查 → 上一步失败/未知后副作用步骤默认阻断 → 前置关卡（状态版本/前台变化、
 *   风险策略、交接用户、确认、授权消费、前置条件）→ 派发前再次检查取消/deadline →
 *   派发（含重试/占位/结果审计）→ 后置条件验证 → 步级记录（StepResult + Trace/Audit）。
 *
 * 关键安全语义：
 * - 取消/deadline 后不再派发任何后续步骤；
 * - 任一步 FAILED/UNCERTAIN 后，后续有副作用的步骤默认停止（不因 on_failure=continue 绕过）；
 * - 副作用动作派发超时由 driver 显式标记 UNCERTAIN，执行器不会重试（重试逻辑在 driver 内，需同样遵守）；
 * - 每步记录 step_id/action_digest/起止时间/结果/失败原因/state_version/trace_id。
 *
 * 纯 Java（AgentModels.Action 与 RiskPolicy 均为纯 Java），可 JVM 单测注入假 driver。
 */
public final class ActionBatchExecutor {

    public enum Flow {
        /** 继续下一步骤阶段 */
        CONTINUE,
        /** 跳过本步剩余阶段/跳过本步派发，进入下一步（例如可选步骤被跳过、on_failure=continue、确认步骤已完成） */
        SKIP,
        /** 终止计划（driver 已写入终态 finalStatus/finalError） */
        STOP
    }

    /**
     * 步骤驱动接口：由 AgentRuntime 实现，负责复用既有组件完成各阶段真实执行，
     * 执行器只负责顺序、检查、记录与停止边界。
     */
    public interface StepDriver {
        /**
         * 派发前关卡：状态版本/前台变化校验、风险策略、交接用户、request_confirmation、
         * 动作级授权消费、前置条件。返回 CONTINUE 允许派发；SKIP 进入下一步；STOP 终止。
         */
        Flow prepareStep(BatchExecutionContext ctx, int index, AgentModels.Action action, StepResult sr) throws Exception;

        /**
         * 派发阶段：占位校验、ActionDispatcher.dispatch、重试（副作用不重试、UNCERTAIN 不重试）、
         * 结果/审计记录。返回 CONTINUE 进入后置验证；SKIP 进入下一步；STOP 终止。
         */
        Flow dispatchStep(BatchExecutionContext ctx, int index, AgentModels.Action action, StepResult sr) throws Exception;

        /** 后置条件验证阶段（仅派发 CONTINUE 后调用）。返回 CONTINUE 进入下一步；STOP 终止。 */
        Flow verifyStep(BatchExecutionContext ctx, int index, AgentModels.Action action, StepResult sr) throws Exception;

        /** 该步是否为有副作用动作（基于既有 RiskPolicy 判定，不得降级） */
        boolean isSideEffectStep(BatchExecutionContext ctx, int index, AgentModels.Action action);

        /** 上一步失败/未知后，本步（有副作用）被默认阻断：driver 写终态/Trace/审计 */
        void onBlockedAfterFailure(BatchExecutionContext ctx, int index, AgentModels.Action action,
                                   StepResult sr, StepResult previous) throws Exception;

        /** 执行器在步前/派发前检测到取消：driver 写入与既有语义一致的终态与文案 */
        void onCancelled(BatchExecutionContext ctx, int index, String phase);

        /** 执行器在步前/派发前检测到总 deadline 到期：driver 写入终态与文案 */
        void onDeadline(BatchExecutionContext ctx, int index, String phase);

        /** 每次步级记录生成后回调（driver 可更新 ctx.stateVersion、写审计等） */
        void onStepRecorded(BatchExecutionContext ctx, int index, AgentModels.Action action, StepResult sr);
    }

    public static final class Result {
        /** 所有步骤按顺序处理完毕（期间可能有 on_failure=continue 跳过的失败步） */
        public boolean completed;
        /** 被显式终止 */
        public boolean stopped;
        public String stopPhase = "";
        public String stopStepId = "";
        public int lastStepIndex = -1;
        public int stepsSucceeded;
        public int stepsFailed;
        public int stepsUncertain;
        public int stepsSkipped;
    }

    public Result execute(BatchExecutionContext ctx, List<AgentModels.Action> actions, StepDriver driver)
            throws Exception {
        Result res = new Result();
        if (ctx == null || actions == null || driver == null) {
            res.completed = true;
            return res;
        }
        if (!ctx.markExecuted()) {
            throw new IllegalStateException("BatchExecutionContext 已被执行，禁止重复/并发执行同一计划");
        }
        ctx.totalSteps = actions.size();
        if (actions.isEmpty()) {
            res.completed = true;
            return res;
        }

        StepResult lastUnsatisfied = null;
        for (int index = 0; index < actions.size(); index++) {
            ctx.currentStepIndex = index;
            res.lastStepIndex = index;
            AgentModels.Action action = actions.get(index);
            StepResult sr = new StepResult(action == null ? "" : action.id,
                    action == null ? "" : action.type);
            sr.stepIndex = index;
            sr.traceId = ctx.traceId;
            try {
                sr.actionDigest = action == null ? "" : RiskPolicy.actionDigest(action);
            } catch (Throwable t) {
                sr.actionDigest = "";
            }
            // APERT Runtime P3：耗时统一用单调时钟；墙上时钟仅用于展示/跨系统关联
            sr.wallClockTimestamp = System.currentTimeMillis();
            sr.startedAtMs = sr.wallClockTimestamp;
            sr.startedAtMonotonicMs = ctx.nowUptimeMs();
            sr.beforeStateVersion = ctx.stateVersion;

            // 1) 步前取消 / 总 deadline 检查（严格先于任何前置/派发）
            if (ctx.isCancelled()) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "CANCELLED";
                sr.errorMessage = "cancelled before step " + (index + 1);
                driver.onCancelled(ctx, index, "pre");
                finishStep(ctx, driver, index, action, sr);
                ctx.recoveryRequired = true;
                res.stopped = true;
                res.stopPhase = "pre_cancel";
                res.stopStepId = sr.stepId;
                count(res, sr);
                return res;
            }
            if (ctx.isDeadlineExceeded()) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "TOTAL_TIMEOUT";
                sr.errorMessage = "deadline exceeded before step " + (index + 1);
                driver.onDeadline(ctx, index, "pre");
                finishStep(ctx, driver, index, action, sr);
                ctx.recoveryRequired = true;
                res.stopped = true;
                res.stopPhase = "pre_deadline";
                res.stopStepId = sr.stepId;
                count(res, sr);
                return res;
            }

            // 2) 上一步失败/未知后，后续有副作用的步骤默认停止（默认安全边界，不依赖上游显式声明）
            if (lastUnsatisfied != null && action != null && driver.isSideEffectStep(ctx, index, action)) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "BLOCKED_AFTER_FAILURE";
                sr.errorMessage = "后续有副作用动作在 " + lastUnsatisfied.stepId + "（"
                        + lastUnsatisfied.status + "）后默认停止";
                driver.onBlockedAfterFailure(ctx, index, action, sr, lastUnsatisfied);
                finishStep(ctx, driver, index, action, sr);
                ctx.recoveryRequired = true;
                res.stopped = true;
                res.stopPhase = "side_effect_blocked";
                res.stopStepId = sr.stepId;
                count(res, sr);
                return res;
            }

            // 3) 派发前关卡（风险/确认/授权/前置条件等）
            sr.status = StepResult.RUNNING;
            Flow f = driver.prepareStep(ctx, index, action, sr);
            if (f == Flow.STOP) {
                if (StepResult.RUNNING.equals(sr.status) || StepResult.PENDING.equals(sr.status)) {
                    sr.status = StepResult.FAILED;
                }
                finishStep(ctx, driver, index, action, sr);
                res.stopped = true;
                res.stopPhase = "prepare_stop";
                res.stopStepId = sr.stepId;
                if (StepResult.FAILED.equals(sr.status) || StepResult.UNCERTAIN.equals(sr.status)) {
                    ctx.recoveryRequired = true;
                }
                count(res, sr);
                return res;
            }
            if (f == Flow.SKIP) {
                finishStep(ctx, driver, index, action, sr);
                if (StepResult.FAILED.equals(sr.status) || StepResult.UNCERTAIN.equals(sr.status)) {
                    lastUnsatisfied = sr;
                    ctx.recoveryRequired = true;
                }
                count(res, sr);
                continue;
            }

            // 4) 派发前再次检查取消/deadline：取消/超时后不再派发动作
            if (ctx.isCancelled()) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "CANCELLED";
                sr.errorMessage = "cancelled before dispatch " + (index + 1);
                driver.onCancelled(ctx, index, "dispatch");
                finishStep(ctx, driver, index, action, sr);
                ctx.recoveryRequired = true;
                res.stopped = true;
                res.stopPhase = "dispatch_cancel";
                res.stopStepId = sr.stepId;
                count(res, sr);
                return res;
            }
            if (ctx.isDeadlineExceeded()) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "TOTAL_TIMEOUT";
                sr.errorMessage = "deadline exceeded before dispatch " + (index + 1);
                driver.onDeadline(ctx, index, "dispatch");
                finishStep(ctx, driver, index, action, sr);
                ctx.recoveryRequired = true;
                res.stopped = true;
                res.stopPhase = "dispatch_deadline";
                res.stopStepId = sr.stepId;
                count(res, sr);
                return res;
            }

            // 5) 派发
            f = driver.dispatchStep(ctx, index, action, sr);
            if (f == Flow.STOP) {
                if (StepResult.RUNNING.equals(sr.status) || StepResult.PENDING.equals(sr.status)) {
                    sr.status = StepResult.FAILED;
                }
                finishStep(ctx, driver, index, action, sr);
                res.stopped = true;
                res.stopPhase = "dispatch_stop";
                res.stopStepId = sr.stepId;
                if (StepResult.FAILED.equals(sr.status) || StepResult.UNCERTAIN.equals(sr.status)) {
                    ctx.recoveryRequired = true;
                }
                count(res, sr);
                return res;
            }
            if (f == Flow.SKIP) {
                finishStep(ctx, driver, index, action, sr);
                if (StepResult.FAILED.equals(sr.status) || StepResult.UNCERTAIN.equals(sr.status)) {
                    lastUnsatisfied = sr;
                    ctx.recoveryRequired = true;
                }
                count(res, sr);
                continue;
            }

            // 6) 后置条件验证（仅在派发成功后进入）
            // APERT Runtime P0-1：没有后置条件不等于动作已验证成功。verifyStep 返回后若步骤
            // 仍未给出明确终态（RUNNING/PENDING/空），不得由执行器兜底补成 SUCCEEDED，
            // 必须按未决 UNCERTAIN 停止，交上游重新感知/核实。
            f = driver.verifyStep(ctx, index, action, sr);
            if (sr.status == null || StepResult.RUNNING.equals(sr.status)
                    || StepResult.PENDING.equals(sr.status)) {
                StepVerifyPolicy.Decision ud = StepVerifyPolicy.unresolvedStatus(
                        action == null ? "" : action.id,
                        action == null ? "" : action.type, sr.status);
                sr.status = ud.stepStatus;
                sr.errorCode = ud.errorCode;
                sr.errorMessage = ud.errorMessage;
                ctx.recoveryRequired = true;
                finishStep(ctx, driver, index, action, sr);
                res.stopped = true;
                res.stopPhase = "verify_unresolved";
                res.stopStepId = sr.stepId;
                count(res, sr);
                return res;
            }
            finishStep(ctx, driver, index, action, sr);
            if (f == Flow.STOP) {
                res.stopped = true;
                res.stopPhase = "verify_stop";
                res.stopStepId = sr.stepId;
                if (StepResult.FAILED.equals(sr.status) || StepResult.UNCERTAIN.equals(sr.status)) {
                    ctx.recoveryRequired = true;
                }
                count(res, sr);
                return res;
            }
            if (StepResult.FAILED.equals(sr.status) || StepResult.UNCERTAIN.equals(sr.status)) {
                lastUnsatisfied = sr;
                ctx.recoveryRequired = true;
            }
            count(res, sr);
        }
        res.completed = true;
        return res;
    }

    private static void finishStep(BatchExecutionContext ctx, StepDriver driver, int index,
                                   AgentModels.Action action, StepResult sr) {
        sr.endedAtMs = System.currentTimeMillis();
        sr.endedAtMonotonicMs = ctx.nowUptimeMs();
        sr.durationMs = Math.max(0L, sr.endedAtMonotonicMs - sr.startedAtMonotonicMs);
        try {
            driver.onStepRecorded(ctx, index, action, sr);
        } catch (Throwable ignored) {
        }
        sr.afterStateVersion = ctx.stateVersion;
        ctx.stepResults.add(sr);
    }

    private static void count(Result res, StepResult sr) {
        if (StepResult.SUCCEEDED.equals(sr.status)) {
            res.stepsSucceeded++;
        } else if (StepResult.UNCERTAIN.equals(sr.status)) {
            res.stepsUncertain++;
        } else if (StepResult.SKIPPED.equals(sr.status)) {
            res.stepsSkipped++;
        } else {
            res.stepsFailed++;
        }
    }
}
