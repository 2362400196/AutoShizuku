package com.shizuku.toolbox.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * APERT Runtime P2：执行适配器注册表（纯 Java，可 JVM 单测）。
 *
 * strategy（native / semantic / vision / recovery）→ ExecutionAdapter 显式注册与解析。
 * 未注册/未知策略安全回退到 semantic 适配器（与 ExecutionStrategySelector 默认策略一致），
 * 绝不因策略缺失而跳过 AgentRuntime 安全边界或静默成功。
 */
public final class ExecutionAdapterRegistry {

    private static volatile ExecutionAdapterRegistry DEFAULT;

    private final Map<String, ExecutionAdapter> byStrategy = new LinkedHashMap<>();

    public ExecutionAdapterRegistry() {
        register(new NativeActionAdapter());
        register(new SemanticActionAdapter());
        register(new VisionActionAdapter());
        register(new RecoveryCoordinator());
    }

    /** 默认注册表（四个适配器各一个无状态实例） */
    public static ExecutionAdapterRegistry defaultRegistry() {
        ExecutionAdapterRegistry d = DEFAULT;
        if (d == null) {
            synchronized (ExecutionAdapterRegistry.class) {
                d = DEFAULT;
                if (d == null) {
                    d = new ExecutionAdapterRegistry();
                    DEFAULT = d;
                }
            }
        }
        return d;
    }

    /** 注册/覆盖策略对应适配器（测试可注入记录型/替身适配器证明路由） */
    public ExecutionAdapterRegistry register(ExecutionAdapter adapter) {
        if (adapter != null && adapter.strategy() != null) {
            byStrategy.put(adapter.strategy(), adapter);
        }
        return this;
    }

    /**
     * 解析策略对应适配器；strategy 为空/未知时回退 semantic 适配器（安全默认）。
     * 返回结果永不为 null：语义适配器缺失时返回一个 fail-closed 适配器（拒绝派发，不静默成功）。
     */
    public ExecutionAdapter adapterFor(String strategy) {
        String s = strategy == null ? "" : strategy;
        ExecutionAdapter a = byStrategy.get(s);
        if (a != null) {
            return a;
        }
        ExecutionAdapter fallback = byStrategy.get(ExecutionStrategySelector.SEMANTIC);
        if (fallback != null) {
            return fallback;
        }
        return FAIL_CLOSED;
    }

    public boolean supports(String strategy) {
        return strategy != null && byStrategy.containsKey(strategy);
    }

    public List<String> strategies() {
        return new ArrayList<>(byStrategy.keySet());
    }

    /** fail-closed 兜底：注册表被清空时也不得让动作静默成功 */
    private static final ExecutionAdapter FAIL_CLOSED = new ExecutionAdapter() {
        @Override
        public String name() {
            return "FailClosedAdapter";
        }

        @Override
        public String strategy() {
            return "unavailable";
        }

        @Override
        public AdapterResult execute(AdapterContext ctx) {
            AdapterResult r = new AdapterResult("unavailable", name());
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_PRECONDITION_FAILED;
            dr.error = "没有可用的执行适配器（fail-closed，拒绝派发）";
            r.dispatchResult = dr;
            r.detail = dr.error;
            return r;
        }
    };
}
