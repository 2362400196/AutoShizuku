package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * 第三轮 Stage 2（隐私统一）自动化测试：
 * PRIV-001 短文本（如「明天见」）同样不留原文，脱敏幂等；
 * PRIV-002 嵌套对象 / 数组（actions / steps / params）逐层脱敏，白名单键不再让数组绕过。
 */
public class PrivacySanitizerTest {

    // ------------------------------------------------------------ PRIV-001

    @Test
    public void priv001_shortTextNeverStoredInPlaintext() throws Exception {
        String raw = "明天见";
        String red = PrivacySanitizer.redact(raw);
        assertFalse(red.contains(raw));
        assertTrue(red.startsWith("<redacted len=3 sha="));
        assertEquals("脱敏必须幂等", red, PrivacySanitizer.redact(red));

        String goal = PrivacySanitizer.goalSummary(raw);
        assertFalse(goal.contains(raw));
        assertTrue(goal.startsWith("goal[len=3,sha="));
        assertEquals(goal, PrivacySanitizer.goalSummary(raw));

        assertEquals("", PrivacySanitizer.redact(""));
        assertEquals("", PrivacySanitizer.redact(null));
        assertEquals("", PrivacySanitizer.goalSummary(null));
    }

    @Test
    public void priv001_freeTextIsRedactedAndHashIsStable() throws Exception {
        String a = PrivacySanitizer.redactFreeText("请帮我把这条消息发给凡凡");
        String b = PrivacySanitizer.redactFreeText("请帮我把这条消息发给凡凡");
        assertEquals(a, b);
        assertFalse(a.contains("凡凡"));
        assertTrue(a.contains("sha=" + PrivacySanitizer.shortHash("请帮我把这条消息发给凡凡")));
    }

    // ------------------------------------------------------------ PRIV-002

    @Test
    public void priv002_nestedObjectsAndArraysAreSanitized() throws Exception {
        JSONObject args = new JSONObject();
        args.put("text", "明天见");
        args.put("submit", true);
        args.put("x", 120);

        JSONObject action = new JSONObject();
        action.put("id", "a1");
        action.put("type", "input_text");
        action.put("args", args);

        JSONArray actions = new JSONArray();
        actions.put(action);

        JSONArray reasons = new JSONArray();
        reasons.put("设备端判定为高风险：发送");

        JSONObject displayOwners = new JSONObject();
        displayOwners.put("d1", "task-1");

        JSONObject src = new JSONObject();
        src.put("task_id", "task-1");
        src.put("goal", "给凡凡发消息说明天见");
        src.put("actions", actions);
        src.put("steps", new JSONArray().put("明天见"));
        src.put("reasons", reasons);
        src.put("policy_reasons", new JSONArray().put("高风险动作永不豁免"));
        src.put("display_owners", displayOwners);
        src.put("note", "这是一段备注文本");

        JSONObject out = PrivacySanitizer.sanitize(src);
        String dumped = out.toString();
        assertFalse("输出中不得出现任何原文", dumped.contains("明天见"));
        assertFalse(dumped.contains("凡凡"));
        assertFalse(dumped.contains("这是一段备注文本"));

        assertEquals("task-1", out.optString("task_id"));
        assertTrue(out.optString("goal").startsWith("<redacted len="));

        JSONObject oAction = out.getJSONArray("actions").getJSONObject(0);
        assertEquals("a1", oAction.optString("id"));
        assertEquals("input_text", oAction.optString("type"));
        JSONObject oArgs = oAction.getJSONObject("args");
        assertTrue(oArgs.optString("text").startsWith("<redacted"));
        assertTrue(oArgs.optBoolean("submit"));
        assertEquals(120, oArgs.optInt("x"));

        // 白名单键 + 数组：仅 reasons / policy_reasons 原样保留
        assertEquals("设备端判定为高风险：发送", out.getJSONArray("reasons").optString(0));
        assertEquals("高风险动作永不豁免", out.getJSONArray("policy_reasons").optString(0));
        assertTrue(out.getJSONArray("steps").optString(0).startsWith("<redacted"));

        // display_owners 为标识映射，原样保留
        assertEquals("task-1", out.getJSONObject("display_owners").optString("d1"));
    }

    @Test
    public void priv002_whitelistedArrayKeyCannotBypassWhenNotLiteralPolicy() throws Exception {
        // 白名单键 "params" + 数组：array 内字符串必须脱敏（历史绕过点）
        JSONObject src = new JSONObject();
        src.put("params", new JSONArray().put("我的银行卡密码是123456"));
        JSONObject out = PrivacySanitizer.sanitize(src);
        String dumped = out.toString();
        assertFalse(dumped.contains("123456"));
        assertTrue(out.getJSONArray("params").optString(0).startsWith("<redacted"));

        // 嵌套数组（数组里的数组）同样逐层脱敏
        JSONObject nested = new JSONObject();
        nested.put("actions", new JSONArray().put(new JSONArray().put("明天见")));
        JSONObject o2 = PrivacySanitizer.sanitize(nested);
        assertFalse(o2.toString().contains("明天见"));
        assertTrue(o2.getJSONArray("actions").getJSONArray(0).optString(0).startsWith("<redacted"));
    }

    @Test
    public void priv002_auditSanitizeArgsSharesSamePolicy() throws Exception {
        JSONObject args = new JSONObject();
        args.put("text", "明天见");
        args.put("package", "com.tencent.mm");
        args.put("direction", "down");

        JSONObject out = AuditLog.sanitizeArgs(args);
        assertFalse(out.toString().contains("明天见"));
        assertTrue(out.optString("text").startsWith("<redacted len=3"));
        assertEquals("com.tencent.mm", out.optString("package"));
        assertEquals("down", out.optString("direction"));
        assertNotNull(PrivacySanitizer.shortHash("x"));
        assertEquals(8, PrivacySanitizer.shortHash("x").length());
    }

    @Test
    public void priv002_safeKeyClassification() throws Exception {
        assertTrue(PrivacySanitizer.isSafeKey("task_id"));
        assertTrue(PrivacySanitizer.isSafeKey("status"));
        assertTrue(PrivacySanitizer.isSafeKey("trust_level"));
        assertFalse(PrivacySanitizer.isSafeKey("text"));
        assertFalse(PrivacySanitizer.isSafeKey("goal"));
        assertFalse(PrivacySanitizer.isSafeKey("note"));
        assertFalse(PrivacySanitizer.isSafeKey("title"));
        assertFalse(PrivacySanitizer.isSafeKey(null));
    }

    @Test
    public void p1_consentAuditKeepsScopeEnumButStillRedactsFreeText() throws Exception {
        // P1 raw_text_save_denied 审计：固定 scope/purpose 枚举需原样保留，方便定位范围
        JSONObject src = new JSONObject();
        src.put("raw_input_allowed", true);
        src.put("raw_input_scope", PrivacyConsent.SCOPE_DEBUG_SCREENSHOT_RAW);
        src.put("raw_input_purpose", PrivacyConsent.PURPOSE_DEBUG_SCREENSHOT);
        src.put("raw_input_expires_at", 123456789L);
        src.put("requested_scope", PrivacyConsent.SCOPE_TRAJECTORY_INPUT_RAW);
        src.put("requested_scope_allowed", false);
        src.put("note", "用户自由文本不得保留");

        JSONObject out = PrivacySanitizer.sanitize(src);
        assertEquals(PrivacyConsent.SCOPE_DEBUG_SCREENSHOT_RAW, out.optString("raw_input_scope"));
        assertEquals(PrivacyConsent.PURPOSE_DEBUG_SCREENSHOT, out.optString("raw_input_purpose"));
        assertEquals(PrivacyConsent.SCOPE_TRAJECTORY_INPUT_RAW, out.optString("requested_scope"));
        assertFalse(out.optBoolean("requested_scope_allowed", true));
        assertEquals(123456789L, out.optLong("raw_input_expires_at"));
        assertTrue("其它自由文本仍须脱敏", out.optString("note").startsWith("<redacted"));
    }
}
