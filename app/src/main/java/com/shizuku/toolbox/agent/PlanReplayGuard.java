package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 原子计划防重放（第三轮改造 Stage 3 / PlanReplayGuard）：
 * 把「检查 seenPlan → 占锁 → 登记 rememberPlan」的分离流程合并成一次原子 claim：
 * 同一计划指纹（task_id + plan_id + 动作序列摘要）并发提交时，只有第一个返回 CLAIMED，
 * 其余返回 DUPLICATE；失败/结束由有效期或显式释放处理，避免不同任务错误共享。
 *
 * 纯 Java 实现（不依赖 Android），可直接跑 JVM 单元测试。
 */
public final class PlanReplayGuard {

    public static final String CLAIMED = "CLAIMED";
    public static final String DUPLICATE = "DUPLICATE";

    /** 默认指纹保留期：10 分钟 */
    public static final long DEFAULT_TTL_MS = 10 * 60 * 1000L;
    private static final int MAX_ENTRIES = 256;

    private static final class Entry {
        final String taskInstanceId;
        final String taskId;
        final long expiresAt;

        Entry(String taskInstanceId, String taskId, long expiresAt) {
            this.taskInstanceId = taskInstanceId;
            this.taskId = taskId;
            this.expiresAt = expiresAt;
        }
    }

    private static final Map<String, Entry> CLAIMS = new ConcurrentHashMap<>();

    private PlanReplayGuard() {
    }

    /**
     * 原子占位：第一次（或旧占位已过期）返回 CLAIMED 并登记；否则返回 DUPLICATE（不覆盖原登记）。
     */
    public static String claim(String fingerprint, String taskInstanceId, String taskId, long ttlMs) {
        if (fingerprint == null || fingerprint.isEmpty()) {
            return DUPLICATE;
        }
        long now = System.currentTimeMillis();
        long ttl = ttlMs <= 0 ? DEFAULT_TTL_MS : ttlMs;
        purgeExpired(now);
        Entry e = new Entry(taskInstanceId == null ? "" : taskInstanceId,
                taskId == null ? "" : taskId, now + ttl);
        Entry prev = CLAIMS.putIfAbsent(fingerprint, e);
        if (prev == null) {
            if (CLAIMS.size() > MAX_ENTRIES) {
                pruneOldest();
            }
            return CLAIMED;
        }
        if (prev.expiresAt <= now) {
            // 旧占位过期：用 replace 做 CAS，只有仍指向旧条目时才替换成功
            if (CLAIMS.replace(fingerprint, prev, e)) {
                return CLAIMED;
            }
            return DUPLICATE;
        }
        return DUPLICATE;
    }

    /** 任务失败后显式释放（仅当占位仍属于该任务实例时） */
    public static boolean release(String fingerprint, String taskInstanceId) {
        if (fingerprint == null) {
            return false;
        }
        Entry e = CLAIMS.get(fingerprint);
        if (e == null) {
            return false;
        }
        if (taskInstanceId != null && !taskInstanceId.equals(e.taskInstanceId)) {
            return false;
        }
        return CLAIMS.remove(fingerprint, e);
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

    public static JSONObject describe(String fingerprint) {
        JSONObject o = new JSONObject();
        Entry e = fingerprint == null ? null : CLAIMS.get(fingerprint);
        if (e == null) {
            return o;
        }
        try {
            o.put("task_id", e.taskId);
            o.put("task_instance_id", e.taskInstanceId);
            o.put("expires_at", e.expiresAt);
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

    private static void pruneOldest() {
        String oldestKey = null;
        long oldest = Long.MAX_VALUE;
        for (Map.Entry<String, Entry> me : CLAIMS.entrySet()) {
            if (me.getValue().expiresAt < oldest) {
                oldest = me.getValue().expiresAt;
                oldestKey = me.getKey();
            }
        }
        if (oldestKey != null) {
            CLAIMS.remove(oldestKey);
        }
    }

    public static void clearAll() {
        CLAIMS.clear();
    }
}
