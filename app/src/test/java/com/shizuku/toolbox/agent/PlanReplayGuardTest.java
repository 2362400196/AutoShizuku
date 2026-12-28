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
        PlanReplayGuard.resetCapacityForTest();
    }

    @After
    public void tearDown() throws Exception {
        PlanReplayGuard.clearAll();
        PlanReplayGuard.resetCapacityForTest();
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
}
