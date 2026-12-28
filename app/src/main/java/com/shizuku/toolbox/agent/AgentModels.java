package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Agent Runtime 协议模型（protocol_version 1.0）：
 * ActionPlan / Action / Selector / Condition 的解析与 ActionResult 的构建。
 *
 * 协议要点（对应《Agent Runtime 改造方案》第四章）：
 * - 模型（Planner）输出受约束的 ActionPlan JSON，不得包含白名单之外的任何东西；
 * - 每个动作可带 precondition / postcondition / timeout_ms / retry / on_failure / risk；
 * - 计划级 completion 描述整段计划的完成条件；
 * - 所有解析失败都以 ProtocolException 报出，由 PlanValidator 汇总为 INVALID_PLAN。
 */
public final class AgentModels {

    public static final String PROTOCOL_VERSION = "1.0";

    /** 动作白名单（第一阶段最小集，方案 4.2） */
    public static final List<String> ACTION_WHITELIST;

    static {
        List<String> a = new ArrayList<>();
        a.add("launch_app");
        a.add("click_node");
        a.add("long_click_node");
        a.add("find_node");
        a.add("input_text");
        a.add("scroll");
        a.add("tap");
        a.add("swipe");
        a.add("press_back");
        a.add("wait_until");
        a.add("capture_screen");
        a.add("request_confirmation");
        ACTION_WHITELIST = Collections.unmodifiableList(a);
    }

    /** 解析失败（协议层面） */
    public static final class ProtocolException extends Exception {
        public ProtocolException(String message) {
            super(message);
        }
    }

    // ------------------------------------------------------------ Selector

    /** 结构化控件选择器；多字段为 AND 关系。 */
    public static final class Selector {
        public String text;              // 精确匹配 text 或 desc
        public String textContains;      // 包含匹配 text 或 desc
        public String resourceId;        // resource-id（支持 pkg:id/name 或裸 name）
        public String contentDescription;
        public String className;         // 支持全名或简单名（EditText）
        public Boolean clickable;
        public Boolean editable;         // EditText 类
        public Boolean focused;
        public int index = -1;           // 多个匹配时取第 N 个（0 基）；-1 表示必须唯一
        public boolean regex;            // text 按正则解释

        public boolean isEmpty() {
            return text == null && textContains == null && resourceId == null
                    && contentDescription == null && className == null
                    && clickable == null && editable == null && focused == null;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                if (text != null) o.put("text", text);
                if (textContains != null) o.put("text_contains", textContains);
                if (resourceId != null) o.put("resource_id", resourceId);
                if (contentDescription != null) o.put("content_description", contentDescription);
                if (className != null) o.put("class_name", className);
                if (clickable != null) o.put("clickable", clickable);
                if (editable != null) o.put("editable", editable);
                if (focused != null) o.put("focused", focused);
                if (index >= 0) o.put("index", index);
                if (regex) o.put("regex", true);
            } catch (JSONException ignored) {
            }
            return o;
        }

        public String describe() {
            StringBuilder sb = new StringBuilder();
            if (resourceId != null) sb.append("id=").append(resourceId).append(' ');
            if (text != null) sb.append("text=\"").append(text).append("\" ");
            if (textContains != null) sb.append("text~\"").append(textContains).append("\" ");
            if (contentDescription != null) sb.append("desc=\"").append(contentDescription).append("\" ");
            if (className != null) sb.append("cls=").append(className).append(' ');
            if (clickable != null && clickable) sb.append("clickable ");
            if (editable != null && editable) sb.append("editable ");
            if (focused != null && focused) sb.append("focused ");
            if (index >= 0) sb.append("#").append(index).append(' ');
            return sb.toString().trim();
        }
    }

    // ------------------------------------------------------------ Condition

    /**
     * 条件：扁平字段之间为 AND；显式 all/any 可嵌套。
     * 支持：visible_text / visible_text_contains / text_gone / resource_id /
     *       foreground_package / foreground_package_not / focused_edit / all / any
     */
    public static final class Condition {
        public String visibleText;            // 精确匹配（text 或 desc）
        public String visibleTextContains;    // 包含匹配
        public String textGone;               // 指定文本不再出现
        public String resourceId;             // 存在带该 id 的节点
        public String foregroundPackage;
        public String foregroundPackageNot;
        public boolean focusedEdit;           // 存在获得焦点的 EditText
        /** 与输入框/屏幕上的某条文本完全一致（trim 后相等；确认输入框回读或精确文案） */
        public String textEquals;
        public List<Condition> all;
        public List<Condition> any;

        public boolean isEmpty() {
            return visibleText == null && visibleTextContains == null && textGone == null
                    && resourceId == null && foregroundPackage == null
                    && foregroundPackageNot == null && !focusedEdit && textEquals == null
                    && (all == null || all.isEmpty()) && (any == null || any.isEmpty());
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                if (visibleText != null) o.put("visible_text", visibleText);
                if (visibleTextContains != null) o.put("visible_text_contains", visibleTextContains);
                if (textGone != null) o.put("text_gone", textGone);
                if (resourceId != null) o.put("resource_id", resourceId);
                if (foregroundPackage != null) o.put("foreground_package", foregroundPackage);
                if (foregroundPackageNot != null) o.put("foreground_package_not", foregroundPackageNot);
                if (focusedEdit) o.put("focused_edit", true);
                if (textEquals != null) o.put("text_equals", textEquals);
                if (all != null && !all.isEmpty()) {
                    JSONArray arr = new JSONArray();
                    for (Condition c : all) arr.put(c.toJson());
                    o.put("all", arr);
                }
                if (any != null && !any.isEmpty()) {
                    JSONArray arr = new JSONArray();
                    for (Condition c : any) arr.put(c.toJson());
                    o.put("any", arr);
                }
            } catch (JSONException ignored) {
            }
            return o;
        }
    }

    // ------------------------------------------------------------ Retry / Action / Plan

    public static final class Retry {
        public int maxAttempts = 1;
        public int backoffMs = 300;
    }

    public static final class Action {
        public String id;
        public String type;
        public JSONObject args = new JSONObject();
        public Selector selector;            // click_node / long_click_node / find_node / input_text.target
        public Condition precondition;
        public Condition postcondition;
        public int timeoutMs = 10_000;
        public Retry retry = new Retry();
        public String onFailure = "replan";  // replan | stop | continue
        /**
         * 模型声明的风险等级（low | medium | high）：仅作提示，写入审计；
         * 设备端实际风险由 RiskPolicy 独立判定，模型不能通过降低该字段绕过确认。
         */
        public String risk = "low";
        public String reason;                // request_confirmation 用
        public String summary;               // request_confirmation 用
        /**
         * 可选步骤（v1.24）：目标不存在（TARGET_NOT_FOUND）或多个候选无法消歧（AMBIGUOUS_MATCH）时
         * 记为 SKIPPED 并继续后续动作，不使整份计划失败；其他错误不跳过，安全确认照常生效。
         */
        public boolean optional;

        /** 序列化为动作对象（摘要/轨迹保存用，字段稳定） */
        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id == null ? "" : id);
                o.put("type", type == null ? "" : type);
                o.put("args", args == null ? new JSONObject() : args);
                if (selector != null) o.put("selector", selector.toJson());
                if (precondition != null) o.put("precondition", precondition.toJson());
                if (postcondition != null) o.put("postcondition", postcondition.toJson());
                o.put("timeout_ms", timeoutMs);
                if (retry != null) {
                    o.put("retry", new JSONObject().put("max_attempts", retry.maxAttempts)
                            .put("backoff_ms", retry.backoffMs));
                }
                o.put("on_failure", onFailure);
                o.put("risk", risk);
                if (optional) o.put("optional", true);
                if (reason != null && !reason.isEmpty()) o.put("reason", reason);
                if (summary != null && !summary.isEmpty()) o.put("summary", summary);
            } catch (Exception ignored) {
            }
            return o;
        }

        public String argString(String key, String def) {
            String v = args.optString(key, def);
            return v == null || v.isEmpty() ? def : v.trim();
        }

        public int argInt(String key, int def) {
            Object v = args.opt(key);
            if (v instanceof Number) return ((Number) v).intValue();
            if (v != null) {
                try {
                    return Integer.parseInt(String.valueOf(v).trim());
                } catch (NumberFormatException ignored) {
                }
            }
            return def;
        }

        public boolean argBool(String key, boolean def) {
            Object v = args.opt(key);
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof String) return Boolean.parseBoolean((String) v);
            return def;
        }
    }

    public static final class ActionPlan {
        public String protocolVersion;
        public String taskId;
        public String planId;
        public String goal;
        public List<Action> actions = new ArrayList<>();
        public Condition completion;
        /**
         * 历史兼容字段（弱标记）：仅记录“调用方自称已确认”，
         * 第二轮改造后不再能单独放行任何高风险动作（必须逐动作 grant）。
         */
        public boolean confirmed;
        /**
         * 计划基于的状态版本（来自 agent_get_state 的 state_version）。
         * 新协议必填整数；缺失/负数/类型错误时 stateBindingError 非空，运行时默认返回 INVALID_PLAN
         * （仅当设备端显式开启 legacy 兼容开关时才允许无绑定执行，且限低风险动作）。
         */
        public long basedOnStateVersion = -1L;
        /** 解析阶段发现的状态绑定错误（字段路径 + 原因）；空串表示合法 */
        public String stateBindingError = "";
        /** 是否提供了 based_on_state_version 字段 */
        public boolean stateVersionProvided = false;
        /** 可选：计划基于的状态指纹（state_hash），提供时与版本一并校验 */
        public String basedOnStateHash = "";
        /** 可选：任务类型标签（APERT Runtime P5，仅用于指标分组统计，不参与执行/安全判定） */
        public String taskType = "";

        public int totalTimeoutMs() {
            int sum = 0;
            for (Action a : actions) {
                int t = Math.max(a.timeoutMs, a.retry.maxAttempts * (a.timeoutMs + a.retry.backoffMs));
                sum += Math.min(t, 90_000);
            }
            return sum;
        }
    }

    // ------------------------------------------------------------ 解析

    public static ActionPlan parsePlan(JSONObject root) throws ProtocolException {
        if (root == null) {
            throw new ProtocolException("计划不是合法的 JSON 对象");
        }
        ActionPlan plan = new ActionPlan();
        plan.protocolVersion = root.optString("protocol_version", PROTOCOL_VERSION);
        if (!PROTOCOL_VERSION.equals(plan.protocolVersion)) {
            throw new ProtocolException("不支持的 protocol_version：" + plan.protocolVersion
                    + "（当前仅支持 " + PROTOCOL_VERSION + "）");
        }
        plan.taskId = root.optString("task_id", "");
        plan.planId = root.optString("plan_id", "");
        plan.goal = root.optString("goal", "");
        plan.confirmed = root.optBoolean("confirmed", false);
        // 状态版本绑定（第三轮改造 Stage 4）：必填整数，缺失/负数/类型错误不在解析阶段静默转 -1，
        // 而是记录明确字段错误，由运行时返回 INVALID_PLAN（除非设备端显式开启 legacy 兼容且限低风险动作）。
        plan.stateVersionProvided = root.has("based_on_state_version");
        Object bv = root.opt("based_on_state_version");
        plan.basedOnStateVersion = -1L;
        plan.stateBindingError = "";
        if (!plan.stateVersionProvided || bv == null || bv == JSONObject.NULL) {
            plan.stateBindingError = "缺少必填字段 $.based_on_state_version（整数，取自 agent_get_state 的 state_version；"
                    + "旧计划不能静默放行，请重新观察后基于最新 state_version 规划）";
        } else if (!(bv instanceof Integer || bv instanceof Long || bv instanceof Short || bv instanceof Byte)) {
            plan.stateBindingError = "$.based_on_state_version 必须是整数（当前值类型："
                    + bv.getClass().getSimpleName() + "）";
        } else {
            long v = ((Number) bv).longValue();
            if (v < 0) {
                plan.stateBindingError = "$.based_on_state_version 不能为负数（当前值 " + v + "）";
            } else {
                plan.basedOnStateVersion = v;
            }
        }
        plan.basedOnStateHash = root.optString("based_on_state_hash", "").trim();
        plan.taskType = RuntimeMetrics.sanitizeTaskType(root.optString("task_type", ""));
        JSONArray actions = root.optJSONArray("actions");
        if (actions == null || actions.length() == 0) {
            throw new ProtocolException("计划缺少 actions 数组（至少一个动作）");
        }
        for (int i = 0; i < actions.length(); i++) {
            JSONObject a = actions.optJSONObject(i);
            if (a == null) {
                throw new ProtocolException("actions[" + i + "] 必须是对象");
            }
            try {
                plan.actions.add(parseAction(a, i));
            } catch (ProtocolException e) {
                throw new ProtocolException("actions[" + i + "]：" + e.getMessage());
            }
        }
        JSONObject completion = root.optJSONObject("completion");
        if (completion != null) {
            try {
                plan.completion = parseCondition(completion);
            } catch (ProtocolException e) {
                throw new ProtocolException("completion：" + e.getMessage());
            }
        }
        return plan;
    }

    public static Action parseAction(JSONObject a, int indexHint) throws ProtocolException {
        Action action = new Action();
        action.id = a.optString("id", "a" + (indexHint + 1));
        action.type = a.optString("type", "").trim().toLowerCase(Locale.US);
        if (action.type.isEmpty()) {
            throw new ProtocolException("缺少 type");
        }
        if (!ACTION_WHITELIST.contains(action.type)) {
            throw new ProtocolException("动作不在白名单：" + action.type
                    + "（允许：" + ACTION_WHITELIST + "）");
        }
        JSONObject args = a.optJSONObject("args");
        if (args != null) {
            action.args = args;
        }
        if (a.has("selector")) {
            JSONObject sel = a.optJSONObject("selector");
            if (sel == null) {
                throw new ProtocolException("selector 必须是对象");
            }
            action.selector = parseSelector(sel);
        }
        action.precondition = parseOptCondition(a.optJSONObject("precondition"), "precondition");
        action.postcondition = parseOptCondition(a.optJSONObject("postcondition"), "postcondition");
        action.timeoutMs = clampInt(a.optInt("timeout_ms", 10_000), 500, 90_000);
        JSONObject retry = a.optJSONObject("retry");
        if (retry != null) {
            action.retry.maxAttempts = clampInt(retry.optInt("max_attempts", 1), 1, 3);
            action.retry.backoffMs = clampInt(retry.optInt("backoff_ms", 300), 0, 5000);
        }
        action.onFailure = a.optString("on_failure", "replan").trim().toLowerCase(Locale.US);
        if (!"replan".equals(action.onFailure) && !"stop".equals(action.onFailure)
                && !"continue".equals(action.onFailure)) {
            throw new ProtocolException("on_failure 只能是 replan / stop / continue");
        }
        action.risk = a.optString("risk", defaultRisk(action.type)).trim().toLowerCase(Locale.US);
        if (!"low".equals(action.risk) && !"medium".equals(action.risk) && !"high".equals(action.risk)) {
            throw new ProtocolException("risk 只能是 low / medium / high");
        }
        action.reason = a.optString("reason", "");
        action.summary = a.optString("summary", "");
        action.optional = a.optBoolean("optional", false);
        return action;
    }

    /** 各动作的默认风险标注（方案第十一章） */
    public static String defaultRisk(String type) {
        switch (type) {
            case "long_click_node":
            case "scroll":
                return "medium";
            case "request_confirmation":
                return "high";
            default:
                return "low";
        }
    }

    /** 顶层解析（供 agent_verify_condition 使用） */
    public static Condition parseCondition(JSONObject o) throws ProtocolException {
        if (o == null || o.length() == 0) {
            throw new ProtocolException("条件不能为空");
        }
        Condition c = parseOptCondition(o, "condition");
        if (c == null) {
            throw new ProtocolException("条件不能为空");
        }
        return c;
    }

    public static Condition parseOptCondition(JSONObject o, String field) throws ProtocolException {
        if (o == null || o.length() == 0) {
            return null;
        }
        Condition c = new Condition();
        c.visibleText = optTrim(o, "visible_text");
        c.visibleTextContains = optTrim(o, "visible_text_contains");
        c.textGone = optTrim(o, "text_gone");
        c.resourceId = optTrim(o, "resource_id");
        c.foregroundPackage = optTrim(o, "foreground_package");
        c.foregroundPackageNot = optTrim(o, "foreground_package_not");
        c.focusedEdit = o.optBoolean("focused_edit", false);
        c.textEquals = optTrim(o, "text_equals");
        JSONArray all = o.optJSONArray("all");
        if (all != null) {
            c.all = new ArrayList<>();
            for (int i = 0; i < all.length(); i++) {
                JSONObject sub = all.optJSONObject(i);
                if (sub == null) {
                    throw new ProtocolException(field + ".all[" + i + "] 必须是对象");
                }
                c.all.add(parseOptCondition(sub, field + ".all[" + i + "]"));
            }
        }
        JSONArray any = o.optJSONArray("any");
        if (any != null) {
            c.any = new ArrayList<>();
            for (int i = 0; i < any.length(); i++) {
                JSONObject sub = any.optJSONObject(i);
                if (sub == null) {
                    throw new ProtocolException(field + ".any[" + i + "] 必须是对象");
                }
                c.any.add(parseOptCondition(sub, field + ".any[" + i + "]"));
            }
        }
        // 未知字段检测：防止模型写出语义拼错的条件（如 visible_txt）而静默忽略
        List<String> known = new ArrayList<>();
        Collections.addAll(known, "visible_text", "visible_text_contains", "text_gone",
                "resource_id", "foreground_package", "foreground_package_not",
                "focused_edit", "text_equals", "all", "any");
        java.util.Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!known.contains(k)) {
                throw new ProtocolException(field + " 含未知条件字段：" + k
                        + "（支持：" + known + "）");
            }
        }
        if (c.isEmpty()) {
            throw new ProtocolException(field + " 没有任何可匹配的字段");
        }
        return c;
    }

    public static Selector parseSelector(JSONObject o) throws ProtocolException {
        if (o == null) {
            throw new ProtocolException("selector 必须是对象");
        }
        Selector s = new Selector();
        s.text = optTrim(o, "text");
        s.textContains = optTrim(o, "text_contains");
        s.resourceId = optTrim(o, "resource_id");
        s.contentDescription = optTrim(o, "content_description");
        s.className = optTrim(o, "class_name");
        if (o.has("clickable")) {
            s.clickable = o.optBoolean("clickable", false);
        }
        if (o.has("editable")) {
            s.editable = o.optBoolean("editable", false);
        }
        if (o.has("focused")) {
            s.focused = o.optBoolean("focused", false);
        }
        if (o.has("index")) {
            s.index = clampInt(o.optInt("index", -1), 0, 100);
        }
        s.regex = o.optBoolean("regex", false);
        List<String> known = new ArrayList<>();
        Collections.addAll(known, "text", "text_contains", "resource_id", "content_description",
                "class_name", "clickable", "editable", "focused", "index", "regex");
        java.util.Iterator<String> keys = o.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!known.contains(k)) {
                throw new ProtocolException("selector 含未知字段：" + k + "（支持：" + known + "）");
            }
        }
        if (s.isEmpty()) {
            throw new ProtocolException("selector 没有任何匹配字段（至少给 text / resource_id / "
                    + "content_description / class_name 之一）");
        }
        return s;
    }

    // ------------------------------------------------------------ ActionResult 构建

    public static JSONObject result(String taskId, Action action, String status,
                                    long startedAtMs, long durationMs,
                                    JSONObject resolvedTarget, String error) {
        JSONObject o = new JSONObject();
        try {
            o.put("task_id", taskId);
            if (action != null) {
                o.put("action_id", action.id);
                o.put("type", action.type);
            }
            o.put("status", status);
            o.put("started_at_ms", startedAtMs);
            o.put("duration_ms", durationMs);
            if (resolvedTarget != null && resolvedTarget.length() > 0) {
                o.put("resolved_target", resolvedTarget);
            }
            if (error != null && !error.isEmpty()) {
                o.put("error", error);
            }
        } catch (JSONException ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------ 工具

    private static String optTrim(JSONObject o, String key) {
        String v = o.optString(key, "");
        return v == null || v.trim().isEmpty() ? null : v.trim();
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private AgentModels() {
    }
}
