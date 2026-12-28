package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * 状态验证器（Verifier，方案第七章）：
 * 分层验证 L0（API 返回值，由 Dispatcher 隐含）→ L1/L2（UI Tree 条件 + 前台状态，本地事件驱动等待）
 * → L3（截图视觉复核，由上游 Planner 决定是否追加）。
 * 默认 L1/L2，绝不在验证路径上偷偷调模型。
 *
 * APERT Runtime P1：verifyWait 复用统一 EventWaiter（事件到达立即重新求值，
 * 条件满足不必等下一个 250ms 周期；事件源不可用时降级为 pollMs 低频有上限兜底并标记 degraded_wait）。
 * 等待源按 displayId 选择：主屏用无障碍事件源，虚拟屏用独立的 VirtualDisplayEventSource，
 * 不混用主屏 stateEpoch。
 */
public final class Verifier {

    private final ConditionEvaluator evaluator;
    private final PerceptionProvider perception;
    private final EventWaiter waiter;

    public Verifier(ConditionEvaluator evaluator, PerceptionProvider perception) {
        this(evaluator, perception, defaultWaiter(perception));
    }

    public Verifier(ConditionEvaluator evaluator, PerceptionProvider perception, EventWaiter waiter) {
        this.evaluator = evaluator;
        this.perception = perception;
        this.waiter = waiter != null ? waiter : defaultWaiter(perception);
    }

    private static EventWaiter defaultWaiter(PerceptionProvider perception) {
        int displayId = perception == null ? 0 : perception.display();
        return new EventWaiter(EventSources.forDisplay(displayId));
    }

    public static final class VerifyResult {
        public boolean success;
        public String detail;
        public long waitedMs;
        public int level = 1;   // 实际使用的验证级别
        /** EventWaiter 退出状态（SATISFIED/TIMEOUT/CANCELLED/INTERRUPTED/SOURCE_UNAVAILABLE） */
        public String waitStatus;
        /** 事件源不可用或无推送能力时走的是低频有上限兜底 */
        public boolean degradedWait;
        /** 监听源不可用导致无法确认条件（不是超时，也不是成功） */
        public boolean sourceUnavailable;

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("success", success);
                if (detail != null && !detail.isEmpty()) {
                    o.put("detail", detail);
                }
                o.put("waited_ms", waitedMs);
                o.put("level", level);
                if (waitStatus != null && !waitStatus.isEmpty()) {
                    o.put("wait_status", waitStatus);
                }
                if (degradedWait) {
                    o.put("degraded_wait", true);
                }
                if (sourceUnavailable) {
                    o.put("source_unavailable", true);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    /**
     * 立即验证（L1/L2，单次求值）。
     */
    public VerifyResult verifyNow(AgentModels.Condition c) {
        long t0 = android.os.SystemClock.uptimeMillis();
        VerifyResult r = new VerifyResult();
        ConditionEvaluator.MatchResult m = evaluator.evaluate(c);
        r.success = m.success;
        r.detail = m.detail;
        r.waitedMs = android.os.SystemClock.uptimeMillis() - t0;
        return r;
    }

    /**
     * 带等待的验证（兼容旧签名：BooleanSupplier 取消判断视为旧式令牌，靠有界重检间隔感知取消）。
     */
    public VerifyResult verifyWait(AgentModels.Condition c, int timeoutMs, int pollMs,
                                   java.util.function.BooleanSupplier cancelled) {
        EventWaiter.CancellationToken token = () -> cancelled != null && cancelled.getAsBoolean();
        return verifyWaitWithToken(c, timeoutMs, pollMs, token);
    }

    /**
     * 带等待的验证（事件驱动，条件满足立即返回；支持主动唤醒的取消令牌不依赖轮询切片）。
     * 超时前仅一次兜底感知；取消与超时、监听源不可用严格区分。pollMs 仅作为事件源不可用 /
     * 无推送能力时的低频兜底间隔。前置条件不满足时立即失败，不做等待。
     */
    public VerifyResult verifyWaitWithToken(AgentModels.Condition c, int timeoutMs, int pollMs,
                                            EventWaiter.CancellationToken token) {
        long t0 = android.os.SystemClock.uptimeMillis();
        VerifyResult r = new VerifyResult();
        if (c == null || c.isEmpty()) {
            r.success = true;
            return r;
        }
        int poll = Math.max(80, Math.min(1000, pollMs <= 0 ? 250 : pollMs));
        final ConditionEvaluator.MatchResult[] last = {null};
        EventWaiter.CancellationToken tk = token == null
                ? EventWaiter.CancellationToken.NONE : token;
        EventWaiter.WaitResult wr = waiter.await(() -> {
            ConditionEvaluator.MatchResult m = evaluator.evaluate(c);
            last[0] = m;
            return m != null && m.success;
        }, EventWaiter.EventFilter.ALL, Math.max(0, timeoutMs), tk, poll);
        r.waitedMs = android.os.SystemClock.uptimeMillis() - t0;
        r.waitStatus = wr.name();
        r.degradedWait = wr.degradedWait;
        if (wr.status == EventWaiter.Status.SATISFIED) {
            r.success = true;
            return r;
        }
        r.success = false;
        if (wr.status == EventWaiter.Status.CANCELLED) {
            r.detail = "任务已取消";
            return r;
        }
        String conditionDetail = last[0] == null ? "未知" : last[0].detail;
        if (wr.status == EventWaiter.Status.SOURCE_UNAVAILABLE) {
            r.sourceUnavailable = true;
            r.detail = "监听源不可用（SOURCE_UNAVAILABLE）：" + conditionDetail;
            return r;
        }
        r.detail = conditionDetail;
        return r;
    }
}
