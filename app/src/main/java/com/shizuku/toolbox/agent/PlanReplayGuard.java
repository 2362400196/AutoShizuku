package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原子计划防重放（第三轮改造 Stage 3 / PlanReplayGuard；下一轮改进方案 P0 生命周期修复）：
 * 把「检查 seenPlan → 占锁 → 登记 rememberPlan」的分离流程合并成一次原子 claim：
 * 同一计划指纹（task_id + plan_id + 动作序列摘要）并发提交时，只有第一个返回 CLAIMED，
 * 其余返回 DUPLICATE。
 *
 * 占位生命周期（均原子 compare-and-set，只有当前 owner 能迁移自己的占位）：
 * - CLAIMED：已占位、尚未派发任何动作；确定无副作用退出时可 releaseIfOwned 安全释放，
 *   释放后允许原样重提（例如设备忙 DEVICE_BUSY、前置校验失败、未派发即取消/超时）；
 * - DISPATCHED：已派发过至少一个动作；失败/取消/超时不允许普通释放，防止重跑已产生副作用的动作；
 * - COMPLETED：计划全部动作成功完成；保留记录阻止重放（直到 TTL 过期）；
 * - UNCERTAIN：动作已派发但结果不确定（派发抛异常 / 效果未核实）；保留记录并优先防重复。
 *
 * TTL 过期与并发 claim / release / mark 均通过 ConcurrentHashMap 的原子 compute 完成，
 * 不存在「先检查后修改」竞态。
 *
 * 纯 Java 实现（不依赖 Android），可直接跑 JVM 单元测试。
 */
public final class PlanReplayGuard {

    public static final String CLAIMED = "CLAIMED";
    public static final String DUPLICATE = "DUPLICATE";
    /** 清理过期记录后占位表仍达到容量上限：明确失败，不淘汰任何未过期（活跃）记录 */
    public static final String CAPACITY_EXCEEDED = "CAPACITY_EXCEEDED";

    /** 占位状态：已占位、尚未派发任何动作（可安全释放） */
    public static final String STATE_CLAIMED = "CLAIMED";
    /** 已派发过动作（不允许普通释放） */
    public static final String STATE_DISPATCHED = "DISPATCHED";
    /** 全部动作成功完成（保留记录阻止重放） */
    public static final String STATE_COMPLETED = "COMPLETED";
    /** 已派发但结果不确定（保留记录并优先防重复） */
    public static final String STATE_UNCERTAIN = "UNCERTAIN";

    /** 默认指纹保留期：10 分钟 */
    public static final long DEFAULT_TTL_MS = 10 * 60 * 1000L;
    /** 占位表默认容量上限（活跃未过期记录数）；不可通过淘汰活跃记录扩容 */
    static final int DEFAULT_MAX_ENTRIES = 256;
    private static volatile int maxEntries = DEFAULT_MAX_ENTRIES;
    /**
     * 容量判定与登记必须原子：claim 是唯一新增占位记录的路径，统一在此锁内完成
     * 「清理过期 → 重复判定 → 容量判定 → 写入」，避免检查与插入之间的竞态。
     * 现有的 releaseIfOwned / transition / purgeExpired 仍通过 ConcurrentHashMap 原子操作修改/删除，
     * 它们只减少记录或改状态、不新增 key，因此不会突破容量上限。
     */
    private static final Object CLAIM_LOCK = new Object();

    private static final class Entry {
        final String taskInstanceId;
        final String taskId;
        final String state;
        final long expiresAt;
        final long createdAt;
        /** 首次派发动作的时间（0 表示从未派发） */
        final long dispatchedAt;
        /** 成功完成的时间（0 表示未完成） */
        final long completedAt;
        final long updatedAt;

        Entry(String taskInstanceId, String taskId, String state, long expiresAt,
              long createdAt, long dispatchedAt, long completedAt, long updatedAt) {
            this.taskInstanceId = taskInstanceId;
            this.taskId = taskId;
            this.state = state;
            this.expiresAt = expiresAt;
            this.createdAt = createdAt;
            this.dispatchedAt = dispatchedAt;
            this.completedAt = completedAt;
            this.updatedAt = updatedAt;
        }

        boolean ownedBy(String instanceId) {
            String other = instanceId == null ? "" : instanceId;
            return taskInstanceId.equals(other);
        }

        Entry withState(String newState, long now, boolean dispatchedNow, boolean completedNow) {
            long dAt = dispatchedNow && dispatchedAt == 0 ? now : dispatchedAt;
            long cAt = completedNow ? now : completedAt;
            return new Entry(taskInstanceId, taskId, newState, expiresAt, createdAt, dAt, cAt, now);
        }
    }

    private static final Map<String, Entry> CLAIMS = new ConcurrentHashMap<>();

    private PlanReplayGuard() {
    }

    /**
     * 原子占位：第一次（或旧占位已过期）返回 CLAIMED 并登记；否则返回 DUPLICATE（不覆盖原登记）。
     * 任何状态（CLAIMED/DISPATCHED/COMPLETED/UNCERTAIN）的未过期占位都会阻止再次 claim。
     *
     * 容量语义（P0）：只清理已过期记录（{@link #purgeExpired(long)}）；清理后仍达到容量上限时，
     * 若本指纹没有可覆盖的过期占位，返回 {@link #CAPACITY_EXCEEDED} 且绝不删除/淘汰任何未过期记录
     * （尤其是已派发 DISPATCHED / 结果不确定 UNCERTAIN / 已完成 COMPLETED 的活跃占位）。
     * 已有活跃占位的指纹仍优先返回 DUPLICATE（不因容量满而误报容量错误）。
     */
    public static String claim(String fingerprint, String taskInstanceId, String taskId, long ttlMs) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return DUPLICATE;
        }
        final long ttl = ttlMs <= 0 ? DEFAULT_TTL_MS : ttlMs;
        final int cap = Math.max(1, maxEntries);
        synchronized (CLAIM_LOCK) {
            final long now = System.currentTimeMillis();
            // 1) 仅清理已过期记录（基于明确 expiresAt = createdAt + ttl）
            purgeExpired(now);
            // 2) 活跃占位（任何状态）拒绝重复
            Entry prev = CLAIMS.get(fingerprint);
            if (prev != null && prev.expiresAt > now) {
                return DUPLICATE;
            }
            // 3) 清理过期后仍达到容量上限：明确失败，不淘汰活跃记录
            if (prev == null && CLAIMS.size() >= cap) {
                return CAPACITY_EXCEEDED;
            }
            // 4) 登记新占位（prev 只可能是已过期记录，会被覆盖）
            Entry fresh = new Entry(taskInstanceId == null ? "" : taskInstanceId,
                    taskId == null ? "" : taskId, STATE_CLAIMED, now + ttl, now, 0L, 0L, now);
            CLAIMS.put(fingerprint, fresh);
            return CLAIMED;
        }
    }

    /** 占位表当前记录数（含尚未清理的过期记录，仅用于测试/诊断） */
    static int size() {
        return CLAIMS.size();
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

    /**
     * 仅当占位仍属于该任务实例、且状态为 CLAIMED（尚未派发任何动作）时原子移除占位（compare-and-remove）。
     * 非 owner、已过期、已派发（DISPATCHED/COMPLETED/UNCERTAIN）一律返回 false 且不改动占位。
     * 返回 true 表示真正释放成功，之后同一指纹可安全重提。
     */
    public static boolean releaseIfOwned(String fingerprint, String taskInstanceId) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        final long now = System.currentTimeMillis();
        final boolean[] released = {false};
        CLAIMS.computeIfPresent(fingerprint, (k, e) -> {
            if (e.expiresAt <= now) {
                // 已过期：清理掉，但不算作持有者释放
                return null;
            }
            if (!e.ownedBy(taskInstanceId)) {
                return e;
            }
            if (!STATE_CLAIMED.equals(e.state)) {
                // 已派发/已完成/不确定：不允许普通释放
                return e;
            }
            released[0] = true;
            return null;
        });
        return released[0];
    }

    /**
     * 兼容旧调用：等价于 {@link #releaseIfOwned(String, String)}（非 owner / 已派发状态均失败）。
     */
    @Deprecated
    public static boolean release(String fingerprint, String taskInstanceId) {
        return releaseIfOwned(fingerprint, taskInstanceId);
    }

    /**
     * 标记「第一个动作即将派发」：CLAIMED→DISPATCHED；已 DISPATCHED 幂等返回 true。
     * 非 owner、已过期、已 COMPLETED/UNCERTAIN 返回 false。
     */
    public static boolean markDispatched(String fingerprint, String taskInstanceId) {
        return transition(fingerprint, taskInstanceId, STATE_DISPATCHED);
    }

    /**
     * 标记「计划全部完成」：CLAIMED/DISPATCHED/UNCERTAIN→COMPLETED（保留记录阻止重放）；
     * 已 COMPLETED 幂等返回 true；非 owner / 已过期返回 false。
     */
    public static boolean markCompleted(String fingerprint, String taskInstanceId) {
        return transition(fingerprint, taskInstanceId, STATE_COMPLETED);
    }

    /**
     * 标记「动作已派发但结果不确定」：CLAIMED/DISPATCHED/UNCERTAIN→UNCERTAIN（不允许普通释放）；
     * 已 UNCERTAIN 幂等返回 true；已 COMPLETED、非 owner、已过期返回 false。
     */
    public static boolean markUncertain(String fingerprint, String taskInstanceId) {
        return transition(fingerprint, taskInstanceId, STATE_UNCERTAIN);
    }

    private static boolean transition(String fingerprint, String instanceId, String target) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return false;
        }
        final long now = System.currentTimeMillis();
        final boolean[] ok = {false};
        CLAIMS.computeIfPresent(fingerprint, (k, e) -> {
            if (e.expiresAt <= now) {
                return null;
            }
            if (!e.ownedBy(instanceId)) {
                return e;
            }
            if (target.equals(e.state)) {
                ok[0] = true;
                return e;
            }
            if (STATE_DISPATCHED.equals(target)) {
                if (!STATE_CLAIMED.equals(e.state)) {
                    return e;
                }
                ok[0] = true;
                return e.withState(STATE_DISPATCHED, now, true, false);
            }
            if (STATE_COMPLETED.equals(target)) {
                ok[0] = true;
                return e.withState(STATE_COMPLETED, now, false, true);
            }
            if (STATE_UNCERTAIN.equals(target)) {
                if (STATE_COMPLETED.equals(e.state)) {
                    return e;
                }
                ok[0] = true;
                return e.withState(STATE_UNCERTAIN, now, false, false);
            }
            return e;
        });
        return ok[0];
    }

    public static boolean isClaimed(String fingerprint) {
        if (fingerprint == null) {
            return false;
        }
        Entry e = CLAIMS.get(fingerprint);
        if (e == null) {
            return false;
        }
        if (e.expiresAt <= System.currentTimeMillis()) {
            CLAIMS.remove(fingerprint, e);
            return false;
        }
        return true;
    }

    /** 当前占位状态（无占位/已过期返回空串） */
    public static String stateOf(String fingerprint) {
        if (fingerprint == null) {
            return "";
        }
        Entry e = CLAIMS.get(fingerprint);
        if (e == null || e.expiresAt <= System.currentTimeMillis()) {
            return "";
        }
        return e.state;
    }

    public static JSONObject describe(String fingerprint) {
        JSONObject o = new JSONObject();
        Entry e = fingerprint == null ? null : CLAIMS.get(fingerprint);
        if (e == null) {
            return o;
        }
        try {
            o.put("task_id", e.taskId);
            o.put("task_instance_id", e.taskInstanceId);
            o.put("state", e.state);
            o.put("expires_at", e.expiresAt);
            o.put("created_at", e.createdAt);
            o.put("updated_at", e.updatedAt);
            if (e.dispatchedAt > 0) {
                o.put("dispatched_at", e.dispatchedAt);
            }
            if (e.completedAt > 0) {
                o.put("completed_at", e.completedAt);
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    public static int purgeExpired(long now) {
        int n = 0;
        for (Map.Entry<String, Entry> me : CLAIMS.entrySet()) {
            if (me.getValue().expiresAt <= now && CLAIMS.remove(me.getKey(), me.getValue())) {
                n++;
            }
        }
        return n;
    }

    public static void clearAll() {
        CLAIMS.clear();
    }
}
