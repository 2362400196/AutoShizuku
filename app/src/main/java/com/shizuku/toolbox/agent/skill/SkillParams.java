package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Skill 模板参数替换（纯 Java，轨迹库 steps 与 verifier 条件共用）。
 *
 * 规则：
 * - 字符串整体等于 "{key}" 且参数为数值/布尔/对象/数组 → 直接保留该类型（可放坐标、范围等）；
 * - 其余字符串内做子串替换；未提供的占位符原样保留；
 * - 递归处理 JSONObject / JSONArray，不修改传入模板。
 */
public final class SkillParams {

    public static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)\\}");

    private SkillParams() {
    }

    /** 替换动作模板数组（steps）中的占位符 */
    public static JSONArray apply(JSONArray steps, JSONObject params) throws Exception {
        Object r = substitute(steps, params == null ? new JSONObject() : params);
        return r instanceof JSONArray ? (JSONArray) r : new JSONArray();
    }

    /** 替换条件/对象模板中的占位符（如 verifier.json 终态条件） */
    public static JSONObject apply(JSONObject template, JSONObject params) throws Exception {
        Object r = substitute(template, params == null ? new JSONObject() : params);
        return r instanceof JSONObject ? (JSONObject) r : new JSONObject();
    }

    /** 显式别名：条件模板替换 */
    public static JSONObject applyCondition(JSONObject template, JSONObject params) throws Exception {
        return apply(template, params);
    }

    public static Object substitute(Object value, JSONObject params) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject src = (JSONObject) value;
            JSONObject dst = new JSONObject();
            java.util.Iterator<String> it = src.keys();
            while (it.hasNext()) {
                String k = it.next();
                dst.put(k, substitute(src.opt(k), params));
            }
            return dst;
        }
        if (value instanceof JSONArray) {
            JSONArray src = (JSONArray) value;
            JSONArray dst = new JSONArray();
            for (int i = 0; i < src.length(); i++) {
                dst.put(substitute(src.opt(i), params));
            }
            return dst;
        }
        if (value instanceof String) {
            String s = (String) value;
            Matcher m = PLACEHOLDER.matcher(s);
            // 整串单占位 → 尝试类型透传
            if (m.matches()) {
                Object v = params.opt(m.group(1));
                if (v instanceof Integer || v instanceof Long || v instanceof Double
                        || v instanceof Boolean || v instanceof JSONObject || v instanceof JSONArray) {
                    return v;
                }
            }
            StringBuffer sb = new StringBuffer();
            m.reset();
            while (m.find()) {
                Object v = params.opt(m.group(1));
                m.appendReplacement(sb,
                        Matcher.quoteReplacement(v == null ? m.group(0) : String.valueOf(v)));
            }
            m.appendTail(sb);
            return sb.toString();
        }
        return value;
    }
}
