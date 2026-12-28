package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P5：RuntimeMetrics task/step 两级统计、12 项指标、单调时钟、
 * P50/P90/P95、按任务类型/设备型号/Android 版本分组、trace_id 关联、并发与重置。
 */
public class RuntimeMetricsTest {

    private final AtomicLong fakeClock = new AtomicLong(10_000L);

    @Before
    public void setUp() {
        RuntimeMetrics.resetForTest();
        RuntimeMetrics.setClockForTest(fakeClock::get);
        RuntimeMetrics.setDeviceInfoForTest("TestModel", "17", 37);
    }

    @After
    public void tearDown() {
        RuntimeMetrics.resetForTest();
    }

    private void advance(long ms) {
        fakeClock.addAndGet(ms);
    }

    private static StepResult step(String id, String type, String status, String strategy,
                                   long dispatchMs, long verifyMs) {
        StepResult sr = new StepResult(id, type);
        sr.status = status;
        sr.strategy = strategy;
        sr.dispatchLatencyMs = dispatchMs;
        sr.verificationLatencyMs = verifyMs;
        sr.traceId = "ignored-by-task-link";
        return sr;
    }

    @Test
    public void p5_clockIsMonotonicSourceAndTotalLatencyUsesIt() throws Exception {
        RuntimeMetrics.armPlanning(120, 1);
        RuntimeMetrics.beginTask("trace-1", "task-1", "ui_flow");
        advance(2345);
        JSONObject summary = RuntimeMetrics.endTask("trace-1", "SUCCESS");
        assertEquals(2345L, summary.getLong("total_latency_ms"));
        JSONObject snap = RuntimeMetrics.snapshot();
        JSONObject bucket = snap.getJSONObject("task_total_latency_ms");
        assertEquals(1L, bucket.getLong("count"));
        assertEquals(2345L, bucket.getLong("total_ms"));
        assertEquals(2345L, bucket.getLong("p50_ms"));
        assertEquals(2345L, bucket.getLong("p90_ms"));
        assertEquals(2345L, bucket.getLong("p95_ms"));
        assertEquals("nanoTime_millis", snap.getString("clock"));
    }

    @Test
    public void p5_twelveMetricsAndTraceLinkage() throws Exception {
        RuntimeMetrics.armPlanning(420, 1);
        RuntimeMetrics.beginTask("trace-abc", "task-abc", "message_send");
        RuntimeMetrics.recordPerception(30, 12, true);
        RuntimeMetrics.recordDispatch(40);
        RuntimeMetrics.recordDispatch(45);
        RuntimeMetrics.recordEventWait(80);
        RuntimeMetrics.recordVerify(25);
        RuntimeMetrics.recordStep(step("a1", "click_node", StepResult.SUCCEEDED, "semantic", 40, 0));
        RuntimeMetrics.recordUncertain();
        RuntimeMetrics.recordReplan();
        RuntimeMetrics.recordRecovery(1);
        RuntimeMetrics.attachPerceptionCounts("trace-abc", 3, 2, 1, 0, 1, 2);
        advance(500);
        RuntimeMetrics.endTask("trace-abc", "SUCCESS");

        JSONObject snap = RuntimeMetrics.snapshot();
        // 12 项指标全部存在
        String[] keys = {
                "task_total_latency_ms", "planning_latency_ms", "model_call_count",
                "snapshot_latency_ms", "ui_tree_latency_ms", "dispatch_latency_ms",
                "event_wait_latency_ms", "verification_latency_ms", "replan_count",
                "recovery_count", "task_success_rate", "uncertain_side_effect_count"
        };
        for (String k : keys) {
            assertTrue("缺少指标 " + k, snap.has(k));
        }
        assertEquals(1L, snap.getJSONObject("planning_latency_ms").getLong("count"));
        assertEquals(420L, snap.getJSONObject("planning_latency_ms").getLong("p50_ms"));
        assertEquals(1L, snap.getJSONObject("model_call_count").getLong("total"));

        JSONObject sn = snap.getJSONObject("snapshot_latency_ms");
        assertEquals(1L, sn.getLong("count"));
        assertEquals(30L, sn.getLong("total_ms"));
        JSONObject ut = snap.getJSONObject("ui_tree_latency_ms");
        assertEquals(1L, ut.getLong("count"));
        assertEquals(12L, ut.getLong("total_ms"));
        JSONObject di = snap.getJSONObject("dispatch_latency_ms");
        assertEquals(2L, di.getLong("count"));
        assertEquals(85L, di.getLong("total_ms"));
        assertEquals(40L, di.getLong("p50_ms"));
        assertEquals(45L, di.getLong("p95_ms"));
        JSONObject ew = snap.getJSONObject("event_wait_latency_ms");
        assertEquals(1L, ew.getLong("count"));
        assertEquals(80L, ew.getLong("total_ms"));
        JSONObject ve = snap.getJSONObject("verification_latency_ms");
        assertEquals(1L, ve.getLong("count"));
        assertEquals(25L, ve.getLong("total_ms"));
        assertEquals(1L, snap.getJSONObject("replan_count").getLong("total"));
        assertEquals(1L, snap.getJSONObject("recovery_count").getLong("total"));
        assertEquals(1.0, snap.getDouble("task_success_rate"), 1e-9);
        assertEquals(1L, snap.getLong("uncertain_side_effect_count"));

        // step 级统计
        JSONObject ss = snap.getJSONObject("step_stats");
        assertEquals(1L, ss.getLong("step_count"));
        assertEquals(1L, ss.getLong("succeeded"));
        assertEquals(1L, ss.getJSONObject("by_strategy").getLong("semantic"));

        // trace_id 关联最近任务
        JSONArray recent = snap.getJSONArray("recent_tasks");
        assertEquals(1, recent.length());
        JSONObject t = recent.getJSONObject(0);
        assertEquals("trace-abc", t.getString("trace_id"));
        assertEquals("task-abc", t.getString("task_id"));
        assertEquals("message_send", t.getString("task_type"));
        assertEquals("SUCCESS", t.getString("final_status"));
        assertEquals(500L, t.getLong("total_latency_ms"));
        assertEquals(420L, t.getLong("planning_latency_ms"));
        assertEquals(1L, t.getLong("model_call_count"));
        assertEquals(3L, t.getLong("snapshot_count"));
        assertEquals(2L, t.getLong("ui_tree_count"));
        assertEquals(1L, t.getLong("screenshot_count"));
        assertEquals(0L, t.getLong("ocr_count"));
        assertEquals(1L, t.getLong("cache_hits"));
        assertEquals(2L, t.getLong("cache_misses"));
        assertEquals(2L, t.getLong("dispatch_count"));
        assertEquals(85L, t.getLong("dispatch_latency_ms"));
        assertEquals(80L, t.getLong("event_wait_latency_ms"));
        assertEquals(25L, t.getLong("verification_latency_ms"));
        assertEquals(1L, t.getLong("replan_count"));
        assertEquals(1L, t.getLong("recovery_count"));
        assertEquals(1L, t.getLong("uncertain_side_effect_count"));
        assertEquals(1L, t.getLong("step_count"));
        assertEquals("TestModel", t.getString("device_model"));
        assertEquals("17", t.getString("android_version"));
        assertEquals(1, t.getJSONArray("steps").length());
        JSONObject st = t.getJSONArray("steps").getJSONObject(0);
        assertEquals("trace-abc", st.getString("trace_id"));
        assertEquals("a1", st.getString("step_id"));
        assertEquals("semantic", st.getString("strategy"));

        // 任务摘要可按 trace 查询且与结果一致
        JSONObject q = RuntimeMetrics.taskMetrics("trace-abc");
        assertEquals("trace-abc", q.getString("trace_id"));
        assertEquals(1L, q.getLong("step_count"));
    }

    @Test
    public void p5_percentilesP50P90P95() throws Exception {
        for (int i = 1; i <= 100; i++) {
            RuntimeMetrics.beginTask("t" + i, "task" + i, "ui_flow");
            advance(i);
            RuntimeMetrics.endTask("t" + i, i <= 90 ? "SUCCESS" : "FAILED");
        }
        JSONObject b = RuntimeMetrics.snapshot().getJSONObject("task_total_latency_ms");
        assertEquals(100L, b.getLong("count"));
        assertEquals(50L, b.getLong("p50_ms"));
        assertEquals(90L, b.getLong("p90_ms"));
        assertEquals(95L, b.getLong("p95_ms"));
        assertEquals(5050L, b.getLong("total_ms"));
        assertEquals(100L, b.getLong("sample_size"));
        assertEquals(0.9, RuntimeMetrics.snapshot().getDouble("task_success_rate"), 1e-9);
    }

    @Test
    public void p5_sampleDequeCappedButCountKeepsGrowing() throws Exception {
        for (int i = 1; i <= 250; i++) {
            RuntimeMetrics.beginTask("t" + i, "task" + i, "ui_flow");
            advance(1);
            RuntimeMetrics.endTask("t" + i, "SUCCESS");
        }
        JSONObject b = RuntimeMetrics.snapshot().getJSONObject("task_total_latency_ms");
        assertEquals(250L, b.getLong("count"));
        assertEquals(RuntimeMetrics.KEEP_SAMPLES, b.getLong("sample_size"));
        // 最近 200 条样本（第 51..250 个任务，每次 1ms）→ p95 = 样本排序后第 190 个 = 第 240 个任务的值
        assertEquals(1L, b.getLong("p95_ms"));
        JSONArray recent = RuntimeMetrics.snapshot().getJSONArray("recent_tasks");
        assertEquals(RuntimeMetrics.RECENT_TASK_KEEP, recent.length());
        assertEquals("t250", recent.getJSONObject(recent.length() - 1).getString("trace_id"));
    }

    @Test
    public void p5_groupingByTaskTypeDeviceModelAndroidVersion() throws Exception {
        RuntimeMetrics.beginTask("a1", "A1", "ui_flow");
        advance(100);
        RuntimeMetrics.endTask("a1", "SUCCESS");
        RuntimeMetrics.beginTask("a2", "A2", "ui_flow");
        advance(200);
        RuntimeMetrics.endTask("a2", "SUCCESS");

        RuntimeMetrics.setDeviceInfoForTest("OtherModel", "15", 35);
        RuntimeMetrics.armPlanning(50, 1);
        RuntimeMetrics.beginTask("b1", "B1", "app_launch");
        advance(300);
        RuntimeMetrics.endTask("b1", "FAILED");

        JSONObject snap = RuntimeMetrics.snapshot();
        JSONObject groups = snap.getJSONObject("groups");
        JSONObject byType = groups.getJSONObject("by_task_type");
        assertEquals(2, byType.length());
        JSONObject ui = byType.getJSONObject("ui_flow");
        assertEquals(2L, ui.getLong("tasks_total"));
        assertEquals(2L, ui.getLong("tasks_success"));
        assertEquals(1.0, ui.getDouble("success_rate"), 1e-9);
        assertEquals(2L, ui.getJSONObject("task_total_latency_ms").getLong("count"));
        assertEquals(100L, ui.getJSONObject("task_total_latency_ms").getLong("p50_ms"));
        assertEquals(200L, ui.getJSONObject("task_total_latency_ms").getLong("p90_ms"));
        JSONObject launch = byType.getJSONObject("app_launch");
        assertEquals(1L, launch.getLong("tasks_total"));
        assertEquals(1L, launch.getLong("tasks_failed"));
        assertEquals(0.0, launch.getDouble("success_rate"), 1e-9);
        assertEquals(1L, launch.getLong("model_call_count"));
        assertEquals(50L, launch.getJSONObject("planning_latency_ms").getLong("p50_ms"));

        JSONObject byModel = groups.getJSONObject("by_device_model");
        assertEquals(2, byModel.length());
        assertEquals(2L, byModel.getJSONObject("TestModel").getLong("tasks_total"));
        assertEquals(1L, byModel.getJSONObject("OtherModel").getLong("tasks_total"));
        assertEquals(0.0, byModel.getJSONObject("OtherModel").getDouble("success_rate"), 1e-9);

        JSONObject byVer = groups.getJSONObject("by_android_version");
        assertEquals(2, byVer.length());
        assertEquals(2L, byVer.getJSONObject("17").getLong("tasks_total"));
        assertEquals(1L, byVer.getJSONObject("15").getLong("tasks_total"));
        assertEquals("OtherModel", snap.getJSONObject("device").getString("model"));
        assertEquals("15", snap.getJSONObject("device").getString("android_version"));
    }

    @Test
    public void p5_concurrentTasksAreLossless() throws Exception {
        int threads = 8;
        int perThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String trace = "trace-" + tid + "-" + i;
                        RuntimeMetrics.beginTask(trace, "task-" + tid + "-" + i, "ui_flow");
                        RuntimeMetrics.recordPerception(5, 3, true);
                        RuntimeMetrics.recordDispatch(7);
                        RuntimeMetrics.recordEventWait(11);
                        RuntimeMetrics.recordVerify(2);
                        StepResult sr = step("s1", "click_node", StepResult.SUCCEEDED,
                                "semantic", 7, 0);
                        RuntimeMetrics.recordStep(sr);
                        RuntimeMetrics.endTask(trace, "SUCCESS");
                    }
                } catch (Throwable e) {
                    throw new RuntimeException(e);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(20, TimeUnit.SECONDS));
        pool.shutdownNow();

        JSONObject snap = RuntimeMetrics.snapshot();
        assertEquals(threads * perThread, snap.getJSONObject("task_total_latency_ms").getLong("count"));
        assertEquals(1.0, snap.getDouble("task_success_rate"), 1e-9);
        assertEquals((long) threads * perThread * 5,
                snap.getJSONObject("snapshot_latency_ms").getLong("total_ms"));
        assertEquals((long) threads * perThread * 7,
                snap.getJSONObject("dispatch_latency_ms").getLong("total_ms"));
        assertEquals((long) threads * perThread * 11,
                snap.getJSONObject("event_wait_latency_ms").getLong("total_ms"));
        assertEquals((long) threads * perThread * 2,
                snap.getJSONObject("verification_latency_ms").getLong("total_ms"));
        assertEquals((long) threads * perThread, snap.getJSONObject("step_stats").getLong("step_count"));
        assertEquals(RuntimeMetrics.RECENT_TASK_KEEP,
                snap.getJSONArray("recent_tasks").length());
    }

    @Test
    public void p5_threadLocalStatsDoNotLeakAcrossTasks() throws Exception {
        RuntimeMetrics.beginTask("t-a", "A", "ui_flow");
        RuntimeMetrics.recordDispatch(10);
        RuntimeMetrics.endTask("t-a", "SUCCESS");

        RuntimeMetrics.beginTask("t-b", "B", "ui_flow");
        RuntimeMetrics.recordDispatch(20);
        JSONObject summaryB = RuntimeMetrics.endTask("t-b", "SUCCESS");

        assertEquals(20L, summaryB.getLong("dispatch_latency_ms"));
        assertEquals(1L, summaryB.getLong("dispatch_count"));
        assertEquals(10L, RuntimeMetrics.taskMetrics("t-a").getLong("dispatch_latency_ms"));
    }

    @Test
    public void p5_planningGapFromStateObservationIsConsumedOnce() throws Exception {
        RuntimeMetrics.noteStateServed();
        advance(250);
        assertEquals(250L, RuntimeMetrics.planningGapMs());
        RuntimeMetrics.armPlanningFromState();
        RuntimeMetrics.beginTask("p1", "T1", "ui_flow");
        advance(10);
        JSONObject s1 = RuntimeMetrics.endTask("p1", "SUCCESS");
        assertEquals(250L, s1.getLong("planning_latency_ms"));
        assertEquals(1L, s1.getLong("model_call_count"));

        // 未武装（如技能重放）：不消耗规划样本、模型调用 0
        RuntimeMetrics.beginTask("p2", "T2", "ui_flow");
        advance(10);
        JSONObject s2 = RuntimeMetrics.endTask("p2", "SUCCESS");
        assertEquals(0L, s2.getLong("planning_latency_ms"));
        assertEquals(0L, s2.getLong("model_call_count"));
        JSONObject pl = RuntimeMetrics.snapshot().getJSONObject("planning_latency_ms");
        assertEquals(1L, pl.getLong("count"));
        assertEquals(250L, pl.getLong("total_ms"));
        assertEquals(1L, RuntimeMetrics.snapshot().getJSONObject("model_call_count").getLong("total"));
    }

    @Test
    public void p5_planningGapExpiresOutsideWindow() throws Exception {
        RuntimeMetrics.noteStateServed();
        advance(700_000);
        assertEquals(-1L, RuntimeMetrics.planningGapMs());
        RuntimeMetrics.armPlanningFromState();
        RuntimeMetrics.beginTask("p3", "T3", "ui_flow");
        RuntimeMetrics.endTask("p3", "SUCCESS");
        JSONObject pl = RuntimeMetrics.snapshot().getJSONObject("planning_latency_ms");
        assertEquals(0L, pl.getLong("count"));
        assertEquals(1L, RuntimeMetrics.snapshot().getJSONObject("model_call_count").getLong("total"));
    }

    @Test
    public void p5_earlyFailureCountsInTaskSuccessRate() throws Exception {
        RuntimeMetrics.beginTask("f1", "F1", "ui_flow");
        JSONObject s = RuntimeMetrics.endTask("f1", "INVALID_PLAN");
        assertEquals("INVALID_PLAN", s.getString("final_status"));
        RuntimeMetrics.beginTask("c1", "C1", "ui_flow");
        RuntimeMetrics.endTask("c1", "CANCELLED");
        RuntimeMetrics.beginTask("s1", "S1", "ui_flow");
        RuntimeMetrics.endTask("s1", "SUCCESS");
        JSONObject snap = RuntimeMetrics.snapshot();
        assertEquals(3L, snap.getJSONObject("task_total_latency_ms").getLong("count"));
        assertEquals(1L / 3.0, snap.getDouble("task_success_rate"), 1e-4);
        // 旧 counters 未被执行路径污染（recordTask 未被调用）
        assertEquals(0L, snap.getLong("tasks_total"));
    }

    @Test
    public void p5_recordsOutsideTaskOnlyAffectGlobalAggregates() throws Exception {
        RuntimeMetrics.recordPerception(15, 8, true);
        RuntimeMetrics.recordDispatch(9);
        RuntimeMetrics.recordEventWait(4);
        RuntimeMetrics.recordVerify(3);
        RuntimeMetrics.recordRecovery(2);
        RuntimeMetrics.recordStep(step("x", "tap", StepResult.SKIPPED, "", 0, 0));
        assertNotNull(RuntimeMetrics.endTask("no-such-trace", "SUCCESS"));
        JSONObject snap = RuntimeMetrics.snapshot();
        assertEquals(1L, snap.getJSONObject("snapshot_latency_ms").getLong("count"));
        assertEquals(1L, snap.getJSONObject("ui_tree_latency_ms").getLong("count"));
        assertEquals(1L, snap.getJSONObject("dispatch_latency_ms").getLong("count"));
        assertEquals(1L, snap.getJSONObject("event_wait_latency_ms").getLong("count"));
        assertEquals(1L, snap.getJSONObject("verification_latency_ms").getLong("count"));
        assertEquals(2L, snap.getJSONObject("recovery_count").getLong("total"));
        assertEquals(1L, snap.getJSONObject("step_stats").getLong("skipped"));
        assertEquals(0, snap.getJSONArray("recent_tasks").length());
        assertFalse(snap.has("planning_latency_ms") && snap.getJSONObject("planning_latency_ms").length() == 0);
    }

    @Test
    public void p5_stepStatsStatusAndStrategyDistribution() throws Exception {
        RuntimeMetrics.beginTask("st1", "ST1", "ui_flow");
        RuntimeMetrics.recordStep(step("s1", "click_node", StepResult.SUCCEEDED, "semantic", 10, 0));
        RuntimeMetrics.recordStep(step("s2", "input_text", StepResult.UNCERTAIN, "vision", 0, 0));
        RuntimeMetrics.recordStep(step("s3", "wait_until", StepResult.SKIPPED, "native", 0, 0));
        RuntimeMetrics.recordStep(step("s4", "tap", StepResult.FAILED, "recovery", 5, 0));
        RuntimeMetrics.recordStep(null);
        JSONObject summary = RuntimeMetrics.endTask("st1", "FAILED");
        assertEquals(4L, summary.getLong("step_count"));
        assertEquals(1L, summary.getJSONObject("step_status_counts").getLong(StepResult.SUCCEEDED));
        assertEquals(1L, summary.getJSONObject("step_status_counts").getLong(StepResult.UNCERTAIN));
        assertEquals(1L, summary.getJSONObject("step_status_counts").getLong(StepResult.SKIPPED));
        assertEquals(1L, summary.getJSONObject("step_status_counts").getLong(StepResult.FAILED));
        assertEquals(1L, summary.getJSONObject("strategy_counts").getLong("vision"));
        JSONObject ss = RuntimeMetrics.snapshot().getJSONObject("step_stats");
        assertEquals(4L, ss.getLong("step_count"));
        assertEquals(1L, ss.getLong("succeeded"));
        assertEquals(1L, ss.getLong("failed"));
        assertEquals(1L, ss.getLong("uncertain"));
        assertEquals(1L, ss.getLong("skipped"));
    }

    @Test
    public void p5_legacyMetricsRemainCompatibleAndResetClearsAll() throws Exception {
        RuntimeMetrics.incMcpCall();
        RuntimeMetrics.recordAction(20);
        RuntimeMetrics.recordWait(15);
        RuntimeMetrics.recordVerify(8);
        RuntimeMetrics.recordTask("SUCCESS", 500);
        RuntimeMetrics.recordTask("FAILED", 700);
        RuntimeMetrics.recordReplan();
        RuntimeMetrics.recordUncertain();
        RuntimeMetrics.armPlanning(100, 1);
        RuntimeMetrics.beginTask("r1", "R1", "ui_flow");
        RuntimeMetrics.recordDispatch(5);
        RuntimeMetrics.endTask("r1", "SUCCESS");

        JSONObject snap = RuntimeMetrics.snapshot();
        assertEquals(1L, snap.getLong("mcp_roundtrips"));
        assertEquals(1L, snap.getLong("action_count"));
        assertEquals(20L, snap.getLong("action_avg_ms"));
        assertEquals(15L, snap.getLong("wait_avg_ms"));
        assertEquals(8L, snap.getLong("verify_avg_ms"));
        assertEquals(2L, snap.getLong("tasks_total"));
        assertEquals(1L, snap.getLong("tasks_success"));
        assertEquals(1L, snap.getLong("tasks_failed"));
        assertEquals(0.5, snap.getDouble("success_rate"), 1e-9);
        assertEquals(500L, snap.getLong("task_p50_ms"));
        assertEquals(700L, snap.getLong("task_p90_ms"));
        assertEquals(700L, snap.getLong("task_p95_ms"));
        assertEquals(2L, snap.getLong("sample_size"));
        assertEquals(1L, snap.getLong("replan_events"));
        assertEquals(1L, snap.getLong("uncertain_actions"));

        RuntimeMetrics.reset();
        JSONObject cleared = RuntimeMetrics.snapshot();
        assertEquals(0L, cleared.getLong("mcp_roundtrips"));
        assertEquals(0L, cleared.getLong("tasks_total"));
        assertEquals(0L, cleared.getJSONObject("task_total_latency_ms").getLong("count"));
        assertEquals(0L, cleared.getJSONObject("model_call_count").getLong("total"));
        assertEquals(0L, cleared.getJSONObject("step_stats").getLong("step_count"));
        assertEquals(0, cleared.getJSONArray("recent_tasks").length());
        assertEquals(0, cleared.getJSONObject("groups").getJSONObject("by_task_type").length());
        assertTrue(RuntimeMetrics.taskMetrics("r1").length() == 0);
    }

    @Test
    public void p5_taskTypeSanitized() throws Exception {
        RuntimeMetrics.beginTask("tt1", "TT1", "  My Task!!<script>  ");
        JSONObject s = RuntimeMetrics.endTask("tt1", "SUCCESS");
        assertEquals("mytaskscript", s.getString("task_type"));
        RuntimeMetrics.beginTask("tt2", "TT2", "");
        JSONObject s2 = RuntimeMetrics.endTask("tt2", "SUCCESS");
        assertEquals("general", s2.getString("task_type"));
    }

    @Test
    public void p5_fastVerifyStillSampledWhileLegacyAvgIgnoresZero() throws Exception {
        RuntimeMetrics.recordVerify(0);
        JSONObject snap = RuntimeMetrics.snapshot();
        // P5：0ms 快速验证也计入 verification_latency_ms 样本（否则快速验证会漏统计）
        assertEquals(1L, snap.getJSONObject("verification_latency_ms").getLong("count"));
        assertEquals(0L, snap.getJSONObject("verification_latency_ms").getLong("total_ms"));
        assertEquals(0L, snap.getJSONObject("verification_latency_ms").getLong("p95_ms"));
        // 旧 verify_avg_ms 语义不变：忽略 0ms 样本
        assertFalse(snap.has("verify_avg_ms"));
        RuntimeMetrics.recordVerify(12);
        JSONObject snap2 = RuntimeMetrics.snapshot();
        assertEquals(2L, snap2.getJSONObject("verification_latency_ms").getLong("count"));
        assertEquals(12L, snap2.getJSONObject("verification_latency_ms").getLong("total_ms"));
        assertEquals(12L, snap2.getLong("verify_avg_ms"));
        assertEquals(0, RuntimeMetrics.taskMetrics("nope").length());
        assertEquals(0, RuntimeMetrics.taskMetrics(null).length());
        assertEquals(0, RuntimeMetrics.endTask(null, "SUCCESS").length());
    }
}
