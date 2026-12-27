package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Skill 标准 v1：Input Schema（严格 JSON Schema 子集）结构校验与参数校验/默认值填充 */
public class SkillInputSchemaTest {

    private static SkillValidationException expectInvalid(JSONObject schema, String code) {
        try {
            SkillInputSchema.parse(schema);
            fail("期望抛出 " + code);
            return null;
        } catch (SkillValidationException e) {
            assertEquals(code, e.code);
            assertTrue(e.errors.length() > 0);
            return e;
        }
    }

    private static JSONObject schemaWithProp(String name, JSONObject prop) throws Exception {
        JSONObject props = new JSONObject();
        props.put(name, prop);
        return new JSONObject().put("type", "object").put("properties", props);
    }

    // ------------------------------------------------------------ 结构校验

    @Test
    public void validFixtureSchemaParses() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(SkillTestFixtures.schema());
        assertEquals("[app, text, wait_ms]", s.propertyNames().toString());
        assertEquals(1, s.requiredNames().length());
        assertEquals("text", s.requiredNames().optString(0));
        assertTrue(s.hasProperty("text"));
        assertFalse(s.hasProperty("other"));
        // toJson 往返一致
        SkillInputSchema again = SkillInputSchema.parse(s.toJson());
        assertEquals(s.propertyNames(), again.propertyNames());
    }

    @Test
    public void fromJsonEmptyReturnsNull() throws Exception {
        assertNull(SkillInputSchema.fromJson(null));
        assertNull(SkillInputSchema.fromJson(""));
        assertNull(SkillInputSchema.fromJson("   "));
        assertNotNull(SkillInputSchema.fromJson(SkillTestFixtures.schema().toString()));
        try {
            SkillInputSchema.fromJson("{not json");
            fail("非法 JSON 应抛 SKILL_SCHEMA_INVALID");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_SCHEMA_INVALID", e.code);
        }
    }

    @Test
    public void rejectsUnknownKeywordsAndBadStructure() throws Exception {
        // 未知关键字（写了不生效的 oneOf / $ref）
        JSONObject oneOf = schemaWithProp("x", new JSONObject().put("type", "string").put("oneOf", new JSONArray()));
        expectInvalid(oneOf, "SKILL_SCHEMA_INVALID");

        JSONObject ref = schemaWithProp("x", new JSONObject().put("type", "string").put("$ref", "#/a"));
        expectInvalid(ref, "SKILL_SCHEMA_INVALID");

        // 顶层必须 object
        expectInvalid(new JSONObject().put("type", "string"), "SKILL_SCHEMA_INVALID");
        expectInvalid(new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string")),
                "SKILL_SCHEMA_INVALID");

        // 缺少 type
        expectInvalid(new JSONObject().put("properties", new JSONObject()), "SKILL_SCHEMA_INVALID");

        // required 引用未声明参数
        JSONObject badReq = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject().put("a", new JSONObject().put("type", "string")))
                .put("required", new JSONArray().put("b"));
        SkillValidationException e = expectInvalid(badReq, "SKILL_SCHEMA_INVALID");
        assertTrue(e.errors.toString().contains("b"));

        // 重复 required
        JSONObject dupReq = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject().put("a", new JSONObject().put("type", "string")))
                .put("required", new JSONArray().put("a").put("a"));
        expectInvalid(dupReq, "SKILL_SCHEMA_INVALID");

        // default 不满足自身约束
        JSONObject badDefault = schemaWithProp("x", new JSONObject()
                .put("type", "integer").put("minimum", 10).put("default", 5));
        expectInvalid(badDefault, "SKILL_SCHEMA_INVALID");

        JSONObject badDefaultEnum = schemaWithProp("x", new JSONObject()
                .put("type", "string").put("enum", new JSONArray().put("a")).put("default", "b"));
        expectInvalid(badDefaultEnum, "SKILL_SCHEMA_INVALID");

        // minLength > maxLength
        expectInvalid(schemaWithProp("x", new JSONObject()
                .put("type", "string").put("minLength", 5).put("maxLength", 2)), "SKILL_SCHEMA_INVALID");

        // 数组缺 items
        expectInvalid(schemaWithProp("x", new JSONObject().put("type", "array")), "SKILL_SCHEMA_INVALID");

        // 非法正则
        expectInvalid(schemaWithProp("x", new JSONObject()
                .put("type", "string").put("pattern", "[")), "SKILL_SCHEMA_INVALID");

        // minimum > maximum / integer 的非整数边界
        expectInvalid(schemaWithProp("x", new JSONObject()
                .put("type", "integer").put("minimum", 10).put("maximum", 5)), "SKILL_SCHEMA_INVALID");
        expectInvalid(schemaWithProp("x", new JSONObject()
                .put("type", "integer").put("minimum", 1.5)), "SKILL_SCHEMA_INVALID");

        // 关键字与类型不匹配（boolean 上写 minLength）
        expectInvalid(schemaWithProp("x", new JSONObject()
                .put("type", "boolean").put("minLength", 1)), "SKILL_SCHEMA_INVALID");

        // enum 与类型不匹配
        expectInvalid(schemaWithProp("x", new JSONObject()
                .put("type", "integer").put("enum", new JSONArray().put("a"))), "SKILL_SCHEMA_INVALID");

        // properties 值不是对象
        expectInvalid(new JSONObject().put("type", "object")
                .put("properties", new JSONObject().put("x", "string")), "SKILL_SCHEMA_INVALID");
    }

    @Test
    public void nestedSchemasValidated() throws Exception {
        JSONObject nested = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("list", new JSONObject()
                                .put("type", "array")
                                .put("items", new JSONObject().put("type", "string").put("minLength", 1))
                                .put("minItems", 1)
                                .put("maxItems", 3)))
                .put("required", new JSONArray().put("list"));
        SkillInputSchema s = SkillInputSchema.parse(nested);
        assertTrue(s.hasProperty("list"));
        // 嵌套 items 里的非法关键字也能查出
        JSONObject badNested = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("list", new JSONObject()
                                .put("type", "array")
                                .put("items", new JSONObject().put("type", "string").put("unknown_kw", 1))));
        expectInvalid(badNested, "SKILL_SCHEMA_INVALID");
    }

    // ------------------------------------------------------------ 参数校验

    private static JSONObject fullSchema() throws Exception {
        JSONObject props = new JSONObject();
        props.put("name", new JSONObject()
                .put("type", "string").put("minLength", 2).put("maxLength", 8)
                .put("pattern", "^[a-z]+$"));
        props.put("count", new JSONObject()
                .put("type", "integer").put("minimum", 1).put("maximum", 10).put("default", 3));
        props.put("ratio", new JSONObject()
                .put("type", "number").put("minimum", 0).put("maximum", 1));
        props.put("flag", new JSONObject().put("type", "boolean").put("default", false));
        props.put("level", new JSONObject()
                .put("type", "string").put("enum", new JSONArray().put("low").put("mid").put("high"))
                .put("default", "mid"));
        props.put("tags", new JSONObject()
                .put("type", "array")
                .put("items", new JSONObject().put("type", "string").put("minLength", 1))
                .put("minItems", 1).put("maxItems", 2));
        props.put("target", new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("text", new JSONObject().put("type", "string"))
                        .put("index", new JSONObject().put("type", "integer").put("default", 0)))
                .put("required", new JSONArray().put("text")));
        return new JSONObject()
                .put("type", "object")
                .put("properties", props)
                .put("required", new JSONArray().put("name").put("tags").put("target"));
    }

    @Test
    public void validatesAllTypesAndFillsDefaults() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(fullSchema());
        JSONObject input = new JSONObject()
                .put("name", "abc")
                .put("ratio", 0.5)
                .put("tags", new JSONArray().put("x"))
                .put("target", new JSONObject().put("text", "hello"));
        SkillInputSchema.Result r = s.validate(input);
        assertTrue("应通过：" + r.errors, r.ok());
        assertEquals(3, r.params.getInt("count"));       // 默认值补齐
        assertFalse(r.params.getBoolean("flag"));         // 默认 false
        assertEquals("mid", r.params.getString("level")); // enum 默认值
        assertEquals(0, r.params.getJSONObject("target").getInt("index")); // 嵌套默认值
        assertEquals("abc", r.params.getString("name"));
        assertEquals(0.5, r.params.getDouble("ratio"), 1e-9);
        assertEquals("hello", r.params.getJSONObject("target").getString("text"));
        // Result.toJson
        JSONObject j = r.toJson();
        assertTrue(j.getBoolean("valid"));
        assertTrue(j.has("params"));
        assertEquals(0, j.getJSONArray("errors").length());
    }

    @Test
    public void rejectsMissingRequiredAndInvalidValues() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(fullSchema());

        // 缺必填
        SkillInputSchema.Result r1 = s.validate(new JSONObject());
        assertFalse(r1.ok());
        String e1 = r1.errors.toString();
        assertTrue(e1.contains("name"));
        assertTrue(e1.contains("tags"));
        assertTrue(e1.contains("target"));
        assertFalse(r1.toJson().has("params"));

        // 类型不符
        JSONObject badType = new JSONObject()
                .put("name", 123)
                .put("count", "3")
                .put("ratio", "0.5")
                .put("flag", "true")
                .put("tags", "x")
                .put("target", "oops");
        SkillInputSchema.Result r2 = s.validate(badType);
        assertFalse(r2.ok());
        assertTrue(r2.errors.toString().contains("name"));
        assertTrue(r2.errors.toString().contains("count"));
        assertTrue(r2.errors.toString().contains("ratio"));
        assertTrue(r2.errors.toString().contains("flag"));
        assertTrue(r2.errors.toString().contains("tags"));
        assertTrue(r2.errors.toString().contains("target"));

        // 约束不符
        JSONObject badConstraints = new JSONObject()
                .put("name", "A")                        // pattern + minLength
                .put("count", 11)                        // maximum
                .put("ratio", -0.1)                      // minimum
                .put("level", "ultra")                   // enum
                .put("tags", new JSONArray().put("a").put("b").put("c")) // maxItems
                .put("target", new JSONObject().put("text", "ok").put("extra", 1)); // 未知字段（additionalProperties 默认 false）
        SkillInputSchema.Result r3 = s.validate(badConstraints);
        assertFalse(r3.ok());
        String e3 = r3.errors.toString();
        assertTrue(e3, e3.contains("正则") || e3.contains("长度"));
        assertTrue(e3.contains("不能大于 10"));
        assertTrue(e3.contains("不能小于 0"));
        assertTrue(e3.contains("枚举"));
        assertTrue(e3.contains("元素个数"));
        assertTrue(e3.contains("extra"));

        // 数组元素类型
        SkillInputSchema.Result r4 = s.validate(new JSONObject()
                .put("name", "ok").put("tags", new JSONArray().put(1))
                .put("target", new JSONObject().put("text", "ok")));
        assertFalse(r4.ok());
        assertTrue(r4.errors.toString().contains("tags[0]"));

        // 嵌套缺必填
        SkillInputSchema.Result r5 = s.validate(new JSONObject()
                .put("name", "ok").put("tags", new JSONArray().put("x"))
                .put("target", new JSONObject()));
        assertFalse(r5.ok());
        assertTrue(r5.errors.toString().contains("target.text"));
    }

    @Test
    public void rejectsUndeclaredParamsUnlessAllowed() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(fullSchema());
        JSONObject input = new JSONObject()
                .put("name", "ok")
                .put("tags", new JSONArray().put("x"))
                .put("target", new JSONObject().put("text", "ok"))
                .put("shell_cmd", "rm -rf /");
        SkillInputSchema.Result r = s.validate(input);
        assertFalse(r.ok());
        assertTrue(r.errors.toString().contains("shell_cmd"));

        JSONObject permissive = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject())
                .put("additionalProperties", true);
        SkillInputSchema s2 = SkillInputSchema.parse(permissive);
        SkillInputSchema.Result r2 = s2.validate(new JSONObject().put("any", 1));
        assertTrue(r2.ok());
        assertEquals(1, r2.params.getInt("any"));
    }

    @Test
    public void explicitNullTreatedAsAbsent() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(fullSchema());
        JSONObject input = new JSONObject()
                .put("name", "ok")
                .put("count", JSONObject.NULL)     // 可选有默认 → 补默认
                .put("level", JSONObject.NULL)     // 可选有默认 → 补默认
                .put("tags", new JSONArray().put("x"))
                .put("target", new JSONObject().put("text", "ok"));
        SkillInputSchema.Result r = s.validate(input);
        assertTrue(r.errors.toString(), r.ok());
        assertEquals(3, r.params.getInt("count"));
        assertEquals("mid", r.params.getString("level"));

        // 必填传 null 视同缺参
        JSONObject withNullRequired = new JSONObject()
                .put("name", JSONObject.NULL)
                .put("tags", new JSONArray().put("x"))
                .put("target", new JSONObject().put("text", "ok"));
        SkillInputSchema.Result r2 = s.validate(withNullRequired);
        assertFalse(r2.ok());
        assertTrue(r2.errors.toString().contains("name"));
    }

    @Test
    public void validateNullInput() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(SkillTestFixtures.schema());
        SkillInputSchema.Result r = s.validate(null);
        assertFalse(r.ok());
        assertTrue(r.errors.toString().contains("text"));
        // 非必填参数仍补默认值
        assertEquals("com.example.app", r.params.getString("app"));
        assertEquals(800, r.params.getInt("wait_ms"));
    }

    @Test
    public void enumAndNumberEquality() throws Exception {
        JSONObject s = new JSONObject()
                .put("type", "object")
                .put("properties", new JSONObject()
                        .put("n", new JSONObject().put("type", "integer")
                                .put("enum", new JSONArray().put(1).put(2)))
                        .put("b", new JSONObject().put("type", "boolean")
                                .put("enum", new JSONArray().put(true))))
                .put("required", new JSONArray().put("n").put("b"));
        SkillInputSchema sc = SkillInputSchema.parse(s);
        assertTrue(sc.validate(new JSONObject().put("n", 2).put("b", true)).ok());
        assertFalse(sc.validate(new JSONObject().put("n", 3).put("b", true)).ok());
        assertFalse(sc.validate(new JSONObject().put("n", 1).put("b", false)).ok());
    }

    @Test
    public void defaultFixtureSchemaValidation() throws Exception {
        SkillInputSchema s = SkillInputSchema.parse(SkillTestFixtures.schema());
        SkillInputSchema.Result ok = s.validate(new JSONObject().put("text", "hello"));
        assertTrue(ok.errors.toString(), ok.ok());
        assertEquals("com.example.app", ok.params.getString("app"));
        assertEquals(800, ok.params.getInt("wait_ms"));
        List<String> names = s.propertyNames();
        assertEquals("app", names.get(0));
        assertEquals("text", names.get(1));
        assertEquals("wait_ms", names.get(2));
    }
}
