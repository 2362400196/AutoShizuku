package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Skill 标准 v1：Manifest 解析、必填/未知字段/权限词表/版本/兼容性校验 */
public class SkillManifestTest {

    private static SkillValidationException expectFail(JSONObject manifest, String code) {
        try {
            SkillManifest.parse(manifest);
            fail("期望抛出 " + code);
            return null;
        } catch (SkillValidationException e) {
            assertEquals(code, e.code);
            if (manifest != null) {
                assertTrue("errors 不应为空", e.errors.length() > 0);
            }
            return e;
        }
    }

    @Test
    public void validManifestParses() throws Exception {
        SkillManifest m = SkillManifest.parse(SkillTestFixtures.manifest());
        assertEquals("1.0", m.schemaVersion);
        assertEquals(SkillTestFixtures.SKILL_ID, m.id);
        assertEquals("发送文本消息", m.name);
        assertEquals("1.0.0", m.version);
        assertEquals("workflow", m.runtime);
        assertEquals("medium", m.risk);
        assertEquals(3, m.permissions.size());
        assertTrue(m.permissions.contains("ui.launch"));
        assertTrue(m.permissions.contains("ui.automation"));
        assertTrue(m.permissions.contains("ui.input"));
        assertEquals(2, m.tags.size());
        assertEquals("test", m.author);
        assertEquals("workflow.json", m.entry);
        // 规范化输出可再次解析（往返一致）
        SkillManifest again = SkillManifest.parse(m.toJson());
        assertEquals(m.id, again.id);
        assertEquals(m.version, again.version);
        assertEquals(m.permissions, again.permissions);
    }

    @Test
    public void defaultRiskIsMediumAndEmptyPermissionsAllowed() throws Exception {
        JSONObject j = SkillTestFixtures.manifest();
        j.remove("risk");
        j.remove("author");
        j.remove("description");
        j.remove("tags");
        j.put("permissions", new JSONArray()); // 无权限技能（如只用 wait_until）显式写 []
        SkillManifest m = SkillManifest.parse(j);
        assertEquals("medium", m.risk);
        assertEquals("", m.author);
        assertEquals("", m.description);
        assertTrue(m.permissions.isEmpty());
        assertTrue(m.tags.isEmpty());
    }

    @Test
    public void missingRequiredFieldsRejected() throws Exception {
        JSONObject j = SkillTestFixtures.safeManifest();
        j.remove("schema_version");
        j.remove("id");
        j.remove("name");
        j.remove("version");
        j.remove("runtime");
        j.remove("permissions");
        SkillValidationException e = expectFail(j, "SKILL_MANIFEST_INVALID");
        assertTrue(e.errors.length() >= 6);
    }

    @Test
    public void unknownFieldRejected() throws Exception {
        JSONObject j = SkillTestFixtures.safeManifest();
        j.put("shell", true);
        SkillValidationException e = expectFail(j, "SKILL_MANIFEST_INVALID");
        assertTrue(e.getMessage().contains("shell") || e.errors.toString().contains("shell"));
    }

    @Test
    public void schemaVersionMustBeSupported() throws Exception {
        JSONObject j = SkillTestFixtures.safeManifest();
        j.put("schema_version", "2.0");
        expectFail(j, "SKILL_MANIFEST_INVALID");
    }

    @Test
    public void runtimeOnlyWorkflowInV1() throws Exception {
        JSONObject j = SkillTestFixtures.safeManifest();
        j.put("runtime", "native");
        expectFail(j, "SKILL_MANIFEST_INVALID");
        JSONObject j2 = SkillTestFixtures.safeManifest();
        j2.put("entry", "other.json");
        expectFail(j2, "SKILL_MANIFEST_INVALID");
    }

    @Test
    public void idRules() throws Exception {
        String[] bad = {"A.b", "bad/id", "bad\\id", "..", "a", "bad id", "bad..id", "-ab", "ab-", "a.b!"};
        for (String id : bad) {
            JSONObject j = SkillTestFixtures.safeManifest();
            j.put("id", id);
            expectFail(j, "SKILL_MANIFEST_INVALID");
        }
        String[] good = {"ab", "demo.send_text", "wechat-send", "a1.b2.c3", "x_y.z"};
        for (String id : good) {
            JSONObject j = SkillTestFixtures.safeManifest();
            j.put("id", id);
            try {
                SkillManifest m = SkillManifest.parse(j);
                assertEquals(id, m.id);
            } catch (SkillValidationException e) {
                fail("合法 id 不应被拒绝：" + id + " -> " + e.getMessage());
            }
        }
    }

    @Test
    public void versionMustBeSemver() throws Exception {
        for (String v : new String[]{"1.0", "v1.0.0", "1", "", "1.0.0.0", "abc"}) {
            JSONObject j = SkillTestFixtures.safeManifest();
            j.put("version", v);
            expectFail(j, "SKILL_MANIFEST_INVALID");
        }
    }

    @Test
    public void permissionsUseLeastPrivilegeVocabulary() throws Exception {
        // 明确拒绝任意 Shell / 文件 / 网络等越界权限
        for (String p : new String[]{"shell", "shell.exec", "file.read", "file.write", "root", "net.http", "UI.INPUT"}) {
            JSONObject j = SkillTestFixtures.safeManifest();
            j.put("permissions", new JSONArray().put(p));
            SkillValidationException e = expectFail(j, "SKILL_MANIFEST_INVALID");
            assertTrue(e.errors.toString().contains(p));
        }
        // 重复声明拒绝
        JSONObject dup = SkillTestFixtures.safeManifest();
        dup.put("permissions", new JSONArray().put("ui.input").put("ui.input"));
        expectFail(dup, "SKILL_MANIFEST_INVALID");
        // 非数组拒绝
        JSONObject nonArr = SkillTestFixtures.safeManifest();
        nonArr.put("permissions", "ui.input");
        expectFail(nonArr, "SKILL_MANIFEST_INVALID");
    }

    @Test
    public void riskValues() throws Exception {
        for (String r : new String[]{"low", "medium", "high"}) {
            JSONObject j = SkillTestFixtures.safeManifest();
            j.put("risk", r);
            try {
                assertEquals(r, SkillManifest.parse(j).risk);
            } catch (SkillValidationException e) {
                fail("合法 risk 不应被拒绝：" + r);
            }
        }
        JSONObject bad = SkillTestFixtures.safeManifest();
        bad.put("risk", "critical");
        expectFail(bad, "SKILL_MANIFEST_INVALID");
        assertEquals(0, SkillManifest.riskRank("low"));
        assertEquals(1, SkillManifest.riskRank("medium"));
        assertEquals(2, SkillManifest.riskRank("high"));
    }

    @Test
    public void tagsValidation() throws Exception {
        JSONObject tooMany = SkillTestFixtures.safeManifest();
        JSONArray ta = new JSONArray();
        for (int i = 0; i < 11; i++) {
            ta.put("t" + i);
        }
        tooMany.put("tags", ta);
        expectFail(tooMany, "SKILL_MANIFEST_INVALID");

        JSONObject badTag = SkillTestFixtures.safeManifest();
        badTag.put("tags", new JSONArray().put("Bad Tag"));
        expectFail(badTag, "SKILL_MANIFEST_INVALID");

        JSONObject dupTag = SkillTestFixtures.safeManifest();
        dupTag.put("tags", new JSONArray().put("im").put("im"));
        expectFail(dupTag, "SKILL_MANIFEST_INVALID");
    }

    @Test
    public void minRuntimeVersionAndCompatibility() throws Exception {
        JSONObject j = SkillTestFixtures.manifest();
        j.put("min_runtime_version", "1.29.0");
        j.put("compatibility", new JSONObject()
                .put("min_android_sdk", 33)
                .put("packages", new JSONArray().put("com.tencent.mm")));
        SkillManifest m = SkillManifest.parse(j);
        assertEquals("1.29.0", m.minRuntimeVersion);
        assertEquals(33, m.minAndroidSdk);
        assertEquals(1, m.compatibilityPackages.size());

        JSONObject badMin = SkillTestFixtures.manifest();
        badMin.put("min_runtime_version", "1.29");
        expectFail(badMin, "SKILL_MANIFEST_INVALID");

        JSONObject badSdk = SkillTestFixtures.manifest();
        badSdk.put("compatibility", new JSONObject().put("min_android_sdk", 33.5));
        expectFail(badSdk, "SKILL_MANIFEST_INVALID");

        JSONObject badPkg = SkillTestFixtures.manifest();
        badPkg.put("compatibility", new JSONObject().put("packages", new JSONArray().put("not a package")));
        expectFail(badPkg, "SKILL_MANIFEST_INVALID");

        JSONObject badCompKey = SkillTestFixtures.manifest();
        badCompKey.put("compatibility", new JSONObject().put("max_android_sdk", 34));
        expectFail(badCompKey, "SKILL_MANIFEST_INVALID");

        // 规范化输出保留兼容性字段
        SkillManifest again = SkillManifest.parse(m.toJson());
        assertEquals(33, again.minAndroidSdk);
        assertFalse(again.compatibilityPackages.isEmpty());
    }

    @Test
    public void normalizeTrimsTextFields() throws Exception {
        JSONObject j = SkillTestFixtures.safeManifest();
        j.put("name", "  发送消息  ");
        j.put("author", "  someone  ");
        j.put("description", "  说明  ");
        SkillManifest m = SkillManifest.parse(j);
        assertEquals("发送消息", m.name);
        assertEquals("someone", m.author);
        assertEquals("说明", m.description);
    }

    @Test
    public void tooLongTextRejected() throws Exception {
        JSONObject j = SkillTestFixtures.safeManifest();
        j.put("name", repeat('a', 81));
        expectFail(j, "SKILL_MANIFEST_INVALID");

        JSONObject j2 = SkillTestFixtures.safeManifest();
        j2.put("description", repeat('a', 501));
        expectFail(j2, "SKILL_MANIFEST_INVALID");

        JSONObject j3 = SkillTestFixtures.safeManifest();
        j3.put("author", repeat('a', 81));
        expectFail(j3, "SKILL_MANIFEST_INVALID");

        SkillValidationException e = expectFail(null, "SKILL_MANIFEST_INVALID");
        assertTrue(e.getMessage().contains("空"));
    }

    private static String repeat(char c, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            sb.append(c);
        }
        return sb.toString();
    }
}
