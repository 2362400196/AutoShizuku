package com.shizuku.toolbox.agent;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/**
 * 隐私授权（第三轮改造 Stage 2）：是否允许持久化保存用户输入的原文。
 *
 * 规则：模型参数（save_input_text=true）不构成授权——只有用户在设备端显式授权
 * （范围=输入原文、用途=轨迹回放、期限=expires_at）后 {@link #isRawInputAllowed(Context)} 才为 true；
 * 默认关闭，过期自动恢复脱敏。授权只写入本地 SharedPreferences，不提供任何 MCP 修改入口。
 */
public final class PrivacyConsent {

    private static final String PREFS = "privacy_consent";
    private static final String KEY_RAW_ALLOWED = "raw_input_allowed";
    private static final String KEY_RAW_EXPIRES_AT = "raw_input_expires_at";
    private static final String KEY_RAW_SCOPE = "raw_input_scope";

    private PrivacyConsent() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 当前是否处于「设备端已授权保存输入原文」且未过期 */
    public static boolean isRawInputAllowed(Context ctx) {
        if (ctx == null) {
            return false;
        }
        try {
            SharedPreferences p = prefs(ctx);
            if (!p.getBoolean(KEY_RAW_ALLOWED, false)) {
                return false;
            }
            long exp = p.getLong(KEY_RAW_EXPIRES_AT, 0L);
            if (exp <= System.currentTimeMillis()) {
                // 过期即恢复脱敏，并清理陈旧授权
                p.edit().putBoolean(KEY_RAW_ALLOWED, false).remove(KEY_RAW_EXPIRES_AT).apply();
                return false;
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 仅供设备端设置页调用（非 MCP 入口）：授权保存输入原文的范围与期限 */
    public static void setRawInputConsent(Context ctx, boolean allow, String scope, long ttlMs) {
        if (ctx == null) {
            return;
        }
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (!allow) {
            e.putBoolean(KEY_RAW_ALLOWED, false).remove(KEY_RAW_EXPIRES_AT).remove(KEY_RAW_SCOPE).apply();
            return;
        }
        long ttl = Math.max(1_000L, Math.min(ttlMs, 24 * 3600 * 1000L));
        e.putBoolean(KEY_RAW_ALLOWED, true)
                .putLong(KEY_RAW_EXPIRES_AT, System.currentTimeMillis() + ttl)
                .putString(KEY_RAW_SCOPE, scope == null ? "trajectory_input_text" : scope)
                .apply();
    }

    /** 当前授权描述（写审计用，不含原文） */
    public static JSONObject describe(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            boolean allowed = isRawInputAllowed(ctx);
            o.put("raw_input_allowed", allowed);
            if (allowed) {
                SharedPreferences p = prefs(ctx);
                o.put("raw_input_scope", p.getString(KEY_RAW_SCOPE, ""));
                o.put("raw_input_expires_at", p.getLong(KEY_RAW_EXPIRES_AT, 0L));
            }
        } catch (Throwable ignored) {
        }
        return o;
    }
}
