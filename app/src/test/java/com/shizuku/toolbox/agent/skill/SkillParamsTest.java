package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Skill 模板参数替换（steps 与 verifier 共用 SkillParams）：类型透传 / 子串替换 / 递归 / 未提供占位保留 */
public class SkillParamsTest {

    @Test
    public void wholePlaceholderKeepsParamType() throws Exception {
        JSONObject params = new JSONObject()
                .put("x", 120)
                .put("y", 340)
                .put("flag", true)
                .put("box", new JSONObject().put("text", "确定"))
                .put("list", new JSONArray().put("a"));
        JSONArray steps = new JSONArray()
                .put(new JSONObject().put("type", "tap")
                        .put("args", new JSONObject().put("x", "{x}").put("y", "{y}")))
                .put(new JSONObject().put("type", "wait_until")
                        .put("args", new JSONObject().put("condition", "{box}")))
                .put(new JSONObject().put("type", "x").put("args", new JSONObject().put("ok", "{flag}")))
                .put(new JSONObject().put("type", "y").put("args", new JSONObject().put("items", "{list}")));
        JSONArray out = SkillParams.apply(steps, params);
        JSONObject tapArgs = out.getJSONObject(0).getJSONObject("args");
        assertEquals(120, tapArgs.get("x"));
        assertEquals(340, tapArgs.get("y"));
        assertTrue(tapArgs.get("x") instanceof Integer);
        assertEquals("确定", out.getJSONObject(1).getJSONObject("args")
                .getJSONObject("condition").getString("text"));
        assertEquals(Boolean.TRUE, out.getJSONObject(2).getJSONObject("args").get("ok"));
        assertEquals("a", out.getJSONObject(3).getJSONObject("args")
                .getJSONArray("items").getString(0));
    }

    @Test
    public void substringPlaceholderIsReplacedAndMissingKept() throws Exception {
        JSONObject params = new JSONObject().put("text", "你好").put("n", 3);
        JSONArray steps = new JSONArray()
                .put(new JSONObject().put("type", "input_text")
                        .put("args", new JSONObject()
                                .put("text", "前缀-{text}")
                                .put("desc", "{text}{n}次")
                                .put("keep", "{unknown}")));
        JSONArray out = SkillParams.apply(steps, params);
        JSONObject args = out.getJSONObject(0).getJSONObject("args");
        assertEquals("前缀-你好", args.getString("text"));
        assertEquals("你好3次", args.getString("desc"));
        assertEquals("{unknown}", args.getString("keep"));
    }

    @Test
    public void nestedStructuresRecursedAndTemplateNotMutated() throws Exception {
        JSONObject template = new JSONObject()
                .put("foreground_package", "{app}")
                .put("all", new JSONArray()
                        .put(new JSONObject().put("visible_text", "欢迎 {name}"))
                        .put(new JSONObject().put("text_equals", "{text}")));
        String before = template.toString();
        JSONObject params = new JSONObject().put("app", "com.demo").put("name", "小明").put("text", "hi");
        JSONObject resolved = SkillParams.applyCondition(template, params);
        assertEquals("com.demo", resolved.getString("foreground_package"));
        JSONArray all = resolved.getJSONArray("all");
        assertEquals("欢迎 小明", all.getJSONObject(0).getString("visible_text"));
        assertEquals("hi", all.getJSONObject(1).getString("text_equals"));
        // 原模板不被修改
        assertEquals(before, template.toString());
        assertEquals("{app}", template.getString("foreground_package"));
    }

    @Test
    public void nullParamsLeavePlaceholdersIntact() throws Exception {
        JSONObject template = new JSONObject().put("foreground_package", "{app}");
        JSONObject resolved = SkillParams.apply(template, null);
        assertEquals("{app}", resolved.getString("foreground_package"));
        JSONArray steps = new JSONArray().put(new JSONObject().put("type", "press_back"));
        JSONArray out = SkillParams.apply(steps, null);
        assertEquals(1, out.length());
        assertEquals("press_back", out.getJSONObject(0).getString("type"));
    }

    @Test
    public void numericSubstringRenderedAsText() throws Exception {
        JSONArray steps = new JSONArray()
                .put(new JSONObject().put("type", "x")
                        .put("args", new JSONObject().put("s", "第{n}条")));
        JSONArray out = SkillParams.apply(steps, new JSONObject().put("n", 2));
        assertEquals("第2条", out.getJSONObject(0).getJSONObject("args").getString("s"));
        assertFalse(out.getJSONObject(0).getJSONObject("args").get("s") instanceof Integer);
    }
}
