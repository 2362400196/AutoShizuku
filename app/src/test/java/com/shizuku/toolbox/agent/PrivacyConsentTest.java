package com.shizuku.toolbox.agent;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 第二阶段（P1）PrivacyConsent 授权范围校验自动化测试：
 * 匹配放行 / 不匹配拒绝 / 缺失拒绝 / 过期拒绝 / 关闭立即拒绝 / 一个 scope 不能放行另一个 /
 * 未知 scope 拒绝 / 记录损坏拒绝 / 用途一致校验 / 旧版本 scope 仅迁移到输入原文范围。
 */
public class PrivacyConsentTest {

    private static final long NOW = 1_800_000_000_000L;
    private static final long FUTURE = NOW + 60_000L;
    private static final String IN = PrivacyConsent.SCOPE_TRAJECTORY_INPUT_RAW;
    private static final String OCR = PrivacyConsent.SCOPE_TRAJECTORY_OCR_RAW;
    private static final String SHOT = PrivacyConsent.SCOPE_DEBUG_SCREENSHOT_RAW;
    private static final String P_TRAJ = PrivacyConsent.PURPOSE_TRAJECTORY_REPLAY;
    private static final String P_DEBUG = PrivacyConsent.PURPOSE_DEBUG_SCREENSHOT;

    @Test
    public void scopeConstantsAreFixed() {
        assertEquals("trajectory.input_text.raw", IN);
        assertEquals("trajectory.ocr_text.raw", OCR);
        assertEquals("debug.screenshot.raw", SHOT);
        assertTrue(PrivacyConsent.isKnownScope(IN));
        assertTrue(PrivacyConsent.isKnownScope(OCR));
        assertTrue(PrivacyConsent.isKnownScope(SHOT));
        assertFalse(PrivacyConsent.isKnownScope("trajectory_input_text"));
        assertFalse(PrivacyConsent.isKnownScope(""));
        assertFalse(PrivacyConsent.isKnownScope(null));
    }

    @Test
    public void matchingScopeAllowed() {
        assertTrue(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, IN, NOW));
        assertTrue(PrivacyConsent.evaluateConsent(true, FUTURE, OCR, P_TRAJ, OCR, NOW));
        assertTrue(PrivacyConsent.evaluateConsent(true, FUTURE, SHOT, P_DEBUG, SHOT, NOW));
    }

    @Test
    public void oneScopeCannotAllowAnother() {
        // 仅授权 input 原文：请求 OCR / 截图必须拒绝
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, OCR, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, SHOT, NOW));
        // 仅授权截图：请求输入原文必须拒绝（即便 purpose 相同也不行）
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, SHOT, P_DEBUG, IN, NOW));
        // 拼接 / 截断 / 近似 scope 均不匹配
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ,
                "trajectory.input_text.raw.extra", NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ,
                "trajectory.input_text", NOW));
    }

    @Test
    public void missingOrCorruptRecordDenied() {
        // 未开启
        assertFalse(PrivacyConsent.evaluateConsent(false, FUTURE, IN, P_TRAJ, IN, NOW));
        // 缺失 scope
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, "", P_TRAJ, IN, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, null, P_TRAJ, IN, NOW));
        // 未知 / 损坏 scope
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, "unknown.scope", P_TRAJ, IN, NOW));
        // 缺 expires_at（0 / 负数）
        assertFalse(PrivacyConsent.evaluateConsent(true, 0L, IN, P_TRAJ, IN, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, -1L, IN, P_TRAJ, IN, NOW));
        // 规范 scope 但缺 purpose → 记录损坏，拒绝（即使用途标签碰巧一致也不放行）
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, "", IN, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, null, IN, NOW));
    }

    @Test
    public void expiredDeniedAtBoundary() {
        assertTrue(PrivacyConsent.evaluateConsent(true, NOW + 1L, IN, P_TRAJ, IN, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, NOW, IN, P_TRAJ, IN, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, NOW - 1L, IN, P_TRAJ, IN, NOW));
    }

    @Test
    public void closedSwitchImmediatelyDenied() {
        // 开关关闭（allowedFlag=false）时不看有效期/scope，立即拒绝
        assertFalse(PrivacyConsent.evaluateConsent(false, FUTURE, IN, P_TRAJ, IN, NOW));
    }

    @Test
    public void unknownRequestedScopeDenied() {
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, null, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, "", NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, "   ", NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ, "*", NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_TRAJ,
                "trajectory.input_text.raw.*", NOW));
    }

    @Test
    public void purposeMustMatchScope() {
        // 用途不一致（输入原文 scope 配调试用途 / 截图 scope 配轨迹用途）拒绝
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, IN, P_DEBUG, IN, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, SHOT, P_TRAJ, SHOT, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE, OCR, P_DEBUG, OCR, NOW));
        assertEquals(P_TRAJ, PrivacyConsent.purposeOf(IN));
        assertEquals(P_TRAJ, PrivacyConsent.purposeOf(OCR));
        assertEquals(P_DEBUG, PrivacyConsent.purposeOf(SHOT));
    }

    @Test
    public void legacyScopeMigratesOnlyToInputTextScope() {
        // 旧版本记录：scope=trajectory_input_text 且缺 purpose
        assertTrue("旧版本轨迹输入授权可迁移放行，仅限 trajectory.input_text.raw",
                PrivacyConsent.evaluateConsent(true, FUTURE,
                        PrivacyConsent.LEGACY_SCOPE_TRAJECTORY_INPUT, "", IN, NOW));
        // 旧别名不能放行 OCR / 截图
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE,
                PrivacyConsent.LEGACY_SCOPE_TRAJECTORY_INPUT, "", OCR, NOW));
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE,
                PrivacyConsent.LEGACY_SCOPE_TRAJECTORY_INPUT, "", SHOT, NOW));
        // 旧别名带错误用途（非空且不一致）也拒绝
        assertFalse(PrivacyConsent.evaluateConsent(true, FUTURE,
                PrivacyConsent.LEGACY_SCOPE_TRAJECTORY_INPUT, P_DEBUG, IN, NOW));
        // normalizeScope 只做这一种映射
        assertEquals(IN, PrivacyConsent.normalizeScope("trajectory_input_text"));
        assertEquals(IN, PrivacyConsent.normalizeScope(IN));
        assertEquals("", PrivacyConsent.normalizeScope("other"));
        assertEquals("", PrivacyConsent.normalizeScope(null));
    }
}
