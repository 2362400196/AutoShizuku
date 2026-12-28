package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 原子计划防重放（第三轮改造 Stage 3 / PlanReplayGuard；下一轮 P0 生命周期修复 / P0-2 分阶段 TTL）。
 *
 * 把「检查 seenPlan → 占锁 → 登记 rememberPlan」的分离流程合并成一次原子 claim：
 * 同一计划指纹（task_id + plan_id + 动作序列摘要）并发提交时，只有第一个返回 CLAIMED，
 * 其余返回 DUPLICATE。
 *
 * 生命周期区分三类互不混用的时间语义（不再使用含义不清的单一 expiresAt）：
 * - claim TTL（CLAIMED）：已占位但尚未派发任何动作的短有效期；超时可安全清理（动作未发生）；
 *   仅 owner 可 releaseIfOwned 释放，非 owner 一律拒绝；
 * - 执行租约（DISPATCHED）：首次派发后进入；租约有效期内始终占位，不因初始 claim TTL 到期而释放；
 *   owner 可续租（renewLease，非 owner 拒绝），并受最大执行生命周期（maxExecutionAt）硬约束；
 *   租约过期或超过最大执行生命周期时先显式转为可诊断的 UNCERTAIN（uncertain_reason 记录原因），
 *   绝不静默删除，随后按 UNCERTAIN 保留策略处理；
 * - 保留期：COMPLETED 从完成时间（completedAt）计算 replay-retention TTL；
 *   UNCERTAIN 从进入 UNCERTAIN 的时间（uncertainAt）计算保留期（幂等 markUncertain 不延长）；
 *   UNCERTAIN 不能当普通失败释放，需重新核实/人工/策略收敛（markCompleted）或保留期到期。
 *
 * 容量语义：只清理已满足各自状态过期/保留策略的记录；活跃记录（CLAIMED 未过期 / DISPATCHED 未过期 /
 * COMPLETED 保留期内 / UNCERTAIN 保留期内）占满容量时新 claim 返回 CAPACITY_EXCEEDED，绝不淘汰活跃记录。
 *
 * 并发：所有状态迁移、续租、过期清理、claim 均在同一把锁内完成（原子操作），不会产生重复 owner。
 *
 * 纯 Java 实现（不依赖 Android），可直接跑 JVM 单元测试。
 */
public final class PlanReplayGuard {

    public static final String CLAIMED = "CLAIMED";
    public static final String DUPLICATE = "DUPLICATE";
    /** 清理过期记录后占位表仍达到容量上限：明确失败，不淘汰任何未过期（活跃）记录 */
    public static final String CAPACITY_EXCEEDED = "CAPACITY_EXCEEDED";

    /** 占位状态：已占位、尚未派发任何动作（短 claim TTL，可安全释放） */
    public static final String STATE_CLAIMED = "CLAIMED";
    /** 已派发过动作（执行租约保护，不允许普通释放，不因 claim TTL 到期释放） */
    public static final String STATE_DISPATCHED = "DISPATCHED";
    /** 全部动作成功完成（从完成时间计算防重放保留期） */
    public static final String STATE_COMPLETED = "COMPLETED";
    /** 已派发但结果不确定/租约失效（从进入时间计算保留期，不可当普通失败释放） */
    public static final String STATE_UNCERTAIN = "UNCERTAIN";

    /** 默认 claim TTL：30 秒（未派发阶段的短有效期） */
    public static final long DEFAULT_CLAIM_TTL_MS = 30 * 1000L;
    /** 默认执行租约：60 秒（DISPATCHED 期间由 owner 续租） */
    public static final long DEFAULT_EXECUTION_LEASE_MS = 60 * 1000L;
    /** 默认最大执行生命周期：10 分钟（从首次派发起算，超限转 UNCERTAIN） */
    public static final long DEFAULT_MAX_EXECUTION_MS = 10 * 60 * 1000L;
    /** COMPLETED 防重放保留期：10 分钟（从完成时间起算） */
    public static final long DEFAULT_REPLAY_RETENTION_MS = 10 * 60 * 1000L;
    /** UNCERTAIN 保留期：15 分钟（从进入 UNCERTAIN 时间起算） */
    public static final long DEFAULT_UNCERTAIN_RETENTION_MS = 15 * 60 * 1000L;
    /** 兼容旧常量名：语义等同 COMPLETED 防重放保留期，不再用于 claim TTL */
    @Deprecated
    public static final long DEFAULT_TTL_MS = DEFAULT_REPLAY_RETENTION_MS;

    /** 占位表默认容量上限（活跃未过期记录数）；不可通过淘汰活跃记录扩容 */
    static final int DEFAULT_MAX_ENTRIES = 256;
    private static volatile int maxEntries = DEFAULT_MAX_ENTRIES;

    /** 可分阶段配置的时长（单测可调小，生产使用默认值） */
    private static volatile long executionLeaseMs = DEFAULT_EXECUTION_LEASE_MS;
    private static volatile long maxExecutionMs = DEFAULT_MAX_EXECUTION_MS;
    private static volatile long replayRetentionMs = DEFAULT_REPLAY_RETENTION_MS;
    private static volatile long uncertainRetentionMs = DEFAULT_UNCERTAIN_RETENTION_MS;

    /** 可注入时钟（单测用假时钟确定性验证过期/保留期；生产使用墙上时钟） */
    private static volatile LongSupplier clock = System::currentTimeMillis;

    /** 单一一致锁：claim / 状态迁移 / 续租 / 释放 / 过期清理全部原子执行 */
    private static final Object LOCK = new Object();

    private static final class Entry {
        final String taskInstanceId;
        final String taskId;
        String state;
        final long createdAt;
        long updatedAt;

        /** CLAIMED：claim TTL */
        long claimTtlMs;
        long claimExpiresAt;

        /** DISPATCHED：执行租约与最大执行生命周期 */
        long dispatchedAt;
        long leaseExpiresAt;
        long maxExecutionAt;
        int leaseRenewals;

        /** COMPLETED：完成时间与防重放保留期 */
        long completedAt;
        long replayRetentionExpiresAt;

        /** UNCERTAIN：进入时间、保留期与可诊断原因 */
        long uncertainAt;
        long uncertainExpiresAt;
        String uncertainReason = "";

        Entry(String taskInstanceId, String taskId, long claimTtlMs, long now) {
            this.taskInstanceId = taskInstanceId == null ? "" : taskInstanceId;
            this.taskId = taskId == null ? "" : taskId;
            this.state = STATE_CLAIMED;
            this.createdAt = now;
            this.updatedAt = now;
            this.claimTtlMs = claimTtlMs;
            this.claimExpiresAt = now + claimTtlMs;
        }

        boolean ownedBy(String instanceId) {
            String other = instanceId == null ? "" : instanceId;
            return taskInstanceId.equals(other);
        }
    }

    private static final Map<String, Entry> CLAIMS = new ConcurrentHashMap<>();

    private PlanReplayGuard() {
    }

    private static long now() {
        try {
            return clock.getAsLong();
        } catch (Throwable t) {
            return System.currentTimeMillis();
        }
    }

    private static long effectiveExpiry(Entry e) {
        if (STATE_COMPLETED.equals(e.state)) {
            return e.replayRetentionExpiresAt;
        }
        if (STATE_UNCERTAIN.equals(e.state)) {
            return e.uncertainExpiresAt;
        }
        if (STATE_DISPATCHED.equals(e.state)) {
            return e.maxExecutionAt;
        }
        return e.claimExpiresAt;
    }

    /**
     * 按各状态自己的过期/保留策略清理或迁移（调用方必须持有 LOCK）：
     * - CLAIMED：claim TTL 到期 → 移除（未派发任何动作，可安全清理）；
     * - DISPATCHED：超过最大执行生命周期 → 转 UNCERTAIN（execution_lifetime_exceeded，保留记录）；
     *               执行租约过期 → 转 UNCERTAIN（execution_lease_expired，保留记录），绝不静默删除；
     * - COMPLETED：完成时间 + replay-retention 到期 → 移除；
     * - UNCERTAIN：进入 UNCERTAIN 时间 + uncertain-retention 到期 → 移除。
     */
    private static void sweepLocked(long current) {
        Iterator<Map.Entry<String, Entry>> it = CLAIMS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Entry> me = it.next();
            Entry e = me.getValue();
            if (STATE_CLAIMED.equals(e.state)) {
                if (current >= e.claimExpiresAt) {
                    it.remove();
                }
            } else if (STATE_DISPATCHED.equals(e.state)) {
                if (current >= e.maxExecutionAt) {
                    enterUncertainLocked(e, current, "execution_lifetime_exceeded");
                } else if (current >= e.leaseExpiresAt) {
                    enterUncertainLocked(e, current, "execution_lease_expired");
                }
            } else if (STATE_COMPLETED.equals(e.state)) {
                if (current >= e.replayRetentionExpiresAt) {
                    it.remove();
                }
            } else if (STATE_UNCERTAIN.equals(e.state)) {
                if (current >= e.uncertainExpiresAt) {
                    it.remove();
                }
            }
        }
    }

    /** 进入 UNCERTAIN：保留期从进入状态的时间起算；已进入过则不重置（幂等、不可通过重复标记延长） */
    private static void enterUncertainLocked(Entry e, long current, String reason) {
        if (e.uncertainAt == 0L) {
            e.uncertainAt = current;
            e.uncertainExpiresAt = current + uncertainRetentionMs;
        }
        if (e.uncertainReason == null || e.uncertainReason.isEmpty()) {
            e.uncertainReason = reason == null ? "" : reason;
        }
        e.state = STATE_UNCERTAIN;
        e.updatedAt = current;
    }

    /**
     * 原子占位：第一次（或旧 CLAIMED 占位 claim TTL 已过期）返回 CLAIMED 并登记；
     * 否则（任何仍活跃的状态，包括 DISPATCHED/COMPLETED/UNCERTAIN）返回 DUPLICATE（不覆盖原登记）。
     *
     * @param ttlMs CLAIMED 阶段的短 claim TTL（毫秒）；<=0 使用 {@link #DEFAULT_CLAIM_TTL_MS}
     */
    public static String claim(String fingerprint, String taskInstanceId, String taskId, long ttlMs) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return DUPLICATE;
        }
        final long claimTtl = ttlMs <= 0 ? DEFAULT_CLAIM_TTL_MS : ttlMs;
        final int cap = Math.max(1, maxEntries);
        synchronized (LOCK) {
            final long current = now();
            // 1) 仅清理满足各自过期/保留策略的记录；过期 DISPATCHED 先转 UNCERTAIN 再按保留期保留
            sweepLocked(current);
            Entry prev = CLAIMS.get(fingerprint);
            // 2) 任何活跃占位（CLAIMED/DISPATCHED/COMPLETED/UNCERTAIN）拒绝重复
            if (prev != null) {
                return DUPLICATE;
            }
            // 3) 清理后仍达到容量上限：明确失败，不淘汰任何活跃记录
            if (CLAIMS.size() >= cap) {
                return CAPACITY_EXCEEDED;
            }
            // 4) 登记新 CLAIMED 占位
            CLAIMS.put(fingerprint, new Entry(taskInstanceId, taskId, claimTtl, current));
            return CLAIMED;
        }
    }

    /** 占位表当前记录数（含尚未清理的过期记录，仅用于测试/诊断） */
    static int size() {
        synchronized (LOCK) {
            return CLAIMS.size();
        }
    }

    /** 当前容量上限（仅用于测试/诊断） */
    static int capacity() {
        return maxEntries;
    }

    /** 仅供单测调整容量上限；生产默认 256 */
    static void setMaxEntriesForTest(int max) {
        maxEntries = Math.max(1, max);
    }

    /** 单测复原默认容量上限 */
    static void resetCapacityForTest() {
        maxEntries = DEFAULT_MAX_ENTRIES;
    }

    /** 仅供单测调整各阶段时长（测试租约/保留期边界） */
    static void setTimingsForTest(long leaseMs, long maxExecMs, long replayMs, long uncertainMs) {
        executionLeaseMs = Math.max(1L, leaseMs);
        maxExecutionMs = Math.max(1L, maxExecMs);
        replayRetentionMs = Math.max(1L, replayMs);
        uncertainRetentionMs = Math.max(1L, uncertainMs);
    }

    /** 单测复原默认时长 */
    static void resetTimingsForTest() {
        executionLeaseMs = DEFAULT_EXECUTION_LEASE_MS;
        maxExecutionMs = DEFAULT_MAX_EXECUTION_MS;
        replayRetentionMs = DEFAULT_REPLAY_RETENTION_MS;
        uncertainRetentionMs = DEFAULT_UNCERTAIN_RETENTION_MS;
    }

    /** 仅供单测注入假时钟（毫秒） */
    static void setClockForTest(LongSupplier c) {
        clock = c == null ? System::currentTimeMillis : c;
    }

    /** 单测恢复真实时钟 */
    static void resetClockForTest() {
        clock = System::currentTimeMillis;
    }

    /**
     * 仅当占位仍属于该任务实例、且状态为 CLAIMED（尚未派发任何动作）时原子移除占位。
     * 非 owner、已派发（DISPATCHED/COMPLETED/UNCERTAIN）一律返回 false 且不改动占位。
     * 返回 true 表示真正释放成功，之后同一指纹可安全重提。
     */
    public static boolean releaseIfOwned(String fingerprint, String taskInstanceId) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            final long current = now();
            sweepLocked(current);
            Entry e = CLAIMS.get(fingerprint);
            if (e == null || !e.ownedBy(taskInstanceId)) {
                return false;
            }
            if (!STATE_CLAIMED.equals(e.state)) {
                // 已派发/已完成/不确定：不允许普通释放
                return false;
            }
            CLAIMS.remove(fingerprint);
            return true;
        }
    }

    /**
     * 兼容旧调用：等价于 {@link #releaseIfOwned(String, String)}（非 owner / 已派发状态均失败）。
     */
    @Deprecated
    public static boolean release(String fingerprint, String taskInstanceId) {
        return releaseIfOwned(fingerprint, taskInstanceId);
    }

    /**
     * 标记「第一个动作即将派发」：CLAIMED→DISPATCHED（建立执行租约 + 最大执行生命周期）；
     * 已 DISPATCHED（owner）幂等并续租；非 owner、已过期、已 COMPLETED/UNCERTAIN 返回 false。
     */
    public static boolean markDispatched(String fingerprint, String taskInstanceId) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            final long current = now();
            sweepLocked(current);
            Entry e = CLAIMS.get(fingerprint);
            if (e == null || !e.ownedBy(taskInstanceId)) {
                return false;
            }
            if (STATE_CLAIMED.equals(e.state)) {
                e.state = STATE_DISPATCHED;
                e.dispatchedAt = current;
                e.leaseExpiresAt = current + executionLeaseMs;
                e.maxExecutionAt = current + maxExecutionMs;
                e.updatedAt = current;
                return true;
            }
            if (STATE_DISPATCHED.equals(e.state)) {
                // 幂等；同时续租（仅当前 owner 可到达此处）
                if (current >= e.maxExecutionAt) {
                    enterUncertainLocked(e, current, "execution_lifetime_exceeded");
                    return false;
                }
                e.leaseExpiresAt = Math.min(current + executionLeaseMs, e.maxExecutionAt);
                e.leaseRenewals++;
                e.updatedAt = current;
                return true;
            }
            // COMPLETED / UNCERTAIN：不可回退为 DISPATCHED
            return false;
        }
    }

    /**
     * 续租：只有当前 owner 可以续租；非 owner、已 COMPLETED/UNCERTAIN、租约已过期或超过最大执行生命周期返回 false。
     * - CLAIMED（owner）：续期的仍是未派发阶段的 claim TTL，不建立执行租约；
     * - DISPATCHED（owner）：在最大执行生命周期内延长执行租约；超最大生命周期会先转为 UNCERTAIN 再返回 false。
     */
    public static boolean renewLease(String fingerprint, String taskInstanceId) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            final long current = now();
            sweepLocked(current);
            Entry e = CLAIMS.get(fingerprint);
            if (e == null || !e.ownedBy(taskInstanceId)) {
                return false;
            }
            if (STATE_CLAIMED.equals(e.state)) {
                e.claimExpiresAt = current + e.claimTtlMs;
                e.updatedAt = current;
                return true;
            }
            if (STATE_DISPATCHED.equals(e.state)) {
                if (current >= e.maxExecutionAt) {
                    enterUncertainLocked(e, current, "execution_lifetime_exceeded");
                    return false;
                }
                e.leaseExpiresAt = Math.min(current + executionLeaseMs, e.maxExecutionAt);
                e.leaseRenewals++;
                e.updatedAt = current;
                return true;
            }
            return false;
        }
    }

    /**
     * 标记「计划全部完成」：CLAIMED/DISPATCHED/UNCERTAIN→COMPLETED；
     * 防重放保留期从完成时间（completedAt）起算；已 COMPLETED 幂等返回 true（不延长保留期）；
     * 非 owner 返回 false。
     */
    public static boolean markCompleted(String fingerprint, String taskInstanceId) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            final long current = now();
            sweepLocked(current);
            Entry e = CLAIMS.get(fingerprint);
            if (e == null || !e.ownedBy(taskInstanceId)) {
                return false;
            }
            if (STATE_COMPLETED.equals(e.state)) {
                return true;
            }
            e.state = STATE_COMPLETED;
            e.completedAt = current;
            e.replayRetentionExpiresAt = current + replayRetentionMs;
            e.updatedAt = current;
            return true;
        }
    }

    /**
     * 标记「动作已派发但结果不确定」：CLAIMED/DISPATCHED/UNCERTAIN→UNCERTAIN（不允许普通释放）；
     * 保留期从首次进入 UNCERTAIN 的时间起算，重复标记幂等且不延长保留期；已 COMPLETED、非 owner 返回 false。
     */
    public static boolean markUncertain(String fingerprint, String taskInstanceId) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        synchronized (LOCK) {
            final long current = now();
            sweepLocked(current);
            Entry e = CLAIMS.get(fingerprint);
            if (e == null || !e.ownedBy(taskInstanceId)) {
                return false;
            }
            if (STATE_COMPLETED.equals(e.state)) {
                return false;
            }
            if (STATE_UNCERTAIN.equals(e.state)) {
                // 已处于 UNCERTAIN：幂等返回，不重置不确定时间/保留期
                return true;
            }
            enterUncertainLocked(e, current, "marked_uncertain");
            return true;
        }
    }

    public static boolean isClaimed(String fingerprint) {
        if (fingerprint == null) {
            return false;
        }
        synchronized (LOCK) {
            sweepLocked(now());
            return CLAIMS.containsKey(fingerprint);
        }
    }

    /** 当前占位状态（无占位/已满足过期策略被清理返回空串） */
    public static String stateOf(String fingerprint) {
        if (fingerprint == null) {
            return "";
        }
        synchronized (LOCK) {
            sweepLocked(now());
            Entry e = CLAIMS.get(fingerprint);
            return e == null ? "" : e.state;
        }
    }

    public static JSONObject describe(String fingerprint) {
        JSONObject o = new JSONObject();
        if (fingerprint == null) {
            return o;
        }
        synchronized (LOCK) {
            sweepLocked(now());
            Entry e = CLAIMS.get(fingerprint);
            if (e == null) {
                return o;
            }
            try {
                o.put("task_id", e.taskId);
                o.put("task_instance_id", e.taskInstanceId);
                o.put("state", e.state);
                o.put("created_at", e.createdAt);
                o.put("updated_at", e.updatedAt);
                o.put("expires_at", effectiveExpiry(e));
                if (e.claimExpiresAt > 0) {
                    o.put("claim_ttl_ms", e.claimTtlMs);
                    o.put("claim_expires_at", e.claimExpiresAt);
                }
                if (e.dispatchedAt > 0) {
                    o.put("dispatched_at", e.dispatchedAt);
                    o.put("lease_expires_at", e.leaseExpiresAt);
                    o.put("max_execution_at", e.maxExecutionAt);
                    o.put("lease_renewals", e.leaseRenewals);
                }
                if (e.completedAt > 0) {
                    o.put("completed_at", e.completedAt);
                    o.put("replay_retention_expires_at", e.replayRetentionExpiresAt);
                }
                if (e.uncertainAt > 0) {
                    o.put("uncertain_at", e.uncertainAt);
                    o.put("uncertain_expires_at", e.uncertainExpiresAt);
                    o.put("uncertain_reason", e.uncertainReason == null ? "" : e.uncertainReason);
                }
            } catch (Exception ignored) {
            }
        }
        return o;
    }

    /**
     * 按各状态策略清理（并将过期 DISPATCHED 先转 UNCERTAIN 保留），返回被移除的记录数。
     * 活跃记录（未过期的 CLAIMED、执行租约内/最大生命周期内的 DISPATCHED、保留期内的 COMPLETED/UNCERTAIN）不会被删除。
     */
    public static int purgeExpired(long now) {
        synchronized (LOCK) {
            int before = CLAIMS.size();
            sweepLocked(now);
            return before - CLAIMS.size();
        }
    }

    public static void clearAll() {
        synchronized (LOCK) {
            CLAIMS.clear();
        }
    }
}
