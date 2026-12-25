package com.shizuku.toolbox.agent;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 设备端信任应用白名单（第三轮增强）：
 * 仅由手机本机配置（MCP 工具 agent_policy_whitelist 管理，SharedPreferences 持久化），
 * 计划内容不能自行声明白名单，避免远程模型自我提权。
 *
 * 命中白名单的应用在前台操作时，RiskPolicy 不再要求逐动作风险确认（requiresConfirmation=false），
 * 原风险等级仍保留用于审计，并标记 whitelisted=true；
 * 计划里显式声明的 request_confirmation 确认门不受白名单影响。
 */
public final class AgentPolicy {

    private static final String PREFS = "agent_policy";
    private static final String KEY_TRUSTED = "trusted_packages";
    private static final String PKG_RE = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+";

    private AgentPolicy() {
    }

    public static boolean isValidPackage(String pkg) {
        if (pkg == null) {
            return false;
        }
        String p = pkg.trim();
        return p.length() > 2 && p.length() <= 200 && p.matches(PKG_RE);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 当前信任应用列表（按字母排序，返回副本） */
    public static synchronized List<String> list(Context ctx) {
        Set<String> set = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        List<String> out = new ArrayList<>();
        if (set != null) {
            out.addAll(set);
        }
        Collections.sort(out);
        return out;
    }

    public static synchronized boolean isTrusted(Context ctx, String pkg) {
        if (ctx == null || pkg == null) {
            return false;
        }
        String p = pkg.trim();
        if (p.isEmpty()) {
            return false;
        }
        Set<String> set = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        return set != null && set.contains(p);
    }

    /** 新增白名单包名；返回实际新增（原列表不存在）的包名 */
    public static synchronized List<String> add(Context ctx, List<String> packages) {
        Set<String> set = new HashSet<>();
        Set<String> old = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        if (old != null) {
            set.addAll(old);
        }
        List<String> added = new ArrayList<>();
        for (String pkg : packages) {
            if (!isValidPackage(pkg)) {
                continue;
            }
            String p = pkg.trim();
            if (set.add(p)) {
                added.add(p);
            }
        }
        if (!added.isEmpty()) {
            prefs(ctx).edit().putStringSet(KEY_TRUSTED, new HashSet<>(set)).apply();
        }
        return added;
    }

    /** 移除白名单包名；返回实际移除的包名 */
    public static synchronized List<String> remove(Context ctx, List<String> packages) {
        Set<String> set = new HashSet<>();
        Set<String> old = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        if (old != null) {
            set.addAll(old);
        }
        List<String> removed = new ArrayList<>();
        for (String pkg : packages) {
            if (pkg == null) {
                continue;
            }
            String p = pkg.trim();
            if (set.remove(p)) {
                removed.add(p);
            }
        }
        if (!removed.isEmpty()) {
            prefs(ctx).edit().putStringSet(KEY_TRUSTED, new HashSet<>(set)).apply();
        }
        return removed;
    }

    public static synchronized void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY_TRUSTED).apply();
    }
}
