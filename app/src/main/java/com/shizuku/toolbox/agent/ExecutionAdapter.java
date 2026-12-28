package com.shizuku.toolbox.agent;

/**
 * APERT Runtime P2：执行适配器接口（纯 Java，可 JVM 单测）。
 *
 * ExecutionStrategySelector 选择策略（native / semantic / vision / recovery）后，
 * 由 ExecutionAdapterRegistry 路由到对应适配器真实执行：
 * - NativeActionAdapter   ：受控 Intent / 系统 API 动作（launch_app / press_back / key / capture_screen / wait_until 等）
 * - SemanticActionAdapter ：无障碍语义定位（通过既有 ActionDispatcher 的控件树/节点路径）
 * - VisionActionAdapter   ：截图/OCR 坐标定位（语义不可用或语义定位失败时切换，click/find 语义动作转为坐标动作）
 * - RecoveryCoordinator   ：重新感知核实、消耗任务级恢复预算、拒绝自动重派不确定副作用动作，必要时要求重规划
 *
 * 所有适配器仍然经过 AgentRuntime 的统一安全边界（计划校验、风险策略、授权、
 * 防重放占位、取消、审计）；适配器自身不校验授权、不绕过硬风险策略、不建立第二套入口。
 */
public interface ExecutionAdapter {

    /** 适配器名称（写入 Trace/Audit，测试用于证明实际调用的适配器） */
    String name();

    /** 对应策略（native / semantic / vision / recovery） */
    String strategy();

    /** 执行（可能抛出派发异常，由 AgentRuntime 按「派发可能已产生副作用」处理） */
    AdapterResult execute(AdapterContext ctx) throws Exception;
}
