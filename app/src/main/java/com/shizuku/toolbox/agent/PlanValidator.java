package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 计划校验器（方案第六章 PlanValidator 边界）：
 * 在动作进入执行器之前做最后一道闸门——数量上限、单步参数合法性、
 * 高风险动作的确认策略、总超时上限。不依赖具体模型。
 */
public final class PlanValidator {

    /** 建议单计划动作数上限（方案 5.2：5～8 步短计划） */
    public static final int RECOMMENDED_MAX_ACTIONS = 8;
    /** 硬上限：超出直接拒绝 */
    public static final int HARD_MAX_ACTIONS = 20;
    /** 单计划总耗时上限 */
    public static final long HARD_MAX_TOTAL_MS = 180_000L;

    public static final class ValidationException extends Exception {
        public ValidationException(String message) {
            super(message);
        }
    }

    /**
     * 校验计划。通过返回 null；不通过抛 ValidationException（错误码 INVALID_PLAN）。
     * args 校验放在这里而不是执行器——非法参数永远不该到达执行器。
     */
    public static void validate(AgentModels.ActionPlan plan) throws ValidationException {
        validate(plan, false);
    }

    /**
     * @param allowLegacyNoBinding 设备端显式开启的旧协议兼容（仅限低风险动作，由运行时再收敛）；
     *                             默认 false：缺失/非法 based_on_state_version 一律 INVALID_PLAN。
     */
    public static void validate(AgentModels.ActionPlan plan, boolean allowLegacyNoBinding)
            throws ValidationException {
        if (plan == null) {
            throw new ValidationException("计划为空");
        }
        if (!allowLegacyNoBinding && plan.stateBindingError != null && !plan.stateBindingError.isEmpty()) {
            throw new ValidationException("INVALID_PLAN：" + plan.stateBindingError);
        }
        if (plan.actions.size() == 0) {
            throw new ValidationException("计划没有任何动作");
        }
        if (plan.actions.size() > HARD_MAX_ACTIONS) {
            throw new ValidationException("计划包含 " + plan.actions.size()
                    + " 个动作，超过硬上限 " + HARD_MAX_ACTIONS
                    + "（建议拆分为 ≤" + RECOMMENDED_MAX_ACTIONS + " 步的短计划，滚动规划）");
        }
        if (plan.totalTimeoutMs() > HARD_MAX_TOTAL_MS) {
            throw new ValidationException("计划总超时超过 "
                    + (HARD_MAX_TOTAL_MS / 1000) + " 秒，请缩短计划或降低各步 timeout_ms");
        }
        for (int i = 0; i < plan.actions.size(); i++) {
            AgentModels.Action a = plan.actions.get(i);
            try {
                validateActionArgs(a);
            } catch (ValidationException e) {
                throw new ValidationException(a.id + " (" + a.type + ")：" + e.getMessage());
            }
        }
    }

    private static void validateActionArgs(AgentModels.Action a) throws ValidationException {
        switch (a.type) {
            case "launch_app": {
                String pkg = a.argString("package", "");
                String app = a.argString("app", "");
                if (pkg.isEmpty() && app.isEmpty()) {
                    throw new ValidationException("launch_app 需要 package（包名）或 app（应用名）");
                }
                if (!pkg.isEmpty() && !pkg.matches("[A-Za-z0-9._]+")) {
                    throw new ValidationException("包名不合法：" + pkg);
                }
                break;
            }
            case "click_node":
            case "long_click_node":
            case "find_node": {
                if (a.selector == null) {
                    throw new ValidationException(a.type + " 需要 selector");
                }
                break;
            }
            case "input_text": {
                String text = a.argString("text", "");
                if (text.isEmpty()) {
                    throw new ValidationException("input_text 需要 text");
                }
                if (text.length() > 2000) {
                    throw new ValidationException("input_text 文本过长（>2000 字符）");
                }
                JSONObject target = a.args.optJSONObject("target_selector");
                if (target != null) {
                    try {
                        a.selector = AgentModels.parseSelector(target);
                    } catch (AgentModels.ProtocolException e) {
                        throw new ValidationException("target_selector：" + e.getMessage());
                    }
                }
                break;
            }
            case "scroll": {
                String dir = a.argString("direction", "down").toLowerCase();
                if (!"up".equals(dir) && !"down".equals(dir) && !"left".equals(dir) && !"right".equals(dir)) {
                    throw new ValidationException("scroll.direction 只能是 up/down/left/right");
                }
                JSONObject container = a.args.optJSONObject("container_selector");
                if (container != null) {
                    try {
                        a.selector = AgentModels.parseSelector(container);
                    } catch (AgentModels.ProtocolException e) {
                        throw new ValidationException("container_selector：" + e.getMessage());
                    }
                }
                break;
            }
            case "tap":
            case "swipe": {
                if (a.argInt("x", -1) < 0 && a.argInt("x1", -1) < 0) {
                    throw new ValidationException(a.type + " 需要坐标参数");
                }
                break;
            }
            case "wait_until": {
                JSONObject cond = a.args.optJSONObject("condition");
                if (cond == null) {
                    throw new ValidationException("wait_until 需要 condition");
                }
                try {
                    AgentModels.parseCondition(cond);
                } catch (AgentModels.ProtocolException e) {
                    throw new ValidationException("condition：" + e.getMessage());
                }
                break;
            }
            case "request_confirmation": {
                if (a.argString("reason", "").isEmpty()) {
                    throw new ValidationException("request_confirmation 需要 reason");
                }
                break;
            }
            case "press_back":
            case "capture_screen":
                break;
            default:
                throw new ValidationException("未知动作类型：" + a.type);
        }
    }

    /**
     * 设备端风险策略判定（第二轮改造 P0-1）：
     * 返回每个动作的 RiskPolicy.Decision。模型 risk 字段只记录不参与放行；
     * 是否需要确认由 RiskPolicy 的独立判定结果（requiresConfirmation）决定。
     */
    public static List<RiskPolicy.Decision> policyDecisions(AgentModels.ActionPlan plan,
                                                            JSONObject context) {
        List<RiskPolicy.Decision> out = new ArrayList<>();
        if (plan == null) {
            return out;
        }
        for (AgentModels.Action a : plan.actions) {
            out.add(RiskPolicy.evaluate(a, context));
        }
        return out;
    }

    /**
     * 需确认动作列表：由设备端 RiskPolicy 判定的高风险动作（不含 request_confirmation 确认门）。
     * 注意：plan.confirmed 不再参与此判断。
     */
    public static List<AgentModels.Action> actionsRequiringConfirmation(AgentModels.ActionPlan plan,
                                                                        JSONObject context) {
        List<AgentModels.Action> need = new ArrayList<>();
        if (plan == null) {
            return need;
        }
        for (AgentModels.Action a : plan.actions) {
            RiskPolicy.Decision d = RiskPolicy.evaluate(a, context);
            if (d.requiresConfirmation) {
                need.add(a);
            }
        }
        return need;
    }

    /** 生成一段给 Planner 看的动作能力摘要（供 agent_get_state / 文档使用） */
    public static String describeWhitelist() {
        StringBuilder sb = new StringBuilder();
        sb.append("动作白名单（protocol_version ").append(AgentModels.PROTOCOL_VERSION).append("）：\n");
        String[][] table = {
                {"launch_app", "package(包名) 或 app(应用名), wait_ms"},
                {"click_node", "selector（无障碍点击，失败自动回退坐标点击）"},
                {"click_node", "selector；可选 tap_offset_x/y（相对节点中心的偏移，强制坐标注入：锁定文本节点所在行后点行内其他区域）"},
                {"long_click_node", "selector, duration_ms；同样支持 tap_offset_x/y"},
                {"find_node", "selector（只查找不操作，返回候选与坐标）"},
                {"input_text", "text, submit(回车), target_selector(可选：先点输入框)"},
                {"scroll", "direction(up/down/left/right), distance_px, container_selector"},
                {"tap", "x, y（视觉兜底；有节点时优先 click_node）"},
                {"swipe", "x1, y1, x2, y2, duration_ms"},
                {"press_back", "（无参数）"},
                {"wait_until", "condition, timeout_ms, poll_interval_ms（本地轮询，不调模型）"},
                {"capture_screen", "quality, maxWidth"},
                {"request_confirmation", "reason, summary（确认门：暂停计划弹设备通知等用户确认）"},
                {"_plan_fields", "based_on_state_version（来自 agent_get_state 的 state_version，过期返回 STALE_PLAN）、"
                        + "based_on_state_hash（可选）、risk（仅提示，设备端按 RiskPolicy 独立判定，不能降级）"},
                {"_action_fields", "id, type, args, selector?, precondition?, postcondition?, timeout_ms?, retry?, on_failure?, risk?, "
                        + "optional（true=目标缺失或候选无法消歧时记为 SKIPPED 继续后续动作；其他错误不跳过、确认照常）"}
        };
        for (String[] row : table) {
            sb.append("· ").append(row[0]).append("：").append(row[1]).append('\n');
        }
        sb.append("风险确认（设备端 RiskPolicy）：发送/删除/支付/转账/发布/授权/敏感输入/回车提交等判为 high，"
                + "逐动作确认（agent_confirm_action 绑定 task_id+plan_id+action_id+action_digest+有效期，单次有效）；"
                + "通用 click_node / tap / swipe 至少 medium，不按低风险处理。\n"
                + "动作效果核实：主屏无障碍可用时动作返回成功后会核实效果（输入框回读/窗口变化），结果带 effect_status"
                + "（confirmed / uncertain / not_checked）；uncertain 会列入 uncertain_actions 且不自动重试——必须先 agent_get_state 核实再决定，不要直接重放。\n"
                + "应用级护栏（AppGuard）：系统设置/权限管理与支付金融类应用默认 user_only，命中计划返回 NEEDS_USER（needs_user / handoff_hint）交还用户；"
                + "可按包名改 confirm（每步确认，不受白名单/受信任令牌豁免）或 allow（agent_app_guard 管理）。\n"
                + "条件额外支持 text_equals（输入框或可见文本完全一致）；成功计划自动录制为技能草稿（review_state=draft），由用户审阅后用 agent_skill_adopt 收下或丢弃。");
        JSONArray arr = new JSONArray();
        for (String t : AgentModels.ACTION_WHITELIST) arr.put(t);
        return sb.toString();
    }
}
