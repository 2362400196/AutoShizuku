package com.shizuku.toolbox.agent;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * APERT Runtime P2：ActionBatchExecutor 单测。
 * 覆盖：顺序执行、前置/后置失败、取消（步前/派发前）、总 deadline、步骤超时、
 * 失败停止、on_failure=continue 后副作用步骤默认阻断、UNCERTAIN 不重试、
 * 步级记录字段、上下文只允许执行一次。
 */
public class ActionBatchExecutorTest {

    private static AgentModels.Action act(String id, String type) {
        AgentModels.Action a = new AgentModels.Action();
        a.id = id;
        a.type = type;
        return a;
    }

    private static List<AgentModels.Action> actions(AgentModels.Action... arr) {
        return new ArrayList<>(Arrays.asList(arr));
    }

    private static BatchExecutionContext ctx() {
        return new BatchExecutionContext("inst-1", "fp-1", "trace-1", 5L);
    }

    /** 可编排的假 driver：记录各阶段调用顺序与步索引 */
    static final class FakeDriver implements ActionBatchExecutor.StepDriver {
        final List<String> calls = new ArrayList<>();
        final Set<String> sideEffect = new HashSet<>();
        final List<Integer> dispatched = new ArrayList<>();
        int prepareStopAt = -1;
        int dispatchStopAt = -1;
        int verifyStopAt = -1;
        boolean continueOnDispatchFail = false;
        boolean dispatchUncertain = false;
        boolean throwOnDispatch = false;
        boolean cancelledAfterPrepare = false;
        boolean markDispatchFlag = false;
        boolean advanceVersion = true;
        Runnable onStep = null;
        String cancelledStatus = "CANCELLED";
        // P0-1：模拟 AgentRuntime 的真实分支
        /** dispatch 显式给出 SUCCEEDED 并返回 CONTINUE（普通成功动作） */
        boolean dispatchExplicitSuccess = false;
        /** 指定步 dispatch 给出 UNCERTAIN 但返回 CONTINUE（效果未核实、等待后置验证） */
        int dispatchUncertainContinueAt = -1;
        /** verify 阶段按 StepVerifyPolicy.noPostcondition 执行（无后置条件分支） */
        boolean useVerifyPolicyNoPostcondition = false;
        /** verify 阶段保留 dispatch 写入的状态并返回 CONTINUE（不收敛、不补成功） */
        boolean verifyPreserveStatus = false;
        /** verify 阶段故意不给出终态（仍为 RUNNING）并返回 CONTINUE */
        boolean verifyLeaveRunning = false;

        @Override
        public ActionBatchExecutor.Flow prepareStep(BatchExecutionContext ctx, int index,
                                                    AgentModels.Action action, StepResult sr) {
            calls.add("prepare:" + index);
            sr.beforeStateVersion = ctx.stateVersion;
            if (index == prepareStopAt) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "PRECONDITION_FAILED";
                sr.errorMessage = "precondition failed";
                return ActionBatchExecutor.Flow.STOP;
            }
            return ActionBatchExecutor.Flow.CONTINUE;
        }

        @Override
        public ActionBatchExecutor.Flow dispatchStep(BatchExecutionContext ctx, int index,
                                                     AgentModels.Action action, StepResult sr) {
            calls.add("dispatch:" + index);
            dispatched.add(index);
            if (throwOnDispatch) {
                throw new RuntimeException("boom");
            }
            sr.dispatchLatencyMs = 12;
            if (index == dispatchStopAt) {
                sr.status = StepResult.FAILED;
                sr.errorCode = continueOnDispatchFail ? "TIMEOUT" : "FAILED";
                sr.errorMessage = "dispatch timed out";
                if (dispatchUncertain) {
                    sr.status = StepResult.UNCERTAIN;
                    sr.errorCode = "TIMEOUT";
                }
                if (continueOnDispatchFail) {
                    return ActionBatchExecutor.Flow.SKIP;
                }
                return ActionBatchExecutor.Flow.STOP;
            }
            if (markDispatchFlag && action.type.startsWith("send")) {
                ctx.dispatchedSideEffect = true;
            }
            if (index == dispatchUncertainContinueAt) {
                sr.status = StepResult.UNCERTAIN;
                sr.errorCode = "EFFECT_UNCERTAIN";
                return ActionBatchExecutor.Flow.CONTINUE;
            }
            if (dispatchExplicitSuccess) {
                sr.status = StepResult.SUCCEEDED;
                return ActionBatchExecutor.Flow.CONTINUE;
            }
            sr.status = StepResult.RUNNING;
            return ActionBatchExecutor.Flow.CONTINUE;
        }

        @Override
        public ActionBatchExecutor.Flow verifyStep(BatchExecutionContext ctx, int index,
                                                   AgentModels.Action action, StepResult sr) {
            calls.add("verify:" + index);
            if (advanceVersion) {
                ctx.stateVersion = ctx.stateVersion + 1;
            }
            sr.verificationLatencyMs = 7;
            if (useVerifyPolicyNoPostcondition) {
                StepVerifyPolicy.Decision pd = StepVerifyPolicy.noPostcondition(sr.status,
                        action == null ? "" : action.id, action == null ? "" : action.type,
                        sideEffect.contains(action == null ? "" : action.id));
                sr.status = pd.stepStatus;
                if (!pd.errorCode.isEmpty()) {
                    sr.errorCode = pd.errorCode;
                }
                if (!pd.errorMessage.isEmpty()) {
                    sr.errorMessage = pd.errorMessage;
                }
                return pd.action == StepVerifyPolicy.Action.STOP
                        ? ActionBatchExecutor.Flow.STOP : ActionBatchExecutor.Flow.CONTINUE;
            }
            if (verifyLeaveRunning) {
                sr.status = StepResult.RUNNING;
                return ActionBatchExecutor.Flow.CONTINUE;
            }
            if (verifyPreserveStatus) {
                return ActionBatchExecutor.Flow.CONTINUE;
            }
            if (index == verifyStopAt) {
                sr.status = StepResult.FAILED;
                sr.errorCode = "POSTCONDITION_FAILED";
                sr.errorMessage = "postcondition failed";
                return ActionBatchExecutor.Flow.STOP;
            }
            sr.status = StepResult.SUCCEEDED;
            return ActionBatchExecutor.Flow.CONTINUE;
        }

        @Override
        public boolean isSideEffectStep(BatchExecutionContext ctx, int index, AgentModels.Action action) {
            calls.add("sidefx:" + index);
            return sideEffect.contains(action.id) || sideEffect.contains(action.type);
        }

        @Override
        public void onBlockedAfterFailure(BatchExecutionContext ctx, int index, AgentModels.Action action,
                                          StepResult sr, StepResult previous) {
            calls.add("blocked:" + index);
            sr.errorCode = "BLOCKED_AFTER_FAILURE";
        }

        @Override
        public void onCancelled(BatchExecutionContext ctx, int index, String phase) {
            calls.add("cancel:" + phase + ":" + index);
        }

        @Override
        public void onDeadline(BatchExecutionContext ctx, int index, String phase) {
            calls.add("deadline:" + phase + ":" + index);
        }

        @Override
        public void onStepRecorded(BatchExecutionContext ctx, int index,
                                   AgentModels.Action action, StepResult sr) {
            calls.add("record:" + index + ":" + sr.status);
            if (onStep != null) {
                onStep.run();
            }
        }
    }

    // ------------------------------------------------------------ 1. 顺序执行 + 步级记录

    @Test
    public void p2_executesStepsInOrderAndRecordsStepResults() throws Exception {
        FakeDriver d = new FakeDriver();
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "launch_app"), act("a2", "click_node"), act("a3", "wait_until")), d);
        assertTrue(r.completed);
        assertFalse(r.stopped);
        assertEquals(3, c.stepResults.size());
        assertEquals(3, r.stepsSucceeded);
        assertEquals(0, r.stepsFailed);
        assertEquals(Arrays.asList("prepare:0", "dispatch:0", "verify:0", "record:0:SUCCEEDED",
                "prepare:1", "dispatch:1", "verify:1", "record:1:SUCCEEDED",
                "prepare:2", "dispatch:2", "verify:2", "record:2:SUCCEEDED"), d.calls);
        assertEquals(Arrays.asList(0, 1, 2), d.dispatched);
        // 步级记录字段
        StepResult s0 = c.stepResults.get(0);
        assertEquals("a1", s0.stepId);
        assertEquals("launch_app", s0.actionType);
        assertEquals(0, s0.stepIndex);
        assertEquals("trace-1", s0.traceId);
        assertEquals(StepResult.SUCCEEDED, s0.status);
        assertTrue("action_digest 应非空", s0.actionDigest != null && s0.actionDigest.length() > 0);
        assertTrue(s0.startedAtMs > 0 && s0.endedAtMs >= s0.startedAtMs);
        assertEquals(12, s0.dispatchLatencyMs);
        assertEquals(7, s0.verificationLatencyMs);
        assertEquals(5L, s0.beforeStateVersion);
        assertEquals(6L, s0.afterStateVersion);
        StepResult s1 = c.stepResults.get(1);
        assertEquals(6L, s1.beforeStateVersion);
        assertEquals(7L, s1.afterStateVersion);
        assertTrue(s0.toJson().has("step_id"));
        assertTrue(s0.toJson().has("action_digest"));
    }

    // ------------------------------------------------------------ 2. 前置失败 / 后置失败

    @Test
    public void p2_preconditionFailureStopsBeforeDispatch() throws Exception {
        FakeDriver d = new FakeDriver();
        d.prepareStopAt = 1;
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "launch_app"), act("a2", "click_node"), act("a3", "wait_until")), d);
        assertTrue(r.stopped);
        assertEquals("prepare_stop", r.stopPhase);
        assertEquals("a2", r.stopStepId);
        assertEquals(Arrays.asList(0), d.dispatched);
        assertEquals(2, c.stepResults.size());
        StepResult s1 = c.stepResults.get(1);
        assertEquals(StepResult.FAILED, s1.status);
        assertEquals("PRECONDITION_FAILED", s1.errorCode);
        assertTrue(c.recoveryRequired);
        assertFalse("第 3 步不应被调用", d.calls.contains("prepare:2"));
    }

    @Test
    public void p2_postconditionFailureStopsPlan() throws Exception {
        FakeDriver d = new FakeDriver();
        d.verifyStopAt = 0;
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "wait_until")), d);
        assertTrue(r.stopped);
        assertEquals("verify_stop", r.stopPhase);
        assertEquals(1, c.stepResults.size());
        assertEquals(StepResult.FAILED, c.stepResults.get(0).status);
        assertEquals("POSTCONDITION_FAILED", c.stepResults.get(0).errorCode);
        assertEquals(7, c.stepResults.get(0).verificationLatencyMs);
        assertTrue(c.recoveryRequired);
        assertEquals(Arrays.asList(0), d.dispatched);
        assertFalse(d.calls.contains("dispatch:1"));
    }

    // ------------------------------------------------------------ 3. 取消：步前 / 派发前 不再派发

    @Test
    public void p2_cancelBeforeStep_doesNotDispatchAnything() throws Exception {
        FakeDriver d = new FakeDriver();
        BatchExecutionContext c = ctx().withCancellation(() -> true);
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "send_message")), d);
        assertTrue(r.stopped);
        assertEquals("pre_cancel", r.stopPhase);
        assertTrue(d.dispatched.isEmpty());
        assertEquals(1, c.stepResults.size());
        assertEquals("CANCELLED", c.stepResults.get(0).errorCode);
        assertTrue(d.calls.contains("cancel:pre:0"));
        assertFalse(d.calls.contains("prepare:0"));
        assertFalse(d.calls.contains("dispatch:0"));
    }

    @Test
    public void p2_cancelAfterPrepare_stopsBeforeDispatchAndSubsequentSteps() throws Exception {
        FakeDriver d = new FakeDriver();
        final boolean[] cancel = {false};
        BatchExecutionContext c = ctx().withCancellation(() -> cancel[0]);
        d.onStep = null;
        // 在 prepareStep 后把取消置位：用自定义 driver 在 prepare 中翻转为 true
        ActionBatchExecutor.StepDriver driver = new ActionBatchExecutor.StepDriver() {
            @Override
            public ActionBatchExecutor.Flow prepareStep(BatchExecutionContext ctx, int index,
                                                        AgentModels.Action action, StepResult sr) {
                d.calls.add("prepare:" + index);
                cancel[0] = true;
                return ActionBatchExecutor.Flow.CONTINUE;
            }

            @Override
            public ActionBatchExecutor.Flow dispatchStep(BatchExecutionContext ctx, int index,
                                                         AgentModels.Action action, StepResult sr) {
                d.dispatched.add(index);
                return ActionBatchExecutor.Flow.CONTINUE;
            }

            @Override
            public ActionBatchExecutor.Flow verifyStep(BatchExecutionContext ctx, int index,
                                                       AgentModels.Action action, StepResult sr) {
                return ActionBatchExecutor.Flow.CONTINUE;
            }

            @Override
            public boolean isSideEffectStep(BatchExecutionContext ctx, int index, AgentModels.Action action) {
                return false;
            }

            @Override
            public void onBlockedAfterFailure(BatchExecutionContext ctx, int index, AgentModels.Action action,
                                              StepResult sr, StepResult previous) {
            }

            @Override
            public void onCancelled(BatchExecutionContext ctx, int index, String phase) {
                d.calls.add("cancel:" + phase + ":" + index);
            }

            @Override
            public void onDeadline(BatchExecutionContext ctx, int index, String phase) {
            }

            @Override
            public void onStepRecorded(BatchExecutionContext ctx, int index,
                                       AgentModels.Action action, StepResult sr) {
            }
        };
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "wait_until")), driver);
        assertTrue(r.stopped);
        assertEquals("dispatch_cancel", r.stopPhase);
        assertTrue("取消后不得派发任何动作", d.dispatched.isEmpty());
        assertEquals(1, c.stepResults.size());
        assertEquals("CANCELLED", c.stepResults.get(0).errorCode);
        assertTrue(d.calls.contains("cancel:dispatch:0"));
    }

    // ------------------------------------------------------------ 4. 总 deadline（单调时钟）

    @Test
    public void p2_deadlineBeforeStep_stopsWithDeadline() throws Exception {
        FakeDriver d = new FakeDriver();
        AtomicLong now = new AtomicLong(1000);
        BatchExecutionContext c = ctx().withDeadline(1500, now::get);
        now.set(1600);
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "wait_until")), d);
        assertTrue(r.stopped);
        assertEquals("pre_deadline", r.stopPhase);
        assertTrue(d.dispatched.isEmpty());
        assertEquals("TOTAL_TIMEOUT", c.stepResults.get(0).errorCode);
        assertTrue(d.calls.contains("deadline:pre:0"));
    }

    @Test
    public void p2_deadlineMidPlan_stopsBeforeNextDispatch() throws Exception {
        FakeDriver d = new FakeDriver();
        final AtomicLong now = new AtomicLong(1000);
        BatchExecutionContext c = ctx().withDeadline(1500, now::get);
        d.onStep = () -> now.set(2000);
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "wait_until"), act("a3", "click_node")), d);
        assertTrue(r.stopped);
        assertEquals(Arrays.asList(0), d.dispatched);
        assertEquals("TOTAL_TIMEOUT", c.stepResults.get(1).errorCode);
        assertEquals("第 1 步成功、第 2 步前超时停止", 2, c.stepResults.size());
        assertTrue(c.recoveryRequired);
    }

    // ------------------------------------------------------------ 5. 步骤失败/超时停止（默认）

    @Test
    public void p2_dispatchFailureStopsSubsequentStepsByDefault() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchStopAt = 0;
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "wait_until")), d);
        assertTrue(r.stopped);
        assertEquals("dispatch_stop", r.stopPhase);
        assertEquals(Arrays.asList(0), d.dispatched);
        assertEquals(1, c.stepResults.size());
        assertEquals(StepResult.FAILED, c.stepResults.get(0).status);
        assertTrue(c.recoveryRequired);
        assertFalse(d.calls.contains("prepare:1"));
    }

    // ------------------------------------------------------------ 6. on_failure=continue：非副作用继续、副作用步骤默认阻断

    @Test
    public void p2_failureWithContinue_allowsReadOnlyButBlocksSideEffectStep() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchStopAt = 0;
        d.continueOnDispatchFail = true;
        d.sideEffect.add("send_message");
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "click_node"), act("a2", "get_text"),
                        act("a3", "send_message"), act("a4", "wait_until")), d);
        assertTrue(r.stopped);
        assertEquals("side_effect_blocked", r.stopPhase);
        assertEquals("a3", r.stopStepId);
        assertEquals(Arrays.asList(0, 1), d.dispatched);
        assertEquals("第 4 步在阻断后不得派发", false, d.dispatched.contains(3));
        assertEquals(3, c.stepResults.size());
        assertEquals(StepResult.FAILED, c.stepResults.get(0).status);
        assertEquals(StepResult.SUCCEEDED, c.stepResults.get(1).status);
        assertEquals(StepResult.FAILED, c.stepResults.get(2).status);
        assertEquals("BLOCKED_AFTER_FAILURE", c.stepResults.get(2).errorCode);
        assertTrue(d.calls.contains("blocked:2"));
        assertFalse(d.calls.contains("dispatch:2"));
        assertTrue(c.recoveryRequired);
    }

    @Test
    public void p2_uncertainNotRetried_andBlocksSubsequentSideEffect() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchStopAt = 0;
        d.continueOnDispatchFail = true;
        d.dispatchUncertain = true;
        d.sideEffect.add("send_message");
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "send_message"), act("a2", "send_message")), d);
        assertTrue(r.stopped);
        assertEquals("side_effect_blocked", r.stopPhase);
        assertEquals("a2", r.stopStepId);
        assertEquals("UNCERTAIN 步骤只派发一次（不盲目重试）", 1, d.dispatched.size());
        assertEquals(2, c.stepResults.size());
        assertEquals(StepResult.UNCERTAIN, c.stepResults.get(0).status);
        assertEquals(StepResult.FAILED, c.stepResults.get(1).status);
        assertEquals("BLOCKED_AFTER_FAILURE", c.stepResults.get(1).errorCode);
        assertTrue(c.recoveryRequired);
        assertFalse(d.calls.contains("dispatch:1"));
    }

    @Test
    public void p2_uncertainStepBlocksNextSideEffectImmediately() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchStopAt = 0;
        d.dispatchUncertain = true;
        d.sideEffect.add("send_message");
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "send_message"), act("a2", "send_message")), d);
        // 第 1 步 UNCERTAIN 且 on_failure 默认停止
        assertTrue(r.stopped);
        assertEquals(1, d.dispatched.size());
        assertEquals(StepResult.UNCERTAIN, c.stepResults.get(0).status);
    }

    // ------------------------------------------------------------ 7. 上下文重复执行保护 / 空计划 / 异常传播

    @Test
    public void p2_contextCannotBeExecutedTwice() throws Exception {
        FakeDriver d = new FakeDriver();
        BatchExecutionContext c = ctx();
        ActionBatchExecutor ex = new ActionBatchExecutor();
        ex.execute(c, actions(act("a1", "wait_until")), d);
        try {
            ex.execute(c, actions(act("a1", "wait_until")), d);
            fail("重复执行同一上下文应抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已被执行"));
        }
    }

    @Test
    public void p2_emptyOrNullActions_completes() throws Exception {
        FakeDriver d = new FakeDriver();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(ctx(), new ArrayList<>(), d);
        assertTrue(r.completed);
        assertFalse(r.stopped);
        assertTrue(d.calls.isEmpty());
        ActionBatchExecutor.Result r2 = new ActionBatchExecutor().execute(null, null, d);
        assertTrue(r2.completed);
        assertNotNull(r2.stopPhase);
    }

    @Test
    public void p2_dispatchExceptionPropagates_andContextNotMarkedCompleted() throws Exception {
        FakeDriver d = new FakeDriver();
        d.throwOnDispatch = true;
        BatchExecutionContext c = ctx();
        try {
            new ActionBatchExecutor().execute(c, actions(act("a1", "click_node")), d);
            fail("dispatch 抛异常应向上传播（由 AgentRuntime 标 UNCERTAIN 保留占位）");
        } catch (RuntimeException expected) {
            assertEquals("boom", expected.getMessage());
        }
        assertEquals(0, c.stepResults.size());
    }

    // ------------------------------------------------------------ 8. P0-1：UNCERTAIN 不得被无 postcondition 覆盖为成功

    @Test
    public void p0_1_uncertainNoPostcondition_remainsUncertain_andStopsSendDeleteSubmit() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchUncertainContinueAt = 0;
        d.useVerifyPolicyNoPostcondition = true;
        d.sideEffect.addAll(Arrays.asList("tap", "send_message", "delete_message", "submit_form"));
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "tap"), act("a2", "send_message"),
                        act("a3", "delete_message"), act("a4", "submit_form")), d);
        assertTrue(r.stopped);
        assertEquals("verify_stop", r.stopPhase);
        assertEquals("a1", r.stopStepId);
        assertEquals("仅派发第 1 步；后续发送/删除/提交一律不得派发", Arrays.asList(0), d.dispatched);
        assertEquals(1, c.stepResults.size());
        StepResult s0 = c.stepResults.get(0);
        assertEquals("Dispatcher 返回 UNCERTAIN 且无 postcondition 必须保持 UNCERTAIN",
                StepResult.UNCERTAIN, s0.status);
        assertEquals(StepVerifyPolicy.ERROR_UNCERTAIN_UNVERIFIED, s0.errorCode);
        assertTrue(s0.errorMessage != null && s0.errorMessage.contains("a1"));
        assertEquals(0, r.stepsSucceeded);
        assertEquals(1, r.stepsUncertain);
        assertTrue(c.recoveryRequired);
        assertFalse(d.calls.contains("prepare:1"));
        assertFalse(d.calls.contains("dispatch:1"));
        assertFalse(d.calls.contains("prepare:2"));
        assertFalse(d.calls.contains("prepare:3"));
    }

    @Test
    public void p0_1_ordinaryNoPostconditionAction_preservesDispatcherStatusWithoutFabricating() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchExplicitSuccess = true;
        d.useVerifyPolicyNoPostcondition = true;
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "launch_app"), act("a2", "wait_until")), d);
        assertTrue(r.completed);
        assertFalse(r.stopped);
        assertEquals(2, r.stepsSucceeded);
        assertEquals(StepResult.SUCCEEDED, c.stepResults.get(0).status);
        assertEquals(StepResult.SUCCEEDED, c.stepResults.get(1).status);
        assertEquals(Arrays.asList(0, 1), d.dispatched);
    }

    @Test
    public void p0_1_verifyLeavesRunning_notFabricatedAsSuccess_stopsWithUncertain() throws Exception {
        FakeDriver d = new FakeDriver();
        d.verifyLeaveRunning = true;
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "tap"), act("a2", "send_message")), d);
        assertTrue(r.stopped);
        assertEquals("验证阶段未给出终态时不得补成功，必须按未决 UNCERTAIN 停止",
                "verify_unresolved", r.stopPhase);
        assertEquals(Arrays.asList(0), d.dispatched);
        assertEquals(1, c.stepResults.size());
        StepResult s0 = c.stepResults.get(0);
        assertEquals(StepResult.UNCERTAIN, s0.status);
        assertEquals(StepVerifyPolicy.ERROR_VERIFY_UNRESOLVED, s0.errorCode);
        assertEquals(0, r.stepsSucceeded);
        assertTrue(c.recoveryRequired);
        assertFalse(d.calls.contains("prepare:1"));
    }

    @Test
    public void p0_1_uncertainPreservedByVerify_stillBlocksNextSideEffectStep() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchUncertainContinueAt = 0;
        d.verifyPreserveStatus = true;
        d.sideEffect.addAll(Arrays.asList("tap", "send_message"));
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "tap"), act("a2", "send_message")), d);
        assertTrue(r.stopped);
        assertEquals("side_effect_blocked", r.stopPhase);
        assertEquals("a2", r.stopStepId);
        assertEquals("UNCERTAIN 后发送步骤不得派发", Arrays.asList(0), d.dispatched);
        assertEquals(2, c.stepResults.size());
        assertEquals(StepResult.UNCERTAIN, c.stepResults.get(0).status);
        assertEquals(StepResult.FAILED, c.stepResults.get(1).status);
        assertEquals("BLOCKED_AFTER_FAILURE", c.stepResults.get(1).errorCode);
        assertFalse(d.calls.contains("dispatch:1"));
    }

    @Test
    public void p0_1_postconditionSuccess_convergesUncertainToSucceededAndContinues() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchUncertainContinueAt = 0;
        // FakeDriver 默认 verifyStep 收敛为 SUCCEEDED（等价于 AgentRuntime 后置条件验证通过）
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "tap"), act("a2", "wait_until")), d);
        assertTrue(r.completed);
        assertFalse(r.stopped);
        assertEquals(StepResult.SUCCEEDED, c.stepResults.get(0).status);
        assertEquals(StepResult.SUCCEEDED, c.stepResults.get(1).status);
        assertEquals(Arrays.asList(0, 1), d.dispatched);
    }

    @Test
    public void p0_1_postconditionFailure_stopsPlanAndBlocksDangerousNextStep() throws Exception {
        FakeDriver d = new FakeDriver();
        d.dispatchExplicitSuccess = true;
        d.verifyStopAt = 0;
        d.sideEffect.addAll(Arrays.asList("tap", "send_message"));
        BatchExecutionContext c = ctx();
        ActionBatchExecutor.Result r = new ActionBatchExecutor().execute(c,
                actions(act("a1", "tap"), act("a2", "send_message")), d);
        assertTrue(r.stopped);
        assertEquals("verify_stop", r.stopPhase);
        assertEquals(Arrays.asList(0), d.dispatched);
        assertEquals(1, c.stepResults.size());
        assertEquals(StepResult.FAILED, c.stepResults.get(0).status);
        assertEquals(StepVerifyPolicy.ERROR_POSTCONDITION_FAILED, c.stepResults.get(0).errorCode);
        assertTrue(c.recoveryRequired);
        assertFalse(d.calls.contains("prepare:1"));
    }
}
