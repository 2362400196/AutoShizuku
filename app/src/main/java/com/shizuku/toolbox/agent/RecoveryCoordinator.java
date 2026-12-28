package com.shizuku.toolbox.agent;

/**
 * APERT Runtime P2：Recovery 协调器（策略 recovery 的真实执行适配器）。
 *
 * 职责（不派发任何动作，不自动重试不确定副作用）：
 * 1) 重新获取状态（通过 RecoveryProbe 真实调用感知层）；
 * 2) 评估是否可安全继续：副作用动作结果不确定 → 拒绝自动重派（BLOCKED_UNCERTAIN_SIDE_EFFECT），
 *    只重新感知核实并返回可诊断原因，要求重新核实/重新规划；
 * 3) 每任务最大恢复次数与总 deadline 由 ExecutionStrategySelector 任务级预算守卫，
 *    被拒绝时返回明确 DENIED_LIMIT / DENIED_DEADLINE（不静默继续、不无限重试）；
 * 4) 允许恢复时消耗一次任务级恢复预算（recordRecovery），并在允许时交付调用方重试同一非副作用动作
 *    （RECOVERED）；副作用动作 / 视觉已尝试仍定位失败 / 后置验证失败等仅重新感知并要求重规划（REPLAN_REQUIRED）。
 */
public final class RecoveryCoordinator implements ExecutionAdapter {

    public static final String NAME = "RecoveryCoordinator";

    /** 拒绝自动重派：副作用动作结果不确定（UNCERTAIN） */
    public static final String BLOCKED_UNCERTAIN_SIDE_EFFECT = "BLOCKED_UNCERTAIN_SIDE_EFFECT";
    /** 恢复被拒绝：任务恢复次数达上限 */
    public static final String DENIED_LIMIT = "DENIED_LIMIT";
    /** 恢复被拒绝：任务总 deadline 已到期 */
    public static final String DENIED_DEADLINE = "DENIED_DEADLINE";
    /** 重新感知失败：状态不可用，禁止在未核实状态下继续 */
    public static final String PROBE_UNAVAILABLE = "PROBE_UNAVAILABLE";
    /** 允许恢复：已重新感知并记账，可重试同一非副作用动作 */
    public static final String RECOVERED = "RECOVERED";
    /** 已重新感知并记账，但不自动重派同一动作，需要 Planner 基于最新状态重新规划 */
    public static final String REPLAN_REQUIRED = "REPLAN_REQUIRED";
    /** 协调器内部异常（保守拒绝） */
    public static final String RECOVERY_ERROR = "RECOVERY_ERROR";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String strategy() {
        return ExecutionStrategySelector.RECOVERY;
    }

    public static boolean isUncertainFailureKind(String failureKind) {
        if (failureKind == null) {
            return false;
        }
        return "UNCERTAIN".equals(failureKind)
                || "UNCERTAIN_SIDE_EFFECT".equals(failureKind)
                || "PLAN_LEASE_LOST".equals(failureKind);
    }

    @Override
    public AdapterResult execute(AdapterContext ctx) {
        AdapterResult r = new AdapterResult(strategy(), NAME);
        r.recoveryAttempted = true;
        if (ctx == null) {
            r.recoveryAllowed = false;
            r.replanRequired = true;
            r.recoveryResult = RECOVERY_ERROR;
            r.recoveryDetail = "恢复上下文缺失，保守拒绝自动恢复";
            return r;
        }
        String fk = ctx.failureKind == null ? "" : ctx.failureKind;

        // 1) 副作用动作结果不确定：绝不自动重派同一动作；先重新感知核实，再交回上游核实/重规划
        if (ctx.sideEffect && (ctx.priorEffectUncertain || isUncertainFailureKind(fk))) {
            r.blockedUncertainSideEffect = true;
            r.recoveryAllowed = false;
            r.replanRequired = true;
            r.recoveryResult = BLOCKED_UNCERTAIN_SIDE_EFFECT;
            RecoveryState st = probe(ctx);
            r.probedState = st;
            r.recoveryDetail = "副作用动作结果不确定（failureKind=" + fk
                    + "）：Recovery 禁止自动重新派发同一动作，必须先重新感知并核实当前状态是否已生效"
                    + probeSuffix(st) + "；请根据核实结果决定是否以新计划继续";
            return r;
        }

        // 2) 策略守卫拒绝（达到每任务最大恢复次数 / 总 deadline 到期）或已取消：明确失败/不确定结果
        if (!ctx.decisionAllowed || ctx.cancelled) {
            r.recoveryAllowed = false;
            r.replanRequired = true;
            boolean deadline = ctx.remainingMs <= 0;
            int count = budgetCount(ctx);
            int max = budgetMax(ctx);
            RecoveryState st = probe(ctx);
            r.probedState = st;
            if (ctx.cancelled) {
                r.recoveryResult = "DENIED_CANCELLED";
                r.recoveryDetail = "任务已取消，停止恢复（failureKind=" + fk + "）";
            } else if (deadline) {
                r.recoveryResult = DENIED_DEADLINE;
                r.recoveryDetail = "恢复被拒绝：任务总 deadline 已到期（remainingMs=" + ctx.remainingMs
                        + "，failureKind=" + fk + "）" + probeSuffix(st)
                        + "；返回明确失败/不确定结果，不再自动恢复";
            } else {
                r.recoveryResult = DENIED_LIMIT;
                r.recoveryDetail = "恢复被拒绝：任务自动恢复次数已达上限（" + count + "/" + max
                        + "，failureKind=" + fk + "）" + probeSuffix(st)
                        + "；返回明确失败/不确定结果，请人工核实后以新的 task_id 重新规划";
            }
            return r;
        }

        // 3) 允许恢复：先重新感知核实（未核实不得继续恢复）
        RecoveryState st = probe(ctx);
        r.probedState = st;
        if (st == null || !st.available) {
            r.recoveryAllowed = false;
            r.replanRequired = true;
            r.recoveryResult = PROBE_UNAVAILABLE;
            r.recoveryDetail = "重新感知失败：当前状态不可用，禁止在未核实状态下继续恢复（failureKind="
                    + fk + (st == null || st.detail == null || st.detail.isEmpty()
                    ? "" : "，" + st.detail) + "）";
            return r;
        }

        // 4) 消耗一次任务级恢复预算（成功恢复才记账；同一 task_id 跨重规划累计，成功任务清零）
        int count = -1;
        if (ctx.recoveryBudget != null && ctx.taskId != null && !ctx.taskId.isEmpty()) {
            count = ctx.recoveryBudget.recordRecovery(ctx.taskId);
        }
        r.recoveryCount = count;
        r.recoveryAllowed = true;
        int max = budgetMax(ctx);
        String budgetLabel = count > 0 ? ("recovery #" + count + "/" + max) : "recovery";
        if (ctx.sideEffect) {
            // 副作用动作（非不确定失败）同样不自动重试，只重新感知后要求重新规划
            r.replanRequired = true;
            r.recoveryResult = REPLAN_REQUIRED;
            r.recoveryDetail = "已重新感知核实" + probeSuffix(st) + "；副作用动作不自动重试（"
                    + budgetLabel + "），请基于最新状态重新规划";
        } else if (!ctx.allowSameActionRetry) {
            r.replanRequired = true;
            r.recoveryResult = REPLAN_REQUIRED;
            r.recoveryDetail = "已重新感知" + probeSuffix(st) + "，不自动重试同一动作（"
                    + budgetLabel + "），请基于最新状态重新规划";
        } else {
            r.recoveryResult = RECOVERED;
            r.recoveryDetail = "已重新感知" + probeSuffix(st) + "，允许重试同一非副作用动作（"
                    + budgetLabel + "）";
        }
        return r;
    }

    private static RecoveryState probe(AdapterContext ctx) {
        if (ctx.recoveryProbe == null) {
            RecoveryState st = new RecoveryState();
            st.available = false;
            st.detail = "未提供恢复探测端口";
            return st;
        }
        try {
            return ctx.recoveryProbe.probe();
        } catch (Throwable t) {
            RecoveryState st = new RecoveryState();
            st.available = false;
            st.detail = "重新感知异常：" + (t.getMessage() == null ? t.toString() : t.getMessage());
            return st;
        }
    }

    private static String probeSuffix(RecoveryState st) {
        if (st == null) {
            return "";
        }
        if (!st.available) {
            return "（重新感知不可用" + (st.detail == null || st.detail.isEmpty() ? "" : "：" + st.detail) + "）";
        }
        StringBuilder sb = new StringBuilder("（重新感知：");
        if (st.stateVersion >= 0) {
            sb.append("state_version=").append(st.stateVersion);
        }
        if (st.foregroundPackage != null && !st.foregroundPackage.isEmpty()) {
            sb.append(st.stateVersion >= 0 ? "，" : "").append("foreground=").append(st.foregroundPackage);
        }
        sb.append("）");
        return sb.toString();
    }

    private static int budgetCount(AdapterContext ctx) {
        try {
            if (ctx.recoveryBudget != null && ctx.taskId != null) {
                return ctx.recoveryBudget.recoveryCount(ctx.taskId);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int budgetMax(AdapterContext ctx) {
        try {
            if (ctx.recoveryBudget != null && ctx.taskId != null) {
                return ctx.recoveryBudget.maxRecoveries(ctx.taskId);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }
}
