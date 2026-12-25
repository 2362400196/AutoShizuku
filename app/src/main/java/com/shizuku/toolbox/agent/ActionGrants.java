package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 动作级确认授权（第二轮改造 P0-1）：
 * 确认必须绑定 task_id + plan_id + action_id + 动作内容摘要（SHA-256）+ 有效期，
 * 单次消费（消费后即失效），一个动作的确认不能授权整份计划或其他动作。
 *
 * 流程：
 * 1. agent_execute_plan 返回 NEED_CONFIRMATION，pending_confirmations 里给出每个动作的 action_digest；
 * 2. 用户确认后调用 agent_confirm_action 逐个登记授权；
 * 3. 原样重发同一 plan（相同 task_id / plan_id），执行到该动作时校验并消费授权。
 */
public final class ActionGrants {

    /** 默认有效期 120 秒 */
    public static final long DEFAULT_TTL_MS = 120_000L;
    /** 最长有效期 10 分钟 */
    public static final long MAX_TTL_MS = 600_000L;

    public static final class Grant {
        public String taskId;
        public String planId;
        public String actionId;
        public String digest;
        public long expiresAt;
        public final long createdAt = System.currentTimeMillis();
        public String note = "";

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("task_id", taskId);
                o.put("plan_id", planId);
                o.put("action_id", actionId);
                o.put("action_digest", digest);
                o.put("expires_at", expiresAt);
                o.put("ttl_ms", Math.max(0, expiresAt - createdAt));
                if (note != null && !note.isEmpty()) {
                    o.put("note", note);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private static final Map<String, Grant> GRANTS = new ConcurrentHashMap<>();

    private ActionGrants() {
    }

    private static String key(String taskId, String planId, String actionId, String digest) {
        return (taskId == null ? "" : taskId) + '\u0001'
                + (planId == null ? "" : planId) + '\u0001'
                + (actionId == null ? "" : actionId) + '\u0001'
                + (digest == null ? "" : digest);
    }

    /**
     * 登记一条动作级确认授权。返回授权描述（含 expires_at）。
     * task_id / action_id / action_digest 必填，plan_id 可空（按空串绑定）。
     */
    public static JSONObject grant(String taskId, String planId, String actionId,
                                   String digest, long ttlMs, String note) {
        if (taskId == null || taskId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 task_id");
        }
        if (actionId == null || actionId.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 action_id");
        }
        if (digest == null || digest.trim().isEmpty()) {
            throw new IllegalArgumentException("缺少 action_digest（来自 NEED_CONFIRMATION 的 pending_confirmations）");
        }
        long ttl = ttlMs <= 0 ? DEFAULT_TTL_MS : Math.min(ttlMs, MAX_TTL_MS);
        purgeExpired();
        Grant g = new Grant();
        g.taskId = taskId.trim();
        g.planId = planId == null ? "" : planId.trim();
        g.actionId = actionId.trim();
        g.digest = digest.trim();
        g.expiresAt = System.currentTimeMillis() + ttl;
        g.note = note == null ? "" : note;
        GRANTS.put(key(g.taskId, g.planId, g.actionId, g.digest), g);
        JSONObject out = g.toJson();
        try {
            out.put("granted", true);
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 是否存在未过期的授权（不消费） */
    public static boolean isGranted(String taskId, String planId, String actionId, String digest) {
        Grant g = GRANTS.get(key(taskId, planId, actionId, digest));
        if (g == null) {
            return false;
        }
        if (g.expiresAt <= System.currentTimeMillis()) {
            GRANTS.remove(key(taskId, planId, actionId, digest), g);
            return false;
        }
        return true;
    }

    /**
     * 校验并消费授权（单次使用）：摘要/任务/计划/动作任一不匹配或已过期都返回 false。
     * 只有真正要执行该动作时才消费。
     */
    public static boolean consume(String taskId, String planId, String actionId, String digest) {
        String k = key(taskId, planId, actionId, digest);
        Grant g = GRANTS.get(k);
        if (g == null) {
            return false;
        }
        if (g.expiresAt <= System.currentTimeMillis()) {
            GRANTS.remove(k, g);
            return false;
        }
        return GRANTS.remove(k, g);
    }

    /** 任务取消/结束时回收该任务的未消费授权 */
    public static void revokeTask(String taskId) {
        if (taskId == null) {
            return;
        }
        Iterator<Map.Entry<String, Grant>> it = GRANTS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Grant> e = it.next();
            if (e.getValue().taskId.equals(taskId)) {
                it.remove();
            }
        }
    }

    public static int purgeExpired() {
        long now = System.currentTimeMillis();
        int n = 0;
        Iterator<Map.Entry<String, Grant>> it = GRANTS.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().expiresAt <= now) {
                it.remove();
                n++;
            }
        }
        return n;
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
}
