package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Skill 标准 v1 单测公共夹具：构造一个合法的标准技能包（演示「找输入框 → 输入文本」工作流）。
 * 参数：text（必填 string）、app（可选 string，默认 com.example.app）、wait_ms（可选 integer，默认 800，0~10000）。
 * 步骤：launch_app → click_node → input_text（带 postcondition 回读）。
 * 需要权限：ui.launch / ui.automation / ui.input。
 */
final class SkillTestFixtures {

    static final String SKILL_ID = "demo.send_text";

    private SkillTestFixtures() {
    }

    static JSONObject manifest() throws Exception {
        return new JSONObject()
                .put("schema_version", "1.0")
                .put("id", SKILL_ID)
                .put("name", "发送文本消息")
                .put("version", "1.0.0")
                .put("author", "test")
                .put("description", "在指定应用里找到输入框并输入一段文本")
                .put("runtime", "workflow")
                .put("risk", "medium")
                .put("permissions", new JSONArray().put("ui.launch").put("ui.automation").put("ui.input"))
                .put("tags", new JSONArray().put("demo").put("im"));
    }

    /** 不抛受检异常版本的 manifest()，便于无 throws 的测试方法使用 */
    static JSONObject safeManifest() {
        try {
            return manifest();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    static JSONObject schema() throws Exception {
        JSONObject props = new JSONObject();
        props.put("text", new JSONObject()
                .put("type", "string")
                .put("title", "文本")
                .put("description", "要输入的内容")
                .put("minLength", 1)
                .put("maxLength", 200));
        props.put("app", new JSONObject()
                .put("type", "string")
                .put("description", "目标应用包名")
                .put("default", "com.example.app"));
        props.put("wait_ms", new JSONObject()
                .put("type", "integer")
                .put("description", "输入后等待毫秒")
                .put("minimum", 0)
                .put("maximum", 10000)
                .put("default", 800));
        return new JSONObject()
                .put("type", "object")
                .put("properties", props)
                .put("required", new JSONArray().put("text"));
    }

    static JSONObject workflow() throws Exception {
        JSONArray steps = new JSONArray();
        steps.put(new JSONObject()
                .put("id", "s1")
                .put("type", "launch_app")
                .put("args", new JSONObject().put("package", "{app}")));
        steps.put(new JSONObject()
                .put("id", "s2")
                .put("type", "click_node")
                .put("selector", new JSONObject().put("text", "输入框").put("editable", true))
                .put("timeout_ms", 5000));
        steps.put(new JSONObject()
                .put("id", "s3")
                .put("type", "input_text")
                .put("args", new JSONObject().put("text", "{text}"))
                .put("postcondition", new JSONObject().put("text_equals", "{text}")));
        return new JSONObject()
                .put("app_package", "com.example.app")
                .put("steps", steps)
                .put("timeout_ms", 60000)
                .put("max_replays", 20)
                .put("max_fail_streak", 2);
    }

    static JSONObject verifier() throws Exception {
        return new JSONObject().put("foreground_package", "{app}");
    }

    static JSONObject bundle() throws Exception {
        return bundle("1.0.0");
    }

    static JSONObject bundle(String version) throws Exception {
        return new JSONObject()
                .put("manifest", manifest().put("version", version))
                .put("input_schema", schema())
                .put("workflow", workflow())
                .put("verifier", verifier())
                .put("skill_md", "# 发送文本消息\n\n在指定应用输入一段文本。\n");
    }

    /** 去掉 skill_md 的包（验证按 manifest 自动生成占位说明） */
    static JSONObject bundleWithoutMd() throws Exception {
        JSONObject b = bundle();
        b.remove("skill_md");
        return b;
    }
}
