package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 动作级一次性授权（第三轮改造 P0 / Stage 1 授权闭环；下一轮改进方案 P1 授权签发边界收紧）。
 *
 * 授权只能由设备端真实用户确认事件签发：{@link ConfirmationService} 登记的 Pending 只有在
 * 用户点击「允许一次」完成 PENDING→GRANTING 迁移后，才由 {@link GrantIssuer} 构造不可伪造的
 * {@link GrantIssuer.DeviceApproval} 并调用 {@link #grant(GrantIssuer.DeviceApproval, long, String)}：
 * - 绑定 task_instance_id + plan_fingerprint + action_index + action_digest + task_id + plan_id +
 *   action_id + 设备端随机 confirmation_nonce + 有效期（expires_at）；
 * - 消费时必须提供完整绑定（{@link Binding}），任一维度不匹配（跨任务实例 / 跨计划 / 跨动作位置 /
 *   参数被替换 / 已过期）都找不到授权 → 拒绝；单次消费（CAS 移除）；
 * - {@link GrantIssuer.DeviceApproval} 构造器私有，只有 GrantIssuer 能在 Pending 用户确认后创建；
 *   MCP 远程工具（agent_confirm_action / agent_confirm_task）没有任何代码路径可以签发 Grant；
 * - 确认超时 / 用户取消 / 计划被替换 / 任务取消时立即撤销。
 *
 * 流程：
 * 1. agent_execute_plan 返回 NEED_CONFIRMATION，同时在手机端弹出确认卡片（通知按钮 / 悬浮卡片）；
 * 2. 用户在手机上点「允许一次」→ ConfirmationService/GrantIssuer 签发一次性 Grant（绑定上述全部字段）；
 * 3. 原样重发同一 plan（相同 task_id / plan_id / 任务实例 / 动作摘要），执行到该动作时校验并消费授权。
 */
public final class ActionGrants {

    /** 默认有效期 120 秒 */
    public static final long DEFAULT_TTL_MS = 120_000L;
    /** 最长有效期 10 分钟（不得为性能放宽） */
    public static final long MAX_TTL_MS = 600_000L;

    private static final SecureRandom RNG = new SecureRandom();
    private static final AtomicLong ISSUED = new AtomicLong();
    private static final AtomicLong CONSUMED = new AtomicLong();
    private static final AtomicLong REJECTED = new AtomicLong();

    /**
     * 授权绑定：任务实例 + 计划指纹 + 动作位置 + 动作摘要（以及 task/plan/action 标识）。
     * 消费与撤销必须基于同一完整绑定，不能只凭 action_id/摘要跨实例复用。
     */
    public static final class Binding {
        public final String taskInstanceId;
        public final String planFingerprint;
        public final String taskId;
        public final String planId;
        public final String actionId;
        public final int actionIndex;
        public final String actionDigest;

        public Binding(String taskInstanceId, String planFingerprint, String taskId, String planId,
                       String actionId, int actionIndex, String actionDigest) {
            this.taskInstanceId = trim(taskInstanceId);
            this.planFingerprint = trim(planFingerprint);
            this.taskId = trim(taskId);
            this.planId = trim(planId);
            this.actionId = trim(actionId);
            this.actionIndex = actionIndex;
            this.actionDigest = trim(actionDigest);
        }

        public boolean isValid() {
            return !taskInstanceId.isEmpty()
                    && !planFingerprint.isEmpty()
                    && !taskId.isEmpty()
                    && !actionId.isEmpty()
                    && !actionDigest.isEmpty()
                    && actionIndex >= 0;
        }

        String key() {
            return ActionGrants.key(this);
        }

        boolean matches(Grant g) {
            return g != null
                    && taskInstanceId.equals(g.taskInstanceId)
                    && planFingerprint.equals(g.planFingerprint)
                    && taskId.equals(g.taskId)
                    && planId.equals(g.planId)
                    && actionId.equals(g.actionId)
                    && actionIndex == g.actionIndex
                    && actionDigest.equals(g.digest);
        }
    }

    public static final class Grant {
        public String taskInstanceId;
        public String planFingerprint;
        public String taskId;
        public String planId;
        public String actionId;
        public int actionIndex;
        public String digest;
        public String nonce;
        public long issuedAt;
        public long expiresAt;
        public String note = "";

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("task_instance_id", taskInstanceId);
                o.put("plan_fingerprint", planFingerprint);
                o.put("task_id", taskId);
                o.put("plan_id", planId);
                o.put("action_id", actionId);
                o.put("action_index", actionIndex);
                o.put("action_digest", digest);
                o.put("confirmation_nonce_sha", PrivacySanitizer.shortHash(nonce));
                o.put("issued_at", issuedAt);
                o.put("expires_at", expiresAt);
                o.put("ttl_ms", Math.max(0, expiresAt - issuedAt));
                o.put("source", "device_ui");
                if (note != null && !note.isEmpty()) {
                    o.put("note_present", true);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private static final Map<String, Grant> GRANTS = new ConcurrentHashMap<>();

    private ActionGrants() {
    }

    /** 生成设备端不可预测的 confirmation_nonce（16 字节随机数十六进制） */
    public static String newNonce() {
        byte[] b = new byte[16];
        RNG.nextBytes(b);
        StringBuilder sb = new StringBuilder(32);
        for (byte x : b) {
            sb.append(String.format(Locale.US, "%02x", x & 0xff));
        }
        return sb.toString();
    }

    private static String trim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String lenField(String s) {
        return s.length() + ":" + s + "|";
    }

    /** 绑定 key：长度前缀拼接后取 SHA-256，避免分隔符注入造成的 key 碰撞 */
    private static String key(Binding b) {
        String raw = lenField(b.taskInstanceId) + lenField(b.planFingerprint)
                + lenField(b.taskId) + lenField(b.planId)
                + lenField(b.actionId) + b.actionIndex + '|' + lenField(b.actionDigest);
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(64);
            for (byte x : d) {
                hex.append(String.format(Locale.US, "%02x", x & 0xff));
            }
            return hex.toString();
        } catch (Throwable t) {
            return raw;
        }
    }

    /**
     * 由设备端确认凭据签发一条动作级授权（仅 {@link GrantIssuer} 在 Pending 用户确认后调用）。
     * 返回授权描述（含绑定字段、issued_at / expires_at；不回显 nonce 原文）。
     */
    public static JSONObject grant(GrantIssuer.DeviceApproval approval, long ttlMs, String note) {
        if (approval == null) {
            throw new IllegalArgumentException("缺少设备端确认凭据");
        }
        if (approval.nonce == null || approval.nonce.length() < 16) {
            throw new IllegalArgumentException("缺少设备端 confirmation_nonce");
        }
        Binding b = approval.binding();
        if (b.taskId.isEmpty()) {
            throw new IllegalArgumentException("缺少 task_id");
        }
        if (b.actionId.isEmpty()) {
            throw new IllegalArgumentException("缺少 action_id");
        }
        if (b.taskInstanceId.isEmpty()) {
            throw new IllegalArgumentException("缺少 task_instance_id（授权必须绑定任务实例）");
        }
        if (b.planFingerprint.isEmpty()) {
            throw new IllegalArgumentException("缺少 plan_fingerprint（授权必须绑定计划指纹）");
        }
        if (b.actionIndex < 0) {
            throw new IllegalArgumentException("action_index 非法（授权必须绑定动作位置）");
        }
        if (b.actionDigest.isEmpty()) {
            throw new IllegalArgumentException("缺少 action_digest");
        }
        long ttl = ttlMs <= 0 ? DEFAULT_TTL_MS : Math.min(ttlMs, MAX_TTL_MS);
        long now = System.currentTimeMillis();
        purgeExpired();
        Grant g = new Grant();
        g.taskInstanceId = b.taskInstanceId;
        g.planFingerprint = b.planFingerprint;
        g.taskId = b.taskId;
        g.planId = b.planId;
        g.actionId = b.actionId;
        g.actionIndex = b.actionIndex;
        g.digest = b.actionDigest;
        g.nonce = approval.nonce;
        g.issuedAt = now;
        g.expiresAt = now + ttl;
        g.note = note == null ? "" : note;
        GRANTS.put(b.key(), g);
        ISSUED.incrementAndGet();
        JSONObject out = g.toJson();
        try {
            out.put("granted", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 是否存在未过期的授权（不消费；必须提供完整绑定） */
    public static boolean isGranted(Binding b) {
        if (b == null || !b.isValid()) {
            return false;
        }
        String k = b.key();
        Grant g = GRANTS.get(k);
        if (g == null) {
            return false;
        }
        if (g.expiresAt <= System.currentTimeMillis()) {
            GRANTS.remove(k, g);
            return false;
        }
        if (!b.matches(g)) {
            return false;
        }
        return true;
    }

    /**
     * 校验并消费授权（单次使用）：任务实例 / 计划指纹 / 任务 / 计划 / 动作 / 动作位置 / 摘要
     * 任一不匹配或已过期都返回 false。并发消费同一授权只有一个能成功（CAS 移除）。
     */
    public static boolean consume(Binding b) {
        if (b == null || !b.isValid()) {
            REJECTED.incrementAndGet();
            return false;
        }
        String k = b.key();
        Grant g = GRANTS.get(k);
        if (g == null) {
            REJECTED.incrementAndGet();
            return false;
        }
        if (g.expiresAt <= System.currentTimeMillis()) {
            GRANTS.remove(k, g);
            REJECTED.incrementAndGet();
            return false;
        }
        if (!b.matches(g)) {
            REJECTED.incrementAndGet();
            return false;
        }
        boolean ok = GRANTS.remove(k, g);
        if (ok) {
            CONSUMED.incrementAndGet();
        } else {
            REJECTED.incrementAndGet();
        }
        return ok;
    }

    /** 撤销某个动作的授权（确认被拒绝/过期/计划变更时立即调用；需完整绑定） */
    public static void revokeAction(Binding b) {
        if (b == null || !b.isValid()) {
            return;
        }
        GRANTS.remove(b.key());
    }

    /** 任务取消/结束时回收该任务的未消费授权 */
    public static void revokeTask(String taskId) {
        if (taskId == null) {
            return;
        }
        String tid = taskId.trim();
        GRANTS.entrySet().removeIf(e -> e.getValue().taskId.equals(tid));
    }

    /** 一键撤销全部授权（用户撤销信任 / 设置页操作） */
    public static void revokeAll() {
        GRANTS.clear();
    }

    public static int purgeExpired() {
        long now = System.currentTimeMillis();
        int before = GRANTS.size();
        GRANTS.entrySet().removeIf(e -> e.getValue().expiresAt <= now);
        return Math.max(0, before - GRANTS.size());
    }

    /** 当前有效授权列表（审计/状态查询用） */
    public static JSONArray activeGrants() {
        purgeExpired();
        JSONArray arr = new JSONArray();
        for (Grant g : GRANTS.values()) {
            arr.put(g.toJson());
        }
        return arr;
    }

    public static int size() {
        purgeExpired();
        return GRANTS.size();
    }

    public static long issuedCount() {
        return ISSUED.get();
    }

    public static long consumedCount() {
        return CONSUMED.get();
    }

    public static long rejectedCount() {
        return REJECTED.get();
    }

    public static void resetStatsForTest() {
        GRANTS.clear();
        ISSUED.set(0);
        CONSUMED.set(0);
        REJECTED.set(0);
    }
}
