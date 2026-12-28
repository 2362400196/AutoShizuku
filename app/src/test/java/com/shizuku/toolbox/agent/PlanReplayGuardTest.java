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
import java.util.concurrent.atomic.AtomicLong;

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
        PlanReplayGuard.resetCapacityForTest();
        PlanReplayGuard.resetTimingsForTest();
        PlanReplayGuard.resetClockForTest();
    }

    @After
    public void tearDown() throws Exception {
        PlanReplayGuard.clearAll();
        PlanReplayGuard.resetCapacityForTest();
        PlanReplayGuard.resetTimingsForTest();
        PlanReplayGuard.resetClockForTest();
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

    // ------------------------------------------------------------ P0 容量与活跃记录保护（7 项必增）

    @Test
    public void p0_capacityFullProtectsActiveDispatchedUncertainCompleted() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(3);
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-cap-a", "inst-a", "task-a", 60_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-cap-a", "inst-a"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-cap-b", "inst-b", "task-b", 60_000L));
        assertTrue(PlanReplayGuard.markUncertain("fp-cap-b", "inst-b"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-cap-c", "inst-c", "task-c", 60_000L));
        assertTrue(PlanReplayGuard.markCompleted("fp-cap-c", "inst-c"));

        assertEquals("容量满时新 claim 必须明确返回 CAPACITY_EXCEEDED",
                PlanReplayGuard.CAPACITY_EXCEEDED,
                PlanReplayGuard.claim("fp-cap-d", "inst-d", "task-d", 60_000L));

        // 活跃记录一个都不能被淘汰或改状态
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-cap-a"));
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-cap-b"));
        assertEquals(PlanReplayGuard.STATE_COMPLETED, PlanReplayGuard.stateOf("fp-cap-c"));
        assertTrue(PlanReplayGuard.isClaimed("fp-cap-a"));
        assertTrue(PlanReplayGuard.isClaimed("fp-cap-b"));
        assertTrue(PlanReplayGuard.isClaimed("fp-cap-c"));
        assertEquals("inst-a", PlanReplayGuard.describe("fp-cap-a").optString("task_instance_id"));
        assertEquals("inst-b", PlanReplayGuard.describe("fp-cap-b").optString("task_instance_id"));
        assertEquals("inst-c", PlanReplayGuard.describe("fp-cap-c").optString("task_instance_id"));
        assertEquals("未成功占位的新指纹不应被登记", "", PlanReplayGuard.stateOf("fp-cap-d"));
        assertEquals(3, PlanReplayGuard.size());
    }

    @Test
    public void p0_expiredPurgedThenNewClaimSucceeds() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(2);
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-exp-1", "inst-1", "task-1", 10L));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-exp-2", "inst-2", "task-2", 60_000L));
        Thread.sleep(40);
        // 只清理过期记录（fp-exp-1），新指纹获得释放出的容量
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-exp-3", "inst-3", "task-3", 60_000L));
        assertEquals("过期记录应被清理", "", PlanReplayGuard.stateOf("fp-exp-1"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-exp-2"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-exp-3"));
        assertEquals(2, PlanReplayGuard.size());
    }

    @Test
    public void p0_activeFullNewClaimReturnsCapacityExceededWhileExistingGetsDuplicate() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(2);
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-full-1", "inst-1", "task-1", 60_000L));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-full-2", "inst-2", "task-2", 60_000L));
        // 新指纹：活跃占满 → 明确容量错误
        assertEquals(PlanReplayGuard.CAPACITY_EXCEEDED,
                PlanReplayGuard.claim("fp-full-3", "inst-3", "task-3", 60_000L));
        // 已存在的活跃指纹：仍按重复处理（不因容量满误报容量错误）
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-full-1", "inst-x", "task-1", 60_000L));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-full-1"));
        assertEquals(2, PlanReplayGuard.size());
    }

    @Test
    public void p0_oldOwnerReleaseAndMarkDoNotAffectNewOwner() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(8);
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-owner", "inst-old", "task-owner", 10L));
        Thread.sleep(40);
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-owner", "inst-new", "task-owner", 60_000L));
        // 旧 owner 的任何操作都不影响新 owner 的占位
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-owner", "inst-old"));
        assertFalse(PlanReplayGuard.markDispatched("fp-owner", "inst-old"));
        assertFalse(PlanReplayGuard.markCompleted("fp-owner", "inst-old"));
        assertFalse(PlanReplayGuard.markUncertain("fp-owner", "inst-old"));
        assertEquals("inst-new", PlanReplayGuard.describe("fp-owner").optString("task_instance_id"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-owner"));
        assertTrue(PlanReplayGuard.isClaimed("fp-owner"));

        // 新 owner 正常迁移后，旧 owner 仍无法释放/迁移
        assertTrue(PlanReplayGuard.markDispatched("fp-owner", "inst-new"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-owner", "inst-old"));
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-owner"));
    }

    @Test
    public void p0_concurrentClaimSameFingerprintOnlyOneSucceeds() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(32);
        int n = 24;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger duplicates = new AtomicInteger();
        AtomicInteger others = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    String r = PlanReplayGuard.claim("fp-cap-concurrent", "inst-" + idx, "task-cc", 60_000L);
                    if (PlanReplayGuard.CLAIMED.equals(r)) {
                        winners.incrementAndGet();
                    } else if (PlanReplayGuard.DUPLICATE.equals(r)) {
                        duplicates.incrementAndGet();
                    } else {
                        others.incrementAndGet();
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
        assertEquals("并发 claim 同一指纹只能有一个成功", 1, winners.get());
        assertEquals(n - 1, duplicates.get());
        assertEquals("不应出现容量错误或其它返回值", 0, others.get());
        assertEquals(1, PlanReplayGuard.size());
    }

    @Test
    public void p0_illegalStateTransitionsRejected() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(8);
        // CLAIMED → DISPATCHED → COMPLETED 后禁止回退/降级
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-tr-a", "inst-a", "task-a", 60_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-tr-a", "inst-a"));
        assertTrue(PlanReplayGuard.markCompleted("fp-tr-a", "inst-a"));
        assertFalse("COMPLETED 不可回退 DISPATCHED/UNCERTAIN",
                PlanReplayGuard.markDispatched("fp-tr-a", "inst-a"));
        assertFalse("COMPLETED 不可标记 UNCERTAIN",
                PlanReplayGuard.markUncertain("fp-tr-a", "inst-a"));
        assertFalse("COMPLETED 不可释放", PlanReplayGuard.releaseIfOwned("fp-tr-a", "inst-a"));
        assertEquals(PlanReplayGuard.STATE_COMPLETED, PlanReplayGuard.stateOf("fp-tr-a"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-tr-a", "inst-a", "task-a", 60_000L));

        // UNCERTAIN 不可回退 DISPATCHED/CLAIMED，不可释放
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-tr-b", "inst-b", "task-b", 60_000L));
        assertTrue(PlanReplayGuard.markUncertain("fp-tr-b", "inst-b"));
        assertFalse("UNCERTAIN 不可回退 DISPATCHED",
                PlanReplayGuard.markDispatched("fp-tr-b", "inst-b"));
        assertFalse("UNCERTAIN 不可释放", PlanReplayGuard.releaseIfOwned("fp-tr-b", "inst-b"));
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-tr-b"));

        // 过期占位被标记/释放时自动移除而非回退 CLAIMED
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-tr-c", "inst-c", "task-c", 10L));
        Thread.sleep(40);
        assertFalse(PlanReplayGuard.markDispatched("fp-tr-c", "inst-c"));
        assertFalse(PlanReplayGuard.markCompleted("fp-tr-c", "inst-c"));
        assertFalse(PlanReplayGuard.markUncertain("fp-tr-c", "inst-c"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-tr-c", "inst-c"));
        assertEquals("过期记录不得存在", "", PlanReplayGuard.stateOf("fp-tr-c"));
    }

    @Test
    public void p0_concurrentCapacityNeverEvictsActiveOrExceedsLimit() throws Exception {
        PlanReplayGuard.setMaxEntriesForTest(4);
        // 预置 4 条活跃记录（DISPATCHED / UNCERTAIN / COMPLETED / CLAIMED）
        assertEquals(PlanReplayGuard.CLAIMED, PlanReplayGuard.claim("fp-act-0", "i0", "t0", 60_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-act-0", "i0"));
        assertEquals(PlanReplayGuard.CLAIMED, PlanReplayGuard.claim("fp-act-1", "i1", "t1", 60_000L));
        assertTrue(PlanReplayGuard.markUncertain("fp-act-1", "i1"));
        assertEquals(PlanReplayGuard.CLAIMED, PlanReplayGuard.claim("fp-act-2", "i2", "t2", 60_000L));
        assertTrue(PlanReplayGuard.markCompleted("fp-act-2", "i2"));
        assertEquals(PlanReplayGuard.CLAIMED, PlanReplayGuard.claim("fp-act-3", "i3", "t3", 60_000L));

        int n = 24;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger capacityErrors = new AtomicInteger();
        AtomicInteger claimed = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    String r = PlanReplayGuard.claim("fp-new-" + idx, "in-" + idx, "tn-" + idx, 60_000L);
                    if (PlanReplayGuard.CAPACITY_EXCEEDED.equals(r)) {
                        capacityErrors.incrementAndGet();
                    } else if (PlanReplayGuard.CLAIMED.equals(r)) {
                        claimed.incrementAndGet();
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
        assertEquals("容量满时所有新 claim 必须失败", 0, claimed.get());
        assertEquals(n, capacityErrors.get());
        assertEquals("容量不得被突破", 4, PlanReplayGuard.size());
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-act-0"));
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-act-1"));
        assertEquals(PlanReplayGuard.STATE_COMPLETED, PlanReplayGuard.stateOf("fp-act-2"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-act-3"));

        // 过期释放一个槽位后，并发新 claim 只有一个能拿到这个槽位，其余容量错误，活跃记录不受影响
        PlanReplayGuard.clearAll();
        PlanReplayGuard.setMaxEntriesForTest(2);
        assertEquals(PlanReplayGuard.CLAIMED, PlanReplayGuard.claim("fp-keep", "ik", "tk", 60_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-keep", "ik"));
        assertEquals(PlanReplayGuard.CLAIMED, PlanReplayGuard.claim("fp-exp", "ie", "te", 10L));
        Thread.sleep(40);
        int m = 12;
        ExecutorService pool2 = Executors.newFixedThreadPool(m);
        CountDownLatch start2 = new CountDownLatch(1);
        CountDownLatch done2 = new CountDownLatch(m);
        AtomicInteger winners2 = new AtomicInteger();
        AtomicInteger cap2 = new AtomicInteger();
        for (int i = 0; i < m; i++) {
            final int idx = i;
            pool2.submit(() -> {
                try {
                    start2.await();
                    String r = PlanReplayGuard.claim("fp-race-" + idx, "ir-" + idx, "tr-" + idx, 60_000L);
                    if (PlanReplayGuard.CLAIMED.equals(r)) {
                        winners2.incrementAndGet();
                    } else if (PlanReplayGuard.CAPACITY_EXCEEDED.equals(r)) {
                        cap2.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    done2.countDown();
                }
            });
        }
        start2.countDown();
        assertTrue(done2.await(5, TimeUnit.SECONDS));
        pool2.shutdownNow();
        assertEquals("仅一个过期槽位被释放，只能有一个新 claim 成功", 1, winners2.get());
        assertEquals(m - 1, cap2.get());
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-keep"));
        assertTrue(PlanReplayGuard.isClaimed("fp-keep"));
        assertTrue(PlanReplayGuard.size() <= 2);
    }

    // ------------------------------------------------------------ P0-2 分阶段 TTL：claim TTL / 执行租约 / 保留期

    @Test
    public void p0_2_dispatchedSurvivesInitialClaimTtl_andBlocksReplay() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(60_000L, 300_000L, 60_000L, 120_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-a", "inst-a", "task-a", 1_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-a", "inst-a"));
        // 越过初始 claim TTL（1s），但仍在执行租约（60s）内
        clock.addAndGet(5_000L);
        assertEquals("DISPATCHED 不得因初始 claim TTL 到期而释放",
                PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-p02-a"));
        assertTrue(PlanReplayGuard.isClaimed("fp-p02-a"));
        assertEquals("跨初始 claim TTL 仍阻止相同 fingerprint 重放",
                PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p02-a", "inst-b", "task-a", 60_000L));

        JSONObject d = PlanReplayGuard.describe("fp-p02-a");
        assertEquals("inst-a", d.optString("task_instance_id"));
        assertEquals(1_001_000L, d.optLong("claim_expires_at"));
        assertTrue("执行租约到期时间应独立于 claim TTL",
                d.optLong("lease_expires_at") > 1_000_000L + 1_000L);
        assertTrue("最大执行生命周期应晚于执行租约",
                d.optLong("max_execution_at") > d.optLong("lease_expires_at"));
    }

    @Test
    public void p0_2_renewLeaseOnlyByCurrentOwner() {
        AtomicLong clock = new AtomicLong(2_000_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(10_000L, 60_000L, 60_000L, 120_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-b", "inst-a", "task-b", 5_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-b", "inst-a"));
        long lease0 = PlanReplayGuard.describe("fp-p02-b").optLong("lease_expires_at");

        clock.addAndGet(6_000L);
        assertFalse("非 owner 不能续租", PlanReplayGuard.renewLease("fp-p02-b", "inst-other"));
        assertEquals("非 owner 续租不得改动租约",
                lease0, PlanReplayGuard.describe("fp-p02-b").optLong("lease_expires_at"));

        assertTrue("当前 owner 可续租", PlanReplayGuard.renewLease("fp-p02-b", "inst-a"));
        long lease1 = PlanReplayGuard.describe("fp-p02-b").optLong("lease_expires_at");
        assertTrue("续租后租约应延后", lease1 > lease0);
        assertEquals(1, PlanReplayGuard.describe("fp-p02-b").optLong("lease_renewals"));

        // 越过原租约到期时间（2_010_000）但未到新租约（2_016_000）
        clock.set(2_015_000L);
        assertEquals("续租后在原租约到期后仍保持 DISPATCHED",
                PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-p02-b"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p02-b", "inst-b", "task-b", 10_000L));
    }

    @Test
    public void p0_2_leaseExpiryTransitionsToDiagnosableUncertain_notDeleted() {
        AtomicLong clock = new AtomicLong(3_000_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(10_000L, 60_000L, 60_000L, 30_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-c", "inst-a", "task-c", 5_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-c", "inst-a"));

        clock.set(3_010_000L); // 租约到期：不得静默删除，应先转为可诊断 UNCERTAIN
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p02-c"));
        JSONObject d = PlanReplayGuard.describe("fp-p02-c");
        assertEquals("execution_lease_expired", d.optString("uncertain_reason"));
        assertEquals(3_010_000L, d.optLong("uncertain_at"));
        assertEquals(3_040_000L, d.optLong("uncertain_expires_at"));
        assertTrue("保留派发时间以便诊断", d.optLong("dispatched_at") > 0);
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p02-c", "inst-b", "task-c", 60_000L));
        assertFalse(PlanReplayGuard.renewLease("fp-p02-c", "inst-a"));
        assertFalse(PlanReplayGuard.markDispatched("fp-p02-c", "inst-a"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p02-c", "inst-a"));

        // 保留期从进入 UNCERTAIN 时间起算（3_010_000 + 30_000）
        clock.set(3_039_999L);
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p02-c"));
        clock.set(3_040_000L);
        assertEquals("保留期到期后才清理", "", PlanReplayGuard.stateOf("fp-p02-c"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-c", "inst-c", "task-c", 5_000L));
    }

    @Test
    public void p0_2_maxExecutionLifetimeExceededTransitionsToUncertain() {
        AtomicLong clock = new AtomicLong(4_000_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(3_000L, 5_000L, 60_000L, 20_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-d", "inst-a", "task-d", 1_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-d", "inst-a"));
        clock.set(4_002_000L);
        assertTrue(PlanReplayGuard.renewLease("fp-p02-d", "inst-a"));
        clock.set(4_004_000L);
        assertTrue(PlanReplayGuard.renewLease("fp-p02-d", "inst-a"));
        clock.set(4_005_000L); // == maxExecutionAt

        assertFalse("超过最大执行生命周期，续租必须拒绝", PlanReplayGuard.renewLease("fp-p02-d", "inst-a"));
        JSONObject d = PlanReplayGuard.describe("fp-p02-d");
        assertEquals("先转为可诊断 UNCERTAIN 而非静默删除",
                PlanReplayGuard.STATE_UNCERTAIN, d.optString("state"));
        assertEquals("execution_lifetime_exceeded", d.optString("uncertain_reason"));
        assertEquals(4_005_000L, d.optLong("uncertain_at"));
        assertEquals(4_025_000L, d.optLong("uncertain_expires_at"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p02-d", "inst-b", "task-d", 5_000L));
        assertEquals("清理只按 UNCERTAIN 保留策略执行，不得删除保留期内记录",
                0, PlanReplayGuard.purgeExpired(4_005_000L));
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p02-d"));

        // 不由 renew 触发、由 sweep 触发同样先转 UNCERTAIN（最大生命周期优先于租约过期原因）
        PlanReplayGuard.clearAll();
        clock.set(5_000_000L);
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-d2", "inst-e", "task-d2", 1_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-d2", "inst-e"));
        clock.set(5_006_000L); // > maxExecutionAt 5_005_000，也 > leaseExpiresAt 5_003_000
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p02-d2"));
        assertEquals("execution_lifetime_exceeded",
                PlanReplayGuard.describe("fp-p02-d2").optString("uncertain_reason"));
    }

    @Test
    public void p0_2_uncertainRetentionStartsAtEnteringUncertain_notAtClaim() {
        AtomicLong clock = new AtomicLong(10_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(60_000L, 300_000L, 60_000L, 30_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-e", "inst-u", "task-e", 1_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-e", "inst-u"));
        clock.set(12_000L); // 初始 claim TTL（11_000）早已过期，但执行租约有效
        assertTrue(PlanReplayGuard.markUncertain("fp-p02-e", "inst-u"));
        JSONObject d = PlanReplayGuard.describe("fp-p02-e");
        assertEquals("保留期从进入 UNCERTAIN 时起算",
                12_000L, d.optLong("uncertain_at"));
        assertEquals(12_000L + 30_000L, d.optLong("uncertain_expires_at"));

        // 幂等重复标记不得延长保留期
        clock.set(30_000L);
        assertTrue(PlanReplayGuard.markUncertain("fp-p02-e", "inst-u"));
        assertEquals(42_000L, PlanReplayGuard.describe("fp-p02-e").optLong("uncertain_expires_at"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p02-e", "inst-x", "task-e", 1_000L));

        clock.set(41_999L);
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p02-e"));
        clock.set(42_000L);
        assertEquals("", PlanReplayGuard.stateOf("fp-p02-e"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-e", "inst-x", "task-e", 1_000L));
    }

    @Test
    public void p0_2_completedRetentionStartsAtCompletionTime_notAtClaim() {
        AtomicLong clock = new AtomicLong(50_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(20_000L, 500_000L, 10_000L, 30_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-f", "inst-c", "task-f", 1_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-f", "inst-c"));
        clock.set(60_000L);
        assertTrue(PlanReplayGuard.markCompleted("fp-p02-f", "inst-c"));
        JSONObject d = PlanReplayGuard.describe("fp-p02-f");
        assertEquals(60_000L, d.optLong("completed_at"));
        assertEquals(70_000L, d.optLong("replay_retention_expires_at"));
        // 幂等 markCompleted 不延长保留期
        clock.set(65_000L);
        assertTrue(PlanReplayGuard.markCompleted("fp-p02-f", "inst-c"));
        assertEquals(70_000L, PlanReplayGuard.describe("fp-p02-f").optLong("replay_retention_expires_at"));

        clock.set(69_999L);
        assertEquals(PlanReplayGuard.STATE_COMPLETED, PlanReplayGuard.stateOf("fp-p02-f"));
        assertEquals(PlanReplayGuard.DUPLICATE,
                PlanReplayGuard.claim("fp-p02-f", "inst-x", "task-f", 1_000L));
        clock.set(70_000L);
        assertEquals("", PlanReplayGuard.stateOf("fp-p02-f"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-f", "inst-x", "task-f", 1_000L));
    }

    @Test
    public void p0_2_oldOwnerCannotReleaseRenewOrOverwriteNewOwnerRecord() {
        AtomicLong clock = new AtomicLong(1_000_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(60_000L, 300_000L, 60_000L, 120_000L);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-g", "inst-old", "task-g", 1_000L));
        clock.addAndGet(1_000L); // 旧 CLAIMED 占位 claim TTL 到期
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-g", "inst-new", "task-g", 60_000L));

        assertFalse(PlanReplayGuard.renewLease("fp-p02-g", "inst-old"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p02-g", "inst-old"));
        assertFalse(PlanReplayGuard.markDispatched("fp-p02-g", "inst-old"));
        assertFalse(PlanReplayGuard.markCompleted("fp-p02-g", "inst-old"));
        assertFalse(PlanReplayGuard.markUncertain("fp-p02-g", "inst-old"));
        assertEquals("inst-new", PlanReplayGuard.describe("fp-p02-g").optString("task_instance_id"));
        assertEquals(PlanReplayGuard.STATE_CLAIMED, PlanReplayGuard.stateOf("fp-p02-g"));

        assertTrue(PlanReplayGuard.markDispatched("fp-p02-g", "inst-new"));
        assertFalse(PlanReplayGuard.renewLease("fp-p02-g", "inst-old"));
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p02-g", "inst-old"));
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-p02-g"));
        assertEquals("inst-new", PlanReplayGuard.describe("fp-p02-g").optString("task_instance_id"));
    }

    @Test
    public void p0_2_capacityProtectsActiveDispatchedAndUncertainAfterClaimTtlExpiry() {
        AtomicLong clock = new AtomicLong(1_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(100_000L, 500_000L, 60_000L, 60_000L);
        PlanReplayGuard.setMaxEntriesForTest(2);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-hd", "inst-d", "task-h", 100L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-hd", "inst-d"));
        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-hu", "inst-u", "task-h", 100L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-hu", "inst-u"));
        assertTrue(PlanReplayGuard.markUncertain("fp-p02-hu", "inst-u"));

        clock.set(2_000L); // 两条记录的初始 claim TTL 均已过期，但 DISPATCHED/UNCERTAIN 仍活跃
        assertEquals("活跃记录占满容量时新 claim 返回明确容量错误，不淘汰活跃记录",
                PlanReplayGuard.CAPACITY_EXCEEDED,
                PlanReplayGuard.claim("fp-p02-hn", "inst-n", "task-n", 1_000L));
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, PlanReplayGuard.stateOf("fp-p02-hd"));
        assertEquals(PlanReplayGuard.STATE_UNCERTAIN, PlanReplayGuard.stateOf("fp-p02-hu"));
        assertEquals("inst-d", PlanReplayGuard.describe("fp-p02-hd").optString("task_instance_id"));
        assertEquals("inst-u", PlanReplayGuard.describe("fp-p02-hu").optString("task_instance_id"));
        assertEquals(2, PlanReplayGuard.size());
        assertEquals("", PlanReplayGuard.stateOf("fp-p02-hn"));
    }

    @Test
    public void p0_2_concurrentClaimRenewCleanupNoDuplicateOwner() throws Exception {
        AtomicLong clock = new AtomicLong(100_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(60_000L, 300_000L, 60_000L, 120_000L);
        PlanReplayGuard.setMaxEntriesForTest(32);

        assertEquals(PlanReplayGuard.CLAIMED,
                PlanReplayGuard.claim("fp-p02-conc", "inst-owner", "task-conc", 5_000L));
        assertTrue(PlanReplayGuard.markDispatched("fp-p02-conc", "inst-owner"));

        int n = 24;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger claimWins = new AtomicInteger();
        AtomicInteger claimDup = new AtomicInteger();
        AtomicInteger renewOtherOk = new AtomicInteger();
        AtomicInteger renewOwnerFail = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            final int idx = i;
            pool.submit(() -> {
                try {
                    start.await();
                    if (idx % 4 == 0) {
                        String r = PlanReplayGuard.claim("fp-p02-conc",
                                "inst-claim-" + idx, "task-conc", 5_000L);
                        if (PlanReplayGuard.CLAIMED.equals(r)) {
                            claimWins.incrementAndGet();
                        } else if (PlanReplayGuard.DUPLICATE.equals(r)) {
                            claimDup.incrementAndGet();
                        }
                    } else if (idx % 4 == 1) {
                        if (PlanReplayGuard.renewLease("fp-p02-conc", "inst-other-" + idx)) {
                            renewOtherOk.incrementAndGet();
                        }
                    } else if (idx % 4 == 2) {
                        if (!PlanReplayGuard.renewLease("fp-p02-conc", "inst-owner")) {
                            renewOwnerFail.incrementAndGet();
                        }
                    } else {
                        PlanReplayGuard.purgeExpired(clock.get());
                        PlanReplayGuard.stateOf("fp-p02-conc");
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

        assertEquals("活跃记录不允许被并发 claim 抢占", 0, claimWins.get());
        assertEquals(6, claimDup.get());
        assertEquals("非 owner 并发续租不得成功", 0, renewOtherOk.get());
        assertEquals("owner 续租不应失败", 0, renewOwnerFail.get());
        JSONObject d = PlanReplayGuard.describe("fp-p02-conc");
        assertEquals("inst-owner", d.optString("task_instance_id"));
        assertEquals(PlanReplayGuard.STATE_DISPATCHED, d.optString("state"));
        assertEquals("并发下不得产生额外 owner 记录", 1, PlanReplayGuard.size());
        assertFalse(PlanReplayGuard.releaseIfOwned("fp-p02-conc", "inst-claim-0"));
    }

    @Test
    public void p0_2_concurrentLeaseExpiryRaceNeverCreatesDuplicateOwner() throws Exception {
        AtomicLong clock = new AtomicLong(1_000_000L);
        PlanReplayGuard.setClockForTest(clock::get);
        PlanReplayGuard.setTimingsForTest(1_000L, 5_000L, 60_000L, 120_000L);
        PlanReplayGuard.setMaxEntriesForTest(16);

        for (int round = 0; round < 20; round++) {
            PlanReplayGuard.clearAll();
            String fp = "fp-p02-race-" + round;
            clock.set(2_000_000L);
            assertEquals(PlanReplayGuard.CLAIMED,
                    PlanReplayGuard.claim(fp, "inst-old", "task-race", 500L));
            assertTrue(PlanReplayGuard.markDispatched(fp, "inst-old")); // lease 1s, max 5s
            clock.set(2_001_000L); // 租约恰好到期
            int n = 8;
            ExecutorService pool = Executors.newFixedThreadPool(n * 2);
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(n * 2);
            AtomicInteger claimWins = new AtomicInteger();
            for (int i = 0; i < n; i++) {
                final int idx = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        String r = PlanReplayGuard.claim(fp, "inst-new-" + idx, "task-race", 500L);
                        if (PlanReplayGuard.CLAIMED.equals(r)) {
                            claimWins.incrementAndGet();
                        }
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                });
                pool.submit(() -> {
                    try {
                        start.await();
                        PlanReplayGuard.renewLease(fp, "inst-old");
                        PlanReplayGuard.markDispatched(fp, "inst-old");
                        PlanReplayGuard.releaseIfOwned(fp, "inst-old");
                        PlanReplayGuard.purgeExpired(clock.get());
                    } catch (InterruptedException ignored) {
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            pool.shutdownNow();
            assertEquals("租约到期的 DISPATCHED 先转 UNCERTAIN，不允许并发抢占产生新 owner",
                    0, claimWins.get());
            JSONObject d = PlanReplayGuard.describe(fp);
            assertEquals(PlanReplayGuard.STATE_UNCERTAIN, d.optString("state"));
            assertEquals("inst-old", d.optString("task_instance_id"));
            assertEquals("execution_lease_expired", d.optString("uncertain_reason"));
            assertEquals(1, PlanReplayGuard.size());
        }
    }
}
