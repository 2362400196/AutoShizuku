package com.shizuku.toolbox.agent;

/**
 * APERT Runtime P2：Native 执行适配器。
 *
 * 只承接明确且受控的系统 Intent / 系统 API / 应用公开能力动作
 * （launch_app / press_back / key / capture_screen / wait_until / request_confirmation / get_state），
 * 通过统一派发端口委托既有 ActionDispatcher（仍是 AgentRuntime 安全边界内的唯一执行实现）。
 */
public final class NativeActionAdapter implements ExecutionAdapter {

    public static final String NAME = "NativeActionAdapter";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String strategy() {
        return ExecutionStrategySelector.NATIVE;
    }

    @Override
    public AdapterResult execute(AdapterContext ctx) {
        AdapterResult r = new AdapterResult(strategy(), NAME);
        if (ctx == null || ctx.action == null) {
            r.detail = "NativeAdapter 缺少动作";
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_FAILED;
            dr.error = r.detail;
            r.dispatchResult = dr;
            return r;
        }
        String type = ctx.action.type == null ? "" : ctx.action.type;
        // 纵深防御：Native 适配器只执行 native 分类动作，拒绝越权承接其它动作
        if (!ExecutionStrategySelector.isNativeAction(type)) {
            r.detail = "NativeAdapter 不承接非 native 动作：" + type;
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_PRECONDITION_FAILED;
            dr.error = r.detail;
            r.dispatchResult = dr;
            return r;
        }
        if ("launch_app".equals(type)) {
            String pkg = ctx.action.argString("package", "");
            if (!ExecutionStrategySelector.isValidPackage(pkg)) {
                r.detail = "NativeAdapter 拒绝非法包名的 launch_app（" + pkg + "），不走系统 Intent";
                ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
                dr.status = ActionDispatcher.S_PRECONDITION_FAILED;
                dr.error = r.detail;
                r.dispatchResult = dr;
                return r;
            }
        }
        if (ctx.dispatch == null) {
            r.detail = "NativeAdapter 派发端口不可用";
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_FAILED;
            dr.error = r.detail;
            r.dispatchResult = dr;
            return r;
        }
        try {
            ActionDispatcher.DispatchResult dr = ctx.dispatch.dispatch(ctx.action);
            r.dispatchResult = dr;
            r.executedAction = ctx.action;
            r.dispatched = dr != null;
            r.detail = dr == null ? "派发端口未返回结果" : "native 系统能力执行：" + type;
        } catch (Exception e) {
            // 派发异常不得被适配器吞掉：异常交给 AgentRuntime 按「可能已产生副作用」处理
            throw new RuntimeException(e);
        }
        return r;
    }
}
