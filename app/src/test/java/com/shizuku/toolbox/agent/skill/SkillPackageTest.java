package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Skill 标准 v1：技能包交叉校验（占位符/权限）、环境兼容、目录读写与标准包往返 */
public class SkillPackageTest {

    private static SkillValidationException expectFail(JSONObject bundle, String code) {
        try {
            SkillPackage.fromBundle(bundle);
            fail("期望抛出 " + code);
            return null;
        } catch (SkillValidationException e) {
            assertEquals(code, e.code);
            assertTrue(e.errors.length() > 0);
            return e;
        }
    }

    @Test
    public void validBundleParsesAndRoundTrips() throws Exception {
        SkillPackage pkg = SkillPackage.fromBundle(SkillTestFixtures.bundle());
        assertEquals(SkillTestFixtures.SKILL_ID, pkg.manifest().id);
        assertEquals("1.0.0", pkg.manifest().version);
        assertEquals(3, pkg.workflow().steps.length());
        assertEquals(3, pkg.schema().propertyNames().size());
        assertEquals("{app}", pkg.verifier().getString("foreground_package"));
        assertTrue(pkg.warnings().isEmpty());

        JSONObject exported = pkg.toBundle();
        assertTrue(exported.has("manifest"));
        assertTrue(exported.has("input_schema"));
        assertTrue(exported.has("workflow"));
        assertTrue(exported.has("verifier"));
        assertTrue(exported.has("skill_md"));

        SkillPackage again = SkillPackage.fromBundle(exported);
        assertEquals(pkg.manifest().id, again.manifest().id);
        assertEquals(pkg.manifest().permissions, again.manifest().permissions);
        assertEquals(pkg.workflow().steps.length(), again.workflow().steps.length());
        assertEquals(pkg.schema().propertyNames(), again.schema().propertyNames());
    }

    @Test
    public void missingOrMalformedComponentsRejected() throws Exception {
        try {
            SkillPackage.fromBundle(null);
            fail("空包应被拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_PACKAGE_INVALID", e.code);
        }

        JSONObject noManifest = SkillTestFixtures.bundle();
        noManifest.remove("manifest");
        expectFail(noManifest, "SKILL_PACKAGE_INVALID");

        JSONObject noSchema = SkillTestFixtures.bundle();
        noSchema.remove("input_schema");
        expectFail(noSchema, "SKILL_PACKAGE_INVALID");

        JSONObject noWorkflow = SkillTestFixtures.bundle();
        noWorkflow.remove("workflow");
        expectFail(noWorkflow, "SKILL_PACKAGE_INVALID");

        // 多处错误一次性汇总
        JSONObject allBad = new JSONObject();
        allBad.put("manifest", new JSONObject());
        allBad.put("input_schema", new JSONObject());
        allBad.put("workflow", new JSONObject());
        SkillValidationException e = expectFail(allBad, "SKILL_PACKAGE_INVALID");
        assertTrue(e.errors.length() >= 3);

        // manifest 内部错误保留 code 归类为 SKILL_PACKAGE_INVALID（带前缀）
        JSONObject badManifest = SkillTestFixtures.bundle();
        badManifest.getJSONObject("manifest").put("version", "1.0");
        SkillValidationException e2 = expectFail(badManifest, "SKILL_PACKAGE_INVALID");
        assertTrue(e2.errors.toString().contains("manifest"));
    }

    @Test
    public void undeclaredPlaceholderRejected() throws Exception {
        JSONObject b = SkillTestFixtures.bundle();
        b.getJSONObject("workflow").getJSONArray("steps").getJSONObject(2)
                .getJSONObject("args").put("text", "{not_declared}");
        SkillValidationException e = expectFail(b, "SKILL_PERMISSION_OR_PARAM_UNDECLARED");
        assertTrue(e.errors.toString().contains("not_declared"));

        // verifier 里的占位符同样必须声明
        JSONObject b2 = SkillTestFixtures.bundle();
        b2.put("verifier", new JSONObject().put("visible_text_contains", "{ghost}"));
        SkillValidationException e2 = expectFail(b2, "SKILL_PERMISSION_OR_PARAM_UNDECLARED");
        assertTrue(e2.errors.toString().contains("ghost"));

        // precondition 里的占位符同样必须声明
        JSONObject b3 = SkillTestFixtures.bundle();
        b3.getJSONObject("workflow").put("precondition", new JSONObject().put("visible_text", "{nope}"));
        SkillValidationException e3 = expectFail(b3, "SKILL_PERMISSION_OR_PARAM_UNDECLARED");
        assertTrue(e3.errors.toString().contains("nope"));
    }

    @Test
    public void undeclaredPermissionRejected() throws Exception {
        // manifest 只声明 ui.launch，但工作流需要 ui.automation + ui.input
        JSONObject b = SkillTestFixtures.bundle();
        b.getJSONObject("manifest").put("permissions", new JSONArray().put("ui.launch"));
        SkillValidationException e = expectFail(b, "SKILL_PERMISSION_OR_PARAM_UNDECLARED");
        String all = e.errors.toString();
        assertTrue(all.contains("ui.automation"));
        assertTrue(all.contains("ui.input"));

        // 多声明权限是允许的（但仍为最小权限词表内）
        JSONObject b2 = SkillTestFixtures.bundle();
        b2.getJSONObject("manifest").put("permissions",
                new JSONArray().put("ui.launch").put("ui.automation").put("ui.input").put("ui.capture"));
        SkillPackage pkg = SkillPackage.fromBundle(b2);
        assertEquals(4, pkg.manifest().permissions.size());
    }

    @Test
    public void verifierAndSkillMdValidated() throws Exception {
        JSONObject badVerifier = SkillTestFixtures.bundle();
        badVerifier.put("verifier", new JSONObject().put("visible_txt", "x"));
        expectFail(badVerifier, "SKILL_PACKAGE_INVALID");

        JSONObject badVerifierType = SkillTestFixtures.bundle();
        badVerifierType.put("verifier", "visible_text=x");
        expectFail(badVerifierType, "SKILL_PACKAGE_INVALID");

        JSONObject badMd = SkillTestFixtures.bundle();
        badMd.put("skill_md", 123);
        expectFail(badMd, "SKILL_PACKAGE_INVALID");

        JSONObject tooLongMd = SkillTestFixtures.bundle();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 20001; i++) {
            sb.append('a');
        }
        tooLongMd.put("skill_md", sb.toString());
        expectFail(tooLongMd, "SKILL_PACKAGE_INVALID");

        // 空 verifier 对象允许（表示不额外校验完成条件）
        JSONObject emptyVerifier = SkillTestFixtures.bundle();
        emptyVerifier.put("verifier", new JSONObject());
        SkillPackage pkg = SkillPackage.fromBundle(emptyVerifier);
        assertEquals(0, pkg.verifier().length());
    }

    @Test
    public void missingSkillMdGeneratesPlaceholderAndWarning() throws Exception {
        SkillPackage pkg = SkillPackage.fromBundle(SkillTestFixtures.bundleWithoutMd());
        assertTrue(pkg.skillMd().isEmpty());
        assertFalse(pkg.warnings().isEmpty());
        String md = pkg.resolvedSkillMd();
        assertTrue(md.contains(SkillTestFixtures.SKILL_ID));
        assertTrue(md.contains("1.0.0"));
        assertTrue(md.contains("text"));
        assertTrue(md.contains("launch_app"));
        // 导出包会带上生成的 skill.md
        assertTrue(pkg.toBundle().getString("skill_md").contains(SkillTestFixtures.SKILL_ID));
    }

    @Test
    public void environmentCompatibility() throws Exception {
        SkillPackage plain = SkillPackage.fromBundle(SkillTestFixtures.bundle());
        assertTrue(plain.checkEnvironment("1.29.0", 33).isEmpty());
        assertTrue(plain.checkEnvironment("1.0.0", 21).isEmpty());

        JSONObject minRuntime = SkillTestFixtures.bundle();
        minRuntime.getJSONObject("manifest").put("min_runtime_version", "1.30.0");
        SkillPackage p1 = SkillPackage.fromBundle(minRuntime);
        List<String> errs = p1.checkEnvironment("1.29.0", 33);
        assertEquals(1, errs.size());
        assertTrue(errs.get(0).contains("min_runtime_version"));
        assertTrue(p1.checkEnvironment("1.30.0", 33).isEmpty());
        assertTrue(p1.checkEnvironment("1.30.1", 33).isEmpty());

        JSONObject minSdk = SkillTestFixtures.bundle();
        minSdk.getJSONObject("manifest").put("compatibility",
                new JSONObject().put("min_android_sdk", 35));
        SkillPackage p2 = SkillPackage.fromBundle(minSdk);
        assertEquals(1, p2.checkEnvironment("1.29.0", 33).size());
        assertTrue(p2.checkEnvironment("1.29.0", 35).isEmpty());
        assertTrue(p2.checkEnvironment("1.29.0", 36).isEmpty());

        // 同时不兼容：汇总两条
        JSONObject both = SkillTestFixtures.bundle();
        both.getJSONObject("manifest")
                .put("min_runtime_version", "9.0.0")
                .put("compatibility", new JSONObject().put("min_android_sdk", 99));
        SkillPackage p3 = SkillPackage.fromBundle(both);
        assertEquals(2, p3.checkEnvironment("1.29.0", 33).size());
    }

    @Test
    public void directoryRoundTripWritesStandardLayout() throws Exception {
        File dir = Files.createTempDirectory("skillpkg").toFile();
        SkillPackage original = SkillPackage.fromBundle(SkillTestFixtures.bundle());
        original.writeToDirectory(dir);

        assertTrue(new File(dir, "manifest.json").isFile());
        assertTrue(new File(dir, "input.schema.json").isFile());
        assertTrue(new File(dir, "workflow.json").isFile());
        assertTrue(new File(dir, "verifier.json").isFile());
        assertTrue(new File(dir, "skill.md").isFile());

        String manifestText = new String(Files.readAllBytes(new File(dir, "manifest.json").toPath()),
                StandardCharsets.UTF_8);
        assertTrue(manifestText.contains(SkillTestFixtures.SKILL_ID));

        SkillPackage read = SkillPackage.readFromDirectory(dir);
        assertEquals(original.manifest().id, read.manifest().id);
        assertEquals(original.manifest().version, read.manifest().version);
        assertEquals(original.workflow().steps.length(), read.workflow().steps.length());
        assertEquals(original.schema().propertyNames(), read.schema().propertyNames());
        assertEquals(original.verifier().getString("foreground_package"),
                read.verifier().getString("foreground_package"));
        assertEquals(original.skillMd(), read.skillMd());
    }

    @Test
    public void directoryReadErrors() throws Exception {
        try {
            SkillPackage.readFromDirectory(new File("/nonexistent/path/xyz"));
            fail("不存在目录应抛 SKILL_NOT_FOUND");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }

        File dir = Files.createTempDirectory("skillpkgmissing").toFile();
        // 缺 manifest.json 等文件
        try {
            SkillPackage.readFromDirectory(dir);
            fail("缺文件应抛 SKILL_NOT_FOUND");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_PACKAGE_INVALID", e.code);
            assertTrue(e.errors.toString().contains("manifest.json"));
        }

        // 文件存在但内容非法
        File bad = Files.createTempDirectory("skillpkgbad").toFile();
        Files.write(new File(bad, "manifest.json").toPath(), "{oops".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(bad, "input.schema.json").toPath(),
                "{\"type\":\"object\",\"properties\":{}}".getBytes(StandardCharsets.UTF_8));
        Files.write(new File(bad, "workflow.json").toPath(),
                "{\"steps\":[{\"type\":\"press_back\"}]}".getBytes(StandardCharsets.UTF_8));
        try {
            SkillPackage.readFromDirectory(bad);
            fail("非法 manifest 应抛 SKILL_PACKAGE_INVALID");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_PACKAGE_INVALID", e.code);
        }
    }

    @Test
    public void toSkillRecordDelegatesToWorkflow() throws Exception {
        SkillPackage pkg = SkillPackage.fromBundle(SkillTestFixtures.bundle());
        JSONObject rec = pkg.toSkillRecord();
        assertEquals(SkillTestFixtures.SKILL_ID, rec.getString("skill_id"));
        assertEquals("package", rec.getString("source"));
        assertEquals(3, rec.getJSONArray("steps").length());
        assertEquals(3, rec.getJSONArray("permissions").length());
        assertTrue(rec.has("input_schema"));
    }
}
