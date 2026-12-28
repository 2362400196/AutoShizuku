package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * APERT Runtime P2：Vision 执行适配器。
 *
 * 语义节点缺失 / 控件树为空（Canvas、屏蔽无障碍应用）/ 语义定位失败时启用：
 * - 对按文本 selector 定位的语义动作（click_node / long_click_node / find_node），
 *   通过截图/OCR 文本定位中心坐标，改写成既有坐标动作（tap / swipe）后交给统一派发端口执行，
 *   不绕过 AgentRuntime 的授权/风险/防重放/审计边界；
 * - 对坐标类/输入类动作（tap / swipe / scroll / input_text 等）直接按视觉坐标模式派发；
 * - OCR 未定位到目标时返回 TARGET_NOT_FOUND（真实失败路径，由策略层决定切换/恢复/停止）。
 */
public final class VisionActionAdapter implements ExecutionAdapter {

    public static final String NAME = "VisionActionAdapter";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String strategy() {
        return ExecutionStrategySelector.VISION;
    }

    @Override
    public AdapterResult execute(AdapterContext ctx) {
        AdapterResult r = new AdapterResult(strategy(), NAME);
        if (ctx == null || ctx.action == null) {
            r.detail = "VisionAdapter 缺少动作";
            r.dispatchResult = failed(ActionDispatcher.S_FAILED, r.detail);
            return r;
        }
        AgentModels.Action a = ctx.action;
        String type = a.type == null ? "" : a.type;
        boolean selectorAction = "click_node".equals(type) || "long_click_node".equals(type)
                || "find_node".equals(type);
        if (!selectorAction) {
            // 坐标/输入等动作本身即可在视觉模式下执行，直接走统一派发端口
            return dispatchDirect(ctx, r);
        }
        if (a.selector == null || a.selector.isEmpty()) {
            r.locateFailed = true;
            r.detail = "视觉模式需要 selector 文本才能通过截图/OCR 定位（" + type + "）";
            r.dispatchResult = failed(ActionDispatcher.S_TARGET_NOT_FOUND, r.detail);
            return r;
        }
        if (a.selector.regex) {
            r.locateFailed = true;
            r.detail = "视觉（OCR）模式不支持正则 selector，请改用 OCR 文本 + tap 坐标（" + type + "）";
            r.dispatchResult = failed(ActionDispatcher.S_TARGET_NOT_FOUND, r.detail);
            return r;
        }
        String text = a.selector.text != null && !a.selector.text.isEmpty()
                ? a.selector.text : a.selector.textContains;
        boolean contains = (a.selector.text == null || a.selector.text.isEmpty())
                && a.selector.textContains != null && !a.selector.textContains.isEmpty();
        if (text == null || text.isEmpty()) {
            r.locateFailed = true;
            r.detail = "视觉模式需要 selector.text / selector.text_contains 文本定位（" + type + "）";
            r.dispatchResult = failed(ActionDispatcher.S_TARGET_NOT_FOUND, r.detail);
            return r;
        }
        if (ctx.visionLocate == null) {
            r.locateFailed = true;
            r.detail = "视觉（OCR）定位端口不可用，无法定位文本「" + text + "」";
            r.dispatchResult = failed(ActionDispatcher.S_TARGET_NOT_FOUND, r.detail);
            return r;
        }
        int[] xy = ctx.visionLocate.locateByText(text, contains);
        if (xy == null || xy.length < 2 || xy[0] < 0 || xy[1] < 0) {
            r.locateFailed = true;
            r.detail = "视觉（截图/OCR）未定位到文本「" + text + "」（" + type + "）";
            r.dispatchResult = failed(ActionDispatcher.S_TARGET_NOT_FOUND, r.detail);
            return r;
        }
        int x = xy[0];
        int y = xy[1];
        if ("find_node".equals(type)) {
            // 只读定位：OCR 命中即返回坐标，不产生任何输入副作用
            ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
            dr.status = ActionDispatcher.S_SUCCESS;
            try {
                dr.resolvedTarget = new JSONObject().put("center_x", x).put("center_y", y)
                        .put("source", "ocr");
            } catch (Exception ignored) {
            }
            dr.note = "视觉（OCR）定位命中文本「" + text + "」中心 (" + x + "," + y + ")";
            r.dispatchResult = dr;
            r.executedAction = a;
            r.dispatched = false;
            r.rerouted = true;
            r.detail = dr.note;
            return r;
        }
        AgentModels.Action converted = new AgentModels.Action();
        converted.id = a.id;
        converted.precondition = a.precondition;
        converted.postcondition = a.postcondition;
        converted.timeoutMs = a.timeoutMs;
        converted.retry = a.retry;
        converted.onFailure = a.onFailure;
        converted.risk = a.risk;
        converted.optional = a.optional;
        if ("long_click_node".equals(type)) {
            converted.type = "swipe";
            int dur = Math.max(200, Math.min(2000, a.argInt("duration_ms", 800)));
            try {
                converted.args = new JSONObject().put("x1", x).put("y1", y)
                        .put("x2", x).put("y2", y).put("duration_ms", dur);
            } catch (Exception ignored) {
            }
            r.detail = "视觉（OCR）定位命中文本「" + text + "」(" + x + "," + y + ")，long_click_node → swipe 长按";
        } else {
            converted.type = "tap";
            try {
                converted.args = new JSONObject().put("x", x).put("y", y);
            } catch (Exception ignored) {
            }
            r.detail = "视觉（OCR）定位命中文本「" + text + "」(" + x + "," + y + ")，click_node → tap 坐标派发";
        }
        if (ctx.dispatch == null) {
            r.detail = "VisionAdapter 派发端口不可用";
            r.dispatchResult = failed(ActionDispatcher.S_FAILED, r.detail);
            return r;
        }
        try {
            ActionDispatcher.DispatchResult dr = ctx.dispatch.dispatch(converted);
            r.dispatchResult = dr;
            r.executedAction = converted;
            r.dispatched = dr != null;
            r.rerouted = true;
            if (dr != null && dr.note != null && !dr.note.isEmpty()) {
                r.detail = r.detail + "；" + dr.note;
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return r;
    }

    private static AdapterResult dispatchDirect(AdapterContext ctx, AdapterResult r) {
        if (ctx.dispatch == null) {
            r.detail = "VisionAdapter 派发端口不可用";
            r.dispatchResult = failed(ActionDispatcher.S_FAILED, r.detail);
            return r;
        }
        try {
            ActionDispatcher.DispatchResult dr = ctx.dispatch.dispatch(ctx.action);
            r.dispatchResult = dr;
            r.executedAction = ctx.action;
            r.dispatched = dr != null;
            r.detail = "vision 坐标/截图模式执行："
                    + (ctx.action.type == null ? "" : ctx.action.type);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return r;
    }

    private static ActionDispatcher.DispatchResult failed(String status, String error) {
        ActionDispatcher.DispatchResult dr = new ActionDispatcher.DispatchResult();
        dr.status = status;
        dr.error = error;
        return dr;
    }
}
