package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 第三轮 Stage 5（信任分级）自动化测试 / TRUST-001：
 * - 信任按 L0（未信任）/ L1（应用白名单）/ L2（受信任调用方或会话信任）分级；
 * - 普通信任只能豁免中低风险的逐动作确认；
 * - 不可逆高风险动作（发送 / 删除 / 支付 / 发布 / 授权 / 敏感输入 / 回车提交等）永不豁免
 *   （matched_rule=high_risk_never_exempt，requires_confirmation=true，exempted=false）；
 * - 未受信任调用方的中风险动作 fail-closed（untrusted_medium_fail_closed）；
 * - 应用级护栏 confirm 只能加严（app_guard_confirm，覆盖并取消豁免），user_only 交还用户；
 * - 模型自报 risk 只能升级不能降级。
 */
public class RiskPolicyTrustTest {

    private static AgentModels.Action action(String type, JSONObject args) throws Exception {
        AgentModels.Action a = new AgentModels.Action();
        a.id = "a1";
        a.type = type;
        a.args = args == null ? new JSONObject() : args;
        a.risk = "low";
        return a;
    }

    private static AgentModels.Action clickAction(String label) throws Exception {
        AgentModels.Action a = action("click_node", null);
        AgentModels.Selector s = new AgentModels.Selector();
        s.text = label;
        a.selector = s;
        return a;
    }

    private static JSONObject ctx(String fg, boolean trustedPackage, boolean trustedCaller, String appRule) throws Exception {
        JSONObject c = new JSONObject();
        c.put("foreground_package", fg);
        c.put("trusted_package", trustedPackage);
        c.put("trusted_caller", trustedCaller);
        c.put("caller_name", "测试模型");
        if (appRule != null) {
            c.put("app_rule", appRule);
        }
        return c;
    }

    // ------------------------------------------------------------ 高风险永不豁免

    @Test
    public void trust001_trustedCallerCannotExemptIrreversibleSubmitInput() throws Exception {
        AgentModels.Action a = action("input_text", new JSONObject().put("text", "明天见").put("submit", true));
        RiskPolicy.Decision d = RiskPolicy.evaluate(a, ctx("com.tencent.mm", false, true, null));
        assertEquals(RiskPolicy.HIGH, d.level);
        assertTrue(d.sideEffect);
        assertTrue("不可逆动作必须逐动作确认", d.requiresConfirmation);
        assertEquals("L2", d.trustLevel);
        assertEquals("high_risk_never_exempt", d.matchedRule);
        assertFalse("受信任调用方也不能豁免", d.exempted);
        assertEquals("irreversible", d.actionClass);
        assertEquals("risk-policy.v3", d.policyId);
    }

    @Test
    public void trust001_trustedPackageCannotExemptSendClick() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(clickAction("发送"),
                ctx("com.tencent.mm", true, false, null));
        assertEquals(RiskPolicy.HIGH, d.level);
        assertTrue(d.sideEffect);
        assertTrue(d.requiresConfirmation);
        assertEquals("L1", d.trustLevel);
        assertEquals("high_risk_never_exempt", d.matchedRule);
        assertFalse(d.exempted);
        assertTrue(d.whitelisted);
    }

    @Test
    public void trust001_bothL1AndL2StillCannotExemptHighRisk() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(clickAction("立即支付"),
                ctx("com.eg.android.AlipayGphone", true, true, null));
        assertEquals(RiskPolicy.HIGH, d.level);
        assertTrue(d.requiresConfirmation);
        assertEquals("high_risk_never_exempt", d.matchedRule);
        assertFalse(d.exempted);
        assertTrue("L2 覆盖 L1", "L2".equals(d.trustLevel));
    }

    @Test
    public void trust001_sensitiveInputIsIrreversible() throws Exception {
        AgentModels.Action a = action("input_text", new JSONObject().put("text", "支付密码 123456"));
        RiskPolicy.Decision d = RiskPolicy.evaluate(a, ctx("com.example.app", true, true, null));
        assertTrue(d.sideEffect);
        assertTrue(d.requiresConfirmation);
        assertFalse(d.exempted);
        assertEquals("irreversible", d.actionClass);
    }

    // ------------------------------------------------------------ 普通信任仅豁免中低风险

    @Test
    public void trust001_trustedCallerExemptsMedium() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(action("scroll", new JSONObject().put("direction", "down")),
                ctx("com.tencent.mm", false, true, null));
        assertEquals(RiskPolicy.MEDIUM, d.level);
        assertFalse("受信任调用方的中风险动作可跳过逐动作确认", d.requiresConfirmation);
        assertTrue(d.exempted);
        assertEquals("L2", d.trustLevel);
    }

    @Test
    public void trust001_trustedPackageExemptsMedium() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(clickAction("查看"),
                ctx("com.example.app", true, false, null));
        assertEquals(RiskPolicy.MEDIUM, d.level);
        assertFalse(d.requiresConfirmation);
        assertTrue(d.exempted);
        assertEquals("L1", d.trustLevel);
        assertTrue(d.whitelisted);
    }

    @Test
    public void trust001_lowRiskNeedsNoConfirmationEvenUntrusted() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(
                action("launch_app", new JSONObject().put("package", "com.example.app")),
                ctx("com.example.app", false, false, null));
        assertEquals(RiskPolicy.LOW, d.level);
        assertFalse(d.requiresConfirmation);
        assertEquals("L0", d.trustLevel);
    }

    // ------------------------------------------------------------ 未受信任 fail-closed

    @Test
    public void trust001_untrustedMediumFailClosed() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(action("scroll", new JSONObject()),
                ctx("com.example.app", false, false, null));
        assertEquals(RiskPolicy.MEDIUM, d.level);
        assertTrue("未受信任调用方的中风险动作必须逐动作确认", d.requiresConfirmation);
        assertEquals("untrusted_medium_fail_closed", d.matchedRule);
        assertFalse(d.exempted);
        assertEquals("L0", d.trustLevel);
    }

    @Test
    public void trust001_untrustedSemanticUnknownClickNeedsConfirmation() throws Exception {
        // 无文本标签的通用 click_node（只有资源 id）：语义不明 → medium，且未受信任调用方 fail-closed
        AgentModels.Action a = action("click_node", null);
        AgentModels.Selector s = new AgentModels.Selector();
        s.resourceId = "com.example.app:id/btn_ok";
        a.selector = s;
        RiskPolicy.Decision d = RiskPolicy.evaluate(a, ctx("com.example.app", false, false, null));
        assertEquals(RiskPolicy.MEDIUM, d.level);
        assertTrue(d.requiresConfirmation);
        assertTrue(d.semanticUnknown);
        assertEquals("untrusted_medium_fail_closed", d.matchedRule);
    }

    // ------------------------------------------------------------ 应用级护栏

    @Test
    public void trust001_appGuardConfirmOverridesAllTrust() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(clickAction("查看"),
                ctx("com.example.app", true, true, "confirm"));
        assertTrue("confirm 护栏下操作类动作强制逐动作确认", d.requiresConfirmation);
        assertEquals("app_guard_confirm", d.matchedRule);
        assertFalse(d.exempted);
        assertFalse("覆盖后不得再标记豁免", d.exempted);
    }

    @Test
    public void trust001_appGuardUserOnlyHandsOff() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(action("tap", new JSONObject().put("x", 100).put("y", 200)),
                ctx("com.android.settings", true, true, "user_only"));
        assertTrue(d.handoffToUser);
        assertEquals(RiskPolicy.HIGH, d.level);
        assertFalse("交还用户不是确认门", d.requiresConfirmation);
    }

    // ------------------------------------------------------------ 模型 risk 只升不降

    @Test
    public void trust001_modelRiskCannotDowngradeDeviceDecision() throws Exception {
        AgentModels.Action a = action("input_text", new JSONObject().put("text", "明天见").put("submit", true));
        a.risk = "low";
        RiskPolicy.Decision d = RiskPolicy.evaluate(a, ctx("com.example.app", false, false, null));
        assertEquals(RiskPolicy.HIGH, d.level);
        assertTrue(d.requiresConfirmation);
    }

    @Test
    public void trust001_modelRiskHighUpgradesMediumAction() throws Exception {
        AgentModels.Action a = clickAction("查看");
        a.risk = "high";
        RiskPolicy.Decision d = RiskPolicy.evaluate(a, ctx("com.example.app", false, false, null));
        assertEquals(RiskPolicy.HIGH, d.level);
        assertTrue(d.sideEffect);
        assertTrue(d.requiresConfirmation);
        assertEquals("high", d.modelRisk);
    }

    @Test
    public void trust001_requestConfirmationIsGateNotRiskAction() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(
                action("request_confirmation", new JSONObject().put("reason", "请确认")),
                ctx("com.example.app", true, true, null));
        assertEquals(RiskPolicy.HIGH, d.level);
        assertFalse("确认门本身不再要求额外 grant", d.requiresConfirmation);
    }

    @Test
    public void trust001_decisionJsonCarriesTrustFields() throws Exception {
        RiskPolicy.Decision d = RiskPolicy.evaluate(clickAction("发送"),
                ctx("com.tencent.mm", true, false, null));
        JSONObject json = d.toJson();
        assertEquals("risk-policy.v3", json.optString("policy_id"));
        assertEquals("L1", json.optString("trust_level"));
        assertEquals("high_risk_never_exempt", json.optString("matched_rule"));
        assertEquals("irreversible", json.optString("action_class"));
        assertFalse(json.optBoolean("exempted"));
        assertTrue(json.optBoolean("requires_confirmation"));
    }
}
