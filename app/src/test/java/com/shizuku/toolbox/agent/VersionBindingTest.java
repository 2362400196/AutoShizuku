package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 第三轮 Stage 4（版本强校验）自动化测试：
 * PLAN-001 新协议计划必须绑定整数 based_on_state_version（缺失 / 字符串 / 负数 / 小数 → INVALID_PLAN）；
 * PLAN-002 仅当设备端显式开启 legacy 兼容时才允许无绑定计划通过校验；
 * 同时覆盖动作参数校验（缺失参数 / 超上限）等边界。
 */
public class VersionBindingTest {

    private static JSONObject basePlan() throws Exception {
        JSONObject plan = new JSONObject();
        plan.put("protocol_version", "1.0");
        plan.put("task_id", "task-1");
        plan.put("plan_id", "plan-1");
        plan.put("goal", "打开应用");
        JSONArray actions = new JSONArray();
        JSONObject a = new JSONObject();
        a.put("id", "a1");
        a.put("type", "launch_app");
        JSONObject args = new JSONObject();
        args.put("package", "com.ss.android.ugc.aweme");
        a.put("args", args);
        actions.put(a);
        plan.put("actions", actions);
        return plan;
    }

    private static JSONObject planWithVersion(Object version) throws Exception {
        JSONObject plan = basePlan();
        if (version != null) {
            plan.put("based_on_state_version", version);
        }
        return plan;
    }

    // ------------------------------------------------------------ PLAN-001

    @Test
    public void plan001_missingVersionIsRejected() throws Exception {
        AgentModels.ActionPlan plan = AgentModels.parsePlan(basePlan());
        assertFalse(plan.stateVersionProvided);
        assertTrue(plan.stateBindingError.contains("based_on_state_version"));
        try {
            PlanValidator.validate(plan);
            fail("缺失 based_on_state_version 必须 INVALID_PLAN");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("INVALID_PLAN"));
            assertTrue(e.getMessage().contains("based_on_state_version"));
        }
    }

    @Test
    public void plan001_stringVersionIsRejected() throws Exception {
        AgentModels.ActionPlan plan = AgentModels.parsePlan(planWithVersion("12"));
        assertTrue(plan.stateVersionProvided);
        assertTrue(plan.stateBindingError.contains("必须是整数"));
        try {
            PlanValidator.validate(plan);
            fail("字符串型版本必须 INVALID_PLAN");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("INVALID_PLAN"));
        }
    }

    @Test
    public void plan001_negativeVersionIsRejected() throws Exception {
        AgentModels.ActionPlan plan = AgentModels.parsePlan(planWithVersion(-1));
        assertTrue(plan.stateBindingError.contains("不能为负数"));
        try {
            PlanValidator.validate(plan);
            fail("负数版本必须 INVALID_PLAN");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("INVALID_PLAN"));
        }
    }

    @Test
    public void plan001_fractionalVersionIsRejected() throws Exception {
        AgentModels.ActionPlan plan = AgentModels.parsePlan(planWithVersion(12.5));
        assertTrue(plan.stateBindingError.contains("必须是整数"));
        try {
            PlanValidator.validate(plan);
            fail("小数版本必须 INVALID_PLAN");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("INVALID_PLAN"));
        }
    }

    @Test
    public void plan001_validVersionPasses() throws Exception {
        AgentModels.ActionPlan plan = AgentModels.parsePlan(planWithVersion(42));
        assertEquals("", plan.stateBindingError);
        assertTrue(plan.stateVersionProvided);
        assertEquals(42L, plan.basedOnStateVersion);
        PlanValidator.validate(plan);
    }

    // ------------------------------------------------------------ PLAN-002

    @Test
    public void plan002_legacyFlagAllowsNoBindingOnlyWhenExplicitlyEnabled() throws Exception {
        AgentModels.ActionPlan plan = AgentModels.parsePlan(basePlan());
        // 默认关闭：必须拒绝
        try {
            PlanValidator.validate(plan, false);
            fail("默认（未开启 legacy）必须拒绝无绑定计划");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("INVALID_PLAN"));
        }
        // 设备端显式开启：校验层放行（运行时再限制为仅低风险动作）
        PlanValidator.validate(plan, true);
    }

    @Test
    public void plan002_invalidProtocolVersionRejectedAtParse() throws Exception {
        JSONObject raw = planWithVersion(1);
        raw.put("protocol_version", "2.0");
        try {
            AgentModels.parsePlan(raw);
            fail("不支持的 protocol_version 必须拒绝");
        } catch (AgentModels.ProtocolException e) {
            assertTrue(e.getMessage().contains("protocol_version"));
        }
    }

    // ------------------------------------------------------------ 边界

    @Test
    public void plan002_tooManyActionsRejected() throws Exception {
        JSONObject raw = planWithVersion(1);
        JSONArray actions = new JSONArray();
        for (int i = 0; i < PlanValidator.HARD_MAX_ACTIONS + 1; i++) {
            JSONObject a = new JSONObject();
            a.put("id", "a" + i);
            a.put("type", "press_back");
            actions.put(a);
        }
        raw.put("actions", actions);
        AgentModels.ActionPlan plan = AgentModels.parsePlan(raw);
        try {
            PlanValidator.validate(plan);
            fail("超过硬上限动作数必须拒绝");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("超过硬上限"));
        }
    }

    @Test
    public void plan002_missingActionArgsRejected() throws Exception {
        JSONObject raw = planWithVersion(1);
        JSONArray actions = new JSONArray();
        JSONObject a = new JSONObject();
        a.put("id", "a1");
        a.put("type", "input_text");
        JSONObject args = new JSONObject();
        args.put("text", "   ");
        a.put("args", args);
        actions.put(a);
        raw.put("actions", actions);
        AgentModels.ActionPlan plan = AgentModels.parsePlan(raw);
        try {
            PlanValidator.validate(plan);
            fail("input_text 空文本必须拒绝");
        } catch (PlanValidator.ValidationException e) {
            assertTrue(e.getMessage().contains("input_text"));
        }
    }

    @Test
    public void plan002_emptyActionsRejectedAtParse() throws Exception {
        JSONObject raw = planWithVersion(1);
        raw.put("actions", new JSONArray());
        try {
            AgentModels.parsePlan(raw);
            fail("空 actions 必须拒绝");
        } catch (AgentModels.ProtocolException e) {
            assertNotNull(e.getMessage());
            assertTrue(e.getMessage().contains("actions"));
        }
    }
}
