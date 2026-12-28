package com.shizuku.toolbox.agent;

/**
 * APERT Runtime P0-1：步骤「后置验证阶段」状态迁移策略（纯 Java，可 JVM 单测）。
 *
 * 核心安全语义：没有后置条件不等于动作已验证成功；UNCERTAIN 是独立终态/待核实状态，
 * 不允许被「无 postcondition」分支覆盖为 SUCCEEDED。
 *
 * 状态迁移表：
 * 1) 无后置条件（Dispatcher 已返回状态只能保留，不得凭空补成功结论）：
 *    - SUCCEEDED / SKIPPED → 保留原状态，继续后续步骤（CONTINUE）；
 *    - UNCERTAIN           → 保留 UNCERTAIN，写可诊断 error_code/error_message，
 *                            任务终态显式返回 UNCERTAIN，停止后续全部步骤（STOP）；
 *    - FAILED              → 保留 FAILED，停止（STOP）；
 *    - RUNNING / PENDING / 空 / 未知 → 视为未决，标记 UNCERTAIN 并停止（STOP），不得补成功。
 * 2) 有后置条件（重新感知后由 Verifier 执行独立、明确的结果条件验证）：
 *    - 验证通过 → 收敛为 SUCCEEDED（原派发状态为 UNCERTAIN 时标记 convergedFromUncertain），继续；
 *    - 验证未通过：
 *        · 原派发状态为 UNCERTAIN → 不能确认动作是否生效，保持 UNCERTAIN，任务终态 UNCERTAIN，停止；
 *        · 原派发状态为 SUCCEEDED → 返回 FAILED（POSTCONDITION_FAILED），任务终态 POSTCONDITION_FAILED，停止；
 *    - 总超时 → 返回 FAILED / 任务终态 TOTAL_TIMEOUT，停止。
 */
public final class StepVerifyPolicy {

    /** 任务/步骤级不确定终态（独立状态，不等同于 SUCCESS/FAILED） */
    public static final String ST_UNCERTAIN = StepResult.UNCERTAIN;
    /** 无后置条件且派发效果未核实：保留 UNCERTAIN 并停止 */
    public static final String ERROR_UNCERTAIN_UNVERIFIED = "EFFECT_UNCERTAIN_UNVERIFIED";
    /** 验证阶段结束时步骤状态仍未决：不得视为成功，标记 UNCERTAIN 并停止 */
    public static final String ERROR_VERIFY_UNRESOLVED = "VERIFY_STATUS_UNRESOLVED";
    public static final String ERROR_POSTCONDITION_FAILED = "POSTCONDITION_FAILED";
    public static final String ST_POSTCONDITION_FAILED = "POSTCONDITION_FAILED";
    public static final String ST_TOTAL_TIMEOUT = "TOTAL_TIMEOUT";
    public static final String ST_FAILED = "FAILED";

    public enum Action {
        CONTINUE,
        STOP
    }

    public static final class Decision {
        public final String stepStatus;
        public final String errorCode;
        public final String errorMessage;
        public final Action action;
        /** 需要写入计划终态的 finalStatus；null 表示不改变既有终态（继续或沿用） */
        public final String planFinalStatus;
        public final String planFinalError;
        /** true：原派发效果为 UNCERTAIN，经后置条件独立验证通过后收敛为 SUCCEEDED */
        public final boolean convergedFromUncertain;

        Decision(String stepStatus, String errorCode, String errorMessage, Action action,
                 String planFinalStatus, String planFinalError, boolean convergedFromUncertain) {
            this.stepStatus = stepStatus == null ? "" : stepStatus;
            this.errorCode = errorCode == null ? "" : errorCode;
            this.errorMessage = errorMessage == null ? "" : errorMessage;
            this.action = action == null ? Action.STOP : action;
            this.planFinalStatus = planFinalStatus;
            this.planFinalError = planFinalError;
            this.convergedFromUncertain = convergedFromUncertain;
        }
    }

    private StepVerifyPolicy() {
    }

    private static String label(String actionId, String actionType, boolean sideEffect) {
        return "动作 " + (actionId == null ? "" : actionId)
                + "（" + (actionType == null ? "" : actionType)
                + (sideEffect ? "，有副作用" : "") + "）";
    }

    /**
     * 无后置条件分支：只保留 Dispatcher 已返回状态，绝不覆盖为 SUCCEEDED。
     *
     * @param dispatcherStatus dispatchStep 结束时写入 StepResult 的状态
     */
    public static Decision noPostcondition(String dispatcherStatus, String actionId, String actionType,
                                           boolean sideEffect) {
        if (StepResult.UNCERTAIN.equals(dispatcherStatus)) {
            String reason = label(actionId, actionType, sideEffect)
                    + "已派发但效果未核实（effect_status=uncertain），且未配置后置条件，"
                    + "无法确认动作是否真的生效；步骤与任务终态显式保持 UNCERTAIN，"
                    + "已停止后续步骤，请先重新感知/核实现场状态后再决定是否继续或重新规划";
            return new Decision(StepResult.UNCERTAIN, ERROR_UNCERTAIN_UNVERIFIED, reason,
                    Action.STOP, ST_UNCERTAIN,
                    (actionId == null ? "" : actionId) + "：" + reason, false);
        }
        if (StepResult.FAILED.equals(dispatcherStatus)) {
            String reason = label(actionId, actionType, sideEffect) + "派发失败，保持 FAILED 并停止后续步骤";
            return new Decision(StepResult.FAILED, "", reason, Action.STOP,
                    ST_FAILED, (actionId == null ? "" : actionId) + "：" + reason, false);
        }
        if (StepResult.SUCCEEDED.equals(dispatcherStatus) || StepResult.SKIPPED.equals(dispatcherStatus)) {
            // Dispatcher 已给出确定结果（例如 EFFECT_CONFIRMED / 普通系统 API 成功 / 可选步骤跳过）：
            // 保留原状态，不额外补写成功结论，继续后续步骤。
            return new Decision(dispatcherStatus, "", "", Action.CONTINUE, null, null, false);
        }
        return unresolvedStatus(actionId, actionType, dispatcherStatus);
    }

    /** 验证阶段结束时步骤仍未决（RUNNING/PENDING/空/未知）：不得视为成功 */
    public static Decision unresolvedStatus(String actionId, String actionType, String status) {
        String reason = label(actionId, actionType, false)
                + "在后置验证阶段结束时仍为未决状态（" + (status == null ? "" : status)
                + "），无法确认是否生效；不得视为成功，标记 UNCERTAIN 并停止后续步骤，请重新感知/核实";
        return new Decision(StepResult.UNCERTAIN, ERROR_VERIFY_UNRESOLVED, reason,
                Action.STOP, ST_UNCERTAIN,
                (actionId == null ? "" : actionId) + "：" + reason, false);
    }

    /** 后置条件（独立重新感知 + 明确结果条件）验证通过：允许收敛为 SUCCEEDED */
    public static Decision postconditionPassed(boolean priorUncertain) {
        return new Decision(StepResult.SUCCEEDED, "", "", Action.CONTINUE, null, null, priorUncertain);
    }

    /** 后置条件验证未通过（非总超时） */
    public static Decision postconditionFailed(boolean priorUncertain, String actionId,
                                               String actionType, String detail) {
        String d = detail == null ? "" : detail;
        if (priorUncertain) {
            String reason = label(actionId, actionType, true)
                    + "派发效果未核实，且后置条件验证未通过：" + d
                    + "；无法确认动作是否生效，保持 UNCERTAIN（不视为成功），请重新感知核实";
            return new Decision(StepResult.UNCERTAIN, ERROR_POSTCONDITION_FAILED, reason,
                    Action.STOP, ST_UNCERTAIN,
                    (actionId == null ? "" : actionId) + " 后置条件未验证通过且原派发结果不确定：" + d, false);
        }
        return new Decision(StepResult.FAILED, ERROR_POSTCONDITION_FAILED, d,
                Action.STOP, ST_POSTCONDITION_FAILED,
                (actionId == null ? "" : actionId) + " 后置条件未满足：" + d, false);
    }

    /** 后置条件验证期间到达技能总超时上限 */
    public static Decision postconditionTimeout(boolean priorUncertain, String actionId,
                                                String actionType, long totalTimeoutBudgetMs) {
        String reason = "超过技能总超时上限 " + totalTimeoutBudgetMs + "ms（后置条件验证期间）";
        return new Decision(StepResult.FAILED, ST_TOTAL_TIMEOUT, reason,
                Action.STOP, ST_TOTAL_TIMEOUT,
                (actionId == null ? "" : actionId) + "：" + reason, false);
    }
}
