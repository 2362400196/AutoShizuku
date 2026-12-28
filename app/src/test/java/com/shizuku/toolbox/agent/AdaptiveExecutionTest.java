package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P2 自适应执行适配器接入单测（纯 JVM）：
 * - Native/Semantic/Vision 策略真实路由到对应 Adapter（可证明实际调用）；
 * - failureKind 由真实失败路径填充；
 * - 语义定位失败按规则切换 Vision（只切一次，不无限重试）；
 * - 副作用动作 UNCERTAIN 时 Recovery 先重新感知核实、拒绝自动重派同一动作；
 * - 每任务最大恢复次数与总 deadline 约束，被拒绝返回明确失败/不确定结果；
 * - 策略/适配器/失败类型/恢复结果写入 StepResult 与 Trace。
 */
public class AdaptiveExecutionTest {

    private FakeBudget budget;
    private FakeHooks hooks;

    @Before
    public void setUp() {
        ExecutionStrategySelector.clearAllForTest();
        budget = new FakeBudget();
        hooks = new FakeHooks();
    }

    // ------------------------------------------------------------ 测试替身

    private static final class FakeBudget implements AdapterContext.RecoveryBudget {
        int count;
        int max = ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES;
        int recordCalls;

        FakeBudget(int count, int max) {
            this.count = count;
            this.max = max;
        }

        FakeBudget() {
        }

        @Override
        public int recoveryCount(String taskId) {
            return count;
        }

        @Override
        public int maxRecoveries(String taskId) {
            return max;
        }

        @Override
        public int recordRecovery(String taskId) {
            recordCalls++;
            count++;
            return count;
        }
    }

    private static final class FakeHooks implements AdaptiveExecutionController.Hooks {
        final List<AgentModels.Action> dispatched = new ArrayList<>();
        final List<AgentModels.Action> aboutToDispatch = new ArrayList<>();
        final List<Integer> backoffs = new ArrayList<>();
        int probeCalls;
        int beforeAttemptCalls;
        boolean claimOk = true;
        boolean cancelled;
        int[] locateResult;
        RecoveryState probe = null;
        DispatchBehavior behavior;

        interface DispatchBehavior {
            ActionDispatcher.DispatchResult onDispatch(int callIndex, AgentModels.Action action);
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean beforeAttempt(int attempt) {
            beforeAttemptCalls++;
            return claimOk;
        }

        @Override
        public void onAboutToDispatch(AgentModels.Action action) {
            aboutToDispatch.add(action);
        }

        @Override
        public void onDispatched(AgentModels.Action action, ActionDispatcher.DispatchResult dr) {
        }

        @Override
        public void backoff(int ms) {
            backoffs.add(ms);
        }

        @Override
        public ActionDispatcher.DispatchResult dispatch(AgentModels.Action action) {
            dispatched.add(action);
            int idx = dispatched.size();
            if (behavior != null) {
                return behavior.onDispatch(idx, action);
            }
            return result(ActionDispatcher.S_SUCCESS);
        }

        @Override
        public int[] locateByText(String text, boolean contains) {
            return locateResult;
        }

        @Override
        public RecoveryState probeState() {
            probeCalls++;
            if (probe != null) {
                return probe;
            }
            RecoveryState st = new RecoveryState();
            st.available = true;
            st.stateVersion = 7;
            st.foregroundPackage = "com.android.settings";
            st.a11yConnected = true;
            st.treeEmpty = false;
            st.ocrAvailable = true;
            return st;
        }
    }

    private static ActionDispatcher.DispatchResult result(String status) {
        ActionDispatcher.DispatchResult r = new ActionDispatcher.DispatchResult();
        r.status = status;
        return r;
    }

    private static ActionDispatcher.DispatchResult result(String status, String effectStatus) {
        ActionDispatcher.DispatchResult r = new ActionDispatcher.DispatchResult();
        r.status = status;
        r.effectStatus = effectStatus;
        return r;
    }

    private static AgentModels.Action action(String id, String type) {
        AgentModels.Action a = new AgentModels.Action();
        a.id = id;
        a.type = type;
        a.args = new JSONObject();
        return a;
    }

    private AdaptiveExecutionController.Request req(AgentModels.Action action, boolean sideEffect) {
        AdaptiveExecutionController.Request r = new AdaptiveExecutionController.Request();
        r.action = action;
        r.sideEffect = sideEffect;
        r.taskId = "task-p2-" + System.nanoTime();
        r.hooks = hooks;
        r.recoveryBudget = budget;
        r.a11yConnected = true;
        r.treeEmpty = false;
        r.ocrAvailable = false;
        return r;
    }

    // ------------------------------------------------------------ 策略 → 适配器真实路由

    @Test
    public void p2_nativeStrategyRoutesToNativeAdapter() throws Exception {
        AgentModels.Action a = action("a1", "press_back");
        AdaptiveExecutionController.Request r = req(a, false);
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(ExecutionStrategySelector.NATIVE, res.strategy);
        assertEquals(NativeActionAdapter.NAME, res.adapterName);
        assertTrue(res.decisions.get(0).strategy.equals(ExecutionStrategySelector.NATIVE));
        assertEquals(NativeActionAdapter.NAME, res.decisions.get(0).adapterName);
        assertEquals(1, hooks.dispatched.size());
        assertEquals("press_back", hooks.dispatched.get(0).type);
        assertEquals(1, hooks.beforeAttemptCalls);
        assertEquals(ActionDispatcher.S_SUCCESS, res.dispatchResult.status);
    }

    @Test
    public void p2_launchAppInvalidPackageDoesNotEnterNativeAdapter() throws Exception {
        AgentModels.Action a = action("a1", "launch_app");
        a.args = new JSONObject().put("package", "bad package!");
        AdaptiveExecutionController.Request r = req(a, false);
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(ExecutionStrategySelector.SEMANTIC, res.strategy);
        assertEquals(SemanticActionAdapter.NAME, res.adapterName);
        assertEquals(1, hooks.dispatched.size());

        // 纵深防御：即使直接调用 NativeActionAdapter 也不会用非法包名走系统 Intent
        AdapterContext ctx = new AdapterContext();
        ctx.action = a;
        ctx.dispatch = act -> {
            throw new AssertionError("非法包名不得调用派发端口");
        };
        AdapterResult nr = new NativeActionAdapter().execute(ctx);
        assertFalse(nr.dispatched);
        assertEquals(ActionDispatcher.S_PRECONDITION_FAILED, nr.dispatchResult.status);
        assertEquals(NativeActionAdapter.NAME, nr.adapterName);
    }

    @Test
    public void p2_semanticStrategyRoutesToSemanticAdapter() throws Exception {
        AgentModels.Action a = action("a1", "click_node");
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = "设置";
        a.selector = sel;
        AdaptiveExecutionController.Request r = req(a, false);
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(ExecutionStrategySelector.SEMANTIC, res.strategy);
        assertEquals(SemanticActionAdapter.NAME, res.adapterName);
        assertEquals(SemanticActionAdapter.NAME, res.decisions.get(0).adapterName);
        assertEquals(1, hooks.dispatched.size());
        assertEquals("设置", hooks.dispatched.get(0).selector.text);
    }

    @Test
    public void p2_visionStrategyRoutesToVisionAdapter() throws Exception {
        AgentModels.Action a = action("a1", "tap");
        a.args = new JSONObject().put("x", 300).put("y", 400);
        AdaptiveExecutionController.Request r = req(a, false);
        r.a11yConnected = false;
        r.treeEmpty = true;
        r.ocrAvailable = false;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(ExecutionStrategySelector.VISION, res.strategy);
        assertEquals(VisionActionAdapter.NAME, res.adapterName);
        assertEquals(1, hooks.dispatched.size());
        assertEquals("tap", hooks.dispatched.get(0).type);
        assertEquals(300, hooks.dispatched.get(0).argInt("x", -1));
    }

    @Test
    public void p2_visionAdapterConvertsClickNodeTextToTapByOcr() throws Exception {
        AgentModels.Action a = action("a1", "click_node");
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = "搜索";
        a.selector = sel;
        hooks.locateResult = new int[]{120, 480};
        AdaptiveExecutionController.Request r = req(a, false);
        r.a11yConnected = true;
        r.treeEmpty = true;   // 控件树为空（屏蔽无障碍）→ vision
        r.ocrAvailable = true;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(ExecutionStrategySelector.VISION, res.strategy);
        assertEquals(VisionActionAdapter.NAME, res.adapterName);
        assertEquals(1, hooks.dispatched.size());
        AgentModels.Action executed = hooks.dispatched.get(0);
        assertEquals("tap", executed.type);
        assertEquals(120, executed.argInt("x", -1));
        assertEquals(480, executed.argInt("y", -1));
        assertEquals("a1", executed.id);
        assertEquals("tap", res.executedAction.type);
        assertEquals(ActionDispatcher.S_SUCCESS, res.dispatchResult.status);
        assertFalse(res.recoveryAttempted);
    }

    @Test
    public void p2_visionFindNodeReturnsOcrCoordinatesWithoutDispatch() throws Exception {
        AgentModels.Action a = action("a1", "find_node");
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = "蓝牙";
        a.selector = sel;
        hooks.locateResult = new int[]{200, 900};
        AdaptiveExecutionController.Request r = req(a, false);
        r.a11yConnected = false;
        r.treeEmpty = true;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(VisionActionAdapter.NAME, res.adapterName);
        assertEquals(0, hooks.dispatched.size());
        assertEquals(ActionDispatcher.S_SUCCESS, res.dispatchResult.status);
        assertEquals(200, res.dispatchResult.resolvedTarget.optInt("center_x", -1));
        assertEquals(900, res.dispatchResult.resolvedTarget.optInt("center_y", -1));
    }

    @Test
    public void p2_registryOverrideProvesActualAdapterInvocation() throws Exception {
        final AtomicInteger customCalls = new AtomicInteger();
        final AtomicInteger nativeCalls = new AtomicInteger();
        ExecutionAdapterRegistry custom = new ExecutionAdapterRegistry();
        custom.register(new ExecutionAdapter() {
            @Override
            public String name() {
                return "RecordingSemantic";
            }

            @Override
            public String strategy() {
                return ExecutionStrategySelector.SEMANTIC;
            }

            @Override
            public AdapterResult execute(AdapterContext ctx) {
                customCalls.incrementAndGet();
                AdapterResult ar = new AdapterResult(strategy(), name());
                ar.dispatchResult = result(ActionDispatcher.S_SUCCESS);
                ar.dispatched = true;
                ar.executedAction = ctx.action;
                return ar;
            }
        });
        custom.register(new ExecutionAdapter() {
            @Override
            public String name() {
                return "RecordingNative";
            }

            @Override
            public String strategy() {
                return ExecutionStrategySelector.NATIVE;
            }

            @Override
            public AdapterResult execute(AdapterContext ctx) {
                nativeCalls.incrementAndGet();
                AdapterResult ar = new AdapterResult(strategy(), name());
                ar.dispatchResult = result(ActionDispatcher.S_SUCCESS);
                return ar;
            }
        });
        AgentModels.Action a = action("a1", "click_node");
        AdaptiveExecutionController.Request r = req(a, false);
        r.registry = custom;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(1, customCalls.get());
        assertEquals(0, nativeCalls.get());
        assertEquals("RecordingSemantic", res.adapterName);
        assertEquals(0, hooks.dispatched.size()); // 自定义适配器未调用默认端口，证明确实走了注入的 Adapter
    }

    @Test
    public void p2_registryFallbackAndFailClosed() {
        ExecutionAdapterRegistry reg = new ExecutionAdapterRegistry();
        for (String s : new String[]{ExecutionStrategySelector.NATIVE, ExecutionStrategySelector.SEMANTIC,
                ExecutionStrategySelector.VISION, ExecutionStrategySelector.RECOVERY}) {
            assertTrue(reg.supports(s));
        }
        assertEquals(SemanticActionAdapter.NAME, reg.adapterFor("unknown-strategy").name());
        assertEquals(SemanticActionAdapter.NAME, reg.adapterFor(null).name());
        assertEquals(4, reg.strategies().size());

        // 默认实例稳定性（单例）
        assertNotNull(ExecutionAdapterRegistry.defaultRegistry());
        assertTrue(ExecutionAdapterRegistry.defaultRegistry() == ExecutionAdapterRegistry.defaultRegistry());
    }

    // ------------------------------------------------------------ 语义定位失败 → Vision 切换（不无限重试）

    @Test
    public void p2_selectorLocateFailureSwitchesToVisionWhenPreviousSemantic() {
        ExecutionStrategySelector.Context c = new ExecutionStrategySelector.Context();
        c.actionType = "click_node";
        c.a11yConnected = true;
        c.treeEmpty = false;
        c.failureKind = "TARGET_NOT_FOUND";
        c.previousStrategy = ExecutionStrategySelector.SEMANTIC;
        c.remainingMs = 5000;
        c.recoveryCount = 0;
        c.maxRecoveries = 3;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.VISION, d.strategy);
        assertTrue(d.allowed);
        assertTrue(d.reason.contains("切换 Vision"));

        // 上一策略已是 vision：不再无限切换回 vision，而是进入 Recovery（受预算/deadline 约束）
        c.previousStrategy = ExecutionStrategySelector.VISION;
        ExecutionStrategySelector.Decision d2 = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.RECOVERY, d2.strategy);
        assertTrue(d2.allowed);

        // deadline 到期：不切换，明确拒绝
        c.previousStrategy = ExecutionStrategySelector.SEMANTIC;
        c.remainingMs = 0;
        ExecutionStrategySelector.Decision d3 = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.RECOVERY, d3.strategy);
        assertFalse(d3.allowed);
        assertTrue(d3.reason.contains("deadline"));

        // report_confirmation 等非 UI 动作不因定位失败切 vision
        c.actionType = "wait_until";
        c.remainingMs = 5000;
        assertEquals(ExecutionStrategySelector.RECOVERY,
                ExecutionStrategySelector.select(c).strategy);

        assertTrue(ExecutionStrategySelector.isLocateFailure("TARGET_NOT_FOUND"));
        assertTrue(ExecutionStrategySelector.isLocateFailure("AMBIGUOUS_MATCH"));
        assertFalse(ExecutionStrategySelector.isLocateFailure("FAILED"));
        assertFalse(ExecutionStrategySelector.isLocateFailure(null));
    }

    @Test
    public void p2_semanticLocateFailureSwitchesToVisionOnceThenSucceeds() throws Exception {
        AgentModels.Action a = action("a1", "click_node");
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = "搜索";
        a.selector = sel;
        hooks.locateResult = new int[]{50, 60};
        hooks.behavior = (idx, action) -> {
            if (idx == 1) {
                // 语义路径：控件定位失败（真实失败路径）
                ActionDispatcher.DispatchResult r = result(ActionDispatcher.S_TARGET_NOT_FOUND);
                r.error = "没有匹配的可见节点";
                return r;
            }
            // 视觉路径：转换后的坐标 tap 成功
            return result(ActionDispatcher.S_SUCCESS);
        };
        AdaptiveExecutionController.Request r = req(a, false);
        r.a11yConnected = true;
        r.treeEmpty = false;
        r.ocrAvailable = true;
        r.maxAttempts = 1;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(2, hooks.dispatched.size());
        assertEquals("click_node", hooks.dispatched.get(0).type); // semantic 原始语义动作
        assertEquals("tap", hooks.dispatched.get(1).type);         // vision 改写后的坐标动作
        assertEquals(2, res.decisions.size());
        assertEquals(ExecutionStrategySelector.SEMANTIC, res.decisions.get(0).strategy);
        assertEquals(SemanticActionAdapter.NAME, res.decisions.get(0).adapterName);
        assertEquals(ExecutionStrategySelector.VISION, res.decisions.get(1).strategy);
        assertEquals(VisionActionAdapter.NAME, res.decisions.get(1).adapterName);
        assertEquals("TARGET_NOT_FOUND", res.decisions.get(0).failureKind);
        assertEquals(ExecutionStrategySelector.VISION, res.strategy);
        assertEquals(VisionActionAdapter.NAME, res.adapterName);
        assertEquals(ActionDispatcher.S_SUCCESS, res.dispatchResult.status);
        assertEquals(2, res.attempts);
    }

    @Test
    public void p2_semanticThenVisionLocateFailureStopsWithReplanNoInfiniteRetry() throws Exception {
        AgentModels.Action a = action("a1", "click_node");
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = "不存在的文本";
        a.selector = sel;
        hooks.locateResult = null; // OCR 也定位不到
        hooks.behavior = (idx, action) -> {
            ActionDispatcher.DispatchResult r = result(ActionDispatcher.S_TARGET_NOT_FOUND);
            r.error = "未找到目标";
            return r;
        };
        AdaptiveExecutionController.Request r = req(a, false);
        r.a11yConnected = true;
        r.treeEmpty = false;
        r.ocrAvailable = true;
        r.maxAttempts = 3;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        // 语义一次 + 视觉一次（视觉 OCR 未命中，不再重派动作），随后 Recovery 只重新感知并请求重规划
        assertEquals(2, hooks.aboutToDispatch.size());
        assertEquals(1, hooks.dispatched.size()); // 只有语义路径真正调用了派发端口（视觉 OCR 未命中直接返回 TARGET_NOT_FOUND）
        assertEquals(2, res.attempts);
        assertEquals(3, res.decisions.size());
        assertEquals(ExecutionStrategySelector.SEMANTIC, res.decisions.get(0).strategy);
        assertEquals(ExecutionStrategySelector.VISION, res.decisions.get(1).strategy);
        assertEquals(VisionActionAdapter.NAME, res.decisions.get(1).adapterName);
        assertEquals(ExecutionStrategySelector.RECOVERY, res.decisions.get(2).strategy);
        assertEquals(RecoveryCoordinator.NAME, res.decisions.get(2).adapterName);
        assertEquals("TARGET_NOT_FOUND", res.failureKind);
        assertTrue(res.recoveryAttempted);
        assertTrue(res.recoveryAllowed);    // 允许重新感知并消耗恢复预算
        assertTrue(res.replanRequired);     // 但不再自动重派同一动作：交回 Planner 重规划
        assertEquals(RecoveryCoordinator.REPLAN_REQUIRED, res.recoveryResult);
        assertTrue(hooks.probeCalls >= 1); // Recovery 先重新感知核实
        assertEquals(1, budget.count);      // 允许恢复并重新感知后消耗一次任务级恢复预算
        assertEquals(ActionDispatcher.S_TARGET_NOT_FOUND, res.dispatchResult.status);
    }

    // ------------------------------------------------------------ 副作用 UNCERTAIN 不自动重派

    @Test
    public void p2_uncertainSideEffectTimeoutBlockedByRecoveryNoRedispatch() throws Exception {
        AgentModels.Action a = action("a1", "input_text");
        a.args = new JSONObject().put("text", "hello");
        a.retry.maxAttempts = 3;
        hooks.behavior = (idx, action) -> result(ActionDispatcher.S_TIMEOUT);
        AdaptiveExecutionController.Request r = req(a, true);
        r.maxAttempts = 3;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        // 副作用动作强制不自动重试（retry 被压到 1 次）+ 超时显式 UNCERTAIN
        assertTrue(res.retryCapped);
        assertEquals(1, hooks.dispatched.size());
        assertEquals(1, res.attempts);
        assertEquals(ActionDispatcher.EFFECT_UNCERTAIN, res.dispatchResult.effectStatus);
        assertTrue(res.recoveryAttempted);
        assertTrue(res.blockedUncertainSideEffect);
        assertFalse(res.recoveryAllowed);
        assertTrue(res.replanRequired);
        assertEquals(RecoveryCoordinator.BLOCKED_UNCERTAIN_SIDE_EFFECT, res.recoveryResult);
        assertTrue(hooks.probeCalls >= 1);   // 先重新感知核实
        assertEquals(0, budget.count);       // 拒绝自动重派不消耗恢复预算
        assertTrue(res.recoveryDetail.contains("禁止自动重新派发"));
        assertEquals("UNCERTAIN", res.failureKind);
    }

    @Test
    public void p2_uncertainEffectSuccessSideEffectNeverRedispatched() throws Exception {
        AgentModels.Action a = action("a1", "click_node");
        a.selector = new AgentModels.Selector();
        a.selector.text = "发送";
        hooks.behavior = (idx, action) -> result(ActionDispatcher.S_SUCCESS,
                ActionDispatcher.EFFECT_UNCERTAIN);
        AdaptiveExecutionController.Request r = req(a, true);
        r.maxAttempts = 3;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(1, hooks.dispatched.size());
        assertEquals(1, res.attempts);
        assertEquals(ActionDispatcher.S_SUCCESS, res.dispatchResult.status);
        assertEquals(ActionDispatcher.EFFECT_UNCERTAIN, res.dispatchResult.effectStatus);
        assertFalse(res.recoveryAttempted);
    }

    @Test
    public void p2_nonSideEffectFailedRecoveryProbesThenRetriesWithinBudget() throws Exception {
        AgentModels.Action a = action("a1", "tap");
        a.args = new JSONObject().put("x", 10).put("y", 20);
        hooks.behavior = (idx, action) -> idx == 1
                ? result(ActionDispatcher.S_FAILED)
                : result(ActionDispatcher.S_SUCCESS);
        AdaptiveExecutionController.Request r = req(a, false);
        r.maxAttempts = 2;
        r.a11yConnected = true;
        r.treeEmpty = false;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(2, hooks.dispatched.size());
        assertEquals(2, res.attempts);
        assertTrue(res.recoveryAttempted);
        assertTrue(res.recoveryAllowed);
        assertEquals(RecoveryCoordinator.RECOVERED, res.recoveryResult);
        assertEquals(1, res.recoveryCount);
        assertEquals(1, budget.count);
        assertEquals(1, hooks.probeCalls); // 重试前先重新感知
        assertEquals(ActionDispatcher.S_SUCCESS, res.dispatchResult.status);
        // 决策序列：semantic 失败 → recovery(重新感知) → 恢复后重新选择策略成功
        assertEquals(3, res.decisions.size());
        assertEquals(ExecutionStrategySelector.RECOVERY, res.decisions.get(1).strategy);
        assertEquals(RecoveryCoordinator.NAME, res.decisions.get(1).adapterName);
        assertEquals(RecoveryCoordinator.RECOVERED, res.decisions.get(1).outcome);
    }

    // ------------------------------------------------------------ 恢复预算 / deadline 明确拒绝

    @Test
    public void p2_recoveryLimitExceededReturnsExplicitDeniedResult() throws Exception {
        budget = new FakeBudget(3, 3); // 已用尽 3/3
        AgentModels.Action a = action("a1", "tap");
        a.args = new JSONObject().put("x", 10).put("y", 20);
        hooks.behavior = (idx, action) -> result(ActionDispatcher.S_FAILED);
        AdaptiveExecutionController.Request r = req(a, false);
        r.maxAttempts = 3;
        r.a11yConnected = true;
        r.treeEmpty = false;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(1, hooks.dispatched.size()); // 达上限后不再重派
        assertEquals(1, res.attempts);
        assertTrue(res.recoveryAttempted);
        assertFalse(res.recoveryAllowed);
        assertTrue(res.recoveryDenied);
        assertTrue(res.replanRequired);
        assertEquals(RecoveryCoordinator.DENIED_LIMIT, res.recoveryResult);
        assertTrue(res.recoveryDetail.contains("上限"));
        assertEquals("FAILED", res.failureKind);
        assertEquals(ActionDispatcher.S_FAILED, res.dispatchResult.status);
        assertEquals(3, budget.count);
        assertEquals(0, budget.recordCalls);
        assertEquals(ExecutionStrategySelector.RECOVERY, res.decisions.get(1).strategy);
        assertFalse(res.decisions.get(1).allowed);
    }

    @Test
    public void p2_recoveryDeadlineExceededReturnsExplicitDeniedResult() throws Exception {
        budget = new FakeBudget(0, 3);
        AgentModels.Action a = action("a1", "tap");
        a.args = new JSONObject().put("x", 10).put("y", 20);
        AdaptiveExecutionController.Request r = req(a, false);
        r.maxAttempts = 3;
        r.a11yConnected = true;
        r.treeEmpty = false;
        // 第一次派发时 deadline 未到；失败后剩余时间归零
        final int[] remain = {5000};
        r.remainingMs = () -> remain[0];
        hooks.behavior = (idx, action) -> {
            remain[0] = 0;
            return result(ActionDispatcher.S_FAILED);
        };
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(1, hooks.dispatched.size());
        assertTrue(res.recoveryDenied);
        assertEquals(RecoveryCoordinator.DENIED_DEADLINE, res.recoveryResult);
        assertTrue(res.recoveryDetail.contains("deadline"));
        assertEquals(0, budget.count);
        assertEquals(0, budget.recordCalls);
        assertEquals(ActionDispatcher.S_FAILED, res.dispatchResult.status);
    }

    @Test
    public void p2_recoveryProbeUnavailableRefusesRetryExplicitly() throws Exception {
        AgentModels.Action a = action("a1", "tap");
        hooks.behavior = (idx, action) -> result(ActionDispatcher.S_FAILED);
        RecoveryState unavailable = new RecoveryState();
        unavailable.available = false;
        unavailable.detail = "感知源断开";
        hooks.probe = unavailable;
        AdaptiveExecutionController.Request r = req(a, false);
        r.maxAttempts = 3;
        r.a11yConnected = true;
        r.treeEmpty = false;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertEquals(1, hooks.dispatched.size());
        assertFalse(res.recoveryAllowed);
        assertTrue(res.recoveryDenied);
        assertTrue(res.replanRequired);
        assertEquals(RecoveryCoordinator.PROBE_UNAVAILABLE, res.recoveryResult);
        assertEquals(0, budget.count);
        assertEquals(0, budget.recordCalls);
    }

    @Test
    public void p2_recoveryDecisionOnVerifyFailureReperceivesAndReplans() throws Exception {
        AdapterContext ctx = new AdapterContext();
        ctx.taskId = "task-verify-recovery";
        ctx.failureKind = "POSTCONDITION_FAILED";
        ctx.sideEffect = true;
        ctx.decisionAllowed = true;
        ctx.allowSameActionRetry = false;
        ctx.remainingMs = 5000;
        ctx.recoveryProbe = () -> {
            RecoveryState st = new RecoveryState();
            st.available = true;
            st.stateVersion = 11;
            st.foregroundPackage = "com.android.settings";
            return st;
        };
        ctx.recoveryBudget = budget;
        AdapterResult rr = new RecoveryCoordinator().execute(ctx);
        assertTrue(rr.recoveryAttempted);
        assertEquals(RecoveryCoordinator.NAME, rr.adapterName);
        assertFalse(rr.dispatched);
        assertTrue(rr.recoveryAllowed);
        assertTrue(rr.replanRequired);
        assertEquals(RecoveryCoordinator.REPLAN_REQUIRED, rr.recoveryResult);
        assertEquals(1, budget.count);
        assertNotNull(rr.probedState);
        assertEquals(11, rr.probedState.stateVersion);

        // 同 failureKind 若为副作用且效果不确定：即便 decisionAllowed 也拒绝自动重派
        AdapterContext ctx2 = new AdapterContext();
        ctx2.taskId = "task-verify-recovery";
        ctx2.failureKind = "UNCERTAIN";
        ctx2.sideEffect = true;
        ctx2.priorEffectUncertain = true;
        ctx2.decisionAllowed = true;
        ctx2.recoveryProbe = ctx.recoveryProbe;
        ctx2.recoveryBudget = budget;
        AdapterResult rr2 = new RecoveryCoordinator().execute(ctx2);
        assertTrue(rr2.blockedUncertainSideEffect);
        assertFalse(rr2.recoveryAllowed);
        assertEquals(RecoveryCoordinator.BLOCKED_UNCERTAIN_SIDE_EFFECT, rr2.recoveryResult);
    }

    // ------------------------------------------------------------ 占位/取消边界

    @Test
    public void p2_claimLostStopsWithoutDispatch() throws Exception {
        hooks.claimOk = false;
        AgentModels.Action a = action("a1", "tap");
        AdaptiveExecutionController.Request r = req(a, false);
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        assertTrue(res.claimLost);
        assertEquals(0, hooks.dispatched.size());
        assertEquals(0, res.attempts);
        assertNull(res.dispatchResult);
    }

    @Test
    public void p2_cancelledBeforeDispatchDoesNothing() throws Exception {
        hooks.cancelled = true;
        AgentModels.Action a = action("a1", "tap");
        AdaptiveExecutionController.Request r = req(a, false);
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);
        assertEquals(0, hooks.dispatched.size());
        assertNull(res.dispatchResult);
    }

    // ------------------------------------------------------------ Step/Trace 记录

    @Test
    public void p2_stepAndTraceRecordAdapterFailureKindAndRecoveryResult() throws Exception {
        AgentModels.Action a = action("a1", "click_node");
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = "设置";
        a.selector = sel;
        hooks.behavior = (idx, action) -> {
            ActionDispatcher.DispatchResult r = result(ActionDispatcher.S_TARGET_NOT_FOUND);
            r.error = "节点不存在";
            return r;
        };
        AdaptiveExecutionController.Request r = req(a, false);
        r.a11yConnected = true;
        r.treeEmpty = false;
        r.ocrAvailable = true;
        AdaptiveExecutionController.Result res = new AdaptiveExecutionController().execute(r);

        StepResult sr = new StepResult("a1", "click_node");
        sr.strategy = res.strategy;
        sr.strategyReason = res.strategyReason;
        sr.adapter = res.adapterName;
        sr.failureKind = res.failureKind;
        sr.recoveryResult = res.recoveryResult;
        sr.recoveryCount = res.recoveryCount;
        JSONObject sj = sr.toJson();
        assertEquals(ExecutionStrategySelector.RECOVERY, sj.optString("strategy"));
        assertEquals(RecoveryCoordinator.NAME, sj.optString("adapter"));
        assertEquals("TARGET_NOT_FOUND", sj.optString("failure_kind"));
        assertEquals(RecoveryCoordinator.REPLAN_REQUIRED, sj.optString("recovery_result"));

        TraceRecorder.Step step = new TraceRecorder.Step("a1", "click_node");
        step.strategy = res.strategy;
        step.strategyReason = res.strategyReason;
        step.adapter = res.adapterName;
        step.failureKind = res.failureKind;
        step.recoveryResult = res.recoveryResult;
        step.recoveryCount = res.recoveryCount;
        JSONObject tj = step.toJson();
        assertEquals(ExecutionStrategySelector.RECOVERY, tj.optString("strategy"));
        assertEquals(RecoveryCoordinator.NAME, tj.optString("adapter"));
        assertEquals("TARGET_NOT_FOUND", tj.optString("failure_kind"));
        assertEquals(RecoveryCoordinator.REPLAN_REQUIRED, tj.optString("recovery_result"));
        assertTrue(tj.optString("strategy_reason").contains("TARGET_NOT_FOUND"));

        // decisions 序列化包含每次策略/适配器/失败类型/恢复结果
        JSONArray arr = res.decisionsJson();
        assertEquals(res.decisions.size(), arr.length());
        JSONObject last = arr.getJSONObject(arr.length() - 1);
        assertEquals(RecoveryCoordinator.NAME, last.optString("adapter"));
        assertEquals(RecoveryCoordinator.REPLAN_REQUIRED, last.optString("recovery_result"));
    }

    // ------------------------------------------------------------ 并发隔离（P2 任务书：并发测试）

    @Test
    public void p2_concurrentStrategiesRouteToOwnAdaptersWithoutCrosstalk() throws Exception {
        final int rounds = 25;
        final String[] kinds = {"native", "semantic", "vision", "semantic_to_vision", "vision_to_recovery"};
        ExecutorService pool = Executors.newFixedThreadPool(kinds.length);
        final CountDownLatch gate = new CountDownLatch(1);
        List<Future<Void>> futures = new ArrayList<>();
        try {
            for (int k = 0; k < kinds.length; k++) {
                final int kind = k;
                final String kindName = kinds[k];
                futures.add(pool.submit(() -> {
                    gate.await();
                    for (int i = 0; i < rounds; i++) {
                        FakeHooks h = new FakeHooks();
                        FakeBudget b = new FakeBudget();
                        AdaptiveExecutionController.Request r = new AdaptiveExecutionController.Request();
                        r.taskId = "conc-" + kindName + "-" + i;
                        r.hooks = h;
                        r.recoveryBudget = b;
                        r.a11yConnected = true;
                        r.treeEmpty = false;
                        r.ocrAvailable = false;
                        AgentModels.Action a;
                        if (kind == 0) {
                            a = action("n" + i, "press_back");
                            r.action = a;
                            h.behavior = (idx, act) -> result(ActionDispatcher.S_SUCCESS);
                        } else if (kind == 1) {
                            a = action("s" + i, "click_node");
                            a.selector = selector("设置");
                            r.action = a;
                            h.behavior = (idx, act) -> result(ActionDispatcher.S_SUCCESS);
                        } else if (kind == 2) {
                            a = action("v" + i, "click_node");
                            a.selector = selector("设置");
                            r.action = a;
                            r.a11yConnected = false;
                            r.treeEmpty = true;
                            r.ocrAvailable = true;
                            h.locateResult = new int[]{120, 480};
                            h.behavior = (idx, act) -> result(ActionDispatcher.S_SUCCESS);
                        } else if (kind == 3) {
                            a = action("sv" + i, "click_node");
                            a.selector = selector("设置");
                            r.action = a;
                            r.ocrAvailable = true;
                            h.locateResult = new int[]{160, 520};
                            h.behavior = (idx, act) -> idx == 1
                                    ? result(ActionDispatcher.S_TARGET_NOT_FOUND)
                                    : result(ActionDispatcher.S_SUCCESS);
                        } else {
                            a = action("vr" + i, "click_node");
                            a.selector = selector("设置");
                            r.action = a;
                            r.a11yConnected = false;
                            r.treeEmpty = true;
                            r.ocrAvailable = true;
                            h.locateResult = null;
                            h.behavior = (idx, act) -> result(ActionDispatcher.S_TARGET_NOT_FOUND);
                        }
                        AdaptiveExecutionController.Result res =
                                new AdaptiveExecutionController().execute(r);
                        if (kind == 0) {
                            assertEquals(kindName, ExecutionStrategySelector.NATIVE, res.strategy);
                            assertEquals(kindName, NativeActionAdapter.NAME, res.adapterName);
                            assertEquals(kindName, 1, h.dispatched.size());
                            assertEquals(kindName, "press_back", h.dispatched.get(0).type);
                            assertTrue(kindName, b.recordCalls == 0);
                        } else if (kind == 1) {
                            assertEquals(kindName, ExecutionStrategySelector.SEMANTIC, res.strategy);
                            assertEquals(kindName, SemanticActionAdapter.NAME, res.adapterName);
                            assertEquals(kindName, 1, h.dispatched.size());
                            assertEquals(kindName, "click_node", h.dispatched.get(0).type);
                        } else if (kind == 2) {
                            assertEquals(kindName, ExecutionStrategySelector.VISION, res.strategy);
                            assertEquals(kindName, VisionActionAdapter.NAME, res.adapterName);
                            assertEquals(kindName, 1, h.dispatched.size());
                            // Vision 适配器按 OCR 中心坐标改写为 tap 后派发
                            assertEquals(kindName, "tap", h.dispatched.get(0).type);
                            assertEquals(kindName, 120,
                                    h.dispatched.get(0).args.optInt("x", -1));
                            assertEquals(kindName, 480,
                                    h.dispatched.get(0).args.optInt("y", -1));
                        } else if (kind == 3) {
                            // 语义定位失败 → 规则切换到 Vision，改写为 tap 坐标动作成功
                            assertEquals(kindName, ExecutionStrategySelector.VISION, res.strategy);
                            assertEquals(kindName, VisionActionAdapter.NAME, res.adapterName);
                            assertEquals(kindName, "TARGET_NOT_FOUND", res.failureKind);
                            assertEquals(kindName, 2, h.dispatched.size());
                            assertEquals(kindName, "click_node", h.dispatched.get(0).type);
                            assertEquals(kindName, "tap", h.dispatched.get(1).type);
                            assertEquals(kindName, 160,
                                    h.dispatched.get(1).args.optInt("x", -1));
                            assertEquals(kindName, 520,
                                    h.dispatched.get(1).args.optInt("y", -1));
                        } else {
                            // 视觉定位再次失败 → Recovery 重新感知并记账，不自动重派同一动作
                            assertEquals(kindName, ExecutionStrategySelector.RECOVERY, res.strategy);
                            assertEquals(kindName, RecoveryCoordinator.NAME, res.adapterName);
                            assertEquals(kindName, "TARGET_NOT_FOUND", res.failureKind);
                            assertEquals(kindName, RecoveryCoordinator.REPLAN_REQUIRED,
                                    res.recoveryResult);
                            assertTrue(kindName, res.recoveryAllowed);
                            assertEquals(kindName, 1, b.count);
                            assertEquals(kindName, 0, h.dispatched.size());
                        }
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (Future<Void> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void p2_concurrentRealRecoveryBudgetsAreIsolatedPerTask() throws Exception {
        final int threads = 6;
        final int rounds = ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES + 1;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        final CountDownLatch gate = new CountDownLatch(1);
        final AtomicInteger sequential = new AtomicInteger(0);
        List<Future<Void>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                final String taskId = "conc-budget-" + sequential.incrementAndGet();
                futures.add(pool.submit(() -> {
                    gate.await();
                    for (int round = 1; round <= rounds; round++) {
                        FakeHooks h = new FakeHooks();
                        h.locateResult = null;
                        h.behavior = (idx, act) -> result(ActionDispatcher.S_TARGET_NOT_FOUND);
                        AgentModels.Action a = action("b" + round, "click_node");
                        a.selector = selector("目标");
                        AdaptiveExecutionController.Request r = new AdaptiveExecutionController.Request();
                        r.action = a;
                        r.taskId = taskId;
                        r.hooks = h;
                        r.ocrAvailable = true;
                        r.a11yConnected = false;
                        r.treeEmpty = true;
                        r.maxAttempts = 1;
                        // 不设 recoveryBudget：使用默认预算（真实 ExecutionStrategySelector 任务级计数）
                        AdaptiveExecutionController.Result res =
                                new AdaptiveExecutionController().execute(r);
                        if (round <= ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES) {
                            assertTrue(taskId, res.recoveryAllowed);
                            assertEquals(taskId, RecoveryCoordinator.REPLAN_REQUIRED,
                                    res.recoveryResult);
                            assertEquals(taskId, round,
                                    ExecutionStrategySelector.recoveryCount(taskId));
                        } else {
                            assertFalse(taskId, res.recoveryAllowed);
                            assertEquals(taskId, RecoveryCoordinator.DENIED_LIMIT,
                                    res.recoveryResult);
                            assertTrue(taskId, res.recoveryDenied);
                            assertEquals(taskId, ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES,
                                    ExecutionStrategySelector.recoveryCount(taskId));
                        }
                        assertEquals(taskId, 0, h.dispatched.size());
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (Future<Void> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
            // 各任务独立计数（不串扰、不互相消耗）
            for (int t = 1; t <= threads; t++) {
                assertEquals(ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES,
                        ExecutionStrategySelector.recoveryCount("conc-budget-" + t));
            }
        } finally {
            pool.shutdownNow();
            ExecutionStrategySelector.clearAllForTest();
        }
    }

    // ------------------------------------------------------------ 真实组件集成（非替身预算 + 默认注册表）

    @Test
    public void p2_realComponentIntegrationRecoveryBudgetAcrossReplans() throws Exception {
        String taskId = "task-p2-integration";
        ExecutionStrategySelector.beginTask(taskId);
        int allowed = 0;
        for (int round = 1; round <= ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES + 1; round++) {
            FakeHooks h = new FakeHooks();
            h.locateResult = null;
            h.behavior = (idx, act) -> result(ActionDispatcher.S_TARGET_NOT_FOUND);
            AgentModels.Action a = action("i" + round, "click_node");
            a.selector = selector("设置");
            AdaptiveExecutionController.Request r = new AdaptiveExecutionController.Request();
            r.action = a;
            r.taskId = taskId;
            r.hooks = h;
            r.ocrAvailable = true;
            r.a11yConnected = true;
            r.treeEmpty = false;
            r.maxAttempts = 1;
            AdaptiveExecutionController.Result res =
                    new AdaptiveExecutionController().execute(r);
            if (round <= ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES) {
                assertTrue(res.recoveryAllowed);
                assertEquals(RecoveryCoordinator.REPLAN_REQUIRED, res.recoveryResult);
                assertEquals(round, ExecutionStrategySelector.recoveryCount(taskId));
                allowed++;
            } else {
                assertFalse(res.recoveryAllowed);
                assertEquals(RecoveryCoordinator.DENIED_LIMIT, res.recoveryResult);
                assertTrue(res.replanRequired);
                assertEquals(ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES,
                        ExecutionStrategySelector.recoveryCount(taskId));
            }
            // 语义派发 1 次（真实 TARGET_NOT_FOUND）；Vision OCR 未命中不派发、不盲目重试
            assertEquals(1, h.dispatched.size());
            assertEquals("click_node", h.dispatched.get(0).type);
        }
        assertEquals(ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES, allowed);
        ExecutionStrategySelector.resetTask(taskId);
        assertEquals(0, ExecutionStrategySelector.recoveryCount(taskId));
    }

    private static AgentModels.Selector selector(String text) {
        AgentModels.Selector sel = new AgentModels.Selector();
        sel.text = text;
        return sel;
    }
}
