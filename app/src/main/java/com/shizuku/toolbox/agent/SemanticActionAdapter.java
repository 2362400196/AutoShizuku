package com.shizuku.toolbox.agent;

/**
 * APERT Runtime P2：Semantic 执行适配器。
 *
 * 通过既有 ActionDispatcher 的无障碍语义路径执行（控件树节点定位 / 文本 / 资源 ID / 稳定语义），
 * 复用其节点点击优先、坐标兜底、前置/后置校验与效果核实逻辑。
 * 不绕过 AgentRuntime 的授权/风险/审计边界。
 */
public final class SemanticActionAdapter implements ExecutionAdapter {

    public static final String NAME = "SemanticActionAdapter";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String strategy() {
        return ExecutionStrategySelector.SEMANTIC;
    }

    @Override
    public AdapterResult execute(AdapterContext ctx) {
        AdapterResult r = new AdapterResult(strategy(), NAME);
        if (ctx == null || ctx.action == null) {
            r.detail = "SemanticAdapter 缺少动作";
            r.dispatchResult = failed(ActionDispatcher.S_FAILED, r.detail);
            return r;
        }
        if (ctx.dispatch == null) {
            r.detail = "SemanticAdapter 派发端口不可用";
            r.dispatchResult = failed(ActionDispatcher.S_FAILED, r.detail);
            return r;
        }
        try {
            ActionDispatcher.DispatchResult dr = ctx.dispatch.dispatch(ctx.action);
            r.dispatchResult = dr;
            r.executedAction = ctx.action;
            r.dispatched = dr != null;
            if (dr != null && (ActionDispatcher.S_TARGET_NOT_FOUND.equals(dr.status)
                    || ActionDispatcher.S_AMBIGUOUS_MATCH.equals(dr.status))) {
                r.locateFailed = true;
                r.detail = "语义定位失败（" + dr.status + "）：" + (dr.error == null ? "" : dr.error);
            } else {
                r.detail = "semantic 无障碍语义路径执行："
                        + (ctx.action.type == null ? "" : ctx.action.type);
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return r;
    }

    private static ActionDispatcher.DispatchResult failed(String status, String error) {
        ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
        dr.status = status;
        dr.error = error;
        return dr;
    }
}
