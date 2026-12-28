package com.shizuku.toolbox.agent;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P0-1：后置验证阶段状态迁移策略单测。
 *
 * 覆盖：
 * - Dispatcher 返回 UNCERTAIN 且无 postcondition → 仍为 UNCERTAIN（不得被覆盖为 SUCCEEDED）；
 * - UNCERTAIN 步骤停止后续步骤；无副作用 UNCERTAIN 同样不得伪造成功；
 * - 普通无 postcondition 动作保留 Dispatcher 状态，不自动补成功；
 * - 验证结束仍 RUNNING/PENDING → UNCERTAIN + 停止；
 * - 后置条件验证通过 → 收敛 SUCCEEDED（含从 UNCERTAIN 收敛）；
 * - 后置条件失败/超时 → 返回 FAILED 或 UNCERTAIN，不返回 SUCCEEDED。
 */
public class StepVerifyPolicyTest {

    @Test
    public void p0_1_uncertainWithoutPostcondition_staysUncertainAndStops() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.noPostcondition(
                StepResult.UNCERTAIN, "a1", "send_message", true);
        assertEquals(StepResult.UNCERTAIN, d.stepStatus);
        assertEquals(StepVerifyPolicy.ERROR_UNCERTAIN_UNVERIFIED, d.errorCode);
        assertEquals(StepVerifyPolicy.Action.STOP, d.action);
        assertEquals(StepVerifyPolicy.ST_UNCERTAIN, d.planFinalStatus);
        assertTrue(d.errorMessage.contains("a1"));
        assertTrue(d.errorMessage.contains("UNCERTAIN"));
        assertTrue(d.planFinalError != null && d.planFinalError.contains("a1"));
        assertFalse(d.convergedFromUncertain);
    }

    @Test
    public void p0_1_uncertainNonSideEffect_noFabricatedSuccess() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.noPostcondition(
                StepResult.UNCERTAIN, "a2", "wait_until", false);
        assertEquals(StepResult.UNCERTAIN, d.stepStatus);
        assertFalse("不得因缺少 postcondition 自动伪造成功",
                StepResult.SUCCEEDED.equals(d.stepStatus));
        assertEquals(StepVerifyPolicy.Action.STOP, d.action);
        assertEquals(StepVerifyPolicy.ST_UNCERTAIN, d.planFinalStatus);
        assertEquals(StepVerifyPolicy.ERROR_UNCERTAIN_UNVERIFIED, d.errorCode);
    }

    @Test
    public void p0_1_succeededWithoutPostcondition_preservesDispatcherStatusOnly() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.noPostcondition(
                StepResult.SUCCEEDED, "a1", "launch_app", false);
        assertEquals(StepResult.SUCCEEDED, d.stepStatus);
        assertEquals(StepVerifyPolicy.Action.CONTINUE, d.action);
        assertNull("成功保留原状态，不额外写计划终态覆盖", d.planFinalStatus);
        assertEquals("", d.errorCode);
    }

    @Test
    public void p0_1_failedWithoutPostcondition_staysFailedAndStops() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.noPostcondition(
                StepResult.FAILED, "a1", "tap", true);
        assertEquals(StepResult.FAILED, d.stepStatus);
        assertEquals(StepVerifyPolicy.Action.STOP, d.action);
        assertEquals(StepVerifyPolicy.ST_FAILED, d.planFinalStatus);
        assertFalse(StepResult.SUCCEEDED.equals(d.stepStatus));
    }

    @Test
    public void p0_1_runningOrPendingAfterVerify_isUnresolvedUncertainNotSuccess() {
        for (String st : new String[]{StepResult.RUNNING, StepResult.PENDING, null, ""}) {
            StepVerifyPolicy.Decision d = StepVerifyPolicy.noPostcondition(st, "a1", null, false);
            assertEquals("状态 " + st + " 不得被补成成功", StepResult.UNCERTAIN, d.stepStatus);
            assertEquals(StepVerifyPolicy.ERROR_VERIFY_UNRESOLVED, d.errorCode);
            assertEquals(StepVerifyPolicy.Action.STOP, d.action);
            assertEquals(StepVerifyPolicy.ST_UNCERTAIN, d.planFinalStatus);
        }
    }

    @Test
    public void p0_1_postconditionSuccess_convergesToSucceededWithMarker() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.postconditionPassed(true);
        assertEquals(StepResult.SUCCEEDED, d.stepStatus);
        assertEquals(StepVerifyPolicy.Action.CONTINUE, d.action);
        assertTrue("从 UNCERTAIN 经独立后置条件验证收敛时需标记", d.convergedFromUncertain);
        assertNull(d.planFinalStatus);
        StepVerifyPolicy.Decision d2 = StepVerifyPolicy.postconditionPassed(false);
        assertEquals(StepResult.SUCCEEDED, d2.stepStatus);
        assertFalse(d2.convergedFromUncertain);
    }

    @Test
    public void p0_1_postconditionFailure_fromUncertain_returnsUncertainNotSuccess() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.postconditionFailed(
                true, "a1", "send_message", "observed text mismatch");
        assertEquals(StepResult.UNCERTAIN, d.stepStatus);
        assertEquals(StepVerifyPolicy.ERROR_POSTCONDITION_FAILED, d.errorCode);
        assertEquals(StepVerifyPolicy.Action.STOP, d.action);
        assertEquals(StepVerifyPolicy.ST_UNCERTAIN, d.planFinalStatus);
        assertTrue(d.errorMessage.contains("observed text mismatch"));
        assertFalse(StepResult.SUCCEEDED.equals(d.stepStatus));
    }

    @Test
    public void p0_1_postconditionFailure_fromSucceeded_returnsFailedNotSuccess() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.postconditionFailed(
                false, "a1", "click_node", "state mismatch");
        assertEquals(StepResult.FAILED, d.stepStatus);
        assertEquals(StepVerifyPolicy.ERROR_POSTCONDITION_FAILED, d.errorCode);
        assertEquals(StepVerifyPolicy.Action.STOP, d.action);
        assertEquals(StepVerifyPolicy.ST_POSTCONDITION_FAILED, d.planFinalStatus);
        assertFalse(StepResult.SUCCEEDED.equals(d.stepStatus));
    }

    @Test
    public void p0_1_postconditionTimeout_returnsFailureAndStops() {
        StepVerifyPolicy.Decision d = StepVerifyPolicy.postconditionTimeout(
                true, "a1", "input_text", 30000L);
        assertEquals(StepResult.FAILED, d.stepStatus);
        assertEquals(StepVerifyPolicy.ST_TOTAL_TIMEOUT, d.errorCode);
        assertEquals(StepVerifyPolicy.Action.STOP, d.action);
        assertEquals(StepVerifyPolicy.ST_TOTAL_TIMEOUT, d.planFinalStatus);
        assertTrue(d.errorMessage.contains("30000"));
    }
}
