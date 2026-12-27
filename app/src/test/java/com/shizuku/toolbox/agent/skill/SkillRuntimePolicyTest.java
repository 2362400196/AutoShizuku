package com.shizuku.toolbox.agent.skill;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Skill Runtime 策略：fallback.on_failure 归一化 / 失败结果语义 / verifier 模板替换 */
public class SkillRuntimePolicyTest {

    @Test
    public void normalizeOnFailureDefaultsToReplan() {
        assertEquals("replan", SkillRuntimePolicy.normalizeOnFailure(null));
        assertEquals("replan", SkillRuntimePolicy.normalizeOnFailure(""));
        assertEquals("replan", SkillRuntimePolicy.normalizeOnFailure("whatever"));
        assertEquals("replan", SkillRuntimePolicy.normalizeOnFailure("RETRY"));
        assertEquals("abort", SkillRuntimePolicy.normalizeOnFailure("abort"));
        assertEquals("abort", SkillRuntimePolicy.normalizeOnFailure("  ABORT "));
        assertTrue(SkillRuntimePolicy.isAbort("Abort"));
        assertFalse(SkillRuntimePolicy.isAbort("replan"));
        assertFalse(SkillRuntimePolicy.isAbort(null));
    }

    @Test
    public void abortMarksAbortedAndReplacesReplanHint() throws Exception {
        JSONObject out = new JSONObject()
                .put("final_status", "POSTCONDITION_FAILED")
                .put("replan_hint", "旧提示");
        JSONObject r = SkillRuntimePolicy.applyFailureFallback(out, "abort");
        assertEquals("abort", r.getString("fallback_on_failure"));
        assertEquals("abort", r.getString("fallback_action"));
        assertTrue(r.getBoolean("aborted"));
        assertFalse(r.getBoolean("replan_required"));
        String hint = r.getString("replan_hint");
        assertTrue(hint.contains("fallback.on_failure=abort"));
        assertTrue(hint.contains("POSTCONDITION_FAILED"));
        assertFalse(hint.contains("旧提示"));
    }

    @Test
    public void replanMarksReplanRequiredAndPrefixesHintOnce() throws Exception {
        JSONObject out = new JSONObject()
                .put("final_status", "FAILED")
                .put("replan_hint", "原有提示");
        JSONObject r = SkillRuntimePolicy.applyFailureFallback(out, "replan");
        assertEquals("replan", r.getString("fallback_on_failure"));
        assertEquals("replan", r.getString("fallback_action"));
        assertTrue(r.getBoolean("replan_required"));
        assertFalse(r.optBoolean("aborted", false));
        String hint = r.getString("replan_hint");
        assertTrue(hint.startsWith("技能 fallback.on_failure=replan"));
        assertTrue(hint.contains("原有提示"));
        // 重复应用不重复加前缀
        JSONObject r2 = SkillRuntimePolicy.applyFailureFallback(r, "replan");
        String hint2 = r2.getString("replan_hint");
        assertEquals(hint, hint2);
        assertEquals(1, countOccurrences(hint2, "技能 fallback.on_failure=replan"));
    }

    @Test
    public void replanWithoutOriginalHintStillSetsHint() throws Exception {
        JSONObject r = SkillRuntimePolicy.applyFailureFallback(new JSONObject(), "replan");
        assertEquals("replan", r.getString("fallback_on_failure"));
        assertTrue(r.getString("replan_hint").contains("fallback.on_failure=replan"));
        assertTrue(r.getBoolean("replan_required"));
    }

    @Test
    public void unknownModeFallsBackToReplan() throws Exception {
        JSONObject r = SkillRuntimePolicy.applyFailureFallback(new JSONObject(), "nope");
        assertEquals("replan", r.getString("fallback_on_failure"));
        assertTrue(r.getBoolean("replan_required"));
    }

    @Test
    public void resolveVerifierSubstitutesParamsAndHandlesEmpty() throws Exception {
        JSONObject tpl = new JSONObject()
                .put("foreground_package", "{app}")
                .put("visible_text", "发送给 {name}");
        JSONObject resolved = SkillRuntimePolicy.resolveVerifier(tpl,
                new JSONObject().put("app", "com.tencent.mm").put("name", "凡凡"));
        assertEquals("com.tencent.mm", resolved.getString("foreground_package"));
        assertEquals("发送给 凡凡", resolved.getString("visible_text"));
        // 空/缺省 verifier 返回空对象
        assertEquals(0, SkillRuntimePolicy.resolveVerifier(null, new JSONObject()).length());
        assertEquals(0, SkillRuntimePolicy.resolveVerifier(new JSONObject(), new JSONObject()).length());
    }

    private static int countOccurrences(String s, String sub) {
        int n = 0;
        int i = 0;
        while ((i = s.indexOf(sub, i)) >= 0) {
            n++;
            i += sub.length();
        }
        return n;
    }
}
