package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P3：统一单调时钟 + 任务级指标上下文（MetricsContext）。
 * 覆盖：每任务独立 MetricsContext 直接记账、并发隔离、跨线程显式传递、
 * 任务结束后的迟到写入不污染结果、StepResult/TraceRecorder 单调时钟、
 * 任务书 §6.3 要求的指标输出键。
 */
public class MetricsP3Test {

    private final AtomicLong fakeClock = new AtomicLong(50_000L);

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

    // ------------------------------------------------------------ 1. 任务级直接记账 + 全量指标键

    @Test
    public void p3_taskMetricsRecordedDirectlyWithAllRequiredFields() throws Exception {
        RuntimeMetrics.armPlanning(120, 1);
        RuntimeMetrics.beginTask("trace-p3-1", "inst-p3-1", "task-p3-1", "ui_flow");
        MetricsContext ctx = MetricsContext.current();
        assertNotNull("beginTask 后必须绑定当前线程 MetricsContext", ctx);
        assertEquals("trace-p3-1", ctx.traceId);
        assertEquals("inst-p3-1", ctx.taskInstanceId);

        // 感知 / 截图 / OCR / UI Tree / 缓存：在发生时直接记入当前任务上下文
        RuntimeMetrics.recordSnapshot(30);
        RuntimeMetrics.recordSnapshot(12);
        RuntimeMetrics.recordUiTree(9);
        RuntimeMetrics.recordScreenshot();
        RuntimeMetrics.recordScreenshot();
        RuntimeMetrics.recordOcr(45);
        RuntimeMetrics.recordCache(true);
        RuntimeMetrics.recordCache(false);
        RuntimeMetrics.recordCache(false);
        // 动作 / 等待 / 验证 / 重规划 / 恢复 / 不确定副作用
        RuntimeMetrics.recordDispatch(40);
        RuntimeMetrics.recordDispatch(45);
        RuntimeMetrics.recordEventWait(80);
        RuntimeMetrics.recordVerify(25);
        RuntimeMetrics.recordReplan();
        RuntimeMetrics.recordRecovery(1);
        RuntimeMetrics.recordUncertain();
        StepResult sr = new StepResult("a1", "click_node");
        sr.status = StepResult.SUCCEEDED;
        sr.strategy = "semantic";
        sr.startedAtMonotonicMs = 10;
        sr.endedAtMonotonicMs = 60;
        sr.durationMs = 50;
        RuntimeMetrics.recordStep(sr);

        advance(500);
        JSONObject summary = RuntimeMetrics.endTask("trace-p3-1", "SUCCESS");
        assertEquals("inst-p3-1", summary.getString("task_instance_id"));
        assertEquals(500L, summary.getLong("task_total_latency_ms"));
        assertEquals(500L, summary.getLong("total_latency_ms"));
        assertEquals(120L, summary.getLong("planning_latency_ms"));
        assertEquals(1L, summary.getLong("model_call_count"));
        assertEquals(2L, summary.getLong("snapshot_count"));
        assertEquals(42L, summary.getLong("snapshot_latency_ms"));
        assertEquals(1L, summary.getLong("ui_tree_count"));
        assertEquals(9L, summary.getLong("ui_tree_latency_ms"));
        assertEquals(2L, summary.getLong("screenshot_count"));
        assertEquals(1L, summary.getLong("ocr_count"));
        assertEquals(45L, summary.getLong("ocr_latency_ms"));
        assertEquals(1L, summary.getLong("cache_hits"));
        assertEquals(2L, summary.getLong("cache_misses"));
        assertEquals(2L, summary.getLong("dispatch_count"));
        assertEquals(85L, summary.getLong("dispatch_latency_ms"));
        assertEquals(1L, summary.getLong("event_wait_count"));
        assertEquals(80L, summary.getLong("event_wait_latency_ms"));
        assertEquals(1L, summary.getLong("verification_count"));
        assertEquals(25L, summary.getLong("verification_latency_ms"));
        assertEquals(1L, summary.getLong("replan_count"));
        assertEquals(1L, summary.getLong("recovery_count"));
        assertEquals(1L, summary.getLong("uncertain_side_effect_count"));
        assertEquals(1L, summary.getLong("step_count"));
        assertEquals(50L, summary.getJSONArray("steps").getJSONObject(0).getLong("duration_ms"));

        JSONObject snap = RuntimeMetrics.snapshot();
        assertTrue("top-level 缺少 ocr_latency_ms", snap.has("ocr_latency_ms"));
        assertEquals(1L, snap.getJSONObject("ocr_latency_ms").getLong("count"));
        assertEquals(45L, snap.getJSONObject("ocr_latency_ms").getLong("total_ms"));
        assertEquals(1L, snap.getJSONObject("ocr_count").getLong("total"));
        assertEquals(2L, snap.getLong("screenshot_count"));
        JSONObject byType = snap.getJSONObject("groups").getJSONObject("by_task_type")
                .getJSONObject("ui_flow");
        assertEquals(1.0, byType.getDouble("success_rate"), 1e-9);
        assertEquals(1L, byType.getLong("tasks_total"));
    }

    // ------------------------------------------------------------ 2. 并发任务指标互不串扰

    @Test
    public void p3_concurrentTasksHaveIsolatedMetricsContexts() throws Exception {
        int threads = 6;
        int perThread = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        @SuppressWarnings("unchecked")
        final List<JSONObject>[] results = new List[threads];
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            results[tid] = new ArrayList<>();
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        String trace = "trace-c-" + tid + "-" + i;
                        String inst = "inst-c-" + tid + "-" + i;
                        RuntimeMetrics.beginTask(trace, inst, "task-c-" + tid + "-" + i, "ui_flow");
                        // 每个任务使用不同的次数/耗时段，任何串扰都会直接暴露
                        for (int n = 0; n < tid + 1; n++) {
                            RuntimeMetrics.recordSnapshot(10 + tid);
                            RuntimeMetrics.recordScreenshot();
                            RuntimeMetrics.recordOcr(20 + tid);
                        }
                        RuntimeMetrics.recordDispatch(100 + tid);
                        RuntimeMetrics.recordEventWait(200 + tid);
                        RuntimeMetrics.recordVerify(300 + tid);
                        if (tid % 2 == 0) {
                            RuntimeMetrics.recordReplan();
                        }
                        if (tid % 3 == 0) {
                            RuntimeMetrics.recordUncertain();
                        }
                        advance(1);
                        JSONObject summary = RuntimeMetrics.endTask(trace, tid == 0 ? "FAILED" : "SUCCESS");
                        synchronized (results[tid]) {
                            results[tid].add(summary);
                        }
                    }
                } catch (Throwable e) {
                    throw new RuntimeException(e);
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(30, TimeUnit.SECONDS));
        pool.shutdownNow();

        for (int tid = 0; tid < threads; tid++) {
            assertEquals(perThread, results[tid].size());
            for (JSONObject s : results[tid]) {
                assertEquals(tid + 1, s.getLong("snapshot_count"));
                assertEquals((long) (tid + 1) * (10 + tid), s.getLong("snapshot_latency_ms"));
                assertEquals(tid + 1, s.getLong("screenshot_count"));
                assertEquals(tid + 1, s.getLong("ocr_count"));
                assertEquals((long) (tid + 1) * (20 + tid), s.getLong("ocr_latency_ms"));
                assertEquals(1L, s.getLong("dispatch_count"));
                assertEquals(100 + tid, s.getLong("dispatch_latency_ms"));
                assertEquals(200 + tid, s.getLong("event_wait_latency_ms"));
                assertEquals(300 + tid, s.getLong("verification_latency_ms"));
                assertEquals(tid % 2 == 0 ? 1L : 0L, s.getLong("replan_count"));
                assertEquals(tid % 3 == 0 ? 1L : 0L, s.getLong("uncertain_side_effect_count"));
            }
        }
        assertEquals((long) threads * perThread, RuntimeMetrics.snapshot()
                .getJSONObject("task_total_latency_ms").getLong("count"));
    }

    // ------------------------------------------------------------ 3. 显式跨线程传递 + 未绑定线程不污染任务

    @Test
    public void p3_crossThreadMetricsContextPropagationIsExplicit() throws Exception {
        RuntimeMetrics.beginTask("trace-x-1", "inst-x-1", "task-x-1", "message_send");
        final MetricsContext ctx = MetricsContext.current();
        assertNotNull(ctx);

        // 显式携带上下文到工作线程（该线程的累计必须计入本任务）
        Thread worker = new Thread(() -> MetricsContext.runWith(ctx, () -> {
            RuntimeMetrics.recordSnapshot(11);
            RuntimeMetrics.recordOcr(7);
            RuntimeMetrics.recordDispatch(3);
        }));
        // 未显式传递上下文的线程：只进全局总览，不得污染任务级统计
        Thread stranger = new Thread(() -> RuntimeMetrics.recordDispatch(999));
        worker.start();
        stranger.start();
        worker.join(10_000);
        stranger.join(10_000);

        JSONObject summary = RuntimeMetrics.endTask("trace-x-1", "SUCCESS");
        assertEquals(1L, summary.getLong("snapshot_count"));
        assertEquals(11L, summary.getLong("snapshot_latency_ms"));
        assertEquals(1L, summary.getLong("ocr_count"));
        assertEquals(7L, summary.getLong("ocr_latency_ms"));
        assertEquals(1L, summary.getLong("dispatch_count"));
        assertEquals(3L, summary.getLong("dispatch_latency_ms"));
        // 全局总览仍包含未绑定线程的那次派发
        JSONObject snap = RuntimeMetrics.snapshot();
        assertEquals(2L, snap.getJSONObject("dispatch_latency_ms").getLong("count"));
    }

    // ------------------------------------------------------------ 4. 同一任务跨线程并发记账不丢更新

    @Test
    public void p3_sharedContextConcurrentRecordingIsLossless() throws Exception {
        RuntimeMetrics.beginTask("trace-shared", "inst-shared", "task-shared", "ui_flow");
        final MetricsContext ctx = MetricsContext.current();
        int threads = 4;
        int perThread = 50;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        for (int t = 0; t < threads; t++) {
            pool.submit(() -> {
                try {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        MetricsContext.runWith(ctx, () -> {
                            RuntimeMetrics.recordOcr(1);
                            RuntimeMetrics.recordDispatch(2);
                        });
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
        JSONObject summary = RuntimeMetrics.endTask("trace-shared", "SUCCESS");
        assertEquals(threads * perThread, summary.getLong("ocr_count"));
        assertEquals(threads * perThread, summary.getLong("ocr_latency_ms"));
        assertEquals(threads * perThread, summary.getLong("dispatch_count"));
        assertEquals(threads * perThread * 2L, summary.getLong("dispatch_latency_ms"));
    }

    // ------------------------------------------------------------ 5. 任务结束后迟到写入不污染

    @Test
    public void p3_lateWritesAfterTaskEndAreIgnored() throws Exception {
        RuntimeMetrics.beginTask("trace-late", "inst-late", "task-late", "ui_flow");
        final MetricsContext ctx = MetricsContext.current();
        RuntimeMetrics.recordDispatch(10);
        JSONObject summary = RuntimeMetrics.endTask("trace-late", "SUCCESS");
        assertEquals(10L, summary.getLong("dispatch_latency_ms"));
        MetricsContext.runWith(ctx, () -> RuntimeMetrics.recordDispatch(500));
        JSONObject after = RuntimeMetrics.taskMetrics("trace-late");
        assertEquals(10L, after.getLong("dispatch_latency_ms"));
        assertEquals(1L, after.getLong("dispatch_count"));
    }

    // ------------------------------------------------------------ 6. 步级单调时钟计时（不依赖墙上时钟）

    @Test
    public void p3_stepTimingUsesMonotonicClockNotWallClock() throws Exception {
        BatchExecutionContext c = new BatchExecutionContext("inst-m", "fp-m", "trace-m", 5L)
                .withDeadline(0L, fakeClock::get);
        ActionBatchExecutor.StepDriver driver = new ActionBatchExecutor.StepDriver() {
            @Override
            public ActionBatchExecutor.Flow prepareStep(BatchExecutionContext ctx, int index,
                                                        AgentModels.Action action, StepResult sr) {
                advance(10);
                return ActionBatchExecutor.Flow.CONTINUE;
            }

            @Override
            public ActionBatchExecutor.Flow dispatchStep(BatchExecutionContext ctx, int index,
                                                         AgentModels.Action action, StepResult sr) {
                advance(120);
                sr.status = StepResult.SUCCEEDED;
                return ActionBatchExecutor.Flow.CONTINUE;
            }

            @Override
            public ActionBatchExecutor.Flow verifyStep(BatchExecutionContext ctx, int index,
                                                       AgentModels.Action action, StepResult sr) {
                advance(5);
                return ActionBatchExecutor.Flow.CONTINUE;
            }

            @Override
            public boolean isSideEffectStep(BatchExecutionContext ctx, int index, AgentModels.Action action) {
                return false;
            }

            @Override
            public void onBlockedAfterFailure(BatchExecutionContext ctx, int index, AgentModels.Action action,
                                              StepResult sr, StepResult previous) {
            }

            @Override
            public void onCancelled(BatchExecutionContext ctx, int index, String phase) {
            }

            @Override
            public void onDeadline(BatchExecutionContext ctx, int index, String phase) {
            }

            @Override
            public void onStepRecorded(BatchExecutionContext ctx, int index, AgentModels.Action action,
                                       StepResult sr) {
            }
        };
        AgentModels.Action a = new AgentModels.Action();
        a.id = "a1";
        a.type = "click_node";
        new ActionBatchExecutor().execute(c, new ArrayList<>(Arrays.asList(a)), driver);
        assertEquals(1, c.stepResults.size());
        StepResult s0 = c.stepResults.get(0);
        assertEquals(50_000L, s0.startedAtMonotonicMs);
        assertEquals(50_135L, s0.endedAtMonotonicMs);
        assertEquals(135L, s0.durationMs);
        // 墙上时钟只用于展示/关联，不参与耗时计算
        assertTrue(s0.wallClockTimestamp > 0);
        assertEquals(s0.wallClockTimestamp, s0.startedAtMs);
        assertTrue(s0.endedAtMs >= s0.startedAtMs);
        JSONObject json = s0.toJson();
        assertEquals(135L, json.getLong("duration_ms"));
        assertEquals(50_000L, json.getLong("started_at_monotonic_ms"));
        assertEquals(50_135L, json.getLong("ended_at_monotonic_ms"));
        assertTrue(json.getLong("wall_clock_timestamp") > 0);
    }

    // ------------------------------------------------------------ 7. TraceRecorder 总耗时使用单调时钟

    @Test
    public void p3_traceTotalMsUsesMonotonicClock() throws Exception {
        TraceRecorder.TaskTrace tr = TraceRecorder.begin("task-tr", "goal");
        advance(300);
        TraceRecorder.finish(tr);
        JSONObject last = TraceRecorder.lastTrace();
        assertNotNull(last);
        assertEquals(300L, last.getLong("total_ms"));
        assertTrue(last.has("started_at_monotonic_ms"));
        // 墙上时钟仍保留为可读时间戳
        assertTrue(last.has("started_at"));
    }
}
