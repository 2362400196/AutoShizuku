package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 设备端动作确认待确认项服务（下一轮改进方案 P1：PlanApproval / ActionGrants 签发边界收紧）。
 *
 * 纯 Java 状态机（不依赖 Android UI，便于 JVM 单测）：
 * - 只有经 {@link #register} 登记、绑定 task_instance_id + plan_fingerprint + action_index +
 *   action_digest + task_id/plan_id/action_id 的真实 Pending，才会被用户确认流程处理；
 * - {@link #respondLocal(String, boolean)} 是设备端用户确认/拒绝的唯一状态入口：
 *   PENDING → GRANTING（CAS，并发重复响应只有一次成功）→ 经 {@link GrantIssuer} 签发一次性
 *   Grant → GRANTED；拒绝 PENDING → DENIED 并回收该动作授权；拒绝/过期/撤销后的旧 Pending
 *   不能再签发（状态已非 PENDING，重复响应用 CAS 拒绝）；
 * - 远程 MCP 工具只能查询（{@link #pendingList()}，不含 nonce）或取消（{@link #revokeTask} /
 *   {@link #revokeAction}），没有任何签发入口；
 * - 同一任务在「待确认 / 已确认待消费」窗口内复用同一 task_instance_id（{@link #reuseInstanceIdForTask}），
 *   保证用户确认后原样重发计划时能命中绑定到该任务实例的 Grant；计划指纹 / 动作位置 / 摘要任一变化
 *   都不匹配，必须重新确认。
 */
public final class ConfirmationService {

    private static final long DEFAULT_TTL_MS = ActionGrants.DEFAULT_TTL_MS;
    /** 待确认项有效期（正常情况下固定 DEFAULT_TTL_MS；仅测试可缩短/拉长以覆盖过期与上限场景） */
    private static volatile long TTL_MS = DEFAULT_TTL_MS;
    /** 非 PENDING 的旧记录保留时长（便于查询/排障），到期清理 */
    private static final long RETENTION_MS = 60_000L;

    /** UI 回调：用 Pending 创建时弹卡片/通知，状态终结时由 UI 侧移除卡片/通知（JVM 测试可无监听） */
    public interface Listener {
        void onDismiss(String nonce);
    }

    private static volatile Listener listener;

    public static final class Pending {
        final String nonce;
        public final String taskInstanceId;
        public final String planFingerprint;
        public final String taskId;
        public final String planId;
        public final String actionId;
        public final String type;
        public final int actionIndex;
        public final String digest;
        public final String summary;
        public final String risk;
        public final String reasonText;
        public final JSONArray reasons;
        public final long createdAt;
        public final long expiresAt;
        final AtomicReference<String> state = new AtomicReference<>("PENDING");
        final String key;

        Pending(String nonce, String taskInstanceId, String planFingerprint, String taskId, String planId,
                int actionIndex, AgentModels.Action a, String digest, String risk, JSONArray reasons,
                String reasonText, long createdAt) {
            this.nonce = nonce;
            this.taskInstanceId = taskInstanceId;
            this.planFingerprint = planFingerprint;
            this.taskId = taskId;
            this.planId = planId == null ? "" : planId;
            this.actionId = a.id == null ? "" : a.id;
            this.type = a.type == null ? "" : a.type;
            this.actionIndex = actionIndex;
            this.digest = digest == null ? "" : digest;
            this.summary = RiskPolicy.summary(a);
            this.risk = risk == null ? "" : risk;
            this.reasonText = reasonText == null ? "" : reasonText;
            this.reasons = reasons == null ? new JSONArray() : reasons;
            this.createdAt = createdAt;
            this.expiresAt = createdAt + TTL_MS;
            this.key = key(taskInstanceId, planFingerprint, this.taskId, this.planId, this.actionId,
                    actionIndex, this.digest);
        }

        public String stateName() {
            return state.get();
        }

        public boolean isPending() {
            return "PENDING".equals(state.get());
        }

        String nonce() {
            return nonce;
        }

        public ActionGrants.Binding binding() {
            return new ActionGrants.Binding(taskInstanceId, planFingerprint, taskId, planId,
                    actionId, actionIndex, digest);
        }

        /** 返回给上层的描述：不含 nonce，含动作摘要与绑定位置 */
        public JSONObject describe() {
            JSONObject o = new JSONObject();
            try {
                o.put("task_id", taskId);
                o.put("plan_id", planId);
                o.put("action_id", actionId);
                o.put("action_index", actionIndex);
                o.put("type", type);
                o.put("risk", risk);
                o.put("policy_risk", risk);
                o.put("side_effect", true);
                o.put("requires_confirmation", true);
                if (reasons.length() > 0) {
                    o.put("reasons", reasons);
                }
                o.put("action_digest", digest);
                o.put("action_summary", summary);
                o.put("device_approval_required", true);
                o.put("approval_state", stateName());
                o.put("expires_in_ms", Math.max(0, expiresAt - System.currentTimeMillis()));
            } catch (Exception ignored) {
            }
            return o;
        }

        public JSONObject queryJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("task_id", taskId);
                o.put("plan_id", planId);
                o.put("action_id", actionId);
                o.put("action_index", actionIndex);
                o.put("type", type);
                o.put("action_summary", summary);
                o.put("policy_risk", risk);
                o.put("action_digest", digest);
                o.put("state", stateName());
                o.put("remaining_ms", Math.max(0, expiresAt - System.currentTimeMillis()));
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    public static final class RegisterResult {
        public final Pending pending;
        public final boolean created;

        RegisterResult(Pending pending, boolean created) {
            this.pending = pending;
            this.created = created;
        }
    }

    public static final class RespondResult {
        public final String status;
        public final Pending pending;

        RespondResult(String status, Pending pending) {
            this.status = status;
            this.pending = pending;
        }
    }

    private static final Map<String, Pending> BY_NONCE = new ConcurrentHashMap<>();
    /** 绑定 key（实例+指纹+任务+计划+动作+位置+摘要）→ nonce */
    private static final Map<String, String> BY_KEY = new ConcurrentHashMap<>();
    private static final Object REGISTER_LOCK = new Object();

    private ConfirmationService() {
    }

    public static void setListener(Listener l) {
        listener = l;
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String lenField(String s) {
        return s.length() + ":" + s + "|";
    }

    private static String key(String instanceId, String fp, String taskId, String planId,
                              String actionId, int actionIndex, String digest) {
        return lenField(instanceId) + lenField(fp) + lenField(taskId) + lenField(planId)
                + lenField(actionId) + actionIndex + '|' + lenField(digest);
    }

    private static void dismiss(Pending p) {
        Listener l = listener;
        if (l != null && p != null) {
            try {
                l.onDismiss(p.nonce);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 登记（或复用）一个待确认项。必须提供完整绑定；任一绑定缺失即拒绝（不创建 Pending）。
     */
    public static RegisterResult register(String taskInstanceId, String planFingerprint, String taskId,
                                          String planId, int actionIndex, AgentModels.Action a,
                                          String digest, String risk, JSONArray reasons, String reasonText) {
        if (a == null) {
            throw new IllegalArgumentException("缺少动作");
        }
        String inst = trim(taskInstanceId);
        String fp = trim(planFingerprint);
        String tid = trim(taskId);
        String pid = trim(planId);
        String aid = trim(a.id);
        String dg = trim(digest);
        if (inst.isEmpty()) {
            throw new IllegalArgumentException("缺少 task_instance_id（授权必须绑定任务实例）");
        }
        if (fp.isEmpty()) {
            throw new IllegalArgumentException("缺少 plan_fingerprint（授权必须绑定计划指纹）");
        }
        if (tid.isEmpty()) {
            throw new IllegalArgumentException("缺少 task_id");
        }
        if (aid.isEmpty()) {
            throw new IllegalArgumentException("缺少 action_id");
        }
        if (dg.isEmpty()) {
            throw new IllegalArgumentException("缺少 action_digest");
        }
        if (actionIndex < 0) {
            throw new IllegalArgumentException("action_index 非法（授权必须绑定动作位置）");
        }
        purgeExpired();
        long now = System.currentTimeMillis();
        String k = key(inst, fp, tid, pid, aid, actionIndex, dg);
        synchronized (REGISTER_LOCK) {
            String existingNonce = BY_KEY.get(k);
            Pending r = existingNonce == null ? null : BY_NONCE.get(existingNonce);
            if (r != null && r.isPending() && r.expiresAt > now) {
                return new RegisterResult(r, false);
            }
            r = new Pending(ActionGrants.newNonce(), inst, fp, tid, pid, actionIndex, a, dg, risk,
                    reasons, reasonText, now);
            BY_NONCE.put(r.nonce, r);
            BY_KEY.put(k, r.nonce);
            return new RegisterResult(r, true);
        }
    }

    /**
     * 设备端用户确认/拒绝入口（通知按钮 / 悬浮卡片回调）。
     * 一次性状态迁移：并发重复响应（含同时点允许与拒绝）只有第一个 CAS 成功；
     * 允许时在 PENDING→GRANTING 成功后由 GrantIssuer 在同一流程内签发绑定完整的 Grant。
     * 返回：granted / denied / already_resolved / expired / not_found
     */
    public static RespondResult respondLocal(String nonce, boolean allow) {
        if (nonce == null) {
            return new RespondResult("not_found", null);
        }
        Pending r = BY_NONCE.get(nonce);
        if (r == null) {
            return new RespondResult("not_found", null);
        }
        if (allow) {
            if (!r.state.compareAndSet("PENDING", "GRANTING")) {
                return new RespondResult("already_resolved", r);
            }
            try {
                GrantIssuer.issue(r, r.expiresAt - System.currentTimeMillis(), "device_ui");
                r.state.set("GRANTED");
                AuditLog.write("plan_action_approved", approvalAudit(r));
                dismiss(r);
                return new RespondResult("granted", r);
            } catch (Throwable t) {
                // 签发失败按拒绝处理，避免留下半授权状态
                r.state.set("DENIED");
                ActionGrants.revokeAction(r.binding());
                AuditLog.write("plan_action_approve_failed", approvalAudit(r));
                dismiss(r);
                return new RespondResult("denied", r);
            }
        }
        if (!r.state.compareAndSet("PENDING", "DENIED")) {
            return new RespondResult("already_resolved", r);
        }
        ActionGrants.revokeAction(r.binding());
        AuditLog.write("plan_action_denied", approvalAudit(r));
        dismiss(r);
        return new RespondResult("denied", r);
    }

    private static JSONObject approvalAudit(Pending r) {
        JSONObject o = new JSONObject();
        try {
            o.put("task_id", r.taskId);
            o.put("task_instance_id", r.taskInstanceId);
            o.put("plan_fingerprint", r.planFingerprint);
            o.put("plan_id", r.planId);
            o.put("action_id", r.actionId);
            o.put("action_index", r.actionIndex);
            o.put("type", r.type);
            o.put("action_digest", r.digest);
            o.put("policy_risk", r.risk);
            o.put("approval_state", r.stateName());
            o.put("source", "device_ui");
        } catch (Exception ignored) {
        }
        return o;
    }

    public static Pending findByNonceForTest(String nonce) {
        return nonce == null ? null : BY_NONCE.get(nonce);
    }

    /** 查询（不含 nonce） */
    public static JSONArray pendingList() {
        purgeExpired();
        JSONArray arr = new JSONArray();
        for (Pending r : BY_NONCE.values()) {
            if (!r.isPending()) {
                continue;
            }
            arr.put(r.queryJson());
        }
        return arr;
    }

    public static JSONArray pendingForTask(String taskId) {
        JSONArray all = pendingList();
        JSONArray out = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && taskId != null && taskId.equals(o.optString("task_id"))) {
                out.put(o);
            }
        }
        return out;
    }

    public static boolean hasPending(String taskId) {
        return pendingForTask(taskId).length() > 0;
    }

    /** 取消单个待确认动作（远程只能取消，不能放行）：PENDING→EXPIRED 并回收授权；返回被取消的条数 */
    public static int revokeAction(String taskId, String actionId) {
        if (taskId == null || actionId == null) {
            return 0;
        }
        purgeExpired();
        int n = 0;
        for (Pending r : BY_NONCE.values()) {
            if (taskId.equals(r.taskId) && actionId.equals(r.actionId)) {
                if (r.state.compareAndSet("PENDING", "EXPIRED")) {
                    ActionGrants.revokeAction(r.binding());
                    AuditLog.write("plan_approval_revoked_remote", approvalAudit(r));
                    n++;
                } else {
                    ActionGrants.revokeAction(r.binding());
                }
                dismiss(r);
            }
        }
        return n;
    }

    /** 任务取消/计划替换：撤销该任务的全部待确认项并回收相应授权 */
    public static void revokeTask(String taskId) {
        if (taskId == null) {
            return;
        }
        String tid = taskId.trim();
        for (Pending r : BY_NONCE.values()) {
            if (tid.equals(r.taskId)) {
                if (r.state.compareAndSet("PENDING", "EXPIRED")) {
                    AuditLog.write("plan_approval_revoked", approvalAudit(r));
                }
                ActionGrants.revokeAction(r.binding());
                dismiss(r);
            }
        }
        ActionGrants.revokeTask(tid);
    }

    public static int purgeExpired() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Pending r : BY_NONCE.values()) {
            if (r.isPending() && r.expiresAt <= now) {
                if (r.state.compareAndSet("PENDING", "EXPIRED")) {
                    ActionGrants.revokeAction(r.binding());
                    AuditLog.write("plan_approval_expired", approvalAudit(r));
                    n++;
                }
                dismiss(r);
            } else if (!r.isPending() && r.expiresAt + RETENTION_MS <= now) {
                BY_NONCE.remove(r.nonce, r);
                BY_KEY.remove(r.key, r.nonce);
            }
        }
        return n;
    }

    public static void revokeAll() {
        for (Pending r : BY_NONCE.values()) {
            r.state.compareAndSet("PENDING", "EXPIRED");
            dismiss(r);
        }
        BY_NONCE.clear();
        BY_KEY.clear();
        ActionGrants.revokeAll();
    }

    /**
     * 同一任务在确认窗口内复用 task_instance_id：存在本任务未处理完的 Pending（PENDING/GRANTING）
     * 或已确认但尚未消费的有效 Grant 时，返回该 Pending 绑定的实例 ID；否则使用新实例 ID。
     * 这样用户确认后原样重发计划才能命中绑定在本实例上的 Grant，而其他任务/计划/动作无法跨实例复用。
     */
    public static String reuseInstanceIdForTask(String taskId, String proposedNewInstanceId) {
        String tid = trim(taskId);
        if (tid.isEmpty()) {
            return proposedNewInstanceId;
        }
        purgeExpired();
        long now = System.currentTimeMillis();
        for (Pending p : BY_NONCE.values()) {
            if (!tid.equals(p.taskId)) {
                continue;
            }
            String st = p.state.get();
            boolean active = "PENDING".equals(st) || "GRANTING".equals(st)
                    || ("GRANTED".equals(st) && ActionGrants.isGranted(p.binding()));
            if (active && p.expiresAt > now) {
                return p.taskInstanceId;
            }
        }
        return proposedNewInstanceId;
    }

    /** 测试专用：调整待确认项有效期（默认 120s） */
    static void setTtlForTest(long ttlMs) {
        TTL_MS = ttlMs <= 0 ? DEFAULT_TTL_MS : ttlMs;
    }

    /** 测试清理（不影响 UI 监听器） */
    public static void resetForTest() {
        BY_NONCE.clear();
        BY_KEY.clear();
        TTL_MS = DEFAULT_TTL_MS;
    }
}
