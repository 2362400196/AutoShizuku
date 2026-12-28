package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * APERT Runtime P2：适配器执行结果（纯 Java，可 JVM 单测）。
 * 每个结果都带有实际执行的适配器名称（adapterName），供 Trace/Audit/测试证明路由到了对应适配器。
 */
public final class AdapterResult {

    public String strategy = "";
    public String adapterName = "";
    /** 是否真实调用了动作派发端口（RecoveryCoordinator 只重新感知/评估，不派发动作） */
    public boolean dispatched;
    public ActionDispatcher.DispatchResult dispatchResult;
    /** 实际派发的动作（VisionAdapter 可能把 click_node 转成 tap/swipe 坐标动作） */
    public AgentModels.Action executedAction;
    /** VisionAdapter 是否把语义定位动作改写为截图/OCR 坐标动作 */
    public boolean rerouted;
    /** 语义定位失败（TARGET_NOT_FOUND / AMBIGUOUS_MATCH） */
    public boolean locateFailed;
    public String detail = "";

    // ---- RecoveryCoordinator 结果 ----
    public boolean recoveryAttempted;
    public boolean recoveryAllowed;
    public boolean blockedUncertainSideEffect;
    public boolean replanRequired;
    public String recoveryResult = "";
    public String recoveryDetail = "";
    public int recoveryCount;
    public RecoveryState probedState;

    public AdapterResult() {
    }

    public AdapterResult(String strategy, String adapterName) {
        this.strategy = strategy == null ? "" : strategy;
        this.adapterName = adapterName == null ? "" : adapterName;
    }

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("strategy", strategy);
            o.put("adapter", adapterName);
            o.put("dispatched", dispatched);
            if (rerouted) {
                o.put("rerouted", true);
            }
            if (locateFailed) {
                o.put("locate_failed", true);
            }
            if (dispatchResult != null && dispatchResult.status != null) {
                o.put("status", dispatchResult.status);
            }
            if (detail != null && !detail.isEmpty()) {
                o.put("detail", PrivacySanitizer.redactFreeText(detail));
            }
            if (recoveryAttempted) {
                o.put("recovery_attempted", true);
                o.put("recovery_allowed", recoveryAllowed);
                o.put("recovery_result", recoveryResult);
                o.put("recovery_detail", PrivacySanitizer.redactFreeText(
                        recoveryDetail == null ? "" : recoveryDetail));
                if (recoveryCount > 0) {
                    o.put("recovery_count", recoveryCount);
                }
                if (blockedUncertainSideEffect) {
                    o.put("blocked_uncertain_side_effect", true);
                }
                if (replanRequired) {
                    o.put("replan_required", true);
                }
            }
            if (probedState != null) {
                o.put("probed_state", probedState.toJson());
            }
        } catch (Exception ignored) {
        }
        return o;
    }
}
