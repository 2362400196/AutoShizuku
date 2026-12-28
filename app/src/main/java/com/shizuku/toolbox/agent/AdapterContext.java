package com.shizuku.toolbox.agent;

/**
 * APERT Runtime P2：适配器执行上下文（纯 Java，可 JVM 单测）。
 *
 * 适配器只接收「已通过 AgentRuntime 校验/风险策略/授权/防重放占位」的动作，
 * 并通过端口回调既有执行组件（ActionDispatcher / ScreenOcr / PerceptionProvider /
 * ExecutionStrategySelector 恢复预算），不建立第二套执行入口，也不绕过任何安全门禁。
 */
public final class AdapterContext {

    /** 动作派发端口：生产实现直接委托既有 ActionDispatcher.dispatch（取消/效果核实/感知失效均复用） */
    public interface ActionDispatch {
        ActionDispatcher.DispatchResult dispatch(AgentModels.Action action) throws Exception;
    }

    /** 视觉定位端口：截图/OCR 按文本定位目标中心坐标；找不到返回 null */
    public interface VisionLocate {
        int[] locateByText(String text, boolean contains);
    }

    /** 恢复探测端口：重新感知当前设备状态（必须真实调用感知层） */
    public interface RecoveryProbe {
        RecoveryState probe();
    }

    /** 任务级恢复预算端口：默认复用 ExecutionStrategySelector 的任务级恢复计数 */
    public interface RecoveryBudget {
        int recoveryCount(String taskId);

        int maxRecoveries(String taskId);

        int recordRecovery(String taskId);
    }

    /** 默认恢复预算：直接复用 ExecutionStrategySelector 的任务级恢复计数（同一 task_id 跨重规划累计） */
    public static final RecoveryBudget DEFAULT_BUDGET = new RecoveryBudget() {
        @Override
        public int recoveryCount(String taskId) {
            return ExecutionStrategySelector.recoveryCount(taskId);
        }

        @Override
        public int maxRecoveries(String taskId) {
            return ExecutionStrategySelector.maxRecoveries(taskId);
        }

        @Override
        public int recordRecovery(String taskId) {
            return ExecutionStrategySelector.recordRecovery(taskId);
        }
    };

    public AgentModels.Action action;
    public String strategy = "";
    public String strategyReason = "";
    /** 策略选择是否允许（预算/deadline 守卫结论） */
    public boolean decisionAllowed = true;
    public boolean sideEffect;
    /** 本步派发效果已明确为 UNCERTAIN（待核实），恢复时不得自动重派副作用动作 */
    public boolean priorEffectUncertain;
    /** 调用方是否允许 Recovery 在重新感知后重试同一动作（非副作用/非不确定失败时可为 true） */
    public boolean allowSameActionRetry = true;
    public String failureKind = "";
    public String taskId = "";
    public int attempt = 1;
    /** 距离任务总 deadline 的剩余毫秒（Long.MAX_VALUE 表示无 deadline） */
    public long remainingMs = Long.MAX_VALUE;
    public boolean cancelled;

    public ActionDispatch dispatch;
    public VisionLocate visionLocate;
    public RecoveryProbe recoveryProbe;
    public RecoveryBudget recoveryBudget = DEFAULT_BUDGET;
}
