package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P4 自适应执行策略单测（纯 JVM）：
 * 覆盖 native/semantic/vision/recovery 选择规则、动作分类、包名校验、
 * 恢复预算（最大次数/deadline 拒绝/禁止无限切模式/成功清零）、决策 JSON 与步级/Trace 记录。
 */
public class ExecutionStrategyTest {

    private static ExecutionStrategySelector.Context ctx(String type) {
        ExecutionStrategySelector.Context c = new ExecutionStrategySelector.Context();
        c.actionType = type;
        return c;
    }

    @Test
    public void p4_nativeActionsSelectedFirst() throws Exception {
        ExecutionStrategySelector.Context c = ctx("wait_until");
        c.a11yConnected = true;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.NATIVE, d.strategy);
        assertTrue(d.allowed);

        assertEquals(ExecutionStrategySelector.NATIVE,
                ExecutionStrategySelector.select(ctx("press_back")).strategy);
        assertEquals(ExecutionStrategySelector.NATIVE,
                ExecutionStrategySelector.select(ctx("capture_screen")).strategy);
        assertEquals(ExecutionStrategySelector.NATIVE,
                ExecutionStrategySelector.select(ctx("request_confirmation")).strategy);

        // launch_app：包名合法 → native 系统 Intent
        ExecutionStrategySelector.Context la = ctx("launch_app");
        la.args = new JSONObject().put("package", "com.android.settings");
        ExecutionStrategySelector.Decision d2 = ExecutionStrategySelector.select(la);
        assertEquals(ExecutionStrategySelector.NATIVE, d2.strategy);
        assertEquals(true, d2.allowed);
        assertTrue(d2.reason.contains("com.android.settings"));
    }

    @Test
    public void p4_launchAppInvalidPackageFallsBackNotNative() throws Exception {
        for (String bad : new String[]{"", "com..bad", "with space", "http://x", "123abc"}) {
            ExecutionStrategySelector.Context c = ctx("launch_app");
            c.args = new JSONObject().put("package", bad);
            ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
            assertFalse("非法包名不走 native: " + bad, ExecutionStrategySelector.NATIVE.equals(d.strategy));
            assertEquals(ExecutionStrategySelector.SEMANTIC, d.strategy);
        }
        ExecutionStrategySelector.Context missing = ctx("launch_app");
        assertEquals(ExecutionStrategySelector.SEMANTIC,
                ExecutionStrategySelector.select(missing).strategy);
        assertFalse(ExecutionStrategySelector.isValidPackage(null));
        assertFalse(ExecutionStrategySelector.isValidPackage("a/b"));
    }

    @Test
    public void p4_semanticPreferredWhenA11yTreeAvailable() {
        ExecutionStrategySelector.Context c = ctx("click_node");
        c.a11yConnected = true;
        c.treeEmpty = false;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.SEMANTIC, d.strategy);
        assertTrue(d.allowed);

        for (String t : new String[]{"long_click_node", "find_node", "tap", "input_text", "scroll", "swipe"}) {
            ExecutionStrategySelector.Context cc = ctx(t);
            cc.a11yConnected = true;
            cc.treeEmpty = false;
            assertEquals(t, ExecutionStrategySelector.SEMANTIC,
                    ExecutionStrategySelector.select(cc).strategy);
        }
    }

    @Test
    public void p4_visionOnlyWhenSemanticUnavailable() {
        // 控件树为空且 OCR 可用 → 升级 vision（不每步调用视觉模型，仅语义不足时）
        ExecutionStrategySelector.Context c = ctx("click_node");
        c.a11yConnected = true;
        c.treeEmpty = true;
        c.ocrAvailable = true;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.VISION, d.strategy);
        assertTrue(d.allowed);
        assertTrue(d.reason.contains("OCR"));

        // 无障碍断连、控件树为空（Canvas / 屏蔽无障碍）→ vision
        ExecutionStrategySelector.Context c2 = ctx("input_text");
        c2.a11yConnected = false;
        c2.treeEmpty = true;
        c2.ocrAvailable = false;
        ExecutionStrategySelector.Decision d2 = ExecutionStrategySelector.select(c2);
        assertEquals(ExecutionStrategySelector.VISION, d2.strategy);
        assertTrue(d2.allowed);

        // 坐标类动作在无语义无 OCR 时仍允许坐标兜底
        ExecutionStrategySelector.Context c3 = ctx("tap");
        c3.a11yConnected = false;
        c3.treeEmpty = true;
        assertEquals(ExecutionStrategySelector.VISION,
                ExecutionStrategySelector.select(c3).strategy);
    }

    @Test
    public void p4_recoveryWithinBudgetAllowed() {
        ExecutionStrategySelector.Context c = ctx("click_node");
        c.failureKind = "REPLAN_REQUIRED";
        c.recoveryCount = 0;
        c.maxRecoveries = 3;
        c.remainingMs = 5000;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.RECOVERY, d.strategy);
        assertTrue(d.allowed);
        assertTrue(d.reason.contains("REPLAN_REQUIRED"));
        assertTrue(d.reason.contains("1/3"));

        c.recoveryCount = 2;
        ExecutionStrategySelector.Decision d2 = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.RECOVERY, d2.strategy);
        assertTrue(d2.allowed);
        assertTrue(d2.reason.contains("3/3"));
    }

    @Test
    public void p4_recoveryDeniedWhenBudgetExhausted() {
        ExecutionStrategySelector.Context c = ctx("click_node");
        c.failureKind = "POSTCONDITION_FAILED";
        c.recoveryCount = 3;
        c.maxRecoveries = 3;
        c.remainingMs = 5000;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertEquals(ExecutionStrategySelector.RECOVERY, d.strategy);
        assertFalse(d.allowed);
        assertTrue(d.reason.contains("上限"));
        assertTrue(d.reason.contains("POSTCONDITION_FAILED"));

        // max=0 也不允许任何恢复
        c.recoveryCount = 0;
        c.maxRecoveries = 0;
        assertFalse(ExecutionStrategySelector.select(c).allowed);
    }

    @Test
    public void p4_recoveryDeniedWhenDeadlineExceeded() {
        ExecutionStrategySelector.Context c = ctx("click_node");
        c.failureKind = "REPLAN_REQUIRED";
        c.recoveryCount = 0;
        c.maxRecoveries = 3;
        c.remainingMs = 0;
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        assertFalse(d.allowed);
        assertTrue(d.reason.contains("deadline"));

        c.remainingMs = -5;
        assertFalse(ExecutionStrategySelector.select(c).allowed);

        // 无 deadline（Long.MAX_VALUE）不因时间被拒
        c.remainingMs = Long.MAX_VALUE;
        assertTrue(ExecutionStrategySelector.select(c).allowed);
    }

    @Test
    public void p4_singleFailureDoesNotRotateStrategies() {
        // 同一页面状态重复选择结果稳定：不会因一次失败自动在 native/semantic/vision 间轮换
        ExecutionStrategySelector.Context c = ctx("click_node");
        c.a11yConnected = true;
        c.treeEmpty = false;
        String first = ExecutionStrategySelector.select(c).strategy;
        for (int i = 0; i < 5; i++) {
            assertEquals(first, ExecutionStrategySelector.select(c).strategy);
        }
        // 副作用动作在恢复决策中仅作保护输入，策略仍为 recovery（授权不降级由 AgentRuntime 负责）
        ExecutionStrategySelector.Context rc = ctx("input_text");
        rc.failureKind = "UNCERTAIN_SIDE_EFFECT";
        rc.sideEffect = true;
        rc.recoveryCount = 0;
        rc.maxRecoveries = 3;
        rc.remainingMs = 1000;
        ExecutionStrategySelector.Decision rd = ExecutionStrategySelector.select(rc);
        assertEquals(ExecutionStrategySelector.RECOVERY, rd.strategy);
        assertTrue(rd.allowed);
        assertTrue(rd.reason.contains("副作用保护"));
    }

    @Test
    public void p4_actionClassificationHelpers() {
        assertTrue(ExecutionStrategySelector.isNativeAction("launch_app"));
        assertTrue(ExecutionStrategySelector.isNativeAction("wait_until"));
        assertTrue(ExecutionStrategySelector.isNativeAction("capture_screen"));
        assertFalse(ExecutionStrategySelector.isNativeAction("tap"));
        assertFalse(ExecutionStrategySelector.isNativeAction(null));

        assertTrue(ExecutionStrategySelector.isUiAction("click_node"));
        assertTrue(ExecutionStrategySelector.isUiAction("input_text"));
        assertTrue(ExecutionStrategySelector.isUiAction("swipe"));
        assertFalse(ExecutionStrategySelector.isUiAction("launch_app"));
        assertFalse(ExecutionStrategySelector.isUiAction(null));

        assertTrue(ExecutionStrategySelector.isCoordinateAction("tap"));
        assertTrue(ExecutionStrategySelector.isCoordinateAction("swipe"));
        assertFalse(ExecutionStrategySelector.isCoordinateAction("click_node"));
        assertFalse(ExecutionStrategySelector.isCoordinateAction(null));

        // 未归类动作默认语义
        assertEquals(ExecutionStrategySelector.SEMANTIC,
                ExecutionStrategySelector.select(ctx("unknown_action")).strategy);
        // null 上下文安全返回
        ExecutionStrategySelector.Decision nd = ExecutionStrategySelector.select(null);
        assertEquals(ExecutionStrategySelector.SEMANTIC, nd.strategy);
        assertTrue(nd.allowed);
    }

    @Test
    public void p4_recoveryBudgetPerTaskLifecycle() {
        ExecutionStrategySelector.clearAllForTest();
        assertEquals(0, ExecutionStrategySelector.beginTask("task-rb-1"));
        assertEquals(0, ExecutionStrategySelector.recoveryCount("task-rb-1"));
        assertEquals(1, ExecutionStrategySelector.recordRecovery("task-rb-1"));
        assertEquals(2, ExecutionStrategySelector.recordRecovery("task-rb-1"));
        assertEquals(2, ExecutionStrategySelector.beginTask("task-rb-1"));
        assertEquals(ExecutionStrategySelector.DEFAULT_MAX_RECOVERIES,
                ExecutionStrategySelector.maxRecoveries("task-rb-1"));

        // 不同任务互不影响
        assertEquals(0, ExecutionStrategySelector.beginTask("task-rb-2"));
        assertEquals(2, ExecutionStrategySelector.recoveryCount("task-rb-1"));

        // 成功清零
        ExecutionStrategySelector.resetTask("task-rb-1");
        assertEquals(0, ExecutionStrategySelector.recoveryCount("task-rb-1"));
        assertEquals(1, ExecutionStrategySelector.recordRecovery("task-rb-1"));

        // null taskId 安全
        assertEquals(0, ExecutionStrategySelector.beginTask(null));
        assertEquals(0, ExecutionStrategySelector.recordRecovery(null));
        assertEquals(0, ExecutionStrategySelector.recoveryCount(null));
        ExecutionStrategySelector.resetTask(null);
        ExecutionStrategySelector.clearAllForTest();
        assertEquals(0, ExecutionStrategySelector.recoveryCount("task-rb-1"));
    }

    @Test
    public void p4_decisionAndStepJsonExposeStrategy() throws Exception {
        ExecutionStrategySelector.Context c = ctx("launch_app");
        c.args = new JSONObject().put("package", "com.android.settings");
        ExecutionStrategySelector.Decision d = ExecutionStrategySelector.select(c);
        JSONObject j = d.toJson();
        assertEquals(ExecutionStrategySelector.NATIVE, j.optString("strategy"));
        assertEquals(d.reason, j.optString("reason"));
        assertTrue(j.optBoolean("allowed"));

        StepResult sr = new StepResult("a1", "launch_app");
        sr.strategy = d.strategy;
        sr.strategyReason = d.reason;
        JSONObject sj = sr.toJson();
        assertEquals(ExecutionStrategySelector.NATIVE, sj.optString("strategy"));
        assertEquals(d.reason, sj.optString("strategy_reason"));

        TraceRecorder.Step step = new TraceRecorder.Step("a1", "launch_app");
        step.strategy = d.strategy;
        step.strategyReason = d.reason;
        JSONObject tj = step.toJson();
        assertEquals(ExecutionStrategySelector.NATIVE, tj.optString("strategy"));
        assertEquals(d.reason, tj.optString("strategy_reason"));
    }
}
