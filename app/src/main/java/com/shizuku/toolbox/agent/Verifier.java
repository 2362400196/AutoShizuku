package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * 状态验证器（Verifier，方案第七章）：
 * 分层验证 L0（API 返回值，由 Dispatcher 隐含）→ L1/L2（UI Tree 条件 + 前台状态，本地轮询）
 * → L3（截图视觉复核，由上游 Planner 决定是否追加）。
 * 默认 L1/L2，绝不在验证路径上偷偷调模型。
 */
public final class Verifier {

    private final ConditionEvaluator evaluator;
    private final PerceptionProvider perception;

    public Verifier(ConditionEvaluator evaluator, PerceptionProvider perception) {
        this.evaluator = evaluator;
        this.perception = perception;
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
     * 带轮询的验证（postcondition 默认走这里）：在 timeout 内按 poll 间隔反复求值。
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
        int timeout = Math.max(0, timeoutMs);
        long deadline = android.os.SystemClock.uptimeMillis() + timeout;
        ConditionEvaluator.MatchResult last = null;
        while (true) {
            if (cancelled != null && cancelled.getAsBoolean()) {
                last = evaluator.evaluate(c);
                r.success = false;
                r.detail = "任务已取消";
                r.waitedMs = android.os.SystemClock.uptimeMillis() - t0;
                return r;
            }
            last = evaluator.evaluate(c);
            if (last.success) {
                r.success = true;
                r.waitedMs = android.os.SystemClock.uptimeMillis() - t0;
                return r;
            }
            if (android.os.SystemClock.uptimeMillis() >= deadline) {
                break;
            }
            try {
                Thread.sleep(poll);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        r.success = false;
        r.detail = last == null ? "未知" : last.detail;
        r.waitedMs = android.os.SystemClock.uptimeMillis() - t0;
        return r;
    }
}
