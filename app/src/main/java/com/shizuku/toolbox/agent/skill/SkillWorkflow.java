package com.shizuku.toolbox.agent.skill;

import com.shizuku.toolbox.agent.AgentModels;
import com.shizuku.toolbox.agent.PlanValidator;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Skill 标准 v1 · Workflow（workflow.json）解析与校验。
 *
 * 顶层字段：
 * - app_package: 所属应用包名（可选；技能重放前会校验当前前台/所属应用）
 * - precondition: 页面前置条件（可选，结构同 ActionPlan 条件）
 * - steps: 动作模板数组（必填，1~20 步；结构与 agent_execute_plan.actions 相同，可含 {param} 占位）
 * - timeout_ms / max_replays / max_fail_streak: 运行限制（可选）
 * - fallback: {on_failure: replan|abort, auto_reset_retry: boolean} 失败恢复策略（可选）
 *
 * 权限推导：每个动作类型映射到最小权限（见 permissionForActionType），
 * 安装 Skill 包时必须由 manifest.permissions 完整声明，工作流不能自行扩大权限。
 */
public final class SkillWorkflow {

    public static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)\\}");
    public static final Pattern PACKAGE_NAME = Pattern.compile("^[A-Za-z0-9]+(?:\\.[A-Za-z0-9]+)+$");
    public static final int MAX_STEPS = PlanValidator.HARD_MAX_ACTIONS;

    private static final Set<String> TOP_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "app_package", "precondition", "steps", "timeout_ms", "max_replays", "max_fail_streak", "fallback")));
    private static final Set<String> STEP_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "id", "type", "args", "selector", "precondition", "postcondition", "timeout_ms", "retry",
            "on_failure", "risk", "optional", "reason", "summary")));
    private static final Set<String> FALLBACK_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "on_failure", "auto_reset_retry")));

    public String appPackage = "";
    public JSONObject precondition;
    public JSONArray steps = new JSONArray(); // 规范化后的步骤（补齐 id）
    public int totalTimeoutMs = 0;
    public int maxReplays = 0;
    public int maxFailStreak = 0;
    public boolean autoResetRetry = false;
    public String onFailure = "replan";

    private JSONObject rawJson;

    private SkillWorkflow() {
    }

    public static SkillWorkflow parse(JSONObject json) throws SkillValidationException {
        List<String> errs = new ArrayList<>();
        if (json == null) {
            throw new SkillValidationException("SKILL_WORKFLOW_INVALID", "workflow 为空");
        }
        JSONObject root = copyObject(json);
        SkillWorkflow wf = new SkillWorkflow();
        wf.rawJson = copyObject(root);

        Iterator<String> keys = root.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!TOP_KEYS.contains(k)) {
                errs.add("workflow." + k + ": 未知字段（支持：" + TOP_KEYS + "）");
            }
        }

        if (root.has("app_package")) {
            Object ap = root.opt("app_package");
            if (!(ap instanceof String) || ((String) ap).trim().isEmpty()) {
                errs.add("workflow.app_package: 必须是应用包名字符串（如 com.tencent.mm）");
            } else if (!PACKAGE_NAME.matcher(((String) ap).trim()).matches()) {
                errs.add("workflow.app_package: 包名格式非法：" + ap);
            } else {
                wf.appPackage = ((String) ap).trim();
            }
        }

        if (root.has("precondition")) {
            Object pre = root.opt("precondition");
            if (!(pre instanceof JSONObject)) {
                errs.add("workflow.precondition: 必须是条件对象（结构同 postcondition）");
            } else {
                if (validateCondition((JSONObject) pre, "workflow.precondition", errs)) {
                    wf.precondition = copyObject((JSONObject) pre);
                }
            }
        }

        Object sv = root.opt("steps");
        if (!(sv instanceof JSONArray)) {
            errs.add("workflow.steps: 必填动作模板数组（1~" + MAX_STEPS + " 步）");
        } else {
            JSONArray sa = (JSONArray) sv;
            if (sa.length() == 0) {
                errs.add("workflow.steps: 至少需要 1 个动作");
            } else if (sa.length() > MAX_STEPS) {
                errs.add("workflow.steps: 包含 " + sa.length() + " 步，超过硬上限 " + MAX_STEPS
                        + "（建议拆分为短技能）");
            }
            JSONArray normalized = new JSONArray();
            Set<String> ids = new HashSet<>();
            for (int i = 0; i < sa.length(); i++) {
                Object s = sa.opt(i);
                if (!(s instanceof JSONObject)) {
                    errs.add("workflow.steps[" + i + "]: 必须是动作对象");
                    continue;
                }
                JSONObject step = copyObject((JSONObject) s);
                String path = "workflow.steps[" + i + "]";
                validateStep(step, path, errs);
                String id = step.optString("id", "").trim();
                if (id.isEmpty()) {
                    id = "s" + (i + 1);
                    putQuiet(step, "id", id);
                } else if (!ids.add(id)) {
                    errs.add(path + ".id: 重复的步骤 id \"" + id + "\"");
                } else {
                    ids.add(id);
                }
                normalized.put(step);
            }
            wf.steps = normalized;
        }

        if (root.has("timeout_ms")) {
            Object t = root.opt("timeout_ms");
            if (!(t instanceof Number) || !isIntegral((Number) t)
                    || ((Number) t).longValue() < 1000 || ((Number) t).longValue() > 180000) {
                errs.add("workflow.timeout_ms: 需为 1000~180000 的整数（毫秒）");
            } else {
                wf.totalTimeoutMs = ((Number) t).intValue();
            }
        }
        if (root.has("max_replays")) {
            Object m = root.opt("max_replays");
            if (!(m instanceof Number) || !isIntegral((Number) m)
                    || ((Number) m).longValue() < 1 || ((Number) m).longValue() > 1000) {
                errs.add("workflow.max_replays: 需为 1~1000 的整数");
            } else {
                wf.maxReplays = ((Number) m).intValue();
            }
        }
        if (root.has("max_fail_streak")) {
            Object m = root.opt("max_fail_streak");
            if (!(m instanceof Number) || !isIntegral((Number) m)
                    || ((Number) m).longValue() < 1 || ((Number) m).longValue() > 100) {
                errs.add("workflow.max_fail_streak: 需为 1~100 的整数");
            } else {
                wf.maxFailStreak = ((Number) m).intValue();
            }
        }
        if (root.has("fallback")) {
            Object f = root.opt("fallback");
            if (!(f instanceof JSONObject)) {
                errs.add("workflow.fallback: 必须是对象 {on_failure?, auto_reset_retry?}");
            } else {
                JSONObject fo = (JSONObject) f;
                Iterator<String> fk = fo.keys();
                while (fk.hasNext()) {
                    String k = fk.next();
                    if (!FALLBACK_KEYS.contains(k)) {
                        errs.add("workflow.fallback." + k + ": 未知字段（支持：" + FALLBACK_KEYS + "）");
                    }
                }
                if (fo.has("on_failure")) {
                    Object of = fo.opt("on_failure");
                    if (!"replan".equals(of) && !"abort".equals(of)) {
                        errs.add("workflow.fallback.on_failure: 只能是 replan 或 abort");
                    } else {
                        wf.onFailure = (String) of;
                    }
                }
                if (fo.has("auto_reset_retry")) {
                    Object ar = fo.opt("auto_reset_retry");
                    if (!(ar instanceof Boolean)) {
                        errs.add("workflow.fallback.auto_reset_retry: 必须是布尔值");
                    } else {
                        wf.autoResetRetry = (Boolean) ar;
                    }
                }
                if ("abort".equals(wf.onFailure) && wf.autoResetRetry) {
                    errs.add("workflow.fallback: on_failure=abort 与 auto_reset_retry=true 不能同时使用");
                }
            }
        }

        if (!errs.isEmpty()) {
            throw new SkillValidationException("SKILL_WORKFLOW_INVALID",
                    "workflow 校验失败：" + errs.get(0) + (errs.size() > 1 ? " 等 " + errs.size() + " 项" : ""), errs);
        }
        return wf;
    }

    private static void validateStep(JSONObject step, String path, List<String> errs) {
        Iterator<String> keys = step.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!STEP_KEYS.contains(k)) {
                errs.add(path + "." + k + ": 未知动作字段（支持：" + STEP_KEYS + "）");
            }
        }
        Object tv = step.opt("type");
        if (!(tv instanceof String) || ((String) tv).trim().isEmpty()) {
            errs.add(path + ".type: 缺少动作类型");
            return;
        }
        String type = ((String) tv).trim().toLowerCase(java.util.Locale.US);
        if (!AgentModels.ACTION_WHITELIST.contains(type)) {
            errs.add(path + ".type: 动作不在白名单 \"" + type + "\"（允许：" + AgentModels.ACTION_WHITELIST + "）");
            return;
        }
        if (!type.equals(tv)) {
            putQuiet(step, "type", type);
        }
        if (step.has("args") && !(step.opt("args") instanceof JSONObject)) {
            errs.add(path + ".args: 必须是对象");
        }
        JSONObject args = step.optJSONObject("args");
        if (args == null) {
            args = new JSONObject();
        }
        if (step.has("selector")) {
            Object sel = step.opt("selector");
            if (!(sel instanceof JSONObject)) {
                errs.add(path + ".selector: 必须是对象");
            } else {
                validateSelector((JSONObject) sel, path + ".selector", errs);
            }
        }
        if (step.has("precondition")) {
            Object pre = step.opt("precondition");
            if (!(pre instanceof JSONObject)) {
                errs.add(path + ".precondition: 必须是条件对象");
            } else {
                validateCondition((JSONObject) pre, path + ".precondition", errs);
            }
        }
        if (step.has("postcondition")) {
            Object post = step.opt("postcondition");
            if (!(post instanceof JSONObject)) {
                errs.add(path + ".postcondition: 必须是条件对象");
            } else {
                validateCondition((JSONObject) post, path + ".postcondition", errs);
            }
        }
        if (step.has("timeout_ms")) {
            Object t = step.opt("timeout_ms");
            if (!(t instanceof Number) || !isIntegral((Number) t)
                    || ((Number) t).longValue() < 500 || ((Number) t).longValue() > 90000) {
                errs.add(path + ".timeout_ms: 需为 500~90000 的整数");
            }
        }
        if (step.has("retry")) {
            Object r = step.opt("retry");
            if (!(r instanceof JSONObject)) {
                errs.add(path + ".retry: 必须是对象 {max_attempts?, backoff_ms?}");
            } else {
                JSONObject ro = (JSONObject) r;
                Iterator<String> rk = ro.keys();
                while (rk.hasNext()) {
                    String k = rk.next();
                    if (!"max_attempts".equals(k) && !"backoff_ms".equals(k)) {
                        errs.add(path + ".retry." + k + ": 未知字段（支持 max_attempts / backoff_ms）");
                    }
                }
                if (ro.has("max_attempts")) {
                    Object v = ro.opt("max_attempts");
                    if (!(v instanceof Number) || !isIntegral((Number) v)
                            || ((Number) v).longValue() < 1 || ((Number) v).longValue() > 3) {
                        errs.add(path + ".retry.max_attempts: 需为 1~3 的整数");
                    }
                }
                if (ro.has("backoff_ms")) {
                    Object v = ro.opt("backoff_ms");
                    if (!(v instanceof Number) || !isIntegral((Number) v)
                            || ((Number) v).longValue() < 0 || ((Number) v).longValue() > 5000) {
                        errs.add(path + ".retry.backoff_ms: 需为 0~5000 的整数");
                    }
                }
            }
        }
        if (step.has("on_failure")) {
            Object of = step.opt("on_failure");
            if (!"replan".equals(of) && !"stop".equals(of) && !"continue".equals(of)) {
                errs.add(path + ".on_failure: 只能是 replan / stop / continue");
            }
        }
        if (step.has("risk")) {
            Object r = step.opt("risk");
            if (!(r instanceof String) || !("low".equals(r) || "medium".equals(r) || "high".equals(r))) {
                errs.add(path + ".risk: 只能是 low / medium / high（仅提示，设备端 RiskPolicy 独立判定）");
            }
        }
        if (step.has("optional") && !(step.opt("optional") instanceof Boolean)) {
            errs.add(path + ".optional: 必须是布尔值");
        }
        if (step.has("summary") && !(step.opt("summary") instanceof String)) {
            errs.add(path + ".summary: 必须是字符串");
        }

        // 按动作类型做最小必填校验（允许 {param} 占位，占位在 SkillPackage 中与 schema 交叉校验）
        switch (type) {
            case "launch_app": {
                String pkg = args.optString("package", "").trim();
                String app = args.optString("app", "").trim();
                if (pkg.isEmpty() && app.isEmpty()) {
                    errs.add(path + ": launch_app 需要 args.package（包名）或 args.app（应用名）");
                }
                if (!pkg.isEmpty() && !pkg.contains("{") && !pkg.matches("[A-Za-z0-9._]+")) {
                    errs.add(path + ": launch_app.args.package 包名不合法：" + pkg);
                }
                break;
            }
            case "click_node":
            case "long_click_node":
            case "find_node": {
                if (!(step.opt("selector") instanceof JSONObject)) {
                    errs.add(path + ": " + type + " 需要 selector 对象");
                }
                break;
            }
            case "input_text": {
                Object text = args.opt("text");
                if (!(text instanceof String) || ((String) text).isEmpty()) {
                    errs.add(path + ": input_text 需要非空 args.text");
                } else if (((String) text).length() > 2000) {
                    errs.add(path + ": input_text.args.text 超过 2000 字符");
                }
                if (args.has("target_selector")) {
                    Object ts = args.opt("target_selector");
                    if (!(ts instanceof JSONObject)) {
                        errs.add(path + ": input_text.args.target_selector 必须是对象");
                    } else {
                        validateSelector((JSONObject) ts, path + ".args.target_selector", errs);
                    }
                }
                break;
            }
            case "scroll": {
                if (args.has("direction")) {
                    Object dir = args.opt("direction");
                    if (!(dir instanceof String)
                            || !("up".equalsIgnoreCase((String) dir) || "down".equalsIgnoreCase((String) dir)
                            || "left".equalsIgnoreCase((String) dir) || "right".equalsIgnoreCase((String) dir))) {
                        errs.add(path + ": scroll.args.direction 只能是 up/down/left/right");
                    }
                }
                if (args.has("container_selector")) {
                    Object cs = args.opt("container_selector");
                    if (!(cs instanceof JSONObject)) {
                        errs.add(path + ": scroll.args.container_selector 必须是对象");
                    } else {
                        validateSelector((JSONObject) cs, path + ".args.container_selector", errs);
                    }
                }
                break;
            }
            case "tap": {
                if (!args.has("x") || !args.has("y")) {
                    errs.add(path + ": tap 需要 args.x / args.y（可为 {param} 占位）");
                }
                break;
            }
            case "swipe": {
                if (!args.has("x1") || !args.has("y1") || !args.has("x2") || !args.has("y2")) {
                    errs.add(path + ": swipe 需要 args.x1 / y1 / x2 / y2");
                }
                break;
            }
            case "wait_until": {
                Object cond = args.opt("condition");
                if (!(cond instanceof JSONObject)) {
                    errs.add(path + ": wait_until 需要 args.condition 对象");
                } else {
                    validateCondition((JSONObject) cond, path + ".args.condition", errs);
                }
                break;
            }
            case "request_confirmation": {
                Object reason = args.opt("reason");
                if (!(reason instanceof String) || ((String) reason).trim().isEmpty()) {
                    errs.add(path + ": request_confirmation 需要 args.reason");
                }
                if (args.has("summary") && !(args.opt("summary") instanceof String)) {
                    errs.add(path + ": request_confirmation.args.summary 必须是字符串");
                }
                break;
            }
            case "press_back":
            case "capture_screen":
                break;
            default:
                break;
        }
    }

    private static void validateSelector(JSONObject sel, String path, List<String> errs) {
        try {
            AgentModels.parseSelector(sel);
        } catch (AgentModels.ProtocolException e) {
            errs.add(path + ": " + e.getMessage());
        }
    }

    private static boolean validateCondition(JSONObject cond, String path, List<String> errs) {
        try {
            AgentModels.parseCondition(cond);
            return true;
        } catch (AgentModels.ProtocolException e) {
            errs.add(path + ": " + e.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------ 权限与占位符

    /** 动作类型 → 最小权限；无权限要求的动作（wait_until 等）返回 null */
    public static String permissionForActionType(String type) {
        if (type == null) {
            return null;
        }
        switch (type) {
            case "launch_app":
                return "ui.launch";
            case "click_node":
            case "long_click_node":
            case "find_node":
                return "ui.automation";
            case "scroll":
            case "tap":
            case "swipe":
                return "ui.gesture";
            case "input_text":
                return "ui.input";
            case "press_back":
                return "ui.navigation";
            case "capture_screen":
                return "ui.capture";
            default:
                return null;
        }
    }

    /** 工作流全部步骤需要的权限集合（按需最小集合；未声明即非法） */
    public Set<String> permissions() {
        Set<String> out = new TreeSet<>();
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) {
                continue;
            }
            String p = permissionForActionType(s.optString("type", ""));
            if (p != null) {
                out.add(p);
            }
        }
        return out;
    }

    /** steps + precondition 中引用的 {param} 占位符名 */
    public Set<String> placeholders() {
        Set<String> out = new TreeSet<>();
        collectPlaceholders(steps, out);
        if (precondition != null) {
            collectPlaceholders(precondition, out);
        }
        return out;
    }

    public static void collectPlaceholders(Object value, Set<String> out) {
        if (value instanceof String) {
            Matcher m = PLACEHOLDER.matcher((String) value);
            while (m.find()) {
                out.add(m.group(1));
            }
        } else if (value instanceof JSONObject) {
            JSONObject o = (JSONObject) value;
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                collectPlaceholders(o.opt(it.next()), out);
            }
        } else if (value instanceof JSONArray) {
            JSONArray a = (JSONArray) value;
            for (int i = 0; i < a.length(); i++) {
                collectPlaceholders(a.opt(i), out);
            }
        }
    }

    public JSONObject toJson() {
        return copyObject(rawJson);
    }

    // ------------------------------------------------------------ 转内部技能记录

    /**
     * 转为 TrajectoryStore 可保存的技能记录（运行时仍走既有 agent_skill_run 路径：
     * 参数校验（input_schema）、前置条件、重放上限、熔断、逐动作 RiskPolicy 与设备端确认均保留）。
     */
    public JSONObject toSkillRecord(SkillManifest manifest, SkillInputSchema schema, JSONObject verifier) {
        JSONObject rec = new JSONObject();
        putQuiet(rec, "skill_id", manifest.id);
        putQuiet(rec, "source", "package");
        putQuiet(rec, "app_package", appPackage);
        putQuiet(rec, "intent_desc", manifest.description.isEmpty() ? manifest.name : manifest.description);
        JSONArray params = schema == null ? new JSONArray() : schema.requiredNames();
        putQuiet(rec, "params", params);
        putQuiet(rec, "steps", copyArray(steps));
        putQuiet(rec, "verify", verifier == null ? new JSONObject() : copyObject(verifier));
        if (precondition != null) {
            putQuiet(rec, "precondition", copyObject(precondition));
        }
        if (totalTimeoutMs > 0) {
            putQuiet(rec, "total_timeout_ms", totalTimeoutMs);
        }
        if (maxReplays > 0) {
            putQuiet(rec, "max_replays", maxReplays);
        }
        if (maxFailStreak > 0) {
            putQuiet(rec, "max_fail_streak", maxFailStreak);
        }
        if (autoResetRetry) {
            putQuiet(rec, "auto_reset_retry", true);
        }
        putQuiet(rec, "fallback_on_failure", "abort".equals(onFailure) ? "abort" : "replan");
        if (schema != null) {
            putQuiet(rec, "input_schema", schema.toJson());
        }
        putQuiet(rec, "package_version", manifest.version);
        putQuiet(rec, "permissions", new JSONArray(manifest.permissions));
        StringBuilder notes = new StringBuilder();
        notes.append("skill-package ").append(manifest.id).append('@').append(manifest.version)
                .append(" · name=").append(manifest.name)
                .append(" · risk=").append(manifest.risk)
                .append(" · permissions=").append(manifest.permissions);
        if (!manifest.author.isEmpty()) {
            notes.append(" · author=").append(manifest.author);
        }
        putQuiet(rec, "notes", notes.toString());
        return rec;
    }

    // ------------------------------------------------------------ 工具方法

    private static boolean isIntegral(Number n) {
        if (n instanceof Integer || n instanceof Long || n instanceof Short || n instanceof Byte) {
            return true;
        }
        double d = n.doubleValue();
        return Double.isFinite(d) && d == Math.floor(d);
    }

    private static JSONObject copyObject(JSONObject o) {
        if (o == null) {
            return new JSONObject();
        }
        try {
            return new JSONObject(o.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static JSONArray copyArray(JSONArray a) {
        if (a == null) {
            return new JSONArray();
        }
        try {
            return new JSONArray(a.toString());
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static void putQuiet(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }
}
