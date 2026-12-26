package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 第三轮 Stage 3（任务隔离 / 原子防重放）自动化测试：
 * TASK-001 同一计划指纹首次占位成功、重复提交被拒；
 * TASK-002 释放只能由持有该占位的任务实例执行，释放后新实例可重新占位；
 * TASK-003 过期占位可被新实例抢占；并发提交同一指纹只有一个成功。
 */
public class PlanReplayGuardTest {

    @Before
    public void setUp() throws Exception {
        PlanReplayGuard.clearAll();
    }

    @After
    public void tearDown() throws Exception {
        PlanReplayGuard.clearAll();
    }

    @Test
    public void task001_sameFingerprintSecondClaimIsDuplicate() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-1", "inst-1", "task-1", 60_000L));
        assertEquals("重复提交同一计划必须 DUPLICATE",
                PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-1", "inst-2", "task-1", 60_000L));
        assertTrue(PlanReplayGuard.isClaimed("fp-1"));

        JSONObject desc = PlanReplayGuard.describe("fp-1");
        assertEquals("inst-1", desc.optString("task_instance_id"));
        assertEquals("task-1", desc.optString("task_id"));
        assertTrue(desc.optLong("expires_at") > System.currentTimeMillis());
    }

    @Test
    public void task001_blankFingerprintIsDuplicate() throws Exception {
        assertEquals(PlanReplayGuard.DUPLICATE, PlanReplayGuard.claim("", "i", "t", 1000L));
        assertEquals(PlanReplayGuard.DUPLICATE, PlanReplayGuard.claim(null, "i", "t", 1000L));
        assertFalse(PlanReplayGuard.isClaimed(null));
    }

    @Test
    public void task002_releaseOnlyByOwningInstance() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-r", "inst-owner", "task-r", 60_000L));
        assertFalse("非持有实例不能释放占位",
                PlanReplayGuard.release("fp-r", "inst-other"));
        assertTrue(PlanReplayGuard.isClaimed("fp-r"));
        assertTrue(PlanReplayGuard.release("fp-r", "inst-owner"));
        assertFalse(PlanReplayGuard.isClaimed("fp-r"));

        assertEquals("释放后新实例可重新占位",
                PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-r", "inst-new", "task-r", 60_000L));
    }

    @Test
    public void task003_expiredClaimCanBeReclaimedByNewInstance() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-e", "inst-old", "task-e", 5L));
        Thread.sleep(25);
        assertFalse(PlanReplayGuard.isClaimed("fp-e"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-e", "inst-fresh", "task-e", 60_000L));
        assertEquals("inst-fresh", PlanReplayGuard.describe("fp-e").optString("task_instance_id"));
    }

    @Test
    public void task003_concurrentClaimsOnlyOneWinner() throws Exception {
        int n = 16;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger duplicates = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    String r = PlanReplayGuard.claim("fp-concurrent", "inst-" + idx, "task-c", 60_000L);
                    if (PlanReplayGuard.CLAIMED.equals(r)) {
                        winners.incrementAndGet();
                    } else if (PlanReplayGuard.DUPLICATE.equals(r)) {
                        duplicates.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals("并发占位只能有一个 CLAIMED", 1, winners.get());
        assertEquals(n - 1, duplicates.get());
    }
}
