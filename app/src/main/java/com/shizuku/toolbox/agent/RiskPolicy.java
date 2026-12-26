package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * 设备端风险策略（第二轮改造 P0-1）：
 * 由设备端根据动作类型、目标应用、目标控件语义、参数与任务上下文独立计算风险等级。
 *
 * 规则：
 * - 模型输出的 action.risk 只是提示（仅记录到 model_risk），不能降低设备端判定结果；模型自报 high 时按额外信号升级（v1.23）；
 * - 无法可靠判断语义的通用 click_node / tap / swipe 不会简单认定为 low；
 * - 发送、删除、支付、转账、发布、授权、敏感输入等动作固定判为 high，需逐动作确认；
 * - 未受信任调用方（主令牌 / 未信任调用方令牌 / 未鉴权）的 medium 动作同样需逐动作确认（v1.23 fail-closed，
 *   防止用坐标 tap 等语义不明动作绕过确认门）；仅 low（只读 / launch_app / press_back）免确认；
 * - 信任应用白名单或受信任调用方令牌可跳过逐动作确认（原风险等级保留审计）；
 * - request_confirmation 本身是确认门，不是风险动作（requiresConfirmation=false）。
 */
public final class RiskPolicy {

    public static final String LOW = "low";
    public static final String MEDIUM = "medium";
    public static final String HIGH = "high";

    /** 具有外部副作用的语义关键词（命中即 high） */
    private static final String[] SIDE_EFFECT_WORDS = {
            "发送", "发送给", "发给", "立即发送", "确认发送",
            "删除", "移除", "清空", "卸载", "注销", "退出登录", "退出账号", "解绑",
            "支付", "付款", "确认支付", "立即支付", "去支付", "购买", "下单", "提交订单",
            "结算", "转账", "汇款", "提现", "充值", "打赏", "发红包",
            "发布", "发表", "分享", "转发", "评论", "提交", "保存修改", "确认修改",
            "授权", "授予", "允许", "同意并", "开通", "续费", "订阅", "修改密码", "重置密码",
            "拉黑", "举报", "加入黑名单", "清除数据", "格式化",
            "send", "delete", "remove", "pay", "payment", "transfer", "publish", "post",
            "share", "submit", "grant", "allow", "uninstall", "logout", "checkout", "buy now"
    };

    /** 敏感输入语义（input_text 命中即 high） */
    private static final String[] SENSITIVE_INPUT_WORDS = {
            "密码", "验证码", "支付密码", "取款密码", "短信验证码",
            "身份证", "银行卡", "卡号", "有效期", "安全码", "cvv", "口令", "私钥", "助记词",
            "password", "passwd", "passcode", "otp", "verify code", "verification code"
    };

    /** 支付/金融类应用包名特征：在这些应用内输入或点击默认提高风险 */
    private static final String[] SENSITIVE_PACKAGE_HINTS = {
            "alipay", "tenpay", "wallet", "unionpay", "bank", "pay", "ccb", "icbc",
            "cmb", "abc", "boc", "psbc", "cebbank", "spdb", "cgb", "hxb"
    };

    public static final class Decision {
        public String actionId = "";
        public String type = "";
        /** 设备端判定等级（最终依据，忽略模型 risk 的降级） */
        public String level = LOW;
        /** 模型声明值，仅作审计提示 */
        public String modelRisk = "";
        /** 是否需要动作级用户确认（high 且非 request_confirmation） */
        public boolean requiresConfirmation;
        /** 是否具有外部副作用（发送/删除/支付/发布/授权/敏感输入等） */
        public boolean sideEffect;
        /** 是否无法判断语义（通用 click_node / 纯坐标动作等） */
        public boolean semanticUnknown;
        /** 目标应用是否在设备端信任白名单中（跳过逐动作确认，风险等级保留用于审计） */
        public boolean whitelisted;
        /** 调用方令牌是否被信任（按模型/客户端区分，跳过逐动作确认，风险等级保留用于审计） */
        public boolean trustedCaller;
        /** 调用方名称（如「模型A」，可空） */
        public String callerName = "";
        /** 命中的敏感应用包名（可空） */
        public String foregroundPackage = "";
        /** 应用级护栏规则（AppGuard）：allow / confirm / user_only */
        public String appRule = AppGuard.RULE_ALLOW;
        /** 应用被设为 user_only：操作类动作不自动执行，交还用户（NEEDS_USER） */
        public boolean handoffToUser;
        /** 信任等级（第三轮改造 Stage 5）：L0 未信任 / L1 普通信任（应用白名单）/ L2 扩展信任（受信任调用方或会话信任） */
        public String trustLevel = "L0";
        /** 命中的策略标识与规则（审计用） */
        public String policyId = "risk-policy.v3";
        public String matchedRule = "default";
        /** 动作类别：low / medium / high / irreversible（有外部副作用的高风险） */
        public String actionClass = "low";
        /** 是否因信任而豁免了确认（仅中/低风险可豁免；高风险/sideEffect 永不豁免） */
        public boolean exempted;
        public List<String> reasons = new ArrayList<>();

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("action_id", actionId);
                o.put("type", type);
                o.put("policy_risk", level);
                if (modelRisk != null && !modelRisk.isEmpty()) {
                    o.put("model_risk", modelRisk);
                }
                o.put("requires_confirmation", requiresConfirmation);
                o.put("side_effect", sideEffect);
                if (semanticUnknown) {
                    o.put("semantic_unknown", true);
                }
                if (whitelisted) {
                    o.put("whitelisted", true);
                }
                if (trustedCaller) {
                    o.put("trusted_caller", true);
                }
                o.put("trust_level", trustLevel);
                o.put("policy_id", policyId);
                o.put("matched_rule", matchedRule);
                o.put("action_class", actionClass);
                o.put("exempted", exempted);
                if (callerName != null && !callerName.isEmpty()) {
                    o.put("caller", callerName);
                }
                if (foregroundPackage != null && !foregroundPackage.isEmpty()) {
                    o.put("foreground_package", foregroundPackage);
                }
                if (appRule != null && !appRule.isEmpty() && !AppGuard.RULE_ALLOW.equals(appRule)) {
                    o.put("app_rule", appRule);
                }
                if (handoffToUser) {
                    o.put("handoff_to_user", true);
                }
                if (!reasons.isEmpty()) {
                    JSONArray arr = new JSONArray();
                    for (String r : reasons) {
                        arr.put(r);
                    }
                    o.put("reasons", arr);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private RiskPolicy() {
    }

    /**
     * 设备端独立判定一个动作的风险。
     *
     * @param a   动作
     * @param ctx 可选上下文：foreground_package（当前前台应用包名）
     */
    public static Decision evaluate(AgentModels.Action a, JSONObject ctx) {
        Decision d = new Decision();
        if (a == null) {
            return d;
        }
        d.actionId = a.id == null ? "" : a.id;
        d.type = a.type == null ? "" : a.type;
        d.modelRisk = a.risk == null ? "" : a.risk.toLowerCase(Locale.US);
        String fg = ctx == null ? "" : ctx.optString("foreground_package", "").trim();
        d.foregroundPackage = fg;
        d.callerName = ctx == null ? "" : ctx.optString("caller_name", "");
        String appRule = ctx == null ? "" : ctx.optString("app_rule", "").trim().toLowerCase(Locale.US);
        if (!AppGuard.RULE_CONFIRM.equals(appRule) && !AppGuard.RULE_USER_ONLY.equals(appRule)) {
            appRule = AppGuard.RULE_ALLOW;
        }
        d.appRule = appRule;
        boolean sensitiveApp = isSensitivePackage(fg);
        boolean operate = AppGuard.isOperateAction(d.type);

        switch (d.type) {
            case "request_confirmation":
                // 确认门动作本身：由设备通知等待用户应答，不要求额外 grant
                d.level = HIGH;
                d.requiresConfirmation = false;
                d.reasons.add("确认门动作：暂停计划等待用户确认");
                break;
            case "launch_app":
                d.level = LOW;
                break;
            case "find_node":
            case "wait_until":
            case "capture_screen":
            case "press_back":
                d.level = LOW;
                break;
            case "scroll":
                d.level = MEDIUM;
                d.semanticUnknown = true;
                d.reasons.add("滚动可能触发列表中的可点击项，语义不完全可控");
                break;
            case "tap":
            case "swipe":
                d.level = MEDIUM;
                d.semanticUnknown = true;
                d.reasons.add("坐标动作无法判断目标语义，不按低风险处理");
                break;
            case "input_text": {
                String text = a.argString("text", "");
                String selLabel = selectorLabel(a.selector);
                boolean submit = a.argBool("submit", false);
                if (submit) {
                    d.level = HIGH;
                    d.sideEffect = true;
                    d.reasons.add("input_text 带 submit=true，回车可能直接发送/提交");
                } else if (mentionsSensitiveInput(text) || mentionsSensitiveInput(selLabel)) {
                    d.level = HIGH;
                    d.sideEffect = true;
                    d.reasons.add("输入内容或目标控件疑似密码/验证码/银行卡等敏感信息");
                } else if (sensitiveApp) {
                    d.level = HIGH;
                    d.sideEffect = true;
                    d.reasons.add("在前台敏感应用（" + fg + "）中输入文本");
                } else {
                    d.level = MEDIUM;
                    d.reasons.add("文本输入可能改变应用状态，至少按中风险处理");
                }
                break;
            }
            case "click_node":
            case "long_click_node": {
                String label = selectorLabel(a.selector);
                boolean semanticUnknown = label.trim().isEmpty();
                // 资源 id 中的语义线索（如 btn_send / delete / pay）也纳入判定
                String resource = a.selector == null || a.selector.resourceId == null
                        ? "" : a.selector.resourceId;
                String probe = (label + " " + resource).toLowerCase(Locale.US);
                if (mentionsSideEffect(probe)) {
                    d.level = HIGH;
                    d.sideEffect = true;
                    d.reasons.add("目标控件语义命中高风险关键词（发送/删除/支付/发布/授权等）");
                } else if (semanticUnknown) {
                    d.level = MEDIUM;
                    d.semanticUnknown = true;
                    d.reasons.add("通用 click_node 无法判断目标语义，不按低风险处理");
                } else if (sensitiveApp) {
                    d.level = HIGH;
                    d.sideEffect = true;
                    d.reasons.add("在前台敏感应用（" + fg + "）中点击控件");
                } else {
                    d.level = MEDIUM;
                    d.reasons.add("控件语义未命中高风险关键词，按中风险处理");
                }
                break;
            }
            default:
                // 未知类型由 PlanValidator 拒绝；这里按最保守处理
                d.level = HIGH;
                d.sideEffect = true;
                d.reasons.add("未识别的动作类型，按高风险处理");
                break;
        }

        // 应用级护栏 user_only：系统设置/权限/支付金融等需用户本人操作的应用，不自动代操作，
        // 直接交还用户（NEEDS_USER），不进入确认/信任豁免流程。
        if (operate && AppGuard.RULE_USER_ONLY.equals(appRule)) {
            d.level = HIGH;
            d.handoffToUser = true;
            d.requiresConfirmation = false;
            d.reasons.add("应用级护栏：前台应用「" + (fg.isEmpty() ? "?" : fg)
                    + "」设为 user_only（系统设置/权限/支付金融等需用户本人操作）：设备端不自动操作，停止并交还用户");
            return d;
        }

        // 模型 risk 仅作为提示：不能降级设备端判定；模型自报 high 时按额外风险信号升级（只升不降，v1.23）
        if (!"request_confirmation".equals(d.type)
                && HIGH.equals(d.modelRisk) && !HIGH.equals(d.level)) {
            d.level = HIGH;
            d.sideEffect = true;
            d.reasons.add("模型自报高风险（model_risk=high）：设备端不降级，按高风险处理并要求逐动作确认");
        }
        d.requiresConfirmation = HIGH.equals(d.level) && !"request_confirmation".equals(d.type);
        d.actionClass = (HIGH.equals(d.level) && d.sideEffect) ? "irreversible" : d.level;
        // 设备端信任应用白名单（L1）/ 受信任调用方令牌或会话信任（L2）：
        // 只能豁免中/低风险的逐动作确认，**不可逆高风险动作（HIGH 或 sideEffect，如发送/删除/支付/发布/授权/敏感输入）
        // 永远需要设备端逐动作确认**（第三轮改造 Stage 5 / TRUST-001）；原信任来源只保留审计标记。
        boolean trusted = ctx != null && ctx.optBoolean("trusted_package", false);
        boolean callerTrusted = ctx != null && ctx.optBoolean("trusted_caller", false);
        boolean confirmEvery = operate && AppGuard.RULE_CONFIRM.equals(appRule);
        boolean irreversible = d.sideEffect || HIGH.equals(d.level);
        if (!"request_confirmation".equals(d.type)) {
            if (trusted) {
                d.whitelisted = true;
                d.trustLevel = "L1";
                if (d.requiresConfirmation && !confirmEvery) {
                    if (irreversible) {
                        d.matchedRule = "high_risk_never_exempt";
                        d.reasons.add("应用在信任白名单（" + fg + "）但属于高风险/副作用动作：普通信任不能豁免，仍需设备端逐动作确认");
                    } else {
                        d.reasons.add("应用在信任白名单（" + fg + "）：跳过风险确认");
                    }
                }
                if (!irreversible && !confirmEvery) {
                    if (d.requiresConfirmation) {
                        d.exempted = true;
                    }
                    d.requiresConfirmation = false;
                }
            }
            if (callerTrusted) {
                d.trustedCaller = true;
                d.trustLevel = "L2";
                if (d.requiresConfirmation && !confirmEvery) {
                    String cn = d.callerName.isEmpty() ? "未知调用方" : d.callerName;
                    if (irreversible) {
                        d.matchedRule = "high_risk_never_exempt";
                        d.reasons.add("调用方「" + cn + "」受信任，但属于高风险/副作用动作：扩展信任不能豁免，仍需设备端逐动作确认");
                    } else {
                        d.reasons.add("调用方「" + cn + "」的令牌被信任：跳过风险确认");
                    }
                }
                if (!irreversible && !confirmEvery) {
                    d.requiresConfirmation = false;
                }
            }
            // 未受信任调用方 fail-closed（v1.23）：中风险动作同样要逐动作确认。
            // 仅 low（只读 / launch_app / press_back）保持免确认；白名单应用与受信任令牌可豁免中风险，
            // 但高风险/副作用动作已被上面锁定为必须确认。
            if (!trusted && !callerTrusted && MEDIUM.equals(d.level)) {
                d.requiresConfirmation = true;
                d.matchedRule = "untrusted_medium_fail_closed";
                String cn = d.callerName.isEmpty() ? "当前调用方" : d.callerName;
                d.reasons.add("调用方「" + cn + "」未受信任：设备端中风险动作（含 tap/swipe/click_node 等语义不明动作与常规输入）"
                        + "同样需要逐动作确认，防止绕过确认门");
            }
            if (d.requiresConfirmation && "default".equals(d.matchedRule)) {
                d.matchedRule = irreversible ? "high_risk_always_confirm" : "requires_confirmation";
            }
            if (d.requiresConfirmation && !irreversible && "default".equals(d.matchedRule)) {
                d.exempted = false;
            }
            if (exemptedAfterTrust(d, trusted, callerTrusted)) {
                d.exempted = true;
            }
            // 应用级护栏 confirm（每步确认）：只能加严，白名单与受信任令牌都不能豁免
            if (confirmEvery) {
                if (!d.requiresConfirmation) {
                    d.reasons.add("应用级护栏：前台应用「" + (fg.isEmpty() ? "?" : fg)
                            + "」设为 confirm（每步确认）：操作类动作强制逐动作确认，不受白名单/受信任令牌豁免");
                }
                d.matchedRule = "app_guard_confirm";
                d.requiresConfirmation = true;
                d.exempted = false;
            }
        }
        return d;
    }

    private static boolean exemptedAfterTrust(Decision d, boolean trusted, boolean callerTrusted) {
        return (trusted || callerTrusted) && !d.requiresConfirmation && !LOW.equals(d.level);
    }

    /** 是否属于支付/金融类应用 */
    public static boolean isSensitivePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) {
            return false;
        }
        String p = pkg.toLowerCase(Locale.US);
        for (String hint : SENSITIVE_PACKAGE_HINTS) {
            if (p.contains(hint)) {
                return true;
            }
        }
        return false;
    }

    /** 文本是否命中副作用关键词 */
    public static boolean mentionsSideEffect(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String s = text.toLowerCase(Locale.US);
        for (String w : SIDE_EFFECT_WORDS) {
            if (s.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /** 文本是否命中敏感输入关键词 */
    public static boolean mentionsSensitiveInput(String text) {
        if (text == null || text.isEmpty()) {
            return false;
        }
        String s = text.toLowerCase(Locale.US);
        for (String w : SENSITIVE_INPUT_WORDS) {
            if (s.contains(w)) {
                return true;
            }
        }
        return false;
    }

    /** 提取 selector 语义标签（text / text_contains / desc / resource_id） */
    public static String selectorLabel(AgentModels.Selector s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        if (s.text != null) sb.append(s.text).append(' ');
        if (s.textContains != null) sb.append(s.textContains).append(' ');
        if (s.contentDescription != null) sb.append(s.contentDescription).append(' ');
        return sb.toString().trim();
    }

    /** 判断一组动作模板中是否含副作用/需确认动作（技能录制与重放保护用） */
    public static boolean stepsContainSideEffects(JSONArray steps, String appPackage) {
        if (steps == null) {
            return false;
        }
        JSONObject ctx = new JSONObject();
        try {
            ctx.put("foreground_package", appPackage == null ? "" : appPackage);
            // 这里问的是动作本身是否含发送/删除/支付等固有副作用（技能自动重放保护），
            // 不是按调用方身份要求逐动作确认；按受信任调用方求值，避免普通 tap 被新 fail-closed 规则误判。
            ctx.put("trusted_caller", true);
        } catch (Exception ignored) {
        }
        for (int i = 0; i < steps.length(); i++) {
            JSONObject o = steps.optJSONObject(i);
            if (o == null) {
                continue;
            }
            try {
                AgentModels.Action a = AgentModels.parseAction(o, i);
                Decision d = evaluate(a, ctx);
                if (d.sideEffect || d.requiresConfirmation) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** 动作摘要文本（给用户看，input_text 脱敏） */
    public static String summary(AgentModels.Action a) {
        if (a == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append(a.type == null ? "?" : a.type);
        if (a.selector != null) {
            String desc = a.selector.describe();
            if (!desc.isEmpty()) {
                sb.append(" [").append(desc).append(']');
            }
        }
        switch (a.type == null ? "" : a.type) {
            case "input_text":
                sb.append(" text=\"").append(AuditLog.maskText(a.argString("text", ""))).append('"');
                if (a.argBool("submit", false)) sb.append(" submit=true");
                break;
            case "tap":
            case "long_press":
                sb.append(" (").append(a.argInt("x", 0)).append(',').append(a.argInt("y", 0)).append(')');
                break;
            case "swipe":
                sb.append(" (").append(a.argInt("x1", 0)).append(',').append(a.argInt("y1", 0))
                        .append(")→(").append(a.argInt("x2", 0)).append(',').append(a.argInt("y2", 0)).append(')');
                break;
            case "launch_app": {
                String pkg = a.argString("package", "");
                String app = a.argString("app", "");
                sb.append(" ").append(!pkg.isEmpty() ? pkg : app);
                break;
            }
            default:
                break;
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 动作摘要（grant 绑定）

    /**
     * 动作内容摘要（SHA-256）：绑定 id / type / args / selector / pre&postcondition。
     * 任一参数被替换都会改变摘要，旧确认随之失效。
     */
    public static String actionDigest(AgentModels.Action a) {
        if (a == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("id=").append(a.id == null ? "" : a.id).append('\n');
        sb.append("type=").append(a.type == null ? "" : a.type).append('\n');
        sb.append("args=").append(canonical(a.args == null ? new JSONObject() : a.args)).append('\n');
        sb.append("selector=").append(a.selector == null ? "" : canonical(a.selector.toJson())).append('\n');
        sb.append("pre=").append(a.precondition == null ? "" : canonical(a.precondition.toJson())).append('\n');
        sb.append("post=").append(a.postcondition == null ? "" : canonical(a.postcondition.toJson())).append('\n');
        return sha256(sb.toString());
    }

    /** 稳定序列化：对象键按字典序排序（用于摘要，避免键顺序影响） */
    public static String canonical(Object v) {
        if (v == null || v == JSONObject.NULL) {
            return "null";
        }
        if (v instanceof JSONObject) {
            JSONObject o = (JSONObject) v;
            TreeMap<String, Object> map = new TreeMap<>();
            Iterator<String> it = o.keys();
            while (it.hasNext()) {
                String k = it.next();
                map.put(k, o.opt(k));
            }
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Object> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                sb.append(JSONObject.quote(e.getKey())).append(':').append(canonical(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (v instanceof JSONArray) {
            JSONArray arr = (JSONArray) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < arr.length(); i++) {
                if (i > 0) sb.append(',');
                sb.append(canonical(arr.opt(i)));
            }
            return sb.append(']').toString();
        }
        if (v instanceof String) {
            return JSONObject.quote((String) v);
        }
        if (v instanceof Number || v instanceof Boolean) {
            return String.valueOf(v);
        }
        return JSONObject.quote(String.valueOf(v));
    }

    public static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(d.length * 2);
            for (byte b : d) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 摘要短码（给用户/日志看的 12 位前缀） */
    public static String shortDigest(String digest) {
        if (digest == null) {
            return "";
        }
        return digest.length() <= 12 ? digest : digest.substring(0, 12);
    }

    /** 供调试打印 */
    public static List<String> wordLists() {
        List<String> l = new ArrayList<>();
        Collections.addAll(l, SIDE_EFFECT_WORDS);
        return l;
    }
}
