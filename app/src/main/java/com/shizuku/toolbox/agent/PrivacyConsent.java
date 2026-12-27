package com.shizuku.toolbox.agent;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 隐私授权（第三轮改造 Stage 2；下一轮改进方案 P1 授权范围校验）。
 *
 * 规则：模型参数（save_input_text=true）不构成授权——只有用户在设备端显式授权
 * （范围 scope、用途 purpose、期限 expires_at）后，对应范围的 {@link #isRawInputAllowed(Context, String)}
 * 才为 true；默认关闭，过期自动恢复脱敏。授权只写入本地 SharedPreferences，不提供任何 MCP 修改入口。
 *
 * 授权范围（scope）由代码固定常量定义，不接受模型 / 远程自由指定：
 * - trajectory.input_text.raw：轨迹回放保存 input_text 原文（用途 trajectory_replay）
 * - trajectory.ocr_text.raw：轨迹保存屏幕 OCR 原文（用途 trajectory_replay，预留，当前没有调用方放行）
 * - debug.screenshot.raw：调试用原始截图（用途 debug_screenshot，预留，当前没有调用方放行）
 *
 * 校验规则（任一不满足即拒绝，fail-closed）：
 * 1) 用户明确开启（raw_input_allowed=true）；
 * 2) 未过期（expires_at > now；过期即清理陈旧授权）；
 * 3) scope 完全匹配（一个 scope 的授权不能放行另一个 scope）；
 * 4) 用途一致（授权记录的 purpose 必须等于该 scope 的固定用途）；
 * 5) 未知 scope 默认拒绝；
 * 6) 授权记录损坏/缺失（缺 scope、缺 expires_at、缺 purpose 等）默认拒绝。
 */
public final class PrivacyConsent {

    private static final String PREFS = "privacy_consent";
    private static final String KEY_RAW_ALLOWED = "raw_input_allowed";
    private static final String KEY_RAW_EXPIRES_AT = "raw_input_expires_at";
    private static final String KEY_RAW_SCOPE = "raw_input_scope";
    private static final String KEY_RAW_PURPOSE = "raw_input_purpose";

    /** 轨迹 input_text 原文（当前唯一会被实际放行的范围） */
    public static final String SCOPE_TRAJECTORY_INPUT_RAW = "trajectory.input_text.raw";
    /** 轨迹 OCR 文本原文（预留） */
    public static final String SCOPE_TRAJECTORY_OCR_RAW = "trajectory.ocr_text.raw";
    /** 调试原始截图（预留） */
    public static final String SCOPE_DEBUG_SCREENSHOT_RAW = "debug.screenshot.raw";

    /** 用途标签（与 scope 一一对应，由代码固定） */
    public static final String PURPOSE_TRAJECTORY_REPLAY = "trajectory_replay";
    public static final String PURPOSE_DEBUG_SCREENSHOT = "debug_screenshot";

    /** 旧版本默认 scope（v1.30 及之前写入的 "trajectory_input_text"）：仅迁移到 trajectory.input_text.raw */
    static final String LEGACY_SCOPE_TRAJECTORY_INPUT = "trajectory_input_text";

    private static final Set<String> KNOWN_SCOPES = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    SCOPE_TRAJECTORY_INPUT_RAW,
                    SCOPE_TRAJECTORY_OCR_RAW,
                    SCOPE_DEBUG_SCREENSHOT_RAW)));

    private PrivacyConsent() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 该 scope 是否为代码定义的已知范围（未知 scope 一律拒绝） */
    public static boolean isKnownScope(String scope) {
        return scope != null && KNOWN_SCOPES.contains(scope.trim());
    }

    /**
     * 归一化 scope：已知 scope 原样返回；旧版本别名 trajectory_input_text 映射为
     * trajectory.input_text.raw（仅此一种迁移，绝不映射到其他范围）；其余返回空串。
     */
    public static String normalizeScope(String scope) {
        if (scope == null) {
            return "";
        }
        String s = scope.trim();
        if (KNOWN_SCOPES.contains(s)) {
            return s;
        }
        if (LEGACY_SCOPE_TRAJECTORY_INPUT.equals(s)) {
            return SCOPE_TRAJECTORY_INPUT_RAW;
        }
        return "";
    }

    /** scope 对应的固定用途（未知 scope 返回空串） */
    public static String purposeOf(String scope) {
        String s = normalizeScope(scope);
        if (SCOPE_TRAJECTORY_INPUT_RAW.equals(s) || SCOPE_TRAJECTORY_OCR_RAW.equals(s)) {
            return PURPOSE_TRAJECTORY_REPLAY;
        }
        if (SCOPE_DEBUG_SCREENSHOT_RAW.equals(s)) {
            return PURPOSE_DEBUG_SCREENSHOT;
        }
        return "";
    }

    /**
     * 纯 Java 授权校验核心（不依赖 Android，便于 JVM 单测）：
     * 开启 + 未过期 + scope 匹配 + 用途一致，缺一即拒绝；未知 scope 与损坏记录默认拒绝。
     */
    static boolean evaluateConsent(boolean allowedFlag, long expiresAt, String storedScope,
                                   String storedPurpose, String requestedScope, long now) {
        if (!allowedFlag) {
            return false;
        }
        if (expiresAt <= 0L || expiresAt <= now) {
            return false;
        }
        if (requestedScope == null) {
            return false;
        }
        String req = requestedScope.trim();
        if (!KNOWN_SCOPES.contains(req)) {
            return false;
        }
        String rawStored = storedScope == null ? "" : storedScope.trim();
        boolean legacy = LEGACY_SCOPE_TRAJECTORY_INPUT.equals(rawStored);
        String normStored = normalizeScope(rawStored);
        if (!KNOWN_SCOPES.contains(normStored)) {
            // 缺失 / 损坏 / 未知 scope → 拒绝
            return false;
        }
        if (!req.equals(normStored)) {
            // 一个 scope 的授权不能放行另一个 scope
            return false;
        }
        String purpose = storedPurpose == null ? "" : storedPurpose.trim();
        if (purpose.isEmpty()) {
            if (!legacy) {
                // 规范 scope 但缺用途 → 记录损坏 → 拒绝
                return false;
            }
            // 旧版本记录没有 purpose 字段：仅允许迁移为轨迹回放用途
            purpose = purposeOf(normStored);
        }
        return purposeOf(req).equals(purpose);
    }

    /**
     * 当前是否允许保存指定范围的原始数据。
     *
     * @param requestedScope 必须是本类定义的固定 scope 常量之一；null / 空 / 未知 scope 一律拒绝
     */
    public static boolean isRawInputAllowed(Context ctx, String requestedScope) {
        if (ctx == null || requestedScope == null) {
            return false;
        }
        String req = requestedScope.trim();
        if (!KNOWN_SCOPES.contains(req)) {
            // 未知 scope 默认拒绝（不触碰任何记录）
            return false;
        }
        try {
            SharedPreferences p = prefs(ctx);
            boolean allowedFlag = p.getBoolean(KEY_RAW_ALLOWED, false);
            long exp = p.getLong(KEY_RAW_EXPIRES_AT, 0L);
            long now = System.currentTimeMillis();
            if (allowedFlag && (exp <= 0L || exp <= now)) {
                // 过期（或期限损坏）即恢复脱敏，并清理陈旧授权
                p.edit().putBoolean(KEY_RAW_ALLOWED, false)
                        .remove(KEY_RAW_EXPIRES_AT)
                        .remove(KEY_RAW_SCOPE)
                        .remove(KEY_RAW_PURPOSE)
                        .apply();
                return false;
            }
            String rawStored = p.getString(KEY_RAW_SCOPE, "");
            String storedPurpose = p.getString(KEY_RAW_PURPOSE, "");
            boolean ok = evaluateConsent(allowedFlag, exp, rawStored, storedPurpose, req, now);
            if (ok && LEGACY_SCOPE_TRAJECTORY_INPUT.equals(rawStored == null ? "" : rawStored.trim())) {
                // 旧版本授权记录原地迁移为规范 scope + purpose
                p.edit().putString(KEY_RAW_SCOPE, normalizeScope(rawStored))
                        .putString(KEY_RAW_PURPOSE, purposeOf(req))
                        .apply();
            }
            return ok;
        } catch (Throwable t) {
            // 读取异常 / 类型损坏 → 默认拒绝
            return false;
        }
    }

    /**
     * 兼容旧调用：等价于 {@link #isRawInputAllowed(Context, String)} 且 scope 固定为
     * {@link #SCOPE_TRAJECTORY_INPUT_RAW}。新代码必须显式传入要求访问的 scope。
     */
    @Deprecated
    public static boolean isRawInputAllowed(Context ctx) {
        return isRawInputAllowed(ctx, SCOPE_TRAJECTORY_INPUT_RAW);
    }

    /**
     * 仅供设备端设置页调用（非 MCP 入口）：授权某个固定范围与期限。
     * 允许时 scope 必须是已知常量（未知/空 scope 拒绝且不写入）；关闭时清除全部记录。
     * 返回是否成功写入。
     */
    public static boolean setRawInputConsent(Context ctx, boolean allow, String scope, long ttlMs) {
        if (ctx == null) {
            return false;
        }
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (!allow) {
            e.putBoolean(KEY_RAW_ALLOWED, false)
                    .remove(KEY_RAW_EXPIRES_AT)
                    .remove(KEY_RAW_SCOPE)
                    .remove(KEY_RAW_PURPOSE)
                    .apply();
            return true;
        }
        String norm = normalizeScope(scope);
        String purpose = purposeOf(norm);
        if (!KNOWN_SCOPES.contains(norm) || purpose.isEmpty()) {
            // 未知 / 非法 scope：拒绝写入，不改变现有授权状态
            return false;
        }
        long ttl = Math.max(1_000L, Math.min(ttlMs, 24 * 3600 * 1000L));
        e.putBoolean(KEY_RAW_ALLOWED, true)
                .putLong(KEY_RAW_EXPIRES_AT, System.currentTimeMillis() + ttl)
                .putString(KEY_RAW_SCOPE, norm)
                .putString(KEY_RAW_PURPOSE, purpose)
                .apply();
        return true;
    }

    /** 当前授权记录描述（写审计用，不含原文）：allowed 表示记录有效（开关开启且未过期、scope 已知） */
    public static JSONObject describe(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            boolean flag = false;
            long exp = 0L;
            String scope = "";
            String purpose = "";
            if (ctx != null) {
                SharedPreferences p = prefs(ctx);
                flag = p.getBoolean(KEY_RAW_ALLOWED, false);
                exp = p.getLong(KEY_RAW_EXPIRES_AT, 0L);
                scope = normalizeScope(p.getString(KEY_RAW_SCOPE, ""));
                purpose = p.getString(KEY_RAW_PURPOSE, "");
                if (flag && (exp <= 0L || exp <= System.currentTimeMillis())) {
                    flag = false;
                }
                if (purpose.isEmpty() && KNOWN_SCOPES.contains(scope)) {
                    purpose = purposeOf(scope);
                }
            }
            boolean valid = flag && exp > System.currentTimeMillis() && isKnownScope(scope)
                    && !purpose.isEmpty() && purpose.equals(purposeOf(scope));
            o.put("raw_input_allowed", valid);
            if (flag) {
                o.put("raw_input_scope", scope);
                o.put("raw_input_purpose", purpose);
                o.put("raw_input_expires_at", exp);
            }
        } catch (Throwable ignored) {
        }
        return o;
    }

    /** 指定 scope 的授权校验结果描述（审计 raw_text_save_denied 等用） */
    public static JSONObject describe(Context ctx, String requestedScope) {
        JSONObject o = describe(ctx);
        try {
            o.put("requested_scope", requestedScope == null ? "" : requestedScope);
            o.put("requested_scope_allowed", isRawInputAllowed(ctx, requestedScope));
        } catch (Throwable ignored) {
        }
        return o;
    }
}
