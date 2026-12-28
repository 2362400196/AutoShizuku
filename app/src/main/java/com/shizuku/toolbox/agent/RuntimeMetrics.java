package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 端到端运行指标（第二轮改造 P2；APERT Runtime P5 升级为 task/step 两级 + trace_id 贯穿）：
 *
 * <p>P5 12 项指标（见任务书 §8）：
 * task_total_latency_ms / planning_latency_ms / model_call_count / snapshot_latency_ms /
 * ui_tree_latency_ms / dispatch_latency_ms / event_wait_latency_ms / verification_latency_ms /
 * replan_count / recovery_count / success_rate / uncertain_side_effect_count。
 *
 * <p>所有耗时使用单调时钟（设备端 SystemClock.uptimeMillis；JVM 单测用 nanoTime 或注入时钟），
 * 不使用墙上时钟计算耗时；时间戳（如 started_at）仍为墙上时钟，仅作绝对定位。
 *
 * <p>task/step 两级统计：每个任务以 trace_id 关联模型/规划、感知、动作派发、事件等待、验证、恢复与步骤记录；
 * 支持 P50/P90/P95，并按任务类型（task_type）、设备型号（Build.MODEL）、Android 版本（Build.VERSION.RELEASE）分组。
 *
 * <p>兼容保留旧字段（tasks_total / tasks_success / action_count / task_p50_ms / task_p95_ms / ...），
 * 旧方法签名不变；新任务级统计覆盖所有 execute_plan 调用（含校验拒绝等未进入动作阶段的尝试），
 * 旧 tasks_* 计数仍只统计已注册进入执行阶段的任务，二者互不覆盖。
 */
public final class RuntimeMetrics {

    public static final int KEEP_SAMPLES = 200;
    public static final int RECENT_TASK_KEEP = 20;
    private static final int MAX_GROUPS = 64;
    private static final int MAX_STEPS_PER_TASK = 100;
    private static final long MAX_PLANNING_GAP_MS = 600_000L;

    // ------------------------------------------------------------ 单调时钟
    private static final boolean ANDROID_RUNTIME = detectAndroidRuntime();
    private static final String CLOCK_NAME = ANDROID_RUNTIME ? "uptimeMillis" : "nanoTime_millis";
    private static final LongSupplier DEFAULT_CLOCK = ANDROID_RUNTIME
            ? () -> android.os.SystemClock.uptimeMillis()
            : () -> System.nanoTime() / 1_000_000L;
    private static volatile LongSupplier CLOCK = DEFAULT_CLOCK;

    private static boolean detectAndroidRuntime() {
        try {
            return android.os.Build.VERSION.SDK_INT > 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 当前单调时钟毫秒值（仅用于耗时差，不用于绝对时间） */
    public static long nowMs() {
        try {
            return CLOCK.getAsLong();
        } catch (Throwable t) {
            return DEFAULT_CLOCK.getAsLong();
        }
    }

    /** 单测注入时钟 */
    static void setClockForTest(LongSupplier clock) {
        CLOCK = clock == null ? DEFAULT_CLOCK : clock;
    }

    static void resetClockForTest() {
        CLOCK = DEFAULT_CLOCK;
    }

    // ------------------------------------------------------------ 旧字段（兼容）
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

    // ------------------------------------------------------------ P5 全局聚合
    private static final DurationBucket TASK_TOTAL = new DurationBucket();
    private static final DurationBucket PLANNING = new DurationBucket();
    private static final DurationBucket SNAPSHOT = new DurationBucket();
    private static final DurationBucket UI_TREE = new DurationBucket();
    private static final DurationBucket DISPATCH = new DurationBucket();
    private static final DurationBucket EVENT_WAIT = new DurationBucket();
    private static final DurationBucket VERIFICATION = new DurationBucket();
    private static final AtomicLong MODEL_CALLS = new AtomicLong();
    private static final AtomicLong REPLAN_COUNT = new AtomicLong();
    private static final AtomicLong RECOVERY_COUNT = new AtomicLong();
    private static final AtomicLong P5_TASKS_TOTAL = new AtomicLong();
    private static final AtomicLong P5_TASKS_SUCCESS = new AtomicLong();
    private static final AtomicLong P5_TASKS_FAILED = new AtomicLong();
    private static final AtomicLong P5_TASKS_CANCELLED = new AtomicLong();

    // step 级汇总
    private static final AtomicLong STEP_TOTAL = new AtomicLong();
    private static final AtomicLong STEP_SUCCEEDED = new AtomicLong();
    private static final AtomicLong STEP_FAILED = new AtomicLong();
    private static final AtomicLong STEP_UNCERTAIN = new AtomicLong();
    private static final AtomicLong STEP_SKIPPED = new AtomicLong();
    private static final ConcurrentHashMap<String, AtomicLong> STEP_STRATEGY_COUNTS =
            new ConcurrentHashMap<>();

    // 任务注册表与线程上下文
    private static final ConcurrentHashMap<String, TaskStat> ACTIVE_TASKS = new ConcurrentHashMap<>();
    private static final ThreadLocal<TaskStat> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<long[]> PENDING_PLANNING = new ThreadLocal<>();
    private static final AtomicLong LAST_STATE_SERVED_MS = new AtomicLong(-1L);

    private static final Object RECENT_LOCK = new Object();
    private static final Deque<JSONObject> RECENT_TASKS = new ArrayDeque<>();
    private static final Map<String, JSONObject> RECENT_BY_TRACE =
            new LinkedHashMap<String, JSONObject>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
                    return size() > 64;
                }
            };

    // 分组统计（按任务类型 / 设备型号 / Android 版本）
    private static final Map<String, GroupStat> BY_TASK_TYPE = lruGroups();
    private static final Map<String, GroupStat> BY_DEVICE_MODEL = lruGroups();
    private static final Map<String, GroupStat> BY_ANDROID_VERSION = lruGroups();

    // 设备信息（可在单测注入）
    private static volatile String deviceModelOverride = null;
    private static volatile String androidVersionOverride = null;
    private static volatile Integer sdkIntOverride = null;
    private static volatile String appVersion = "unknown";

    private RuntimeMetrics() {
    }

    private static Map<String, GroupStat> lruGroups() {
        return Collections.synchronizedMap(new LinkedHashMap<String, GroupStat>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, GroupStat> eldest) {
                return size() > MAX_GROUPS;
            }
        });
    }

    // ------------------------------------------------------------ 旧接口（兼容）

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

    /**
     * 条件验证耗时（任务上下文存在时同步累计到该 trace 的 verification_latency_ms）。
     * P5 的 verification_latency_ms 对每次验证都取样（含 <1ms 取整为 0 的快速验证）；
     * 旧字段 verify_avg_ms 保持原有语义（忽略 0ms 样本，避免拉低旧均值）。
     */
    public static void recordVerify(long verifyMs) {
        long v = Math.max(0L, verifyMs);
        VERIFICATION.add(v);
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.verifyCount++;
            t.verifyMs += v;
        }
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
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.uncertainCount++;
        }
    }

    public static void recordStalePlan() {
        STALE_PLANS.incrementAndGet();
    }

    /** 触发重新规划（replan_events 兼容计数 + P5 replan_count + 当前任务级计数） */
    public static void recordReplan() {
        REPLAN_EVENTS.incrementAndGet();
        REPLAN_COUNT.incrementAndGet();
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.replanCount++;
        }
    }

    /** 旧任务计数（只统计已注册进入执行阶段的任务；与 P5 任务级统计互不覆盖） */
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
            while (TASK_DURATIONS.size() > KEEP_SAMPLES) {
                TASK_DURATIONS.removeFirst();
            }
        }
    }

    // ------------------------------------------------------------ P5 任务级生命周期

    /** 客户端在 agent_get_state 返回时登记状态服务时刻，用于估算外部规划耗时（get_state → execute_plan 间隔） */
    public static void noteStateServed() {
        LAST_STATE_SERVED_MS.set(nowMs());
    }

    /** 外部规划间隔（毫秒）；无近期 get_state 或超过窗口返回 -1 */
    public static long planningGapMs() {
        long last = LAST_STATE_SERVED_MS.get();
        if (last < 0) return -1L;
        long gap = nowMs() - last;
        if (gap < 0 || gap > MAX_PLANNING_GAP_MS) return -1L;
        return gap;
    }

    /**
     * 武装下一次 beginTask 的规划信息（同线程）：planningGapMs 为外部规划耗时（-1 表示未知），
     * modelCalls 为本次计划提交对应的模型调用次数（execute_plan = 1；技能重放不调用）。
     */
    public static void armPlanning(long planningGapMs, int modelCalls) {
        PENDING_PLANNING.set(new long[]{planningGapMs, Math.max(0, modelCalls)});
    }

    /** execute_plan 入口使用：用最近一次 get_state 间隔作为规划耗时，模型调用记 1 次 */
    public static void armPlanningFromState() {
        armPlanning(planningGapMs(), 1);
    }

    public static void clearPendingPlanning() {
        PENDING_PLANNING.remove();
    }

    /** 单测：直接设置设备维度信息 */
    static void setDeviceInfoForTest(String model, String androidVersion, int sdkInt) {
        deviceModelOverride = model;
        androidVersionOverride = androidVersion;
        sdkIntOverride = sdkInt;
    }

    static void resetDeviceInfoForTest() {
        deviceModelOverride = null;
        androidVersionOverride = null;
        sdkIntOverride = null;
    }

    public static void noteAppVersion(String version) {
        if (version != null && !version.isEmpty()) {
            appVersion = version;
        }
    }

    public static String deviceModel() {
        String o = deviceModelOverride;
        if (o != null && !o.isEmpty()) return o;
        try {
            String m = android.os.Build.MODEL;
            return (m == null || m.isEmpty()) ? "unknown" : m;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    public static String androidVersion() {
        String o = androidVersionOverride;
        if (o != null && !o.isEmpty()) return o;
        try {
            String v = android.os.Build.VERSION.RELEASE;
            return (v == null || v.isEmpty()) ? "unknown" : v;
        } catch (Throwable t) {
            return "unknown";
        }
    }

    public static int sdkInt() {
        Integer o = sdkIntOverride;
        if (o != null) return o;
        try {
            return android.os.Build.VERSION.SDK_INT;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 开始任务级统计（同线程内后续 record* 会自动关联该 trace）。
     * 必须与 {@link #endTask(String, String)} 成对；traceId 用于关联模型/感知/派发/等待/验证/恢复。
     */
    public static void beginTask(String traceId, String taskId, String taskType) {
        if (traceId == null || traceId.isEmpty()) return;
        TaskStat t = new TaskStat();
        t.traceId = traceId;
        t.taskId = taskId == null ? "" : taskId;
        String tt = sanitizeTaskType(taskType);
        t.taskType = tt.isEmpty() ? "general" : tt;
        t.deviceModel = deviceModel();
        t.androidVersion = androidVersion();
        t.sdkInt = sdkInt();
        t.startMs = nowMs();
        long[] pending = PENDING_PLANNING.get();
        PENDING_PLANNING.remove();
        if (pending != null) {
            t.modelCalls = (int) Math.max(0, pending[1]);
            if (pending[0] >= 0) {
                t.planningMs = pending[0];
                t.planningRecorded = true;
            }
        }
        ACTIVE_TASKS.put(traceId, t);
        CURRENT.set(t);
    }

    /** 记录显式规划耗时与模型调用次数（任务上下文存在时累计） */
    public static void recordPlanning(long planningMs, int modelCalls) {
        TaskStat t = CURRENT.get();
        if (t == null) return;
        if (planningMs >= 0) {
            t.planningMs += planningMs;
            t.planningRecorded = true;
            PLANNING.add(planningMs);
        }
        if (modelCalls > 0) {
            t.modelCalls += modelCalls;
        }
    }

    /** 感知耗时：snapshot 为本次快照获取耗时；uiTreeCaptured 为 true 时记录控件树获取耗时 */
    public static void recordPerception(long snapshotMs, long uiTreeMs, boolean uiTreeCaptured) {
        long sn = Math.max(0L, snapshotMs);
        SNAPSHOT.add(sn);
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.snapshotMs += sn;
        }
        if (uiTreeCaptured) {
            long ut = Math.max(0L, uiTreeMs);
            UI_TREE.add(ut);
            if (t != null) {
                t.uiTreeMs += ut;
            }
        }
    }

    /** 动作派发耗时（设备接口从请求到返回，不含等待与验证） */
    public static void recordDispatch(long dispatchMs) {
        long d = Math.max(0L, dispatchMs);
        DISPATCH.add(d);
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.dispatchCount++;
            t.dispatchMs += d;
        }
    }

    /** 事件/条件等待耗时（EventWaiter 实际等待） */
    public static void recordEventWait(long waitedMs) {
        long w = Math.max(0L, waitedMs);
        EVENT_WAIT.add(w);
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.eventWaitCount++;
            t.eventWaitMs += w;
        }
    }

    /** 本地恢复流程次数（恢复决策允许时 +1） */
    public static void recordRecovery(int count) {
        if (count <= 0) return;
        RECOVERY_COUNT.addAndGet(count);
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.recoveryCount += count;
        }
    }

    /** step 级统计：状态分布、策略分布与步骤明细（关联当前任务 trace） */
    public static void recordStep(StepResult sr) {
        if (sr == null) return;
        STEP_TOTAL.incrementAndGet();
        String st = sr.status == null ? "" : sr.status;
        if (StepResult.SUCCEEDED.equals(st)) STEP_SUCCEEDED.incrementAndGet();
        else if (StepResult.FAILED.equals(st)) STEP_FAILED.incrementAndGet();
        else if (StepResult.UNCERTAIN.equals(st)) STEP_UNCERTAIN.incrementAndGet();
        else if (StepResult.SKIPPED.equals(st)) STEP_SKIPPED.incrementAndGet();
        String strat = sr.strategy == null || sr.strategy.isEmpty() ? "none" : sr.strategy;
        STEP_STRATEGY_COUNTS.computeIfAbsent(strat, k -> new AtomicLong()).incrementAndGet();
        TaskStat t = CURRENT.get();
        if (t != null) {
            t.stepCount++;
            t.stepStatus.merge(st, 1, Integer::sum);
            t.strategyCounts.merge(strat, 1, Integer::sum);
            if (t.steps.size() < MAX_STEPS_PER_TASK) {
                JSONObject s = new JSONObject();
                try {
                    s.put("trace_id", t.traceId);
                    s.put("step_id", sr.stepId);
                    s.put("step_index", sr.stepIndex);
                    s.put("action_type", sr.actionType);
                    s.put("status", st);
                    if (sr.strategy != null && !sr.strategy.isEmpty()) s.put("strategy", sr.strategy);
                    s.put("dispatch_latency_ms", sr.dispatchLatencyMs);
                    s.put("verification_latency_ms", sr.verificationLatencyMs);
                    if (sr.errorCode != null && !sr.errorCode.isEmpty()) s.put("error_code", sr.errorCode);
                } catch (Exception ignored) {
                }
                t.steps.add(s);
            }
        }
    }

    /** 任务收尾时附带感知验收计数（与 perception_stats 同一来源，保持 trace 内一致） */
    public static void attachPerceptionCounts(String traceId, long snapshotCount, long uiTreeCount,
                                              long screenshotCount, long ocrCount,
                                              long cacheHits, long cacheMisses) {
        TaskStat t = traceId == null ? null : ACTIVE_TASKS.get(traceId);
        if (t == null) return;
        t.snapshotCount = Math.max(0L, snapshotCount);
        t.uiTreeCount = Math.max(0L, uiTreeCount);
        t.screenshotCount = Math.max(0L, screenshotCount);
        t.ocrCount = Math.max(0L, ocrCount);
        t.cacheHits = Math.max(0L, cacheHits);
        t.cacheMisses = Math.max(0L, cacheMisses);
    }

    /**
     * 结束任务级统计：计算 task_total_latency_ms（单调时钟）、更新全局/分组/最近任务。
     * @return 任务摘要（trace 关联），未知 trace 返回空对象
     */
    public static JSONObject endTask(String traceId, String finalStatus) {
        if (traceId == null || traceId.isEmpty()) return new JSONObject();
        TaskStat t = ACTIVE_TASKS.remove(traceId);
        if (t == null) return new JSONObject();
        if (CURRENT.get() == t) {
            CURRENT.remove();
        }
        t.finalStatus = finalStatus == null ? "" : finalStatus;
        t.totalLatencyMs = Math.max(0L, nowMs() - t.startMs);

        TASK_TOTAL.add(t.totalLatencyMs);
        if (t.planningRecorded) PLANNING.add(t.planningMs);
        if (t.modelCalls > 0) MODEL_CALLS.addAndGet(t.modelCalls);
        P5_TASKS_TOTAL.incrementAndGet();
        if ("SUCCESS".equals(t.finalStatus)) {
            P5_TASKS_SUCCESS.incrementAndGet();
        } else if ("CANCELLED".equals(t.finalStatus) || "TASK_CANCELLED".equals(t.finalStatus)) {
            P5_TASKS_CANCELLED.incrementAndGet();
        } else {
            P5_TASKS_FAILED.incrementAndGet();
        }
        updateGroup(BY_TASK_TYPE, t.taskType, t);
        updateGroup(BY_DEVICE_MODEL, t.deviceModel, t);
        updateGroup(BY_ANDROID_VERSION, t.androidVersion, t);

        JSONObject summary = taskSummary(t);
        synchronized (RECENT_LOCK) {
            RECENT_TASKS.addLast(summary);
            while (RECENT_TASKS.size() > RECENT_TASK_KEEP) {
                RECENT_TASKS.removeFirst();
            }
            RECENT_BY_TRACE.put(traceId, summary);
        }
        return summary;
    }

    /** 按 trace_id 查询任务指标摘要（活跃中或最近完成；未知返回空对象） */
    public static JSONObject taskMetrics(String traceId) {
        if (traceId == null || traceId.isEmpty()) return new JSONObject();
        TaskStat active = ACTIVE_TASKS.get(traceId);
        if (active != null) {
            return taskSummary(active);
        }
        synchronized (RECENT_LOCK) {
            JSONObject done = RECENT_BY_TRACE.get(traceId);
            return done == null ? new JSONObject() : done;
        }
    }

    private static void updateGroup(Map<String, GroupStat> map, String key, TaskStat t) {
        String k = key == null || key.isEmpty() ? "unknown" : key;
        synchronized (map) {
            GroupStat g = map.get(k);
            if (g == null) {
                g = new GroupStat();
                map.put(k, g);
            }
            g.onTask(t);
        }
    }

    private static JSONObject taskSummary(TaskStat t) {
        JSONObject o = new JSONObject();
        try {
            o.put("trace_id", t.traceId);
            o.put("task_id", t.taskId);
            o.put("task_type", t.taskType);
            o.put("final_status", t.finalStatus);
            o.put("total_latency_ms", t.totalLatencyMs);
            o.put("planning_latency_ms", t.planningRecorded ? t.planningMs : 0L);
            o.put("model_call_count", t.modelCalls);
            o.put("snapshot_count", t.snapshotCount);
            o.put("snapshot_latency_ms", t.snapshotMs);
            o.put("ui_tree_count", t.uiTreeCount);
            o.put("ui_tree_latency_ms", t.uiTreeMs);
            o.put("screenshot_count", t.screenshotCount);
            o.put("ocr_count", t.ocrCount);
            o.put("cache_hits", t.cacheHits);
            o.put("cache_misses", t.cacheMisses);
            o.put("dispatch_count", t.dispatchCount);
            o.put("dispatch_latency_ms", t.dispatchMs);
            o.put("event_wait_count", t.eventWaitCount);
            o.put("event_wait_latency_ms", t.eventWaitMs);
            o.put("verification_count", t.verifyCount);
            o.put("verification_latency_ms", t.verifyMs);
            o.put("replan_count", t.replanCount);
            o.put("recovery_count", t.recoveryCount);
            o.put("uncertain_side_effect_count", t.uncertainCount);
            o.put("step_count", t.stepCount);
            JSONObject ss = new JSONObject();
            for (Map.Entry<String, Integer> e : t.stepStatus.entrySet()) {
                ss.put(e.getKey(), e.getValue());
            }
            o.put("step_status_counts", ss);
            JSONObject sc = new JSONObject();
            for (Map.Entry<String, Integer> e : t.strategyCounts.entrySet()) {
                sc.put(e.getKey(), e.getValue());
            }
            o.put("strategy_counts", sc);
            JSONArray arr = new JSONArray();
            for (JSONObject s : t.steps) {
                arr.put(s);
            }
            o.put("steps", arr);
            o.put("device_model", t.deviceModel);
            o.put("android_version", t.androidVersion);
            o.put("sdk_int", t.sdkInt);
        } catch (Exception ignored) {
        }
        return o;
    }

    // ------------------------------------------------------------ 快照输出

    public static JSONObject snapshot() {
        JSONObject o = new JSONObject();
        long p5Total = P5_TASKS_TOTAL.get();
        try {
            // ---- 旧字段（兼容）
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
            long[] pct = legacyPercentiles();
            if (pct != null) {
                o.put("task_p50_ms", pct[0]);
                o.put("task_p90_ms", pct[1]);
                o.put("task_p95_ms", pct[2]);
                o.put("sample_size", TASK_DURATIONS.size());
            }

            // ---- P5：12 项指标（task/step 两级 + trace 关联）
            o.put("metrics_version", 2);
            o.put("clock", CLOCK_NAME);
            o.put("device", new JSONObject()
                    .put("model", deviceModel())
                    .put("android_version", androidVersion())
                    .put("sdk_int", sdkInt())
                    .put("app_version", appVersion));
            o.put("task_total_latency_ms", TASK_TOTAL.toJson());
            o.put("planning_latency_ms", PLANNING.toJson());
            o.put("model_call_count", countJson(MODEL_CALLS.get(), p5Total));
            o.put("snapshot_latency_ms", SNAPSHOT.toJson());
            o.put("ui_tree_latency_ms", UI_TREE.toJson());
            o.put("dispatch_latency_ms", DISPATCH.toJson());
            o.put("event_wait_latency_ms", EVENT_WAIT.toJson());
            o.put("verification_latency_ms", VERIFICATION.toJson());
            o.put("replan_count", countJson(REPLAN_COUNT.get(), p5Total));
            o.put("recovery_count", countJson(RECOVERY_COUNT.get(), p5Total));
            o.put("task_success_rate", rate(P5_TASKS_SUCCESS.get(), p5Total));
            o.put("uncertain_side_effect_count", UNCERTAIN_ACTIONS.get());

            JSONObject stepStats = new JSONObject();
            stepStats.put("step_count", STEP_TOTAL.get());
            stepStats.put("succeeded", STEP_SUCCEEDED.get());
            stepStats.put("failed", STEP_FAILED.get());
            stepStats.put("uncertain", STEP_UNCERTAIN.get());
            stepStats.put("skipped", STEP_SKIPPED.get());
            JSONObject byStrat = new JSONObject();
            for (Map.Entry<String, AtomicLong> e : STEP_STRATEGY_COUNTS.entrySet()) {
                byStrat.put(e.getKey(), e.getValue().get());
            }
            stepStats.put("by_strategy", byStrat);
            o.put("step_stats", stepStats);

            JSONObject groups = new JSONObject();
            groups.put("by_task_type", groupsJson(BY_TASK_TYPE));
            groups.put("by_device_model", groupsJson(BY_DEVICE_MODEL));
            groups.put("by_android_version", groupsJson(BY_ANDROID_VERSION));
            o.put("groups", groups);

            JSONArray recent = new JSONArray();
            synchronized (RECENT_LOCK) {
                for (JSONObject r : RECENT_TASKS) {
                    recent.put(r);
                }
            }
            o.put("recent_tasks", recent);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject groupsJson(Map<String, GroupStat> map) {
        JSONObject all = new JSONObject();
        List<Map.Entry<String, GroupStat>> entries;
        synchronized (map) {
            entries = new ArrayList<>(map.entrySet());
        }
        for (Map.Entry<String, GroupStat> e : entries) {
            try {
                all.put(e.getKey(), e.getValue().toJson());
            } catch (Exception ignored) {
            }
        }
        return all;
    }

    private static JSONObject countJson(long total, long tasks) {
        JSONObject o = new JSONObject();
        try {
            o.put("total", total);
            o.put("avg_per_task", tasks > 0
                    ? Math.round(total * 10000.0 / tasks) / 10000.0 : 0.0);
        } catch (Exception ignored) {
        }
        return o;
    }

    private static double rate(long success, long total) {
        if (total <= 0) return 0.0;
        return Math.round(success * 10000.0 / total) / 10000.0;
    }

    private static long[] legacyPercentiles() {
        List<Long> copy;
        synchronized (TASK_DURATIONS) {
            if (TASK_DURATIONS.isEmpty()) {
                return null;
            }
            copy = new ArrayList<>(TASK_DURATIONS);
        }
        Collections.sort(copy);
        return new long[]{pick(copy, 0.50), pick(copy, 0.90), pick(copy, 0.95)};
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
        TASK_TOTAL.clear();
        PLANNING.clear();
        SNAPSHOT.clear();
        UI_TREE.clear();
        DISPATCH.clear();
        EVENT_WAIT.clear();
        VERIFICATION.clear();
        MODEL_CALLS.set(0);
        REPLAN_COUNT.set(0);
        RECOVERY_COUNT.set(0);
        P5_TASKS_TOTAL.set(0);
        P5_TASKS_SUCCESS.set(0);
        P5_TASKS_FAILED.set(0);
        P5_TASKS_CANCELLED.set(0);
        STEP_TOTAL.set(0);
        STEP_SUCCEEDED.set(0);
        STEP_FAILED.set(0);
        STEP_UNCERTAIN.set(0);
        STEP_SKIPPED.set(0);
        STEP_STRATEGY_COUNTS.clear();
        synchronized (RECENT_LOCK) {
            RECENT_TASKS.clear();
            RECENT_BY_TRACE.clear();
        }
        synchronized (BY_TASK_TYPE) {
            BY_TASK_TYPE.clear();
        }
        synchronized (BY_DEVICE_MODEL) {
            BY_DEVICE_MODEL.clear();
        }
        synchronized (BY_ANDROID_VERSION) {
            BY_ANDROID_VERSION.clear();
        }
        LAST_STATE_SERVED_MS.set(-1L);
        PENDING_PLANNING.remove();
    }

    /** 仅单测使用：重置统计并恢复时钟/设备信息覆盖 */
    static void resetForTest() {
        reset();
        CURRENT.remove();
        ACTIVE_TASKS.clear();
        resetClockForTest();
        resetDeviceInfoForTest();
        appVersion = "unknown";
    }

    // ------------------------------------------------------------ 数据类型

    /** 只保留安全字符的任务类型标签（防止任意用户文本进入指标/审计的枚举字段） */
    static String sanitizeTaskType(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(java.util.Locale.US);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length() && sb.length() < 48; i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static final class DurationBucket {
        private final Deque<Long> samples = new ArrayDeque<>();
        private long count;
        private long totalMs;

        void add(long ms) {
            long v = Math.max(0L, ms);
            synchronized (this) {
                count++;
                totalMs += v;
                samples.addLast(v);
                while (samples.size() > KEEP_SAMPLES) {
                    samples.removeFirst();
                }
            }
        }

        synchronized long count() {
            return count;
        }

        synchronized void clear() {
            samples.clear();
            count = 0;
            totalMs = 0;
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            long cnt;
            long tot;
            long[] p = null;
            int size;
            synchronized (this) {
                cnt = count;
                tot = totalMs;
                size = samples.size();
                if (!samples.isEmpty()) {
                    List<Long> c = new ArrayList<>(samples);
                    Collections.sort(c);
                    p = new long[]{pick(c, 0.50), pick(c, 0.90), pick(c, 0.95)};
                }
            }
            try {
                o.put("count", cnt);
                o.put("total_ms", tot);
                if (cnt > 0) {
                    o.put("avg_ms", tot / cnt);
                }
                if (p != null) {
                    o.put("p50_ms", p[0]);
                    o.put("p90_ms", p[1]);
                    o.put("p95_ms", p[2]);
                }
                o.put("sample_size", size);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private static final class TaskStat {
        String traceId;
        String taskId;
        String taskType;
        String deviceModel;
        String androidVersion;
        int sdkInt;
        long startMs;
        String finalStatus = "";
        long totalLatencyMs;

        boolean planningRecorded;
        long planningMs;
        int modelCalls;
        int replanCount;
        int recoveryCount;
        int uncertainCount;

        long snapshotCount;
        long snapshotMs;
        long uiTreeCount;
        long uiTreeMs;
        long screenshotCount;
        long ocrCount;
        long cacheHits;
        long cacheMisses;

        int dispatchCount;
        long dispatchMs;
        int eventWaitCount;
        long eventWaitMs;
        int verifyCount;
        long verifyMs;
        int stepCount;
        final Map<String, Integer> stepStatus = new HashMap<>();
        final Map<String, Integer> strategyCounts = new HashMap<>();
        final List<JSONObject> steps = new ArrayList<>();
    }

    private static final class GroupStat {
        long tasks;
        long success;
        long failed;
        long cancelled;
        long uncertain;
        long modelCalls;
        long replan;
        long recovery;
        final DurationBucket taskLatency = new DurationBucket();
        final DurationBucket planning = new DurationBucket();

        synchronized void onTask(TaskStat t) {
            tasks++;
            if ("SUCCESS".equals(t.finalStatus)) {
                success++;
            } else if ("CANCELLED".equals(t.finalStatus) || "TASK_CANCELLED".equals(t.finalStatus)) {
                cancelled++;
            } else {
                failed++;
            }
            uncertain += t.uncertainCount;
            modelCalls += t.modelCalls;
            replan += t.replanCount;
            recovery += t.recoveryCount;
            taskLatency.add(t.totalLatencyMs);
            if (t.planningRecorded) planning.add(t.planningMs);
        }

        synchronized JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("tasks_total", tasks);
                o.put("tasks_success", success);
                o.put("tasks_failed", failed);
                o.put("tasks_cancelled", cancelled);
                o.put("success_rate", rate(success, tasks));
                o.put("task_total_latency_ms", taskLatency.toJson());
                if (planning.count() > 0) {
                    o.put("planning_latency_ms", planning.toJson());
                }
                o.put("model_call_count", modelCalls);
                o.put("replan_count", replan);
                o.put("recovery_count", recovery);
                o.put("uncertain_side_effect_count", uncertain);
            } catch (Exception ignored) {
            }
            return o;
        }
    }
}
