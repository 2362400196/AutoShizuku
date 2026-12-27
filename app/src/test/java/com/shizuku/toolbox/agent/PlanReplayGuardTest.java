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

    // ------------------------------------------------------------ P0 生命周期：状态机与释放边界

    @Test
    public void p0_releaseIfOwnedRejectsNonOwnerAndDispatched() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p0-a", "inst-owner", "task-p0", 60_000L));
        assertFalse("非 owner 不能 releaseIfOwned",
                PlanReplayGuard.releaseIfOwned("fp-p0-a", "inst-other"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-p0-a"));

        // 设备忙等未派发退出：owner 可安全释放，释放后允许原样重提
        assertTrue(PlanReplayGuard.releaseIfOwned("fp-p0-a", "inst-owner"));
        assertFalse(PlanReplayGuard.isClaimed("fp-p0-a"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p0-a", "inst-retry", "task-p0", 60_000L));

        // 已派发动作：owner 也不能普通释放，占位继续阻止重放
        assertTrue(PlanReplayGuard.markDispatched("fp-p0-a", "inst-retry"));
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-p0-a"));
        assertFalse("已派发动作的计划不能靠释放重跑",
                PlanReplayGuard.releaseIfOwned("fp-p0-a", "inst-retry"));
        assertTrue(PlanReplayGuard.isClaimed("fp-p0-a"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p0-a", "inst-third", "task-p0", 60_000L));
    }

    @Test
    public void p0_stateTransitionsOnlyByOwner() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p0-b", "inst-1", "task-p0b", 60_000L));
        // 非 owner 不能迁移状态
        assertFalse(PlanReplayGuard.markDispatched("fp-p0-b", "inst-2"));
        assertFalse(PlanReplayGuard.markCompleted("fp-p0-b", "inst-2"));
        assertFalse(PlanReplayGuard.markUncertain("fp-p0-b", "inst-2"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-p0-b"));

        // CLAIMED → DISPATCHED（幂等）→ COMPLETED（幂等）
        assertTrue(PlanReplayGuard.markDispatched("fp-p0-b", "inst-1"));
        assertTrue(PlanReplayGuard.markDispatched("fp-p0-b", "inst-1"));
        JSONObject d1 = PlanReplayGuard.describe("fp-p0-b");
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, d1.optString("state"));
        assertTrue(d1.optLong("dispatched_at") > 0);
        assertFalse(d1.has("completed_at"));

        assertTrue(PlanReplayGuard.markCompleted("fp-p0-b", "inst-1"));
        assertTrue(PlanReplayGuard.markCompleted("fp-p0-b", "inst-1"));
        JSONObject d2 = PlanReplayGuard.describe("fp-p0-b");
        assertEquals(PlanReplayGuard.STATE_COMPLETED, d2.optString("state"));
        assertTrue(d2.optLong("completed_at") > 0);
        // COMPLETED 不可降级回 DISPATCHED/UNCERTAIN，也不可释放
        assertFalse(PlanReplayGuard.markDispatched("fp-p0-b", "inst-1"));
        assertFalse(PlanReplayGuard.markUncertain("fp-p0-b", "inst-1"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p0-b", "inst-1"));
        assertEquals(PlanReplayGuard.STATE_COMPLETED, PlanReplayGuard.stateOf("fp-p0-b"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p0-b", "inst-9", "task-p0b", 60_000L));
    }

    @Test
    public void p0_uncertainIsStickyAndBlocksReplay() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p0-c", "inst-u", "task-p0c", 60_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p0-c", "inst-u"));
        // 派发抛异常：标 UNCERTAIN（幂等），不允许释放，不允许再次 claim
        assertTrue(PlanReplayGuard.markUncertain("fp-p0-c", "inst-u"));
        assertTrue(PlanReplayGuard.markUncertain("fp-p0-c", "inst-u"));
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p0-c"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p0-c", "inst-u"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p0-c", "inst-v", "task-p0c", 60_000L));
        // UNCERTAIN 仍可被 owner 在后续确认成功后标为 COMPLETED
        assertTrue(PlanReplayGuard.markCompleted("fp-p0-c", "inst-u"));
        assertEquals(PlanReplayGuard.STATE_COMPLETED, PlanReplayGuard.stateOf("fp-p0-c"));
    }

    @Test
    public void p0_expiredClaimCannotBeMarkedOrReleased() throws Exception {
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p0-e", "inst-old", "task-p0e", 5L));
        Thread.sleep(25);
        assertFalse(PlanReplayGuard.markDispatched("fp-p0-e", "inst-old"));
        assertFalse(PlanReplayGuard.markCompleted("fp-p0-e", "inst-old"));
        assertFalse(PlanReplayGuard.markUncertain("fp-p0-e", "inst-old"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p0-e", "inst-old"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED,
                PlanReplayGuard.claim("fp-p0-e", "inst-new", "task-p0e", 60_000L));
        // 旧 owner 不能迁移新占位
        assertFalse(PlanReplayGuard.markDispatched("fp-p0-e", "inst-old"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p0-e", "inst-old"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-p0-e"));
    }

    @Test
    public void p0_concurrentReleaseAndMarkDispatchedMutex() throws Exception {
        // 同一占位上 releaseIfOwned 与 markDispatched 互斥：要么释放成功且未 DISPATCHED，要么 DISPATCHED 且未释放
        int rounds = 200;
        for (int r = 0; r < rounds; r++) {
            String fp = "fp-p0-race-" + r;
            PlanReplayGuard.clearAll();
            assertEquals(PlanReplayGuard.CLAIMED,
                    PlanReplayGuard.claim(fp, "inst-r", "task-r", 60_000L));
            final boolean[] released = {false};
            final boolean[] dispatched = {false};
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(2);
            Thread t1 = new Thread(() -> {
                try {
                    start.await();
                    released[0] = PlanReplayGuard.releaseIfOwned(fp, "inst-r");
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
            Thread t2 = new Thread(() -> {
                try {
                    start.await();
                    dispatched[0] = PlanReplayGuard.markDispatched(fp, "inst-r");
                } catch (InterruptedException ignored) {
                } finally {
                    done.countDown();
                }
            });
            t1.start();
            t2.start();
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertFalse("释放成功与已派发不能同时成立", released[0] && dispatched[0]);
            assertTrue("两者必须恰有一个成功", released[0] ^ dispatched[0]);
            if (released[0]) {
                assertFalse(PlanReplayGuard.isClaimed(fp));
            } else {
                assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf(fp));
            }
        }
    }

    @Test
    public void p0_expiryRaceWithConcurrentClaimAndMark() throws Exception {
        // TTL 过期瞬间并发：旧 owner 的 mark/release 与新实例的 claim 无竞态：
        // 新实例只能有一个 claim 成功，且最终占位归属该新实例、状态 CLAIMED
        int n = 8;
        for (int round = 0; round < 30; round++) {
            String fp = "fp-p0-exp-" + round;
            PlanReplayGuard.clearAll();
            assertEquals(PlanReplayGuard.CLAIMED,
                    PlanReplayGuard.claim(fp, "inst-old", "task-x", 5L));
            Thread.sleep(12);
            ExecutorService pool = Executors.newFixedThreadPool(n * 2);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(n * 2);
            AtomicInteger winners = new AtomicInteger();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        String r = PlanReplayGuard.claim(fp, "inst-new-" + idx, "task-x", 60_000L);
                        if (PlanReplayGuard.CLAIMED.equals(r)) {
                            winners.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                });
                pool.submit(() -> {
                    try {
                        start.await();
                        PlanReplayGuard.markDispatched(fp, "inst-old");
                        PlanReplayGuard.releaseIfOwned(fp, "inst-old");
                        PlanReplayGuard.markUncertain(fp, "inst-old");
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            pool.shutdownNow();
            assertEquals("过期后并发 claim 只能有一个成功", 1, winners.get());
            JSONObject d = PlanReplayGuard.describe(fp);
            assertTrue("最终占位应归属新实例",
                    d.optString("task_instance_id").startsWith("inst-new-"));
            assertEquals(PlanReplayGuard.STATE_CLAIMED, d.optString("state"));
        }
    }
}
