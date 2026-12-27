package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** Skill 标准 v1：Skill Registry（本地技能包仓库）生命周期、版本隔离、降级保护、卸载与安全边界 */
public class SkillRegistryTest {

    private static final String ID = SkillTestFixtures.SKILL_ID;

    private File root;
    private SkillRegistry reg;

    @Before
    public void setUp() throws Exception {
        root = Files.createTempDirectory("skillregistry").toFile();
        reg = new SkillRegistry(root, "1.29.0", 33);
    }

    private static SkillValidationException expectFail(String code, SkillRegistry r, JSONObject bundle,
                                                       boolean activate, boolean allowDowngrade) {
        try {
            r.install(bundle, activate, allowDowngrade);
            fail("期望抛出 " + code);
            return null;
        } catch (SkillValidationException e) {
            assertEquals(code, e.code);
            return e;
        }
    }

    // ------------------------------------------------------------ dry-run

    @Test
    public void dryRunValidBundleReportsSummaryWithoutWriting() throws Exception {
        JSONObject report = reg.dryRun(SkillTestFixtures.bundle());
        assertTrue(report.optBoolean("valid", false));
        assertEquals(0, report.getJSONArray("errors").length());
        assertTrue(report.getJSONArray("warnings").length() == 0);
        JSONObject mf = report.getJSONObject("manifest");
        assertEquals(ID, mf.getString("id"));
        assertEquals("1.0.0", mf.getString("version"));
        assertEquals("发送文本消息", mf.getString("name"));
        assertEquals("medium", mf.getString("risk"));
        assertEquals(3, mf.getInt("steps"));
        assertEquals("com.example.app", mf.getString("app_package"));
        assertEquals(3, mf.getJSONArray("permissions").length());
        assertEquals(3, mf.getJSONArray("declared_required_permissions").length());
        assertEquals(1, mf.getJSONArray("required_params").length());
        assertEquals(3, mf.getJSONArray("params").length());
        assertFalse(mf.getBoolean("already_installed"));
        assertFalse(mf.getBoolean("would_downgrade"));
        assertEquals(0, mf.getJSONArray("installed_versions").length());
        assertEquals(3, report.getJSONArray("required_permissions").length());

        // 不落盘
        assertFalse(new File(root, "registry.json").exists());
        assertFalse(new File(root, ID).exists());
        assertFalse(reg.isInstalled(ID));
    }

    @Test
    public void dryRunInvalidBundleReportsErrors() throws Exception {
        JSONObject b = SkillTestFixtures.bundle();
        b.getJSONObject("manifest").put("permissions", new JSONArray().put("ui.launch"));
        JSONObject report = reg.dryRun(b);
        assertFalse(report.optBoolean("valid", true));
        assertTrue(report.getJSONArray("errors").length() > 0);
        String errs = report.getJSONArray("errors").toString();
        assertTrue(errs.contains("ui.automation"));
        assertTrue(errs.contains("ui.input"));

        // 缺 manifest
        JSONObject noManifest = new JSONObject().put("workflow", SkillTestFixtures.workflow());
        JSONObject r2 = reg.dryRun(noManifest);
        assertFalse(r2.optBoolean("valid", true));
        assertTrue(r2.getJSONArray("errors").length() > 0);
    }

    @Test
    public void dryRunFlagsInstalledAndDowngrade() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.1.0"), true, false);
        // 同版本
        JSONObject same = reg.dryRun(SkillTestFixtures.bundle("1.1.0"));
        assertTrue(same.optBoolean("valid", false));
        assertTrue(same.getJSONObject("manifest").getBoolean("already_installed"));
        assertFalse(same.getJSONObject("manifest").getBoolean("would_downgrade"));
        // 低版本
        JSONObject lower = reg.dryRun(SkillTestFixtures.bundle("1.0.0"));
        assertTrue(lower.optBoolean("valid", false));
        assertFalse(lower.getJSONObject("manifest").getBoolean("already_installed"));
        assertTrue(lower.getJSONObject("manifest").getBoolean("would_downgrade"));
        assertEquals(1, lower.getJSONObject("manifest").getJSONArray("installed_versions").length());
        // 高版本
        JSONObject higher = reg.dryRun(SkillTestFixtures.bundle("2.0.0"));
        assertFalse(higher.getJSONObject("manifest").getBoolean("would_downgrade"));
    }

    // ------------------------------------------------------------ 安装 / 版本隔离 / 降级

    @Test
    public void installWritesStandardFilesAndIndex() throws Exception {
        SkillPackage pkg = reg.install(SkillTestFixtures.bundle(), true, false);
        assertEquals(ID, pkg.manifest().id);
        assertEquals("1.0.0", reg.currentVersion(ID));
        assertTrue(reg.isInstalled(ID));
        assertEquals(1, reg.versions(ID).length());

        File verDir = new File(new File(root, ID), "1.0.0");
        assertTrue(new File(verDir, "manifest.json").isFile());
        assertTrue(new File(verDir, "input.schema.json").isFile());
        assertTrue(new File(verDir, "workflow.json").isFile());
        assertTrue(new File(verDir, "verifier.json").isFile());
        assertTrue(new File(verDir, "skill.md").isFile());
        assertTrue(new File(root, "registry.json").isFile());

        // 读回
        SkillPackage got = reg.get(ID, null);
        assertEquals("1.0.0", got.manifest().version);
        assertEquals(3, got.workflow().steps.length());
        assertEquals(1, reg.list().length());
    }

    @Test
    public void multipleVersionsCoexistAndDowngradeIsGuarded() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        reg.install(SkillTestFixtures.bundle("1.1.0"), true, false);
        // 再装一个更高版本
        reg.install(SkillTestFixtures.bundle("1.2.0"), true, false);
        assertEquals("1.2.0", reg.currentVersion(ID));
        assertEquals(3, reg.versions(ID).length());
        // 版本目录互不覆盖
        assertTrue(new File(new File(root, ID), "1.0.0").isDirectory());
        assertTrue(new File(new File(root, ID), "1.1.0").isDirectory());
        assertTrue(new File(new File(root, ID), "1.2.0").isDirectory());
        // 指定版本读取
        assertEquals("1.0.0", reg.get(ID, "1.0.0").manifest().version);
        assertEquals("1.1.0", reg.get(ID, "1.1.0").manifest().version);

        // 默认拒绝降级
        SkillValidationException e = expectFail("SKILL_VERSION_DOWNGRADE", reg,
                SkillTestFixtures.bundle("1.0.0"), true, false);
        assertNotNull(e);
        assertEquals("1.2.0", reg.currentVersion(ID));
        assertEquals(3, reg.versions(ID).length());

        // 显式允许降级：版本仍并存，current 指到 1.0.0
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, true);
        assertEquals("1.0.0", reg.currentVersion(ID));
        assertEquals(3, reg.versions(ID).length());

        // 同版本重装不重复登记，也不丢旧版本
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, true);
        assertEquals(3, reg.versions(ID).length());
        assertEquals("1.0.0", reg.currentVersion(ID));
    }

    @Test
    public void installWithoutActivateKeepsCurrent() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        SkillPackage pkg = reg.install(SkillTestFixtures.bundle("1.1.0"), false, false);
        assertEquals("1.1.0", pkg.manifest().version);
        assertEquals("1.0.0", reg.currentVersion(ID));
        assertEquals(2, reg.versions(ID).length());
        // 未生效版本已在仓库中，可随时激活
        reg.activate(ID, "1.1.0");
        assertEquals("1.1.0", reg.currentVersion(ID));

        // 首次安装即使 activate=false 也应生效（否则无法使用）
        SkillRegistry fresh = new SkillRegistry(Files.createTempDirectory("skillregistry2").toFile(), "1.29.0", 33);
        fresh.install(SkillTestFixtures.bundle("0.1.0"), false, false);
        assertEquals("0.1.0", fresh.currentVersion(ID));
    }

    @Test
    public void activateSwitchesAndValidates() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        reg.install(SkillTestFixtures.bundle("1.1.0"), true, false);
        assertEquals("1.1.0", reg.currentVersion(ID));
        SkillPackage back = reg.activate(ID, "1.0.0");
        assertEquals("1.0.0", back.manifest().version);
        assertEquals("1.0.0", reg.currentVersion(ID));

        try {
            reg.activate(ID, "9.9.9");
            fail("未安装版本应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_VERSION_NOT_FOUND", e.code);
        }
        try {
            reg.activate("no.such.skill", "1.0.0");
            fail("未安装技能应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
    }

    @Test
    public void installRejectsInvalidAndIncompatibleBundles() throws Exception {
        expectFail("SKILL_PACKAGE_INVALID", reg, new JSONObject(), true, false);
        assertFalse(reg.isInstalled(ID));

        JSONObject b = SkillTestFixtures.bundle();
        b.getJSONObject("manifest").put("permissions", new JSONArray().put("ui.launch"));
        expectFail("SKILL_PERMISSION_OR_PARAM_UNDECLARED", reg, b, true, false);

        JSONObject runtimeBad = SkillTestFixtures.bundle();
        runtimeBad.getJSONObject("manifest").put("min_runtime_version", "2.0.0");
        SkillValidationException e = expectFail("SKILL_RUNTIME_INCOMPATIBLE", reg, runtimeBad, true, false);
        assertTrue(e.errors.toString().contains("min_runtime_version"));

        JSONObject sdkBad = SkillTestFixtures.bundle();
        sdkBad.getJSONObject("manifest").put("compatibility", new JSONObject().put("min_android_sdk", 35));
        expectFail("SKILL_RUNTIME_INCOMPATIBLE", reg, sdkBad, true, false);

        // 校验失败的安装不应残留任何文件/索引
        assertFalse(reg.isInstalled(ID));
        assertFalse(new File(root, ID).exists());
    }

    // ------------------------------------------------------------ 卸载

    @Test
    public void uninstallSingleVersionAndWholePackage() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        reg.install(SkillTestFixtures.bundle("1.1.0"), true, false);
        reg.install(SkillTestFixtures.bundle("1.2.0"), true, false);
        assertEquals("1.2.0", reg.currentVersion(ID));

        // 卸载当前版本 → 自动切到剩余最高版本
        JSONObject r1 = reg.uninstall(ID, "1.2.0");
        assertEquals(1, r1.getJSONArray("removed_versions").length());
        assertEquals("1.2.0", r1.getJSONArray("removed_versions").getString(0));
        assertEquals("1.1.0", r1.getString("current"));
        assertFalse(r1.getBoolean("removed_all"));
        assertEquals(2, r1.getJSONArray("remaining_versions").length());
        assertFalse(new File(new File(root, ID), "1.2.0").exists());
        assertEquals("1.1.0", reg.currentVersion(ID));

        // 卸载非当前版本 → 当前版本不变
        JSONObject r2 = reg.uninstall(ID, "1.0.0");
        assertEquals("1.1.0", r2.getString("current"));
        assertFalse(r2.getBoolean("removed_all"));
        assertEquals(1, r2.getJSONArray("remaining_versions").length());

        // 卸载最后一个版本 → 整包移除
        JSONObject r3 = reg.uninstall(ID, "1.1.0");
        assertTrue(r3.getBoolean("removed_all"));
        assertEquals("", r3.getString("current"));
        assertEquals(0, r3.getJSONArray("remaining_versions").length());
        assertFalse(reg.isInstalled(ID));
        assertFalse(new File(root, ID).exists());
        assertEquals(0, reg.list().length());

        // 再次安装后整包卸载（不传 version）
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        reg.install(SkillTestFixtures.bundle("2.0.0"), true, false);
        JSONObject all = reg.uninstall(ID, null);
        assertTrue(all.getBoolean("removed_all"));
        assertEquals(2, all.getJSONArray("removed_versions").length());
        assertFalse(reg.isInstalled(ID));
    }

    @Test
    public void uninstallErrors() throws Exception {
        try {
            reg.uninstall(ID, null);
            fail("未安装技能卸载应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        try {
            reg.uninstall(ID, "9.9.9");
            fail("未安装版本卸载应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_VERSION_NOT_FOUND", e.code);
        }
        assertTrue(reg.isInstalled(ID));
    }

    // ------------------------------------------------------------ 导出 / 列表 / 索引容错 / 安全

    @Test
    public void exportBundleCanBeReinstalledInFreshRegistry() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        reg.install(SkillTestFixtures.bundle("1.1.0"), true, false);
        JSONObject exported = reg.exportBundle(ID, null);
        assertEquals(ID, exported.getJSONObject("manifest").getString("id"));
        assertEquals("1.1.0", exported.getJSONObject("manifest").getString("version"));
        assertTrue(exported.has("input_schema"));
        assertTrue(exported.has("workflow"));
        assertTrue(exported.has("verifier"));
        assertTrue(exported.has("skill_md"));

        String oldVer = reg.exportBundle(ID, "1.0.0").getJSONObject("manifest").getString("version");
        assertEquals("1.0.0", oldVer);

        SkillRegistry other = new SkillRegistry(Files.createTempDirectory("skillregistry3").toFile(), "1.29.0", 33);
        SkillPackage pkg = other.install(exported, true, false);
        assertEquals("1.1.0", pkg.manifest().version);
        assertEquals(3, pkg.workflow().steps.length());

        try {
            reg.exportBundle("no.such.skill", null);
            fail("导出未安装技能应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
    }

    @Test
    public void listReturnsSortedSummaries() throws Exception {
        assertEquals(0, reg.list().length());
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        // 第二个技能（不同 id）
        JSONObject b2 = SkillTestFixtures.bundle("2.0.0");
        b2.getJSONObject("manifest").put("id", "alpha.first");
        reg.install(b2, true, false);

        JSONArray list = reg.list();
        assertEquals(2, list.length());
        assertEquals("alpha.first", list.getJSONObject(0).getString("skill_id"));
        assertEquals(ID, list.getJSONObject(1).getString("skill_id"));
        JSONObject item = list.getJSONObject(1);
        assertEquals("1.0.0", item.getString("current"));
        assertEquals(1, item.getJSONArray("versions").length());
        assertEquals("发送文本消息", item.getString("name"));
        assertEquals("medium", item.getString("risk"));
        assertEquals(3, item.getJSONArray("permissions").length());
        assertEquals("com.example.app", item.getString("app_package"));
        assertEquals(3, item.getInt("steps"));
        assertEquals(3, item.getJSONArray("params").length());
        assertTrue(item.getLong("installed_ms") > 0);
    }

    @Test
    public void corruptIndexFallsBackToEmpty() throws Exception {
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        Files.write(new File(root, "registry.json").toPath(), "{broken json".getBytes(StandardCharsets.UTF_8));
        assertEquals("", reg.currentVersion(ID));
        assertFalse(reg.isInstalled(ID));
        assertEquals(0, reg.list().length());
        assertEquals(0, reg.versions(ID).length());
        try {
            reg.get(ID, null);
            fail("索引损坏应视为未安装");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
        // 仍可正常安装并重建索引
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        assertEquals("1.0.0", reg.currentVersion(ID));
        assertEquals(1, reg.list().length());
    }

    @Test
    public void pathTraversalAndBadIdsBlocked() throws Exception {
        JSONObject evil = SkillTestFixtures.bundle("1.0.0");
        evil.getJSONObject("manifest").put("id", "../evil");
        expectFail("SKILL_PACKAGE_INVALID", reg, evil, true, false);
        assertFalse(new File(root.getParentFile(), "evil").exists());

        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        try {
            reg.get("../evil", null);
            fail("非法 id 查询应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
        try {
            reg.activate(ID, "../1.0.0");
            fail("非法版本应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_VERSION_NOT_FOUND", e.code);
        }
        try {
            reg.uninstall(ID, "../../etc");
            fail("非法版本卸载应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_VERSION_NOT_FOUND", e.code);
        }
        assertTrue(reg.isInstalled(ID));
        // 目录中只应有 registry.json 与技能目录
        Set<String> names = new HashSet<>();
        File[] children = root.listFiles();
        assertNotNull(children);
        for (File f : children) {
            names.add(f.getName());
        }
        assertEquals(2, names.size());
        assertTrue(names.contains("registry.json"));
        assertTrue(names.contains(ID));
    }

    @Test
    public void getMissingVersionAndSkill() throws Exception {
        try {
            reg.get(ID, null);
            fail("未安装技能应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
        reg.install(SkillTestFixtures.bundle("1.0.0"), true, false);
        try {
            reg.get(ID, "2.0.0");
            fail("未安装版本应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
        // 版本目录被外部删除 → 视为缺失
        File verDir = new File(new File(root, ID), "1.0.0");
        for (File f : verDir.listFiles()) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
        //noinspection ResultOfMethodCallIgnored
        verDir.delete();
        try {
            reg.get(ID, "1.0.0");
            fail("文件缺失应拒绝");
        } catch (SkillValidationException e) {
            assertEquals("SKILL_NOT_FOUND", e.code);
        }
    }
}
