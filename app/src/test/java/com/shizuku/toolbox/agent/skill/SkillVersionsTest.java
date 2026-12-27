package com.shizuku.toolbox.agent.skill;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Skill 标准 v1：语义化版本规则（校验 / 比较 / 运行时兼容判断） */
public class SkillVersionsTest {

    @Test
    public void semverValidation() throws Exception {
        assertTrue(SkillVersions.isValid("1.0.0"));
        assertTrue(SkillVersions.isValid("1.29.0"));
        assertTrue(SkillVersions.isValid("1.0.0-beta.1"));
        assertTrue(SkillVersions.isValid("1.0.0+build.5"));
        assertTrue(SkillVersions.isValid("1.0.0-rc.1+20261227"));

        assertFalse(SkillVersions.isValid("1.0"));
        assertFalse(SkillVersions.isValid("v1.0.0"));
        assertFalse(SkillVersions.isValid("1.0.0.0"));
        assertFalse(SkillVersions.isValid("1.x.0"));
        assertFalse(SkillVersions.isValid(""));
        assertFalse(SkillVersions.isValid(null));
        assertFalse(SkillVersions.isValid("1.0.0-"));
    }

    @Test
    public void compareMajorMinorPatch() throws Exception {
        assertEquals(0, SkillVersions.compare("1.0.0", "1.0.0"));
        assertTrue(SkillVersions.compare("1.0.0", "1.0.1") < 0);
        assertTrue(SkillVersions.compare("1.0.1", "1.0.0") > 0);
        assertTrue(SkillVersions.compare("1.10.0", "1.9.0") > 0);
        assertTrue(SkillVersions.compare("1.9.0", "1.10.0") < 0);
        assertTrue(SkillVersions.compare("2.0.0", "1.99.99") > 0);
        assertTrue(SkillVersions.compare("0.0.1", "0.1.0") < 0);
    }

    @Test
    public void comparePrereleaseAndBuild() throws Exception {
        // 正式版 > 同版本预发布
        assertTrue(SkillVersions.compare("1.0.0", "1.0.0-beta.1") > 0);
        assertTrue(SkillVersions.compare("1.0.0-alpha", "1.0.0") < 0);
        // 预发布标识符按字典序/数字序
        assertTrue(SkillVersions.compare("1.0.0-alpha", "1.0.0-beta") < 0);
        assertTrue(SkillVersions.compare("1.0.0-beta.2", "1.0.0-beta.1") > 0);
        assertTrue(SkillVersions.compare("1.0.0-beta.10", "1.0.0-beta.2") > 0);
        assertTrue(SkillVersions.compare("1.0.0-1", "1.0.0-alpha") < 0); // 数字标识符 < 字母标识符
        assertTrue(SkillVersions.compare("1.0.0-alpha.1", "1.0.0-alpha") > 0); // 标识符多者更大
        // 构建元数据不参与比较
        assertEquals(0, SkillVersions.compare("1.0.0+a", "1.0.0+b"));
        assertTrue(SkillVersions.compare("1.0.0-beta+a", "1.0.0-beta+b") == 0);
    }

    @Test
    public void isLowerAndAtLeast() throws Exception {
        assertTrue(SkillVersions.isLower("1.0.0", "1.0.1"));
        assertFalse(SkillVersions.isLower("1.0.1", "1.0.1"));
        assertFalse(SkillVersions.isLower("1.1.0", "1.0.1"));

        assertTrue(SkillVersions.isAtLeast("1.29.0", "1.29.0"));
        assertTrue(SkillVersions.isAtLeast("1.29.0", "1.28.9"));
        assertTrue(SkillVersions.isAtLeast("2.0.0", "1.99.99"));
        assertFalse(SkillVersions.isAtLeast("1.28.0", "1.29.0"));
        // 非法版本按不兼容处理（fail-closed）
        assertFalse(SkillVersions.isAtLeast("1.29.0", "not-a-version"));
    }
}
