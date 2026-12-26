package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 动作级一次性授权（第三轮改造 P0 / Stage 1：授权闭环）。
 *
 * 授权只能由设备端真实用户确认事件签发（{@link PlanApproval} 在用户点击「允许一次」后构造
 * {@link DeviceApproval} 凭据并调用 {@link #grant(DeviceApproval, long, String)}）：
 * - 绑定 task_id + plan_id + action_id + 动作内容摘要（SHA-256）+ 设备端随机 confirmation_nonce + 有效期；
 * - 消费时重新比对动作摘要（参数被替换即摘要变化 → 找不到授权 → 拒绝），单次消费（CAS 移除）；
 * - MCP 远程工具（agent_confirm_action / agent_confirm_task）没有任何代码路径可以签发 Grant；
 * - 确认超时 / 用户取消 / 计划被替换 / 任务取消时立即撤销。
 *
 * 流程：
 * 1. agent_execute_plan 返回 NEED_CONFIRMATION，同时在手机端弹出确认卡片（通知按钮 / 悬浮卡片）；
 * 2. 用户在手机上点「允许一次」→ 设备端本地确认处理器签发一次性 Grant（绑定 nonce 与摘要）；
 * 3. 原样重发同一 plan（相同 task_id / plan_id），执行到该动作时校验并消费授权。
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
     * 设备端确认凭据：只能由设备端确认 UI 回调（PlanApproval）在真实点击后创建。
     * 构造器包内可见——其它包（如 MCP 工具层）无法伪造。
     */
    public static final class DeviceApproval {
        final String nonce;
        final String taskId;
        final String planId;
        final String actionId;
        final String digest;
        final long issuedAt;

        DeviceApproval(String nonce, String taskId, String planId, String actionId,
                       String digest, long issuedAt) {
            this.nonce = nonce == null ? "" : nonce;
            this.taskId = taskId == null ? "" : taskId;
            this.planId = planId == null ? "" : planId;
            this.actionId = actionId == null ? "" : actionId;
            this.digest = digest == null ? "" : digest;
            this.issuedAt = issuedAt;
        }
    }

    public static final class Grant {
        public String taskId;
        public String planId;
        public String actionId;
        public String digest;
        public String nonce;
        public long issuedAt;
        public long expiresAt;
        public String note = "";

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("task_id", taskId);
                o.put("plan_id", planId);
                o.put("action_id", actionId);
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

    private static String key(String taskId, String planId, String actionId, String digest) {
        return (taskId == null ? "" : taskId) + '\u0001'
                + (planId == null ? "" : planId) + '\u0001'
                + (actionId == null ? "" : actionId) + '\u0001'
                + (digest == null ? "" : digest);
    }

    /**
     * 由设备端确认凭据签发一条动作级授权（仅 PlanApproval 调用）。
     * 返回授权描述（含 issued_at / expires_at）。
     */
    public static JSONObject grant(DeviceApproval approval, long ttlMs, String note) {
        if (approval == null) {
            throw new IllegalArgumentException("缺少设备端确认凭据");
        }
        if (approval.nonce == null || approval.nonce.length() < 16) {
            throw new IllegalArgumentException("缺少设备端 confirmation_nonce");
        }
        if (approval.taskId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 task_id");
        }
        if (approval.actionId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 action_id");
        }
        if (approval.digest.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 action_digest");
        }
        long ttl = ttlMs <= 0 ? DEFAULT_TTL_MS : Math.min(ttlMs, MAX_TTL_MS);
        long now = System.currentTimeMillis();
        purgeExpired();
        Grant g = new Grant();
        g.taskId = approval.taskId.trim();
        g.planId = approval.planId == null ? "" : approval.planId.trim();
        g.actionId = approval.actionId.trim();
        g.digest = approval.digest.trim();
        g.nonce = approval.nonce;
        g.issuedAt = now;
        g.expiresAt = now + ttl;
        g.note = note == null ? "" : note;
        GRANTS.put(key(g.taskId, g.planId, g.actionId, g.digest), g);
        ISSUED.incrementAndGet();
        JSONObject out = g.toJson();
        try {
            out.put("granted", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 是否存在未过期的授权（不消费） */
    public static boolean isGranted(String taskId, String planId, String actionId, String digest) {
        String k = key(taskId, planId, actionId, digest);
        Grant g = GRANTS.get(k);
        if (g == null) {
            return false;
        }
        if (g.expiresAt <= System.currentTimeMillis()) {
            GRANTS.remove(k, g);
            return false;
        }
        return true;
    }

    /**
     * 校验并消费授权（单次使用）：任务/计划/动作/摘要任一不匹配或已过期都返回 false。
     * 只有真正要执行该动作时才消费；并发消费同一授权只有一个能成功（CAS 移除）。
     */
    public static boolean consume(String taskId, String planId, String actionId, String digest) {
        String k = key(taskId, planId, actionId, digest);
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
        boolean ok = GRANTS.remove(k, g);
        if (ok) {
            CONSUMED.incrementAndGet();
        } else {
            REJECTED.incrementAndGet();
        }
        return ok;
    }

    /** 撤销某个动作的授权（确认被拒绝/过期/计划变更时立即调用） */
    public static void revokeAction(String taskId, String planId, String actionId, String digest) {
        if (taskId == null) {
            return;
        }
        GRANTS.remove(key(taskId, planId, actionId, digest));
    }

    /** 任务取消/结束时回收该任务的未消费授权 */
    public static void revokeTask(String taskId) {
        if (taskId == null) {
            return;
        }
        GRANTS.entrySet().removeIf(e -> e.getValue().taskId.equals(taskId));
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

    public static void resetStatsForTest() {
        GRANTS.clear();
        ISSUED.set(0);
        CONSUMED.set(0);
        REJECTED.set(0);
    }
}
