package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * 状态验证器（Verifier，方案第七章）：
 * 分层验证 L0（API 返回值，由 Dispatcher 隐含）→ L1/L2（UI Tree 条件 + 前台状态，本地事件驱动等待）
 * → L3（截图视觉复核，由上游 Planner 决定是否追加）。
 * 默认 L1/L2，绝不在验证路径上偷偷调模型。
 *
 * APERT Runtime P1：verifyWait 复用统一 EventWaiter（事件到达立即重新求值，
 * 条件满足不必等下一个 250ms 周期；事件源不可用时降级为 pollMs 低频有上限兜底）。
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
        boolean virtual = perception != null && perception.display() > 0;
        return new EventWaiter(virtual
                ? EventWaiter.UNAVAILABLE_SOURCE
                : com.shizuku.toolbox.service.UiTreeService.eventSource());
    }

    public static final class VerifyResult {
        public boolean success;
        public String detail;
        public long waitedMs;
        public int level = 1;   // 实际使用的验证级别

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("success", success);
                if (detail != null && !detail.isEmpty()) {
                    o.put("detail", detail);
                }
                o.put("waited_ms", waitedMs);
                o.put("level", level);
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
     * 带等待的验证（postcondition 默认走这里）：事件驱动（条件满足立即返回），
     * 超时前仅一次兜底感知；取消与超时严格区分。pollMs 仅作为事件源不可用时的低频兜底间隔。
     * 前置条件不满足时立即失败，不做等待（方案 6.3：前置失败立即返回状态差异）。
     */
    public VerifyResult verifyWait(AgentModels.Condition c, int timeoutMs, int pollMs,
                                   java.util.function.BooleanSupplier cancelled) {
        long t0 = android.os.SystemClock.uptimeMillis();
        VerifyResult r = new VerifyResult();
        if (c == null || c.isEmpty()) {
            r.success = true;
            return r;
        }
        int poll = Math.max(80, Math.min(1000, pollMs <= 0 ? 250 : pollMs));
        final ConditionEvaluator.MatchResult[] last = {null};
        EventWaiter.CancellationToken token = () -> cancelled != null && cancelled.getAsBoolean();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            ConditionEvaluator.MatchResult m = evaluator.evaluate(c);
            last[0] = m;
            return m != null && m.success;
        }, EventWaiter.EventFilter.ALL, Math.max(0, timeoutMs), token, poll);
        r.waitedMs = android.os.SystemClock.uptimeMillis() - t0;
        if (wr.status == EventWaiter.Status.SATISFIED) {
            r.success = true;
            return r;
        }
        r.success = false;
        if (wr.status == EventWaiter.Status.CANCELLED) {
            r.detail = "任务已取消";
            return r;
        }
        r.detail = last[0] == null ? "未知" : last[0].detail;
        return r;
    }
}
