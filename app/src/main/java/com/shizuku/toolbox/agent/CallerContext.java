package com.shizuku.toolbox.agent;

/**
 * 当前 MCP 请求的调用方身份（按访问令牌区分）。
 * McpServer 在通过鉴权后写入当前线程，请求结束清除；AgentRuntime / RiskPolicy 读取它来决定
 * 是否跳过逐动作风险确认：信任令牌（trusted=true）等价于「调用方白名单」，
 * 只跳过 RiskPolicy 的逐动作确认，不影响 request_confirmation、STALE_PLAN、DEVICE_BUSY、防重放与技能安全校验。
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

        public static Caller main() {
            return new Caller("main", "默认令牌", false, "main");
        }

        public static Caller anonymous() {
            return new Caller("anonymous", "未鉴权", false, "anonymous");
        }
    }

    private static final ThreadLocal<Caller> CURRENT = new ThreadLocal<>();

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
}
