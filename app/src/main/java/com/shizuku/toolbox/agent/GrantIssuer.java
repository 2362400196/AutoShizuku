package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * 一次性动作授权签发器（下一轮改进方案 P1：授权签发边界收紧）。
 *
 * 唯一的签发入口 {@link #issue(ConfirmationService.Pending, long, String)} 只接受
 * {@link ConfirmationService} 中已由真实用户确认、完成 PENDING→GRANTING 迁移且未过期的 Pending：
 * - {@link DeviceApproval} 构造器私有，只有本类能创建，且只由 {@code issue} 在
 *   {@code pending.state == GRANTING} 时构造——MCP / 模型 / 远程工具无法伪造确认凭据；
 * - 签发的 Grant 绑定 task_instance_id / plan_fingerprint / action_index / action_digest /
 *   task_id / plan_id / action_id / confirmation_nonce / expires_at，有效期来自 Pending 剩余期限
 *   且不超过 {@link ActionGrants#MAX_TTL_MS}。
 */
public final class GrantIssuer {

    private GrantIssuer() {
    }

    /**
     * 设备端确认凭据：构造器私有（仅 GrantIssuer 内部可在 Pending 完成用户确认后创建），
     * 其它类（含 MCP 工具层、同包内非签发代码）无法 new 出新的凭据。
     */
    public static final class DeviceApproval {
        final String nonce;
        final String taskInstanceId;
        final String planFingerprint;
        final String taskId;
        final String planId;
        final String actionId;
        final String digest;
        final int actionIndex;
        final long issuedAt;

        private DeviceApproval(String nonce, ActionGrants.Binding b, long issuedAt) {
            this.nonce = nonce == null ? "" : nonce;
            this.taskInstanceId = b == null ? "" : b.taskInstanceId;
            this.planFingerprint = b == null ? "" : b.planFingerprint;
            this.taskId = b == null ? "" : b.taskId;
            this.planId = b == null ? "" : b.planId;
            this.actionId = b == null ? "" : b.actionId;
            this.digest = b == null ? "" : b.actionDigest;
            this.actionIndex = b == null ? -1 : b.actionIndex;
            this.issuedAt = issuedAt;
        }

        ActionGrants.Binding binding() {
            return new ActionGrants.Binding(taskInstanceId, planFingerprint, taskId, planId,
                    actionId, actionIndex, digest);
        }
    }

    /**
     * 仅由 {@link ConfirmationService.respondLocal} 在用户确认（PENDING→GRANTING）后调用。
     * 非 GRANTING 状态、缺失绑定或已过期的 Pending 一律拒绝签发（抛异常）。
     */
    static JSONObject issue(ConfirmationService.Pending pending, long ttlMs, String note) {
        if (pending == null) {
            throw new IllegalArgumentException("缺少设备端待确认项，无法签发授权");
        }
        if (!"GRANTING".equals(pending.stateName())) {
            throw new IllegalStateException("待确认项不处于用户确认流程（GRANTING），拒绝签发授权");
        }
        long now = System.currentTimeMillis();
        if (pending.expiresAt <= now) {
            throw new IllegalStateException("待确认项已过期，拒绝签发授权");
        }
        ActionGrants.Binding b = pending.binding();
        if (!b.isValid()) {
            throw new IllegalArgumentException("待确认项绑定信息不完整，拒绝签发授权");
        }
        DeviceApproval approval = new DeviceApproval(pending.nonce(), b, now);
        long remain = Math.min(pending.expiresAt - now, ActionGrants.MAX_TTL_MS);
        long ttl = ttlMs <= 0 ? remain : Math.min(ttlMs, remain);
        return ActionGrants.grant(approval, ttl, note);
    }
}
