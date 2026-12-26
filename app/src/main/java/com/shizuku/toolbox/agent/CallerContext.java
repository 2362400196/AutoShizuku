package com.shizuku.toolbox.agent;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 当前 MCP 请求的调用方身份（按访问令牌区分）。
 * McpServer 在通过鉴权后写入当前线程，请求结束清除；AgentRuntime / RiskPolicy 读取它来决定
 * 是否跳过逐动作风险确认：信任令牌（trusted=true）等价于「调用方白名单」，
 * 只跳过 RiskPolicy 的逐动作确认，不影响 request_confirmation、STALE_PLAN、DEVICE_BUSY、防重放与技能安全校验。
 *
 * 另外支持「会话信任」（v1.26）：未受信任的调用方在用户确认一次后，可由上游用
 * agent_confirm_task / agent_confirm_action 的 remember_ms 记住本次授权，在有效期内
 * 对该调用方免逐动作确认（仅内存会话、重启或过期失效；不改变管理类权限，也不影响
 * request_confirmation、STALE_PLAN、DEVICE_BUSY、防重放与技能安全校验）。
 */
public final class CallerContext {

    public static final class Caller {
        /** 令牌标识："main" 主令牌 / CallerTokens 里的 id / "anonymous" 未鉴权 */
        public final String id;
        /** 调用方名称，如「模型A」「默认令牌」 */
        public final String name;
        /** 是否信任（免逐动作风险确认） */
        public final boolean trusted;
        /** main / token / anonymous */
        public final String kind;

        public Caller(String id, String name, boolean trusted, String kind) {
            this.id = id == null ? "" : id;
            this.name = name == null ? "" : name;
            this.trusted = trusted;
            this.kind = kind == null ? "" : kind;
        }

        /** 主令牌（默认令牌），未信任；传入 trustMainToken 配置时按配置决定是否信任 */
        public static Caller main() {
            return main(false);
        }

        public static Caller main(boolean trusted) {
            return new Caller("main", "默认令牌", trusted, "main");
        }

        public static Caller anonymous() {
            return new Caller("anonymous", "未鉴权", false, "anonymous");
        }
    }

    /** 会话信任默认有效期：10 分钟 */
    public static final long SESSION_TRUST_DEFAULT_MS = 10 * 60 * 1000L;
    /** 会话信任最长有效期：30 分钟 */
    public static final long SESSION_TRUST_MAX_MS = 30 * 60 * 1000L;

    private static final ThreadLocal<Caller> CURRENT = new ThreadLocal<>();
    /** 会话信任表：调用方 key（kind:id） -> 过期时间戳（毫秒） */
    private static final Map<String, Long> SESSION_TRUST = new ConcurrentHashMap<>();

    private CallerContext() {
    }

    public static void set(Caller caller) {
        if (caller == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(caller);
        }
    }

    public static void clear() {
        CURRENT.remove();
    }

    /** 当前线程的调用方；非 MCP 请求线程返回 null */
    public static Caller get() {
        return CURRENT.get();
    }

    // ------------------------------------------------------------ 会话信任

    /** 调用方在当前会话内的唯一 key（同名不同类不共享） */
    public static String keyOf(Caller c) {
        if (c == null) {
            return "";
        }
        return (c.kind == null ? "" : c.kind) + ":" + (c.id == null ? "" : c.id);
    }

    /** 生效中的信任：令牌本身受信任（或主令牌开关打开），或存在未过期的会话信任 */
    public static boolean isTrusted(Caller c) {
        if (c == null) {
            return false;
        }
        return c.trusted || remainingSessionTrust(c) > 0;
    }

    /** 是否有未过期的会话信任（不含令牌本身的永久信任） */
    public static boolean hasSessionTrust(Caller c) {
        return remainingSessionTrust(c) > 0;
    }

    /** 会话信任剩余毫秒数（0 表示无/已过期）；过期条目顺手清理 */
    public static long remainingSessionTrust(Caller c) {
        String k = keyOf(c);
        if (k.isEmpty()) {
            return 0;
        }
        Long exp = SESSION_TRUST.get(k);
        if (exp == null) {
            return 0;
        }
        long now = System.currentTimeMillis();
        if (exp <= now) {
            SESSION_TRUST.remove(k, exp);
            return 0;
        }
        return exp - now;
    }

    /**
     * 为用户已确认过的调用方登记一段会话信任（「记住本次授权」）。
     * ttlMs &lt;= 0 使用默认 10 分钟，超过上限按 30 分钟截断；返回实际有效毫秒数（未登记返回 0）。
     */
    public static long grantSessionTrust(Caller c, long ttlMs) {
        String k = keyOf(c);
        if (k.isEmpty()) {
            return 0;
        }
        return grantSessionTrustByKey(k, ttlMs);
    }

    public static long grantSessionTrustByKey(String key, long ttlMs) {
        if (key == null || key.isEmpty()) {
            return 0;
        }
        long ttl = ttlMs <= 0 ? SESSION_TRUST_DEFAULT_MS : Math.min(ttlMs, SESSION_TRUST_MAX_MS);
        long exp = System.currentTimeMillis() + ttl;
        SESSION_TRUST.put(key, exp);
        purgeExpiredSessionTrust();
        return ttl;
    }

    public static void clearSessionTrust(Caller c) {
        String k = keyOf(c);
        if (!k.isEmpty()) {
            SESSION_TRUST.remove(k);
        }
    }

    public static void clearAllSessionTrust() {
        SESSION_TRUST.clear();
    }

    private static void purgeExpiredSessionTrust() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Long>> it = SESSION_TRUST.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue() <= now) {
                it.remove();
            }
        }
    }
}
