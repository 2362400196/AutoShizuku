package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * APERT Runtime P2：自适应执行控制器（纯 Java，可 JVM 单测）。
 *
 * 把 ExecutionStrategySelector 的选择结果真正绑定到执行路径：
 *   ExecutionStrategySelector.select(context) → ExecutionAdapterRegistry 解析适配器
 *   （NativeActionAdapter / SemanticActionAdapter / VisionActionAdapter / RecoveryCoordinator）
 *   → 适配器通过统一派发端口委托既有 ActionDispatcher（AgentRuntime 安全边界的唯一执行实现）。
 *
 * 行为约束：
 * - 每次派发前调用 Hooks.beforeAttempt（AgentRuntime 在此做防重放占位 markDispatched）与
 *   onAboutToDispatch；所有派发仍经过 AgentRuntime 的校验/风险策略/授权/审计/取消；
 * - failureKind 从真实失败结果（TARGET_NOT_FOUND / AMBIGUOUS_MATCH / FAILED / TIMEOUT /
 *   PRECONDITION_FAILED / UNCERTAIN 等）填充，不再恒为空；
 * - 语义定位失败（上一策略 semantic）按规则切换 Vision 一次，不无限重试语义；
 * - 副作用动作不自动重复派发（重试次数强制 1）；结果 UNCERTAIN 时由 RecoveryCoordinator
 *   先重新感知核实并拒绝自动重派（BLOCKED_UNCERTAIN_SIDE_EFFECT）；
 * - 恢复受任务级最大恢复次数（ExecutionStrategySelector 恢复预算）与总 deadline 约束，
 *   被拒绝时返回明确失败/不确定结果（recoveryResult=DENIED_LIMIT / DENIED_DEADLINE 等）；
 * - 每次策略决策（策略/原因/适配器/失败类型/恢复结果）写入 Result.decisions 供 Trace/Audit 记录。
 */
public final class AdaptiveExecutionController {

    public interface Hooks {
        default boolean isCancelled() {
            return false;
        }

        /** 派发前占位校验（如 PlanReplayGuard.markDispatched）；返回 false 表示占位丢失/不可派发 */
        default boolean beforeAttempt(int attempt) {
            return true;
        }

        /** 即将真实派发动作（AgentRuntime 标记 actionDispatched） */
        default void onAboutToDispatch(AgentModels.Action action) {
        }

        /** 一次真实派发完成（AgentRuntime 记录 dispatch 指标） */
        default void onDispatched(AgentModels.Action action, ActionDispatcher.DispatchResult dr) {
        }

        /** 重试退避等待（可取消） */
        default void backoff(int ms) {
        }

        /** 统一动作派发端口（生产实现委托既有 ActionDispatcher.dispatch） */
        default ActionDispatcher.DispatchResult dispatch(AgentModels.Action action) throws Exception {
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_FAILED;
            dr.error = "未提供动作派发端口";
            return dr;
        }

        /** 视觉（截图/OCR）按文本定位中心坐标；找不到返回 null */
        default int[] locateByText(String text, boolean contains) {
            return null;
        }

        /** 恢复重新感知：读取最新设备状态 */
        default RecoveryState probeState() {
            return null;
        }
    }

    public static final class Request {
        public AgentModels.Action action;
        public boolean sideEffect;
        public int maxAttempts = 1;
        public int backoffMs = 0;
        public String taskId = "";
        /** 当前感知状态（策略选择输入）：无障碍连接 / 控件树为空 / OCR 可用 */
        public boolean a11yConnected = true;
        public boolean treeEmpty = false;
        public boolean ocrAvailable = false;
        public LongSupplier remainingMs = () -> Long.MAX_VALUE;
        public Hooks hooks;
        public ExecutionAdapterRegistry registry;
        public AdapterContext.RecoveryBudget recoveryBudget = AdapterContext.DEFAULT_BUDGET;
    }

    public static final class DecisionRecord {
        public int attempt;
        public String strategy = "";
        public String strategyReason = "";
        public String adapterName = "";
        public String failureKind = "";
        public String outcome = "";
        public String recoveryResult = "";
        public boolean allowed = true;
        public boolean dispatched;
        public long remainingMs;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("attempt", attempt);
                o.put("strategy", strategy);
                o.put("strategy_reason", strategyReason);
                o.put("adapter", adapterName);
                o.put("allowed", allowed);
                o.put("dispatched", dispatched);
                if (failureKind != null && !failureKind.isEmpty()) {
                    o.put("failure_kind", failureKind);
                }
                if (outcome != null && !outcome.isEmpty()) {
                    o.put("outcome", outcome);
                }
                if (recoveryResult != null && !recoveryResult.isEmpty()) {
                    o.put("recovery_result", recoveryResult);
                }
                if (remainingMs != Long.MAX_VALUE) {
                    o.put("remaining_ms", remainingMs);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    public static final class Result {
        public ActionDispatcher.DispatchResult dispatchResult;
        public AgentModels.Action executedAction;
        public int attempts;
        public boolean retryCapped;
        public boolean retryBlockedUncertain;
        public boolean claimLost;
        public String strategy = "";
        public String strategyReason = "";
        public String adapterName = "";
        public String failureKind = "";

        public boolean recoveryAttempted;
        public boolean recoveryAllowed;
        public boolean recoveryDenied;
        public boolean blockedUncertainSideEffect;
        public boolean replanRequired;
        public String recoveryResult = "";
        public String recoveryDetail = "";
        public int recoveryCount;
        public RecoveryState probedState;
        public final List<DecisionRecord> decisions = new ArrayList<>();

        public JSONArray decisionsJson() {
            JSONArray arr = new JSONArray();
            for (DecisionRecord d : decisions) {
                arr.put(d.toJson());
            }
            return arr;
        }
    }

    /** 把真实派发结果映射为 failureKind（非空即进入恢复/切换策略判定） */
    public static String classifyFailure(String status, boolean uncertainEffect) {
        if (uncertainEffect) {
            return "UNCERTAIN";
        }
        if (status == null || status.isEmpty()) {
            return "FAILED";
        }
        switch (status) {
            case ActionDispatcher.S_TARGET_NOT_FOUND:
                return "TARGET_NOT_FOUND";
            case ActionDispatcher.S_AMBIGUOUS_MATCH:
                return "AMBIGUOUS_MATCH";
            case ActionDispatcher.S_PRECONDITION_FAILED:
                return "PRECONDITION_FAILED";
            case ActionDispatcher.S_TIMEOUT:
                return "TIMEOUT";
            case ActionDispatcher.S_CANCELLED:
                return "CANCELLED";
            case ActionDispatcher.S_PERMISSION_DENIED:
                return "PERMISSION_DENIED";
            case ActionDispatcher.S_NEED_CONFIRMATION:
                return "NEED_CONFIRMATION";
            default:
                return "FAILED";
        }
    }

    public Result execute(Request req) throws Exception {
        Result res = new Result();
        if (req == null || req.action == null) {
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_FAILED;
            dr.error = "自适应执行缺少动作";
            res.dispatchResult = dr;
            return res;
        }
        final ExecutionAdapterRegistry registry = req.registry == null
                ? ExecutionAdapterRegistry.defaultRegistry() : req.registry;
        final Hooks hooks = req.hooks == null ? new Hooks() {
        } : req.hooks;

        int maxAttempts = Math.max(1, req.maxAttempts);
        if (req.sideEffect && maxAttempts > 1) {
            // 有副作用的动作强制不自动重试（避免重复发送/支付），与既有安全语义一致
            maxAttempts = 1;
            res.retryCapped = true;
        }
        int maxRecoveries = budgetMax(req);
        int maxDispatches = maxAttempts + 1 + Math.max(0, maxRecoveries);
        String failureKind = "";
        String previousStrategy = "";
        String lastStatus = "";
        boolean priorUncertain = false;
        boolean locateFallbackUsed = false;
        int dispatchAttempts = 0;
        int guard = 0;

        while (guard++ < 64) {
            if (hooks.isCancelled()) {
                break;
            }
            long remain = remainingMs(req);
            ExecutionStrategySelector.Context sctx = new ExecutionStrategySelector.Context();
            sctx.actionType = req.action.type == null ? "" : req.action.type;
            sctx.args = req.action.args;
            sctx.a11yConnected = req.a11yConnected;
            sctx.treeEmpty = req.treeEmpty;
            sctx.ocrAvailable = req.ocrAvailable;
            sctx.sideEffect = req.sideEffect;
            sctx.failureKind = failureKind;
            sctx.previousStrategy = previousStrategy;
            sctx.remainingMs = remain;
            sctx.recoveryCount = budgetCount(req);
            sctx.maxRecoveries = budgetMax(req);

            ExecutionStrategySelector.Decision dec = ExecutionStrategySelector.select(sctx);
            ExecutionAdapter adapter = registry.adapterFor(dec.strategy);

            DecisionRecord rec = new DecisionRecord();
            rec.attempt = dispatchAttempts + 1;
            rec.strategy = dec.strategy;
            rec.strategyReason = dec.reason;
            rec.adapterName = adapter.name();
            rec.allowed = dec.allowed;
            rec.failureKind = failureKind;
            rec.remainingMs = remain;

            res.strategy = dec.strategy;
            res.strategyReason = dec.reason;
            res.adapterName = adapter.name();

            AdapterContext actx = new AdapterContext();
            actx.action = req.action;
            actx.strategy = dec.strategy;
            actx.strategyReason = dec.reason;
            actx.decisionAllowed = dec.allowed;
            actx.sideEffect = req.sideEffect;
            actx.priorEffectUncertain = priorUncertain;
            actx.failureKind = failureKind;
            actx.taskId = req.taskId == null ? "" : req.taskId;
            actx.attempt = dispatchAttempts + 1;
            actx.remainingMs = remain;
            actx.cancelled = hooks.isCancelled();
            actx.visionLocate = hooks::locateByText;
            actx.recoveryProbe = hooks::probeState;
            actx.recoveryBudget = req.recoveryBudget == null
                    ? AdapterContext.DEFAULT_BUDGET : req.recoveryBudget;
            actx.dispatch = hooks::dispatch;

            // ---- Recovery 策略：由 RecoveryCoordinator 重新感知/评估，不派发未知动作
            if (ExecutionStrategySelector.RECOVERY.equals(dec.strategy)) {
                boolean allowRetry = !req.sideEffect && !priorUncertain
                        && !ExecutionStrategySelector.isLocateFailure(failureKind)
                        && ("FAILED".equals(lastStatus) || "TIMEOUT".equals(lastStatus))
                        && dispatchAttempts < maxAttempts;
                actx.allowSameActionRetry = allowRetry;
                AdapterResult rr;
                try {
                    rr = adapter.execute(actx);
                } catch (Exception e) {
                    rec.outcome = "RECOVERY_EXCEPTION";
                    res.decisions.add(rec);
                    throw e;
                }
                if (rr == null) {
                    rr = new AdapterResult(ExecutionStrategySelector.RECOVERY, adapter.name());
                    rr.recoveryAttempted = true;
                    rr.recoveryAllowed = false;
                    rr.replanRequired = true;
                    rr.recoveryResult = RecoveryCoordinator.RECOVERY_ERROR;
                    rr.recoveryDetail = "RecoveryCoordinator 未返回结果，保守拒绝自动恢复";
                }
                rec.recoveryResult = rr.recoveryResult == null ? "" : rr.recoveryResult;
                rec.outcome = rec.recoveryResult;
                res.decisions.add(rec);
                res.adapterName = rr.adapterName == null || rr.adapterName.isEmpty()
                        ? adapter.name() : rr.adapterName;
                res.recoveryAttempted = true;
                res.recoveryAllowed = rr.recoveryAllowed;
                res.blockedUncertainSideEffect = rr.blockedUncertainSideEffect;
                res.replanRequired = rr.replanRequired;
                res.recoveryResult = rec.recoveryResult;
                res.recoveryDetail = rr.recoveryDetail == null ? "" : rr.recoveryDetail;
                res.recoveryCount = rr.recoveryCount;
                res.probedState = rr.probedState;
                res.failureKind = failureKind;
                if (rr.probedState != null && rr.probedState.available) {
                    req.a11yConnected = rr.probedState.a11yConnected;
                    req.treeEmpty = rr.probedState.treeEmpty;
                    req.ocrAvailable = rr.probedState.ocrAvailable;
                }
                if (!rr.recoveryAllowed) {
                    res.recoveryDenied = true;
                    break;
                }
                if (rr.replanRequired || !allowRetry
                        || !RecoveryCoordinator.RECOVERED.equals(rr.recoveryResult)) {
                    res.replanRequired = true;
                    break;
                }
                // 已重新感知核实且允许重试同一非副作用动作
                failureKind = "";
                previousStrategy = ExecutionStrategySelector.RECOVERY;
                priorUncertain = false;
                lastStatus = "";
                if (dispatchAttempts >= maxDispatches) {
                    break;
                }
                if (req.backoffMs > 0) {
                    hooks.backoff(req.backoffMs);
                }
                continue;
            }

            // ---- 派发策略：Native / Semantic / Vision 适配器真实执行
            if (dispatchAttempts >= maxDispatches) {
                break;
            }
            // 派发前占位校验（防重放/租约）；占位丢失时不得再派发任何动作
            if (!hooks.beforeAttempt(dispatchAttempts + 1)) {
                res.claimLost = true;
                rec.outcome = "CLAIM_LOST";
                res.decisions.add(rec);
                break;
            }
            dispatchAttempts++;
            actx.attempt = dispatchAttempts;
            rec.attempt = dispatchAttempts;
            hooks.onAboutToDispatch(req.action);

            AdapterResult ar;
            try {
                ar = adapter.execute(actx);
            } catch (Exception e) {
                rec.outcome = "DISPATCH_EXCEPTION";
                res.decisions.add(rec);
                throw e;
            }
            ActionDispatcher.DispatchResult dr = ar == null ? null : ar.dispatchResult;
            if (dr == null) {
                rec.outcome = "NO_RESULT";
                res.decisions.add(rec);
                break;
            }
            AgentModels.Action executed = ar.executedAction == null ? req.action : ar.executedAction;
            hooks.onDispatched(executed, dr);

            // 有副作用的动作派发超时 ≠ 动作未发生：显式 UNCERTAIN，不自动重试（沿既有语义与文案）
            if (req.sideEffect && ActionDispatcher.S_TIMEOUT.equals(dr.status)) {
                dr.effectStatus = ActionDispatcher.EFFECT_UNCERTAIN;
                if (dr.effectDetail == null || dr.effectDetail.isEmpty()) {
                    dr.effectDetail = "有副作用的动作派发超时：动作可能已执行，"
                            + "结果标记为 UNCERTAIN，不自动重试";
                }
            }
            boolean uncertainEffect = ActionDispatcher.EFFECT_UNCERTAIN.equals(dr.effectStatus);
            res.dispatchResult = dr;
            res.executedAction = executed;
            res.attempts = dispatchAttempts;
            res.adapterName = ar.adapterName == null || ar.adapterName.isEmpty()
                    ? adapter.name() : ar.adapterName;
            res.strategy = (ar.strategy == null || ar.strategy.isEmpty()) ? dec.strategy : ar.strategy;
            res.strategyReason = dec.reason;
            rec.adapterName = res.adapterName;
            rec.dispatched = ar.dispatched;
            rec.outcome = ar.locateFailed
                    ? ("LOCATE_FAILED:" + (dr.status == null ? "" : dr.status))
                    : (dr.status == null ? "" : dr.status);

            // 成功（含效果 UNCERTAIN，交由 verifyStep 独立验证）：派发循环结束
            if (ActionDispatcher.S_SUCCESS.equals(dr.status)) {
                res.decisions.add(rec);
                break;
            }

            // 真实失败路径填充 failureKind（不再恒为空）
            String fk = classifyFailure(dr.status, uncertainEffect);
            failureKind = fk;
            lastStatus = dr.status == null ? "" : dr.status;
            priorUncertain = uncertainEffect;
            previousStrategy = res.strategy;
            res.failureKind = fk;
            rec.failureKind = fk;
            res.decisions.add(rec);

            if (req.sideEffect) {
                // 副作用动作任何失败/不确定：进入 RecoveryCoordinator 重新感知评估（绝不自动重派）
                continue;
            }
            if (uncertainEffect) {
                // 非副作用但效果不确定：不盲目重试，进入 Recovery 重新感知核实（允许重试=false）
                res.retryBlockedUncertain = dispatchAttempts < maxAttempts;
                continue;
            }
            if (ExecutionStrategySelector.isLocateFailure(fk)) {
                if (ExecutionStrategySelector.SEMANTIC.equals(previousStrategy) && !locateFallbackUsed) {
                    // 语义定位失败 → 下一轮选择器按规则切换 Vision（只切一次）
                    locateFallbackUsed = true;
                }
                continue;
            }
            if (("FAILED".equals(lastStatus) || "TIMEOUT".equals(lastStatus))
                    && dispatchAttempts < maxAttempts) {
                // 可重试失败：下一轮进入 Recovery 重新感知核实并消耗任务级恢复预算
                continue;
            }
            // 不可恢复类失败（PRECONDITION_FAILED / PERMISSION_DENIED / CANCELLED 等）或重试次数用尽
            break;
        }
        return res;
    }

    private static long remainingMs(Request req) {
        try {
            return req.remainingMs == null ? Long.MAX_VALUE : req.remainingMs.getAsLong();
        } catch (Throwable ignored) {
            return Long.MAX_VALUE;
        }
    }

    private static int budgetCount(Request req) {
        try {
            if (req.recoveryBudget != null && req.taskId != null) {
                return req.recoveryBudget.recoveryCount(req.taskId);
            }
        } catch (Throwable ignored) {
        }
        return 0;
    }

    private static int budgetMax(Request req) {
        try {
            if (req.recoveryBudget != null && req.taskId != null) {
                return req.recoveryBudget.maxRecoveries(req.taskId);
            }
        } catch (Throwable ignored) {
        }
        return ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES;
    }
}
