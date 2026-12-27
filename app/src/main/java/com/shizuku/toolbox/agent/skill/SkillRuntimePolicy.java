package com.shizuku.toolbox.agent.skill;

import org.json.JSONObject;

/**
 * Skill Runtime 纯 Java 策略辅助（可单测）：
 * - fallback.on_failure 运行结果语义（replan / abort）；
 * - verifier.json 模板替换（占位符 → 实际参数）。
 *
 * 与 McpCore.toolAgentSkillRun 保持单一实现：调用方只读 out 的 final_status / replan_hint。
 */
public final class SkillRuntimePolicy {

    public static final String ON_FAILURE_REPLAN = "replan";
    public static final String ON_FAILURE_ABORT = "abort";

    private SkillRuntimePolicy() {
    }

    /** 规范化 fallback.on_failure；未知值 fail-safe 回落到 replan */
    public static String normalizeOnFailure(String raw) {
        if (raw == null) {
            return ON_FAILURE_REPLAN;
        }
        String v = raw.trim().toLowerCase(java.util.Locale.US);
        return ON_FAILURE_ABORT.equals(v) ? ON_FAILURE_ABORT : ON_FAILURE_REPLAN;
    }

    public static boolean isAbort(String raw) {
        return ON_FAILURE_ABORT.equals(normalizeOnFailure(raw));
    }

    /**
     * 把技能级失败恢复策略写入执行结果（仅在工作流执行失败且非前置拒绝时调用）：
     * - on_failure=replan：标记 replan_required=true，并在 replan_hint 前补充技能级说明（保留 current_state 供重新规划）；
     * - on_failure=abort：标记 aborted=true、replan_required=false，替换 replan_hint 为中止说明（不再自动重规划）。
     */
    public static JSONObject applyFailureFallback(JSONObject out, String onFailure) {
        JSONObject o = out == null ? new JSONObject() : out;
        String mode = normalizeOnFailure(onFailure);
        try {
            o.put("fallback_on_failure", mode);
            if (ON_FAILURE_ABORT.equals(mode)) {
                o.put("fallback_action", "abort");
                o.put("aborted", true);
                o.put("replan_required", false);
                String fs = o.optString("final_status", o.optString("status", "?"));
                o.put("replan_hint", "技能 fallback.on_failure=abort：本次技能执行已中止（final_status=" + fs
                        + "），不再自动重新规划；如需继续，请由用户确认后重新发起。");
            } else {
                o.put("fallback_action", "replan");
                o.put("replan_required", true);
                String h = o.optString("replan_hint", "");
                if (!h.contains("fallback.on_failure=replan")) {
                    o.put("replan_hint", "技能 fallback.on_failure=replan：工作流执行失败，请基于 current_state "
                            + "重新观察并规划后续动作（不要原样重放旧计划）。" + (h.isEmpty() ? "" : "\n" + h));
                }
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 替换 verifier.json 模板中的 {param}；空 verifier 返回空对象 */
    public static JSONObject resolveVerifier(JSONObject verifierTemplate, JSONObject params) throws Exception {
        if (verifierTemplate == null || verifierTemplate.length() == 0) {
            return new JSONObject();
        }
        return SkillParams.applyCondition(verifierTemplate, params);
    }
}
