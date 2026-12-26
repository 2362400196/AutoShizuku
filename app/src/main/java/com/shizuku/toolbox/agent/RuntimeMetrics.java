package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 端到端运行指标（第二轮改造 P2）：
 * 任务成功/失败计数、任务耗时 P50/P95、动作/验证/等待耗时、MCP 往返次数、截图次数、
 * 风险确认与重规划事件，供 agent_metrics 查询，用于改造前后性能对比。
 */
public final class RuntimeMetrics {

    private static final int KEEP_DURATIONS = 200;
    private static final AtomicLong MCP_CALLS = new AtomicLong();
    private static final AtomicLong SCREENSHOTS = new AtomicLong();
    private static final AtomicLong ACTIONS = new AtomicLong();
    private static final AtomicLong WAITS = new AtomicLong();
    private static final AtomicLong ACTION_MS = new AtomicLong();
    private static final AtomicLong VERIFY_MS = new AtomicLong();
    private static final AtomicLong VERIFY_COUNT = new AtomicLong();
    private static final AtomicLong WAIT_MS = new AtomicLong();
    private static final AtomicLong TASKS_TOTAL = new AtomicLong();
    private static final AtomicLong TASKS_SUCCESS = new AtomicLong();
    private static final AtomicLong TASKS_FAILED = new AtomicLong();
    private static final AtomicLong TASKS_CANCELLED = new AtomicLong();
    private static final AtomicLong DEVICE_BUSY = new AtomicLong();
    private static final AtomicLong STALE_PLANS = new AtomicLong();
    private static final AtomicLong NEED_CONFIRMATION = new AtomicLong();
    private static final AtomicLong CONFIRM_GRANTED = new AtomicLong();
    private static final AtomicLong CONFIRM_DENIED = new AtomicLong();
    private static final AtomicLong REPLAN_EVENTS = new AtomicLong();
    private static final AtomicLong SKILL_REPLAYS = new AtomicLong();
    private static final AtomicLong UNCERTAIN_ACTIONS = new AtomicLong();
    private static final Deque<Long> TASK_DURATIONS = new ArrayDeque<>();

    private RuntimeMetrics() {
    }

    public static void incMcpCall() {
        MCP_CALLS.incrementAndGet();
    }

    public static void incScreenshot() {
        SCREENSHOTS.incrementAndGet();
    }

    public static void recordWait(long waitMs) {
        WAITS.incrementAndGet();
        WAIT_MS.addAndGet(Math.max(0, waitMs));
    }

    public static void recordAction(long actionMs) {
        ACTIONS.incrementAndGet();
        ACTION_MS.addAndGet(Math.max(0, actionMs));
    }

    public static void recordVerify(long verifyMs) {
        if (verifyMs <= 0) return;
        VERIFY_MS.addAndGet(verifyMs);
        VERIFY_COUNT.incrementAndGet();
    }

    public static void recordSkillReplay() {
        SKILL_REPLAYS.incrementAndGet();
    }

    public static void recordNeedConfirmation() {
        NEED_CONFIRMATION.incrementAndGet();
    }

    public static void recordConfirmation(boolean granted) {
        if (granted) {
            CONFIRM_GRANTED.incrementAndGet();
        } else {
            CONFIRM_DENIED.incrementAndGet();
        }
    }

    public static void recordDeviceBusy() {
        DEVICE_BUSY.incrementAndGet();
    }

    /** 动作已派发但效果未核实（uncertain）：不判失败但需上游核实，且不自动重放 */
    public static void recordUncertain() {
        UNCERTAIN_ACTIONS.incrementAndGet();
    }

    public static void recordStalePlan() {
        STALE_PLANS.incrementAndGet();
    }

    public static void recordReplan() {
        REPLAN_EVENTS.incrementAndGet();
    }

    public static void recordTask(String finalStatus, long totalMs) {
        TASKS_TOTAL.incrementAndGet();
        String s = finalStatus == null ? "" : finalStatus;
        if ("SUCCESS".equals(s)) {
            TASKS_SUCCESS.incrementAndGet();
        } else if ("CANCELLED".equals(s) || "TASK_CANCELLED".equals(s)) {
            TASKS_CANCELLED.incrementAndGet();
        } else {
            TASKS_FAILED.incrementAndGet();
        }
        synchronized (TASK_DURATIONS) {
            TASK_DURATIONS.addLast(Math.max(0, totalMs));
            while (TASK_DURATIONS.size() > KEEP_DURATIONS) {
                TASK_DURATIONS.removeFirst();
            }
        }
    }

    public static JSONObject snapshot() {
        JSONObject o = new JSONObject();
        try {
            long total = TASKS_TOTAL.get();
            long actions = ACTIONS.get();
            o.put("mcp_roundtrips", MCP_CALLS.get());
            o.put("screenshot_count", SCREENSHOTS.get());
            o.put("action_count", actions);
            o.put("wait_count", WAITS.get());
            if (actions > 0) {
                o.put("action_avg_ms", ACTION_MS.get() / actions);
            }
            long waitCount = WAITS.get();
            if (waitCount > 0) {
                o.put("wait_avg_ms", WAIT_MS.get() / waitCount);
            }
            long verifyCount = VERIFY_COUNT.get();
            if (verifyCount > 0) {
                o.put("verify_avg_ms", VERIFY_MS.get() / verifyCount);
            } else if (actions > 0) {
                o.put("verify_avg_ms", 0);
            }
            o.put("tasks_total", total);
            o.put("tasks_success", TASKS_SUCCESS.get());
            o.put("tasks_failed", TASKS_FAILED.get());
            o.put("tasks_cancelled", TASKS_CANCELLED.get());
            o.put("device_busy", DEVICE_BUSY.get());
            o.put("stale_plans", STALE_PLANS.get());
            o.put("need_confirmation", NEED_CONFIRMATION.get());
            o.put("confirm_granted", CONFIRM_GRANTED.get());
            o.put("confirm_denied", CONFIRM_DENIED.get());
            o.put("replan_events", REPLAN_EVENTS.get());
            o.put("skill_replays", SKILL_REPLAYS.get());
            o.put("uncertain_actions", UNCERTAIN_ACTIONS.get());
            if (total > 0) {
                o.put("success_rate", Math.round(TASKS_SUCCESS.get() * 10000.0 / total) / 10000.0);
            }
            long[] pct = percentiles();
            if (pct != null) {
                o.put("task_p50_ms", pct[0]);
                o.put("task_p95_ms", pct[1]);
                o.put("sample_size", TASK_DURATIONS.size());
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    private static long[] percentiles() {
        List<Long> copy;
        synchronized (TASK_DURATIONS) {
            if (TASK_DURATIONS.isEmpty()) {
                return null;
            }
            copy = new ArrayList<>(TASK_DURATIONS);
        }
        Collections.sort(copy);
        return new long[]{pick(copy, 0.50), pick(copy, 0.95)};
    }

    private static long pick(List<Long> sorted, double p) {
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        if (idx < 0) idx = 0;
        if (idx >= sorted.size()) idx = sorted.size() - 1;
        return sorted.get(idx);
    }

    /** 重置统计（agent_metrics action=reset） */
    public static void reset() {
        MCP_CALLS.set(0);
        SCREENSHOTS.set(0);
        ACTIONS.set(0);
        WAITS.set(0);
        ACTION_MS.set(0);
        VERIFY_MS.set(0);
        VERIFY_COUNT.set(0);
        WAIT_MS.set(0);
        TASKS_TOTAL.set(0);
        TASKS_SUCCESS.set(0);
        TASKS_FAILED.set(0);
        TASKS_CANCELLED.set(0);
        DEVICE_BUSY.set(0);
        STALE_PLANS.set(0);
        NEED_CONFIRMATION.set(0);
        CONFIRM_GRANTED.set(0);
        CONFIRM_DENIED.set(0);
        REPLAN_EVENTS.set(0);
        SKILL_REPLAYS.set(0);
        UNCERTAIN_ACTIONS.set(0);
        synchronized (TASK_DURATIONS) {
            TASK_DURATIONS.clear();
        }
    }
}
