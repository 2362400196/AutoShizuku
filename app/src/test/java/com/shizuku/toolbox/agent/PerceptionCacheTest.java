package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P3 感知缓存单测（纯 JVM，不依赖设备）：
 * 覆盖语义/OCR 分层命中、TTL 过期、任意无障碍事件只失效语义层不重建截图+OCR、
 * 窗口切换失效 OCR、动作失效代数（界面动作 vs 页面级动作）、任务作用域隔离、
 * 并发读写下缓存安全，以及验收计数 snapshot_count/ui_tree_count/screenshot_count/ocr_count。
 */
public class PerceptionCacheTest {

    private static final long TTL_SEM = 300;
    private static final long TTL_OCR = 1000;

    private static PerceptionCache cache() {
        return new PerceptionCache(TTL_SEM, TTL_OCR);
    }

    @Test
    public void p3_semanticHitWithinTtl() {
        PerceptionCache c = cache();
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        Object got = c.getSemantic(1299, 5, 2, 7);
        assertEquals("tree-a", got);
    }

    @Test
    public void p3_semanticExpiresAtTtl() {
        PerceptionCache c = cache();
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        assertNull("恰好在 TTL 边界失效", c.getSemantic(1300, 5, 2, 7));
        assertNull(c.getSemantic(1301, 5, 2, 7));
        // 重新写入后恢复命中
        c.putSemantic("tree-b", 1300, 5, 2, 7);
        assertEquals("tree-b", c.getSemantic(1301, 5, 2, 7));
    }

    @Test
    public void p3_semanticInvalidatedByAnyA11yEvent() {
        PerceptionCache c = cache();
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        // 任意无障碍事件（含内容变化）都会递增 stateEpoch → 语义层立即失效
        assertNull(c.getSemantic(1010, 6, 2, 7));
    }

    @Test
    public void p3_semanticInvalidatedByWindowEpochChange() {
        PerceptionCache c = cache();
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        assertNull(c.getSemantic(1010, 5, 3, 7));
    }

    @Test
    public void p3_semanticInvalidatedByActionGeneration() {
        PerceptionCache c = cache();
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        assertNull(c.getSemantic(1010, 5, 2, 8));
    }

    @Test
    public void p3_ocrLongerTtl_andNotInvalidatedByContentEvents() {
        PerceptionCache c = cache();
        c.putOcr("ocr-a", 1000, 2, 7);
        // 语义层 400ms 后已过期、内容变化事件不断递增 epoch；OCR 层仍应命中（不重复截屏+识别）
        assertNull(c.getSemantic(1400, 99, 2, 7));
        assertSame("ocr-a", c.getOcr(1400, 2, 7));
        assertSame("ocr-a", c.getOcr(1950, 2, 7));
        // OCR 层自身 TTL 到期后失效
        assertNull(c.getOcr(2000, 2, 7));
    }

    @Test
    public void p3_windowChangeInvalidatesOcr() {
        PerceptionCache c = cache();
        c.putOcr("ocr-a", 1000, 2, 7);
        assertNull("窗口切换（windowEpoch 变化）失效 OCR", c.getOcr(1100, 3, 7));
    }

    @Test
    public void p3_actionGenerationInvalidatesOcr() {
        PerceptionCache c = cache();
        c.putOcr("ocr-a", 1000, 2, 7);
        assertNull("页面级动作（OCR generation 变化）失效 OCR", c.getOcr(1100, 2, 8));
    }

    @Test
    public void p3_actionClassification_semanticVsPageLevel() {
        // 界面动作都会失效语义层
        assertTrue(PerceptionCache.mutatesUi("tap"));
        assertTrue(PerceptionCache.mutatesUi("click_node"));
        assertTrue(PerceptionCache.mutatesUi("launch_app"));
        assertTrue(PerceptionCache.mutatesUi("press_back"));
        assertTrue(PerceptionCache.mutatesUi("swipe"));
        assertTrue(PerceptionCache.mutatesUi("scroll"));
        assertTrue(PerceptionCache.mutatesUi("input_text"));
        // 只读动作不失效任何层
        assertFalse(PerceptionCache.mutatesUi("get_state"));
        assertFalse(PerceptionCache.mutatesUi("wait_until"));
        assertFalse(PerceptionCache.mutatesUi("capture_screen"));
        assertFalse(PerceptionCache.mutatesUi("verify_condition"));
        assertFalse(PerceptionCache.mutatesUi("request_confirmation"));
        assertFalse(PerceptionCache.mutatesUi((String) null));

        // 页面级动作同时失效 OCR
        assertTrue(PerceptionCache.changesPage("tap", false));
        assertTrue(PerceptionCache.changesPage("click_node", false));
        assertTrue(PerceptionCache.changesPage("launch_app", false));
        assertTrue(PerceptionCache.changesPage("press_back", false));
        assertTrue(PerceptionCache.changesPage("swipe", false));
        assertTrue(PerceptionCache.changesPage("scroll", false));
        assertTrue(PerceptionCache.changesPage("input_text", true));
        // 未提交的文本输入只改输入框内容：只失效语义层，不失效 OCR
        assertFalse(PerceptionCache.changesPage("input_text", false));
        assertFalse(PerceptionCache.changesPage("wait_until", false));
        assertFalse(PerceptionCache.changesPage((String) null, false));
    }

    @Test
    public void p3_providerInvalidateAfterAction_advancesGenerations() {
        PerceptionProvider.resetPerceptionMetricsForTest();
        long sem0 = PerceptionProvider.semanticGeneration();
        long ocr0 = PerceptionProvider.ocrGeneration();

        // 只读动作：两个代数都不变
        PerceptionProvider.invalidateAfterAction(0, "get_state", false);
        PerceptionProvider.invalidateAfterAction(0, "wait_until", false);
        assertEquals(sem0, PerceptionProvider.semanticGeneration());
        assertEquals(ocr0, PerceptionProvider.ocrGeneration());

        // 未提交的输入：只推进语义代数（OCR 层保留）
        PerceptionProvider.invalidateAfterAction(0, "input_text", false);
        assertEquals(sem0 + 1, PerceptionProvider.semanticGeneration());
        assertEquals(ocr0, PerceptionProvider.ocrGeneration());

        // 页面级动作：两个代数都推进
        PerceptionProvider.invalidateAfterAction(0, "tap", false);
        assertEquals(sem0 + 2, PerceptionProvider.semanticGeneration());
        assertEquals(ocr0 + 1, PerceptionProvider.ocrGeneration());

        PerceptionProvider.invalidateAfterAction(1, "input_text", true);
        assertEquals(sem0 + 3, PerceptionProvider.semanticGeneration());
        assertEquals(ocr0 + 2, PerceptionProvider.ocrGeneration());
    }

    @Test
    public void p3_scopeIsolation_clearsOnScopeChange() {
        PerceptionCache c = cache();
        c.setScope("task-a");
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        c.putOcr("ocr-a", 1000, 2, 7);
        assertNotNull(c.getSemantic(1010, 5, 2, 7));
        assertNotNull(c.getOcr(1010, 2, 7));

        // 切到另一个任务：两层缓存立即清空，不能跨任务复用敏感文本
        c.setScope("task-b");
        assertNull(c.getSemantic(1010, 5, 2, 7));
        assertNull(c.getOcr(1010, 2, 7));

        // 再切回原任务也不会复活旧缓存
        c.setScope("task-a");
        assertNull(c.getSemantic(1010, 5, 2, 7));
        assertNull(c.getOcr(1010, 2, 7));

        // 同一作用域内可正常写入/命中
        c.putSemantic("tree-a2", 1000, 5, 2, 7);
        assertEquals("tree-a2", c.getSemantic(1010, 5, 2, 7));
    }

    @Test
    public void p3_clearRemovesBothLayers() {
        PerceptionCache c = cache();
        c.putSemantic("tree-a", 1000, 5, 2, 7);
        c.putOcr("ocr-a", 1000, 2, 7);
        assertTrue(c.hasOcr());
        c.clear();
        assertFalse(c.hasOcr());
        assertNull(c.getSemantic(1010, 5, 2, 7));
        assertNull(c.getOcr(1010, 2, 7));
    }

    @Test
    public void p3_concurrentReadWriteIsSafe() throws Exception {
        final PerceptionCache c = cache();
        c.setScope("task-concurrent");
        final int threads = 8;
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);
        final AtomicBoolean failed = new AtomicBoolean(false);
        final AtomicInteger ops = new AtomicInteger(0);
        List<Thread> list = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            final int tid = t;
            Thread th = new Thread(() -> {
                try {
                    start.await();
                    for (int i = 0; i < 2000; i++) {
                        long gen = 7 + (i % 3);
                        if (i % 5 == 0) {
                            c.putSemantic("v-" + tid, 1000 + i, 5, 2, gen);
                        } else if (i % 7 == 0) {
                            c.putOcr("o-" + tid, 1000 + i, 2, gen);
                        } else if (i % 97 == 0) {
                            c.clear();
                        } else if (i % 13 == 0) {
                            c.setScope("scope-" + (tid % 2));
                        } else {
                            c.getSemantic(1000 + i, 5, 2, gen);
                            c.getOcr(1000 + i, 2, gen);
                            c.hasOcr();
                        }
                        ops.incrementAndGet();
                    }
                } catch (Throwable ex) {
                    failed.set(true);
                } finally {
                    done.countDown();
                }
            });
            list.add(th);
            th.start();
        }
        start.countDown();
        assertTrue(done.await(15, TimeUnit.SECONDS));
        assertFalse("并发读写不应抛异常", failed.get());
        assertEquals(threads * 2000, ops.get());

        // 并发结束后单线程写入/读取仍一致
        c.setScope("final");
        c.putSemantic("final-v", 5000, 1, 1, 1);
        c.putOcr("final-o", 5000, 1, 1);
        assertEquals("final-v", c.getSemantic(5010, 1, 1, 1));
        assertEquals("final-o", c.getOcr(5010, 1, 1));
    }

    @Test
    public void p3_metricsCountersSnapshotsAndHits() {
        PerceptionCache.resetMetricsForTest();
        assertEquals(0, PerceptionCache.counterSnapshot()[0]);
        PerceptionCache.recordSnapshot();
        PerceptionCache.recordSnapshot();
        PerceptionCache.recordUiTree();
        PerceptionCache.recordScreenshot();
        PerceptionCache.recordOcr();
        PerceptionCache.recordOcr();

        PerceptionCache c = cache();
        c.putSemantic("v", 100, 1, 1, 1);
        assertNotNull(c.getSemantic(110, 1, 1, 1)); // hit
        assertNull(c.getSemantic(110, 2, 1, 1));    // miss

        long[] snap = PerceptionCache.counterSnapshot();
        assertEquals(2, snap[0]);
        assertEquals(1, snap[1]);
        assertEquals(1, snap[2]);
        assertEquals(2, snap[3]);
        assertEquals(1, snap[4]);
        assertEquals(1, snap[5]);

        JSONObject m = PerceptionCache.metricsJson();
        assertEquals(2, m.optLong("snapshot_count"));
        assertEquals(1, m.optLong("ui_tree_count"));
        assertEquals(1, m.optLong("screenshot_count"));
        assertEquals(2, m.optLong("ocr_count"));
        assertEquals(1, m.optLong("cache_hits"));
        assertEquals(1, m.optLong("cache_misses"));
        PerceptionCache.resetMetricsForTest();
        assertEquals(0, PerceptionCache.counterSnapshot()[0]);
    }

    @Test
    public void p3_snapshotFields_copyAndJson() {
        PerceptionProvider.Snapshot s = new PerceptionProvider.Snapshot();
        // 默认值：未采集时 source=none / completeness=light / capturedAt=0
        assertEquals("none", s.source);
        assertEquals("light", s.completeness);
        assertEquals(0L, s.capturedAt);

        s.stateVersion = 12;
        s.capturedAt = 123456L;
        s.source = "a11y";
        s.completeness = "tree";
        s.foregroundPackage = "com.android.settings";
        s.visibleTexts.add("设置");
        s.nodeCount = 8;

        PerceptionProvider.Snapshot c = s.copy();
        assertEquals(123456L, c.capturedAt);
        assertEquals("a11y", c.source);
        assertEquals("tree", c.completeness);
        assertEquals(12, c.stateVersion);
        c.source = "ocr";
        c.completeness = "ocr";
        c.visibleTexts.add("篡改");
        // 修改副本不影响原快照
        assertEquals("a11y", s.source);
        assertEquals("tree", s.completeness);
        assertEquals(1, s.visibleTexts.size());

        assertNotNull(s.toJson());
        JSONObject j = s.toJson();
        assertTrue(j.has("captured_at"));
        assertEquals(123456L, j.optLong("captured_at"));
        assertEquals("a11y", j.optString("source"));
        assertEquals("tree", j.optString("completeness"));
    }
}
