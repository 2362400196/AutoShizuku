package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;

/**
 * 统一隐私脱敏器（第三轮改造 P0 / Stage 2）。
 *
 * 所有持久化入口（AuditLog、TraceRecorder、TrajectoryStore、任务摘要与异常信息）都必须经过这里，
 * 禁止各模块自行实现不一致的脱敏逻辑。规则按「字段语义 + 白名单」而不是按字符串长度：
 * - 白名单键（标识、状态、枚举、数值、策略标记）原样保留，供审计/排障；
 * - 其它字符串值（input_text.text、goal、intent_desc、消息正文、搜索词、剪贴板、密码等）一律替换为
 *   不可逆摘要 &lt;redacted len=N sha=xxxxxxxx&gt;（长度 + SHA-256 前 8 位），短文本（如「明天见」）同样不保留原文；
 * - 嵌套对象 / 数组递归处理，保证 args、pending、动作结果等任意深度的字段都经过同一策略。
 */
public final class PrivacySanitizer {

    private static final String PREFIX = "<redacted";

    /** 可安全持久化的字段（结构/状态/枚举/数值/策略标记；不含任何用户自由文本） */
    private static final Set<String> SAFE_KEYS = new HashSet<>(Arrays.asList(
            // 身份与结构
            "task_id", "task_instance_id", "external_task_id", "plan_id", "action_id", "id",
            "trace_id", "step_id", "next_step_id", "previous_step_id", "blocked_by_previous_step",
            "type", "action_type", "previous_status", "event", "ts", "seq", "index", "display_id",
            "display", "draft_id", "skill_id",
            // 状态与结果
            "status", "final_status", "error_code", "code", "step_index", "total_steps",
            "total_ms", "duration_ms", "action_ms", "wait_ms", "verify_ms", "verify_level",
            "started_at_ms", "ended_at_ms", "dispatch_latency_ms", "wait_latency_ms",
            "verification_latency_ms", "state_version_before", "state_version_after",
            "captured_at", "completeness", "snapshot_count", "ui_tree_count",
            "screenshot_count", "ocr_count", "strategy", "strategy_reason",
            "recovery_count", "recovery_required", "recovery_budget_exhausted",
            "recovery_limit_hint", "cache_hits", "cache_misses",
            "task_type", "total_latency_ms", "planning_latency_ms", "model_call_count",
            "replan_count", "uncertain_side_effect_count", "snapshot_latency_ms",
            "ui_tree_latency_ms", "dispatch_latency_ms", "event_wait_latency_ms",
            "verification_latency_ms", "runtime_metrics", "metrics_version", "clock",
            "attempts", "started_at", "updated_at", "created_at", "issued_at", "expires_at",
            "ttl_ms", "remaining_ms", "elapsed_ms", "has_image", "optional", "optional_skipped",
            "retry_capped", "retry_blocked_uncertain", "grant_consumed", "grant_bound",
            "effect_status", "verified", "saved", "redacted", "review_state", "source",
            "outcome", "action_dispatched", "dispatch_threw",
            "raw_text_authorized", "save_input_text", "keep_raw_input_text",
            // 隐私授权范围/用途（固定枚举常量，供审计定位范围；不含原文）
            "raw_input_allowed", "raw_input_scope", "raw_input_purpose", "raw_input_expires_at",
            "requested_scope", "requested_scope_allowed",
            // 授权绑定元数据（P1 签发边界收紧：任务实例/计划指纹/动作位置）
            "plan_fingerprint", "action_index",
            // 状态版本绑定
            "based_on_state_version", "based_on_state_hash", "state_version", "state_hash",
            "expected_state_version", "actual_state_version", "replan_required",
            "legacy_no_state_binding", "legacy_allowed", "protocol_version",
            // 风险与信任策略
            "policy_risk", "model_risk", "risk", "side_effect", "semantic_unknown",
            "requires_confirmation", "whitelisted", "trusted_caller", "trusted_package",
            "foreground_package", "app_rule", "handoff_to_user", "policy_id", "trust_level",
            "matched_rule", "action_class", "exempted", "reasons", "policy_reasons",
            "caller", "caller_kind", "caller_name", "caller_key", "caller_trusted",
            "session_trusted", "session_trust_remaining_ms", "verdict", "action_digest",
            // 非敏感的 args（坐标/包名/方向/开关等）
            "package", "app", "direction", "distance_px", "submit", "quality", "maxWidth",
            "x", "y", "x1", "y1", "x2", "y2", "duration", "duration_ms_",
            "device_approval_required", "approval_pending", "approval_state", "phase",
            "input_kind", "text_length", "content_length", "goal_length", "goal_hash",
            "count", "pending", "actions", "steps", "params", "tool", "i", "n",
            "display_owners", "pending_confirmations", "active_grants", "running_tasks",
            "screen_has_image", "a11y_empty", "capture_ms"
    ));

    private PrivacySanitizer() {
    }

    /** 不可逆摘要替换（幂等：已是 &lt;redacted...&gt; 的直接返回） */
    public static String redact(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        if (s.startsWith(PREFIX)) {
            return s;
        }
        return "<redacted len=" + s.length() + " sha=" + shortHash(s) + ">";
    }

    /** 目标/意图摘要：类型标签 + 脱敏摘要（不落原文） */
    public static String goalSummary(String goal) {
        if (goal == null || goal.isEmpty()) {
            return "";
        }
        return "goal[len=" + goal.length() + ",sha=" + shortHash(goal) + "]";
    }

    /** 自由文本（错误信息/备注/摘要）统一脱敏，避免回显正文 */
    public static String redactFreeText(String s) {
        return redact(s);
    }

    /** 数组内元素为静态策略文案/标识符（非用户自由文本）的键：整数组原样保留 */
    private static final Set<String> LITERAL_ARRAY_KEYS = new HashSet<>(Arrays.asList(
            "reasons", "policy_reasons"
    ));

    /** 字段级脱敏：白名单键保留，其余字符串替换为摘要；容器递归 */
    public static JSONObject sanitize(JSONObject src) {
        if (src == null) {
            return new JSONObject();
        }
        JSONObject out = new JSONObject();
        try {
            Iterator<String> it = src.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = src.opt(k);
                if ("display_owners".equals(k) && v instanceof JSONObject) {
                    // displayId→taskId 映射（均为标识，无自由文本）
                    out.put(k, v);
                    continue;
                }
                out.put(k, sanitizeValue(k, v));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public static JSONArray sanitizeArray(JSONArray arr) {
        JSONArray out = new JSONArray();
        if (arr == null) {
            return out;
        }
        for (int i = 0; i < arr.length(); i++) {
            Object v = arr.opt(i);
            if (v instanceof JSONObject) {
                out.put(sanitize((JSONObject) v));
            } else if (v instanceof JSONArray) {
                out.put(sanitizeArray((JSONArray) v));
            } else if (v instanceof String) {
                out.put(redact((String) v));
            } else {
                out.put(v);
            }
        }
        return out;
    }

    private static Object sanitizeValue(String key, Object v) {
        try {
            if (v == null || v == JSONObject.NULL) {
                return JSONObject.NULL;
            }
            if (v instanceof JSONObject) {
                return sanitize((JSONObject) v);
            }
            if (v instanceof JSONArray) {
                // 仅策略文案数组（reasons / policy_reasons）原样保留；其余数组（actions/steps/params 等）深度递归，
                // 禁止「白名单键 + 数组」整段绕过脱敏（数组内可能含 input_text.text 等原文）
                if (LITERAL_ARRAY_KEYS.contains(key)) {
                    return v;
                }
                return sanitizeArray((JSONArray) v);
            }
            if (v instanceof String) {
                if (isSafe(key)) {
                    return v;
                }
                return redact((String) v);
            }
            // 数值/布尔：仅白名单或纯计数保留（其余数字多为长度/坐标，无隐私风险）
            return v;
        } catch (Exception ignored) {
            return "";
        }
    }

    public static boolean isSafeKey(String key) {
        if (key == null) {
            return false;
        }
        return SAFE_KEYS.contains(key) || SAFE_KEYS.contains(key.toLowerCase(Locale.US));
    }

    private static boolean isSafe(String key) {
        return isSafeKey(key);
    }

    /** 字符串的 SHA-256 前 8 位十六进制 */
    public static String shortHash(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(8);
            for (int i = 0; i < 4; i++) {
                hex.append(String.format(Locale.US, "%02x", d[i]));
            }
            return hex.toString();
        } catch (Throwable t) {
            return "00000000";
        }
    }
}
