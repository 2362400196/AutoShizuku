package com.shizuku.toolbox.agent;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 应用级操作护栏（AppGuard）：按前台应用包名决定「AI 能不能动手、要不要每一步都问」。
 *
 * 三档规则（仅本机 SharedPreferences 持久化，计划与模型不能自行声明，只能通过本机 MCP 工具
 * agent_app_guard 在用户知情下调整；管理操作与信任白名单同样只允许主令牌/受信任调用方）：
 * - allow（默认）：不做额外限制，由 RiskPolicy 按动作语义独立判定风险；
 * - confirm（每步确认）：该应用处于前台时，所有操作类动作（点击/长按/输入/滚动/坐标点按/滑动）
 *   都必须逐动作确认——即使应用在信任白名单或调用方令牌受信任，也不能跳过；
 * - user_only（交还用户）：该应用属于系统设置/权限管理/支付金融等需要用户本人操作的场景，
 *   设备端不自动代操作，直接返回 NEEDS_USER 并停止计划，把控制权交还用户（只读观察不受影响）。
 *
 * 内置默认 user_only：
 * - 系统设置、权限控制器、安全中心等系统级包名（见 DEFAULT_USER_ONLY_PACKAGES）；
 * - 支付/金融类包名（沿用 RiskPolicy.isSensitivePackage 的包名特征）。
 * 用户可在手机端把某个包名显式改成 allow / confirm / user_only 覆盖默认值；清除覆盖后回到默认。
 */
public final class AppGuard {

    public static final String RULE_ALLOW = "allow";
    public static final String RULE_CONFIRM = "confirm";
    public static final String RULE_USER_ONLY = "user_only";

    private static final String PREFS = "agent_app_guard";
    private static final String KEY_RULES = "rules";

    /** 系统设置/权限/安全类默认交还用户（包名精确匹配） */
    private static final String[] DEFAULT_USER_ONLY_PACKAGES = {
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.miui.securityadd",
            "com.miui.permcenter",
            "com.lbe.security.miui",
            "com.oplus.safecenter",
            "com.coloros.safecenter",
            "com.iqoo.secure",
            "com.huawei.systemmanager",
            "com.samsung.android.kgclient"
    };

    /** 会被护栏拦截的操作类动作（只读/启动/返回/确认门不算） */
    private static final Set<String> OPERATE_ACTIONS = new LinkedHashSet<>();

    static {
        Collections.addAll(OPERATE_ACTIONS,
                "click_node", "long_click_node", "input_text", "scroll", "tap", "swipe");
    }

    private AppGuard() {
    }

    /** 动作是否会改变应用状态（操作类）；launch_app/press_back/find_node/wait_until/capture_screen/request_confirmation 不是 */
    public static boolean isOperateAction(String type) {
        return type != null && OPERATE_ACTIONS.contains(type);
    }

    /** 规范化规则名；非法返回 null */
    public static String normalizeRule(String rule) {
        if (rule == null) {
            return null;
        }
        String r = rule.trim().toLowerCase(Locale.US).replace('-', '_');
        if (RULE_ALLOW.equals(r) || RULE_CONFIRM.equals(r) || RULE_USER_ONLY.equals(r)) {
            return r;
        }
        if ("user".equals(r) || "handoff".equals(r) || "handoff_to_user".equals(r) || "need_user".equals(r)) {
            return RULE_USER_ONLY;
        }
        if ("confirm_every".equals(r) || "every".equals(r) || "ask".equals(r)) {
            return RULE_CONFIRM;
        }
        return null;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 读取本机显式覆盖表（包名 → 规则），按包名排序 */
    public static synchronized Map<String, String> overrides(Context ctx) {
        Map<String, String> out = new TreeMap<>();
        try {
            String raw = prefs(ctx).getString(KEY_RULES, "");
            if (raw == null || raw.isEmpty()) {
                return out;
            }
            JSONObject o = new JSONObject(raw);
            java.util.Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = normalizeRule(o.optString(k, ""));
                if (k != null && !k.isEmpty() && v != null) {
                    out.put(k, v);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void saveOverrides(Context ctx, Map<String, String> map) {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : map.entrySet()) {
                o.put(e.getKey(), e.getValue());
            }
            prefs(ctx).edit().putString(KEY_RULES, o.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 是否为内置「交还用户」应用（系统设置/权限类 或 支付金融类） */
    public static boolean isDefaultUserOnlyPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        String p = pkg.trim();
        for (String d : DEFAULT_USER_ONLY_PACKAGES) {
            if (d.equalsIgnoreCase(p)) {
                return true;
            }
        }
        return RiskPolicy.isSensitivePackage(p);
    }

    /** 某应用在无覆盖时的默认规则 */
    public static String defaultRule(String pkg) {
        return isDefaultUserOnlyPackage(pkg) ? RULE_USER_ONLY : RULE_ALLOW;
    }

    /** 应用当前生效规则（显式覆盖优先，其次内置默认） */
    public static String ruleFor(Context ctx, String pkg) {
        if (pkg == null || pkg.trim().isEmpty()) {
            return RULE_ALLOW;
        }
        String p = pkg.trim();
        String o = overrides(ctx).get(p);
        if (o != null) {
            return o;
        }
        return defaultRule(p);
    }

    public static boolean isOverridden(Context ctx, String pkg) {
        return pkg != null && overrides(ctx).containsKey(pkg.trim());
    }

    /**
     * 写入覆盖规则；返回实际发生变化的包名（新值与原生效值不同）。
     * rule 为 allow 且该包默认就是 allow 时，等价于删除覆盖。
     */
    public static synchronized List<String> setRule(Context ctx, List<String> packages, String rule) {
        String r = normalizeRule(rule);
        if (r == null) {
            throw new IllegalArgumentException("未知规则：" + rule + "（支持 allow / confirm / user_only）");
        }
        Map<String, String> map = overrides(ctx);
        List<String> changed = new ArrayList<>();
        for (String raw : packages) {
            if (raw == null) {
                continue;
            }
            String p = raw.trim();
            if (!AgentPolicy.isValidPackage(p)) {
                continue;
            }
            String before = map.containsKey(p) ? map.get(p) : defaultRule(p);
            if (r.equals(before)) {
                continue;
            }
            if (RULE_ALLOW.equals(r) && RULE_ALLOW.equals(defaultRule(p))) {
                map.remove(p);
            } else {
                map.put(p, r);
            }
            changed.add(p);
        }
        if (!changed.isEmpty()) {
            saveOverrides(ctx, map);
        }
        return changed;
    }

    /** 清除指定包名的显式覆盖（回到内置默认）；packages 为空时清除全部覆盖。返回被清除的包名 */
    public static synchronized List<String> clearOverride(Context ctx, List<String> packages) {
        Map<String, String> map = overrides(ctx);
        List<String> removed = new ArrayList<>();
        if (packages == null || packages.isEmpty()) {
            removed.addAll(map.keySet());
            if (!removed.isEmpty()) {
                saveOverrides(ctx, new TreeMap<>());
            }
            return removed;
        }
        for (String raw : packages) {
            if (raw == null) {
                continue;
            }
            String p = raw.trim();
            if (map.remove(p) != null) {
                removed.add(p);
            }
        }
        if (!removed.isEmpty()) {
            saveOverrides(ctx, map);
        }
        return removed;
    }

    /** 供 agent_get_state 展示的一段话 */
    public static String describeSummary(Context ctx) {
        Map<String, String> ov = overrides(ctx);
        StringBuilder sb = new StringBuilder();
        sb.append("内置 user_only（需用户本人操作，默认不自动代操作）：系统设置/权限管理与支付金融类应用；")
                .append("显式覆盖 ").append(ov.size()).append(" 条");
        if (!ov.isEmpty()) {
            sb.append("：").append(ov);
        }
        return sb.toString();
    }

    /** 完整诊断 JSON */
    public static JSONObject describe(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            JSONObject ov = new JSONObject();
            for (Map.Entry<String, String> e : overrides(ctx).entrySet()) {
                ov.put(e.getKey(), e.getValue());
            }
            o.put("overrides", ov);
            JSONArray defaults = new JSONArray();
            for (String d : DEFAULT_USER_ONLY_PACKAGES) {
                defaults.put(d);
            }
            o.put("default_user_only_packages", defaults);
            o.put("finance_packages_user_only", true);
            o.put("operate_actions", new JSONArray(OPERATE_ACTIONS));
            o.put("description", "allow=正常按 RiskPolicy 判定；confirm=该应用前台时操作类动作强制逐动作确认（不受白名单/受信任令牌豁免）；user_only=不自动操作，返回 NEEDS_USER 交还用户");
        } catch (Exception ignored) {
        }
        return o;
    }
}
