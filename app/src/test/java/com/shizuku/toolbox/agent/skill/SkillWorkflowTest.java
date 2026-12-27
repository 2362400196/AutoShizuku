package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Skill 标准 v1：Workflow 解析、步骤校验、权限推导、占位符收集与内部技能记录转换 */
public class SkillWorkflowTest {

    private static SkillValidationException expectInvalid(JSONObject wf, String code) {
        try {
            SkillWorkflow.parse(wf);
            fail("期望抛出 " + code);
            return null;
        } catch (SkillValidationException e) {
            assertEquals(code, e.code);
            assertTrue(e.errors.length() > 0);
            return e;
        }
    }

    private static JSONObject wfWithSteps(JSONArray steps) {
        try {
            return new JSONObject().put("steps", steps);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static JSONObject step(String type, JSONObject args) throws Exception {
        JSONObject s = new JSONObject().put("type", type);
        if (args != null) {
            s.put("args", args);
        }
        return s;
    }

    @Test
    public void validWorkflowParsesAndNormalizes() throws Exception {
        SkillWorkflow wf = SkillWorkflow.parse(SkillTestFixtures.workflow());
        assertEquals("com.example.app", wf.appPackage);
        assertEquals(60000, wf.totalTimeoutMs);
        assertEquals(20, wf.maxReplays);
        assertEquals(2, wf.maxFailStreak);
        assertEquals(3, wf.steps.length());
        assertEquals("s1", wf.steps.getJSONObject(0).getString("id"));
        assertEquals("s3", wf.steps.getJSONObject(2).getString("id"));
        // 权限推导：launch_app→ui.launch, click_node→ui.automation, input_text→ui.input
        Set<String> perms = wf.permissions();
        assertEquals(3, perms.size());
        assertTrue(perms.contains("ui.launch"));
        assertTrue(perms.contains("ui.automation"));
        assertTrue(perms.contains("ui.input"));
        // 占位符：{app} 与 {text}
        Set<String> ph = wf.placeholders();
        assertTrue(ph.contains("app"));
        assertTrue(ph.contains("text"));
        assertEquals(2, ph.size());
        // toJson 往返
        SkillWorkflow again = SkillWorkflow.parse(wf.toJson());
        assertEquals(wf.steps.length(), again.steps.length());
        assertEquals(wf.appPackage, again.appPackage);
    }

    @Test
    public void stepIdsAutoAssignedAndDuplicatesRejected() throws Exception {
        JSONArray steps = new JSONArray();
        steps.put(new JSONObject().put("type", "press_back"));
        steps.put(new JSONObject().put("type", "capture_screen"));
        SkillWorkflow wf = SkillWorkflow.parse(wfWithSteps(steps));
        assertEquals("s1", wf.steps.getJSONObject(0).getString("id"));
        assertEquals("s2", wf.steps.getJSONObject(1).getString("id"));
        assertEquals(2, wf.permissions().size()); // ui.navigation + ui.capture

        JSONArray dup = new JSONArray();
        dup.put(new JSONObject().put("id", "a").put("type", "press_back"));
        dup.put(new JSONObject().put("id", "a").put("type", "capture_screen"));
        SkillValidationException e = expectInvalid(wfWithSteps(dup), "SKILL_WORKFLOW_INVALID");
        assertTrue(e.getMessage().contains("重复") || e.errors.toString().contains("重复"));
    }

    @Test
    public void unknownFieldsAndActionTypesRejected() throws Exception {
        JSONObject top = SkillTestFixtures.workflow();
        top.put("script", "rm -rf /");
        expectInvalid(top, "SKILL_WORKFLOW_INVALID");

        JSONArray steps = new JSONArray();
        steps.put(new JSONObject().put("type", "press_back").put("shell", "id"));
        expectInvalid(wfWithSteps(steps), "SKILL_WORKFLOW_INVALID");

        JSONArray badType = new JSONArray();
        badType.put(new JSONObject().put("type", "run_shell").put("args", new JSONObject()));
        expectInvalid(wfWithSteps(badType), "SKILL_WORKFLOW_INVALID");

        // 缺 type
        JSONArray noType = new JSONArray();
        noType.put(new JSONObject().put("args", new JSONObject()));
        expectInvalid(wfWithSteps(noType), "SKILL_WORKFLOW_INVALID");
    }

    @Test
    public void stepCountLimits() throws Exception {
        JSONArray empty = new JSONArray();
        JSONObject top = new JSONObject().put("steps", empty);
        expectInvalid(top, "SKILL_WORKFLOW_INVALID");

        JSONObject noSteps = new JSONObject().put("app_package", "com.example.app");
        expectInvalid(noSteps, "SKILL_WORKFLOW_INVALID");

        JSONArray tooMany = new JSONArray();
        for (int i = 0; i < SkillWorkflow.MAX_STEPS + 1; i++) {
            tooMany.put(new JSONObject().put("type", "press_back"));
        }
        expectInvalid(new JSONObject().put("steps", tooMany), "SKILL_WORKFLOW_INVALID");

        // 正好 20 步合法
        JSONArray max = new JSONArray();
        for (int i = 0; i < SkillWorkflow.MAX_STEPS; i++) {
            max.put(new JSONObject().put("type", "press_back"));
        }
        SkillWorkflow wf = SkillWorkflow.parse(new JSONObject().put("steps", max));
        assertEquals(SkillWorkflow.MAX_STEPS, wf.steps.length());
    }

    @Test
    public void perTypeRequiredFieldsValidated() throws Exception {
        // click_node / long_click_node / find_node 需要 selector
        for (String t : new String[]{"click_node", "long_click_node", "find_node"}) {
            JSONArray a = new JSONArray();
            a.put(new JSONObject().put("type", t));
            expectInvalid(wfWithSteps(a), "SKILL_WORKFLOW_INVALID");
        }
        // selector 未知字段拒绝
        JSONArray badSel = new JSONArray();
        badSel.put(new JSONObject().put("type", "click_node")
                .put("selector", new JSONObject().put("txt", "x")));
        expectInvalid(wfWithSteps(badSel), "SKILL_WORKFLOW_INVALID");

        // input_text 需要非空 text
        JSONArray emptyText = new JSONArray();
        emptyText.put(new JSONObject().put("type", "input_text").put("args", new JSONObject().put("text", "")));
        expectInvalid(wfWithSteps(emptyText), "SKILL_WORKFLOW_INVALID");

        JSONArray tooLongText = new JSONArray();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 2001; i++) {
            sb.append('a');
        }
        tooLongText.put(new JSONObject().put("type", "input_text")
                .put("args", new JSONObject().put("text", sb.toString())));
        expectInvalid(wfWithSteps(tooLongText), "SKILL_WORKFLOW_INVALID");

        // tap 需要 x/y；swipe 需要四点
        JSONArray tap = new JSONArray();
        tap.put(new JSONObject().put("type", "tap").put("args", new JSONObject().put("x", 1)));
        expectInvalid(wfWithSteps(tap), "SKILL_WORKFLOW_INVALID");

        JSONArray swipe = new JSONArray();
        swipe.put(new JSONObject().put("type", "swipe")
                .put("args", new JSONObject().put("x1", 1).put("y1", 2).put("x2", 3)));
        expectInvalid(wfWithSteps(swipe), "SKILL_WORKFLOW_INVALID");

        // scroll.direction 枚举
        JSONArray scroll = new JSONArray();
        scroll.put(new JSONObject().put("type", "scroll")
                .put("args", new JSONObject().put("direction", "diagonal")));
        expectInvalid(wfWithSteps(scroll), "SKILL_WORKFLOW_INVALID");

        // wait_until 需要合法 condition
        JSONArray wait = new JSONArray();
        wait.put(new JSONObject().put("type", "wait_until")
                .put("args", new JSONObject().put("condition", new JSONObject().put("visible_txt", "x"))));
        expectInvalid(wfWithSteps(wait), "SKILL_WORKFLOW_INVALID");

        JSONArray waitOk = new JSONArray();
        waitOk.put(new JSONObject().put("type", "wait_until")
                .put("args", new JSONObject().put("condition", new JSONObject().put("visible_text", "首页"))));
        SkillWorkflow wfWait = SkillWorkflow.parse(wfWithSteps(waitOk));
        assertTrue(wfWait.permissions().isEmpty()); // wait_until 不需要权限

        // request_confirmation 需要 reason
        JSONArray confirm = new JSONArray();
        confirm.put(new JSONObject().put("type", "request_confirmation")
                .put("args", new JSONObject().put("reason", " ")));
        expectInvalid(wfWithSteps(confirm), "SKILL_WORKFLOW_INVALID");

        // launch_app 需要 package 或 app；包名格式校验（占位符允许）
        JSONArray launchEmpty = new JSONArray();
        launchEmpty.put(new JSONObject().put("type", "launch_app").put("args", new JSONObject()));
        expectInvalid(wfWithSteps(launchEmpty), "SKILL_WORKFLOW_INVALID");

        JSONArray launchPlaceholder = new JSONArray();
        launchPlaceholder.put(new JSONObject().put("type", "launch_app")
                .put("args", new JSONObject().put("package", "{app}")));
        SkillWorkflow wfLaunch = SkillWorkflow.parse(wfWithSteps(launchPlaceholder));
        assertTrue(wfLaunch.placeholders().contains("app"));
    }

    @Test
    public void limitsAndRetryValidated() throws Exception {
        JSONObject badTimeout = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        badTimeout.put("timeout_ms", 500);
        expectInvalid(badTimeout, "SKILL_WORKFLOW_INVALID");

        JSONObject badReplays = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        badReplays.put("max_replays", 0);
        expectInvalid(badReplays, "SKILL_WORKFLOW_INVALID");

        JSONObject badStreak = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        badStreak.put("max_fail_streak", 101);
        expectInvalid(badStreak, "SKILL_WORKFLOW_INVALID");

        JSONObject badStepTimeout = wfWithSteps(new JSONArray().put(
                new JSONObject().put("type", "press_back").put("timeout_ms", 100)));
        expectInvalid(badStepTimeout, "SKILL_WORKFLOW_INVALID");

        JSONObject badRetry = wfWithSteps(new JSONArray().put(
                new JSONObject().put("type", "press_back")
                        .put("retry", new JSONObject().put("max_attempts", 5))));
        expectInvalid(badRetry, "SKILL_WORKFLOW_INVALID");

        JSONObject badRetryKey = wfWithSteps(new JSONArray().put(
                new JSONObject().put("type", "press_back")
                        .put("retry", new JSONObject().put("forever", true))));
        expectInvalid(badRetryKey, "SKILL_WORKFLOW_INVALID");

        JSONObject badRisk = wfWithSteps(new JSONArray().put(
                new JSONObject().put("type", "press_back").put("risk", "extreme")));
        expectInvalid(badRisk, "SKILL_WORKFLOW_INVALID");

        JSONObject badOnFailure = wfWithSteps(new JSONArray().put(
                new JSONObject().put("type", "press_back").put("on_failure", "ignore")));
        expectInvalid(badOnFailure, "SKILL_WORKFLOW_INVALID");

        JSONObject badOptional = wfWithSteps(new JSONArray().put(
                new JSONObject().put("type", "press_back").put("optional", "yes")));
        expectInvalid(badOptional, "SKILL_WORKFLOW_INVALID");
    }

    @Test
    public void fallbackPolicyValidated() throws Exception {
        JSONObject okReplan = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        okReplan.put("fallback", new JSONObject().put("on_failure", "replan").put("auto_reset_retry", true));
        SkillWorkflow wf = SkillWorkflow.parse(okReplan);
        assertEquals("replan", wf.onFailure);
        assertTrue(wf.autoResetRetry);

        JSONObject okAbort = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        okAbort.put("fallback", new JSONObject().put("on_failure", "abort"));
        SkillWorkflow wfAbort = SkillWorkflow.parse(okAbort);
        assertEquals("abort", wfAbort.onFailure);
        assertFalse(wfAbort.autoResetRetry);

        // abort + auto_reset_retry 互斥
        JSONObject conflict = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        conflict.put("fallback", new JSONObject().put("on_failure", "abort").put("auto_reset_retry", true));
        expectInvalid(conflict, "SKILL_WORKFLOW_INVALID");

        JSONObject badValue = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        badValue.put("fallback", new JSONObject().put("on_failure", "retry_forever"));
        expectInvalid(badValue, "SKILL_WORKFLOW_INVALID");

        JSONObject badKey = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        badKey.put("fallback", new JSONObject().put("loop", true));
        expectInvalid(badKey, "SKILL_WORKFLOW_INVALID");
    }

    @Test
    public void preconditionValidatedAndCollected() throws Exception {
        JSONObject wf = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        wf.put("precondition", new JSONObject().put("visible_text", "在{target}页面"));
        SkillWorkflow parsed = SkillWorkflow.parse(wf);
        assertTrue(parsed.placeholders().contains("target"));

        JSONObject bad = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        bad.put("precondition", new JSONObject().put("bogus", 1));
        expectInvalid(bad, "SKILL_WORKFLOW_INVALID");

        JSONObject badPkg = wfWithSteps(new JSONArray().put(new JSONObject().put("type", "press_back")));
        badPkg.put("app_package", "not a package");
        expectInvalid(badPkg, "SKILL_WORKFLOW_INVALID");
    }

    @Test
    public void permissionMappingIsLeastPrivilege() throws Exception {
        assertEquals("ui.launch", SkillWorkflow.permissionForActionType("launch_app"));
        assertEquals("ui.automation", SkillWorkflow.permissionForActionType("click_node"));
        assertEquals("ui.automation", SkillWorkflow.permissionForActionType("long_click_node"));
        assertEquals("ui.automation", SkillWorkflow.permissionForActionType("find_node"));
        assertEquals("ui.gesture", SkillWorkflow.permissionForActionType("tap"));
        assertEquals("ui.gesture", SkillWorkflow.permissionForActionType("swipe"));
        assertEquals("ui.gesture", SkillWorkflow.permissionForActionType("scroll"));
        assertEquals("ui.input", SkillWorkflow.permissionForActionType("input_text"));
        assertEquals("ui.navigation", SkillWorkflow.permissionForActionType("press_back"));
        assertEquals("ui.capture", SkillWorkflow.permissionForActionType("capture_screen"));
        // 无需权限的动作
        assertNull(SkillWorkflow.permissionForActionType("wait_until"));
        assertNull(SkillWorkflow.permissionForActionType("request_confirmation"));
        // 未知动作无权限映射（会被白名单拦截）
        assertNull(SkillWorkflow.permissionForActionType("run_shell"));
        assertNull(SkillWorkflow.permissionForActionType(null));
    }

    @Test
    public void toSkillRecordProducesStoreRecord() throws Exception {
        SkillWorkflow wf = SkillWorkflow.parse(SkillTestFixtures.workflow());
        SkillManifest m = SkillManifest.parse(SkillTestFixtures.manifest());
        SkillInputSchema schema = SkillInputSchema.parse(SkillTestFixtures.schema());
        JSONObject rec = wf.toSkillRecord(m, schema, SkillTestFixtures.verifier());
        assertEquals(SkillTestFixtures.SKILL_ID, rec.getString("skill_id"));
        assertEquals("package", rec.getString("source"));
        assertEquals("com.example.app", rec.getString("app_package"));
        assertEquals("在指定应用里找到输入框并输入一段文本", rec.getString("intent_desc"));
        JSONArray params = rec.getJSONArray("params");
        assertEquals(1, params.length());
        assertEquals("text", params.getString(0));
        assertEquals(3, rec.getJSONArray("steps").length());
        assertEquals("1.0.0", rec.getString("package_version"));
        assertEquals(3, rec.getJSONArray("permissions").length());
        assertEquals(60000, rec.getInt("total_timeout_ms"));
        assertEquals(20, rec.getInt("max_replays"));
        assertEquals(2, rec.getInt("max_fail_streak"));
        // 未配置 fallback 时默认 replan（运行时据此决定是否继续自动重新规划）
        assertEquals("replan", rec.getString("fallback_on_failure"));
        JSONObject schemaOut = rec.getJSONObject("input_schema");
        assertTrue(schemaOut.has("properties"));
        assertEquals("{app}", rec.getJSONObject("verify").getString("foreground_package"));
        // steps 中仍保留占位符（运行时才做参数替换）
        assertTrue(rec.getJSONArray("steps").toString().contains("{text}"));
        // 未配置 precondition / auto_reset_retry 时不下发
        assertFalse(rec.has("precondition"));
        assertFalse(rec.has("auto_reset_retry"));
        assertTrue(rec.getString("notes").contains("skill-package " + SkillTestFixtures.SKILL_ID + "@1.0.0"));
    }

    @Test
    public void toSkillRecordCarriesFallbackAbort() throws Exception {
        JSONObject wfJson = SkillTestFixtures.workflow()
                .put("fallback", new JSONObject().put("on_failure", "abort"));
        SkillWorkflow wf = SkillWorkflow.parse(wfJson);
        SkillManifest m = SkillManifest.parse(SkillTestFixtures.manifest());
        SkillInputSchema schema = SkillInputSchema.parse(SkillTestFixtures.schema());
        JSONObject rec = wf.toSkillRecord(m, schema, SkillTestFixtures.verifier());
        assertEquals("abort", rec.getString("fallback_on_failure"));
    }

    @Test
    public void parseRejectsInvalidFallbackOnFailure() {
        JSONObject wfJson;
        try {
            wfJson = SkillTestFixtures.workflow()
                    .put("fallback", new JSONObject().put("on_failure", "retry"));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        expectInvalid(wfJson, "SKILL_WORKFLOW_INVALID");
    }

    @Test
    public void parseRejectsAbortWithAutoResetRetry() {
        JSONObject wfJson;
        try {
            wfJson = SkillTestFixtures.workflow()
                    .put("fallback", new JSONObject()
                            .put("on_failure", "abort")
                            .put("auto_reset_retry", true));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        expectInvalid(wfJson, "SKILL_WORKFLOW_INVALID");
    }
}
