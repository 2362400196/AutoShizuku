package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P1：EventWaiter 统一事件等待器单测。
 * 覆盖：事件先于等待、等待先于事件、无关事件、事件后条件不满足继续等待、去抖合并、
 * 超时且仅一次兜底、取消与超时区分、中断、监听器释放、事件源不可用降级与有上限兜底、
 * 指标、Verifier 接入（取消/超时语义）。
 */
public class EventWaiterTest {

    /** 可控假事件源 */
    static final class FakeSource implements EventWaiter.EventSource {
        final AtomicLong version = new AtomicLong();
        final CopyOnWriteArrayList<EventWaiter.Listener> listeners = new CopyOnWriteArrayList<>();
        final AtomicInteger registerCount = new AtomicInteger();
        final AtomicInteger unregisterCount = new AtomicInteger();
        final CopyOnWriteArrayList<Runnable> availListeners = new CopyOnWriteArrayList<>();
        volatile boolean available = true;
        volatile boolean pushCapable = true;
        volatile boolean availabilityEvents = false;
        volatile Runnable onRegister;      // 注册瞬间触发（模拟注册窗口内发生事件）

        @Override
        public boolean pushCapable() {
            return pushCapable;
        }

        @Override
        public boolean supportsAvailabilityEvents() {
            return availabilityEvents;
        }

        @Override
        public void addAvailabilityListener(Runnable listener) {
            if (listener != null) {
                availListeners.addIfAbsent(listener);
            }
        }

        @Override
        public void removeAvailabilityListener(Runnable listener) {
            if (listener != null) {
                availListeners.remove(listener);
            }
        }

        void setAvailable(boolean value) {
            boolean changed = available != value;
            available = value;
            if (changed) {
                for (Runnable r : availListeners) {
                    r.run();
                }
            }
        }

        int availabilityListenerCount() {
            return availListeners.size();
        }

        @Override
        public long currentVersion() {
            return version.get();
        }

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public void register(EventWaiter.Listener listener) {
            if (listener != null) {
                listeners.addIfAbsent(listener);
                registerCount.incrementAndGet();
            }
            Runnable r = onRegister;
            if (r != null) {
                r.run();
            }
        }

        @Override
        public void unregister(EventWaiter.Listener listener) {
            if (listener != null && listeners.remove(listener)) {
                unregisterCount.incrementAndGet();
            }
        }

        int fire(int eventType) {
            long v = version.incrementAndGet();
            for (EventWaiter.Listener l : listeners) {
                l.onEvent(eventType, v);
            }
            return listeners.size();
        }

        int listenerCount() {
            return listeners.size();
        }
    }

    private FakeSource source;
    private EventWaiter waiter;

    @Before
    public void setUp() {
        EventWaiter.resetMetricsForTest();
        source = new FakeSource();
        // debounce 10ms / fallback 20ms / cancel slice 5ms，测试更快
        waiter = new EventWaiter(source, 10L, 20L, 5L);
    }

    @After
    public void tearDown() {
        EventWaiter.resetMetricsForTest();
    }

    // ------------------------------------------------------------ 1. 事件先于等待

    @Test
    public void p1_eventBeforeWait_notLost() {
        final AtomicBoolean state = new AtomicBoolean(false);
        // 模拟：调用方检查完条件后、注册监听前，状态已被事件改变
        source.onRegister = () -> {
            state.set(true);
            source.fire(1);
        };
        EventWaiter.WaitResult wr = waiter.await(state::get, EventWaiter.EventFilter.ALL,
                1000, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("condition_satisfied_after_register", wr.detail);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_versionChangedWithoutCallback_notLost() {
        final AtomicBoolean state = new AtomicBoolean(false);
        // 注册期间版本变化但没回调（事件源只 bump 版本）：基线在注册后读取，
        // 但状态由条件读取，仍应在注册后求值时命中
        source.onRegister = () -> {
            source.version.incrementAndGet();
            state.set(true);
        };
        EventWaiter.WaitResult wr = waiter.await(state::get, EventWaiter.EventFilter.ALL,
                1000, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals(0, source.listenerCount());
    }

    // ------------------------------------------------------------ 2. 等待先于事件

    @Test
    public void p1_waitBeforeEvent_satisfiedPromptly() throws Exception {
        final AtomicBoolean state = new AtomicBoolean(false);
        Thread t = new Thread(() -> {
            sleep(80);
            state.set(true);
            source.fire(2);
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(state::get, EventWaiter.EventFilter.ALL,
                3000, EventWaiter.CancellationToken.NONE);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("event_triggered_satisfied", wr.detail);
        assertTrue("应在事件到达后很快返回，而不是等到超时: " + elapsedMs, elapsedMs < 1500);
        assertTrue("事件计数 >= 1", wr.events >= 1);
        assertFalse(wr.fallbackUsed);
        assertEquals(0, source.listenerCount());
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    // ------------------------------------------------------------ 3. 无关事件 / 条件不满足继续等待

    @Test
    public void p1_unrelatedEventsFilteredOut_thenAcceptedEventSatisfies() throws Exception {
        final AtomicBoolean state = new AtomicBoolean(false);
        EventWaiter.EventFilter onlyType7 = (type, v) -> type == 7;
        Thread t = new Thread(() -> {
            sleep(30);
            source.fire(1);
            source.fire(2);
            source.fire(3);
            sleep(30);
            state.set(true);
            source.fire(7);
        });
        t.start();
        EventWaiter.WaitResult wr = waiter.await(state::get, onlyType7, 3000,
                EventWaiter.CancellationToken.NONE);
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("只应统计被过滤接受的事件", 1, wr.events);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_unrelatedEventsOnly_timesOut() {
        final AtomicBoolean state = new AtomicBoolean(false);
        final AtomicInteger evals = new AtomicInteger();
        EventWaiter.EventFilter onlyType7 = (type, v) -> type == 7;
        Thread t = new Thread(() -> {
            sleep(20);
            source.fire(1);
            source.fire(2);
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return state.get();
        }, onlyType7, 120, EventWaiter.CancellationToken.NONE);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        assertEquals(0, wr.events);
        assertTrue("应接近超时才返回: " + elapsedMs, elapsedMs >= 100);
        assertEquals("超时兜底只求值一次，无周期轮询", 2, evals.get());
        assertEquals(0, source.listenerCount());
    }

    // ------------------------------------------------------------ 4. 事件后条件不满足继续等待

    @Test
    public void p1_eventButConditionNotMet_continuesWaiting() throws Exception {
        final AtomicBoolean state = new AtomicBoolean(false);
        final AtomicInteger evals = new AtomicInteger();
        Thread t = new Thread(() -> {
            sleep(40);
            source.fire(5);          // 无关条件的变化：条件仍不满足
            sleep(60);
            state.set(true);
            source.fire(5);
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return state.get();
        }, EventWaiter.EventFilter.ALL, 3000, EventWaiter.CancellationToken.NONE);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertTrue("事件 1 不满足后应继续等事件 2: " + elapsedMs, elapsedMs >= 80);
        assertTrue("应至少求值 3 次（初始 + 事件1 + 事件2）: " + evals.get(), evals.get() >= 3);
        assertEquals(2, wr.events);
        assertEquals(0, source.listenerCount());
    }

    // ------------------------------------------------------------ 5. 去抖 / 事件合并

    @Test
    public void p1_debounceCoalescesBurstEvents() throws Exception {
        final AtomicBoolean state = new AtomicBoolean(false);
        final AtomicInteger evals = new AtomicInteger();
        EventWaiter debounced = new EventWaiter(source, 45L, 20L, 5L);
        Thread t = new Thread(() -> {
            for (int i = 0; i < 40; i++) {
                source.fire(1);
                sleep(2);
            }
            // 等主线程完成对突发事件的合并求值后，再发最终满足事件
            sleep(120);
            state.set(true);
            source.fire(1);
        });
        t.start();
        EventWaiter.WaitResult wr = debounced.await(() -> {
            evals.incrementAndGet();
            return state.get();
        }, EventWaiter.EventFilter.ALL, 3000, EventWaiter.CancellationToken.NONE);
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertTrue("突发事件应被合并，条件求值次数应远小于事件数: " + evals.get(), evals.get() <= 6);
        assertTrue("事件本身都被接收统计: " + wr.events, wr.events >= 40);
        assertEquals(0, source.listenerCount());
    }

    // ------------------------------------------------------------ 6. 超时 / 仅一次兜底感知

    private int evalCount;

    @Test
    public void p1_timeout_singleFallbackEvaluationSatisfies() {
        evalCount = 0;
        // 无任何事件，条件在超时兜底那一次求值才满足 → 必须命中最一次兜底
        EventWaiter.WaitResult wr = waiter.await(() -> ++evalCount >= 2,
                EventWaiter.EventFilter.ALL, 80, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("timeout_fallback_satisfied", wr.detail);
        assertEquals(2, evalCount);
        assertTrue("应等待接近超时预算: " + wr.waitedMs, wr.waitedMs >= 60);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_timeout_fallbackOnlyOnceThenTimeout() {
        evalCount = 0;
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evalCount++;
            return false;
        }, EventWaiter.EventFilter.ALL, 80, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        assertEquals("timeout", wr.detail);
        assertEquals("初始一次 + 超时兜底一次，不得周期性轮询", 2, evalCount);
        assertFalse(wr.fallbackUsed);
        assertEquals(0, source.listenerCount());
    }

    // ------------------------------------------------------------ 7. 取消 与 超时 区分

    @Test
    public void p1_cancelledBeforeWait_immediateCancelNoRegister() {
        AtomicInteger evals = new AtomicInteger();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return false;
        }, EventWaiter.EventFilter.ALL, 3000, () -> true);
        assertEquals(EventWaiter.Status.CANCELLED, wr.status);
        assertEquals("cancelled_before_wait", wr.detail);
        assertEquals(0, evals.get());
        assertEquals(0, source.registerCount.get());
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_cancelledDuringWait_distinctFromTimeout() throws Exception {
        AtomicBoolean cancel = new AtomicBoolean(false);
        Thread t = new Thread(() -> {
            sleep(60);
            cancel.set(true);
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                5000, cancel::get);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.CANCELLED, wr.status);
        assertEquals("cancelled", wr.detail);
        assertTrue("取消应尽快结束而不是等满 5s 超时: " + elapsedMs, elapsedMs < 1500);
        assertEquals(0, source.listenerCount());
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    // ------------------------------------------------------------ 8. 中断

    @Test
    public void p1_interrupted_returnedAndInterruptFlagRestored() throws Exception {
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicReference<EventWaiter.WaitResult> res = new AtomicReference<>();
        final AtomicBoolean flagAfter = new AtomicBoolean(false);
        Thread t = new Thread(() -> {
            started.countDown();
            EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                    5000, EventWaiter.CancellationToken.NONE);
            res.set(wr);
            flagAfter.set(Thread.currentThread().isInterrupted());
            Thread.interrupted(); // 清理中断标记
        });
        t.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        sleep(60);
        t.interrupt();
        t.join(3000);
        assertFalse("等待线程应已退出", t.isAlive());
        assertEquals(EventWaiter.Status.INTERRUPTED, res.get().status);
        assertEquals("interrupted", res.get().detail);
        assertTrue("中断标记应被恢复", flagAfter.get());
        assertEquals(0, source.listenerCount());
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    // ------------------------------------------------------------ 9. 事件源不可用降级（低频有上限）+ SOURCE_UNAVAILABLE

    @Test
    public void p1_sourceUnavailable_fallsBackAndSatisfies() {
        source.available = false;
        long t0 = System.nanoTime();
        final long start = t0;
        EventWaiter.WaitResult wr = waiter.await(
                () -> (System.nanoTime() - start) / 1_000_000L >= 70,
                EventWaiter.EventFilter.ALL, 3000, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertTrue(wr.fallbackUsed);
        assertEquals("fallback_poll_satisfied", wr.detail);
        assertTrue(wr.waitedMs < 1500);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_sourceUnavailable_reportsSourceUnavailableNotTimeout() {
        source.available = false;
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                100, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SOURCE_UNAVAILABLE, wr.status);
        assertTrue(wr.fallbackUsed);
        assertEquals("source_unavailable", wr.detail);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_sourceUnavailable_fallbackPollBounded() {
        source.available = false;
        AtomicInteger evals = new AtomicInteger();
        long t0 = System.nanoTime();
        // 超时预算远大于上限：兜底轮询次数必须有上限（MAX_FALLBACK_POLLS * 10ms ≈ 2s）
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return false;
        }, EventWaiter.EventFilter.ALL, 60_000, EventWaiter.CancellationToken.NONE, 10);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(EventWaiter.Status.SOURCE_UNAVAILABLE, wr.status);
        assertTrue("兜底轮询必须有上限，不能跑满 60s: " + elapsedMs, elapsedMs < 10_000);
        assertTrue("兜底求值次数应有上限: " + evals.get(),
                evals.get() <= EventWaiter.MAX_FALLBACK_POLLS + 2);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_sourceUnavailable_cancelDuringFallback() throws Exception {
        source.available = false;
        AtomicBoolean cancel = new AtomicBoolean(false);
        Thread t = new Thread(() -> {
            sleep(60);
            cancel.set(true);
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                5000, cancel::get);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.CANCELLED, wr.status);
        assertTrue(wr.fallbackUsed);
        assertTrue(elapsedMs < 1500);
    }

    // ------------------------------------------------------------ 10. 监听器释放 / null 条件 / 指标

    @Test
    public void p1_listenerReleasedOnSatisfiedTimeoutCancel() {
        assertEquals(0, source.listenerCount());
        // satisfied
        waiter.await(() -> true, EventWaiter.EventFilter.ALL, 100, EventWaiter.CancellationToken.NONE);
        assertEquals(1, source.registerCount.get());
        assertEquals(1, source.unregisterCount.get());
        assertEquals(0, source.listenerCount());
        // timeout
        waiter.await(() -> false, EventWaiter.EventFilter.ALL, 20, EventWaiter.CancellationToken.NONE);
        assertEquals(2, source.registerCount.get());
        assertEquals(2, source.unregisterCount.get());
        assertEquals(0, source.listenerCount());
        // cancel
        waiter.await(() -> false, EventWaiter.EventFilter.ALL, 100, () -> true);
        assertEquals("取消前直接返回不注册", 2, source.registerCount.get());
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_conditionNull_returnsTimeoutWithDetail() {
        EventWaiter.WaitResult wr = waiter.await(null, EventWaiter.EventFilter.ALL, 1000,
                EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        assertEquals("condition_null", wr.detail);
        assertEquals("name", "TIMEOUT", wr.name());
        JSONObject o = wr.toJson();
        assertEquals("TIMEOUT", o.optString("status"));
        assertTrue(o.has("waited_ms"));
    }

    @Test
    public void p1_metricsCounted() {
        EventWaiter.resetMetricsForTest();
        waiter.await(() -> true, EventWaiter.EventFilter.ALL, 100, EventWaiter.CancellationToken.NONE);
        waiter.await(() -> false, EventWaiter.EventFilter.ALL, 30, EventWaiter.CancellationToken.NONE);
        waiter.await(() -> false, EventWaiter.EventFilter.ALL, 30, () -> true);
        source.fire(1); // 没有监听者，只 bump 版本
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                60, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        JSONObject m = EventWaiter.metrics();
        assertEquals(4, m.optLong("event_wait_total"));
        assertEquals(1, m.optLong("event_wait_satisfied"));
        assertEquals(2, m.optLong("event_wait_timeout"));
        assertEquals(1, m.optLong("event_wait_cancelled"));
        assertEquals(0, m.optLong("event_wait_interrupted"));
        assertEquals(0, m.optLong("event_wait_source_unavailable"));
        assertTrue(m.has("event_wait_events"));
        assertTrue(m.optLong("event_wait_latency_ms") >= 0);
    }

    @Test
    public void p1_nullFilterAndNullToken_treatedAsDefaults() {
        EventWaiter.WaitResult wr = waiter.await(() -> true, null, 100, null);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_defaultConstructorUsesUnavailableSourceForNull() {
        EventWaiter w = new EventWaiter(null);
        EventWaiter.WaitResult wr = w.await(() -> false, EventWaiter.EventFilter.ALL, 40,
                EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SOURCE_UNAVAILABLE, wr.status);
        assertTrue(wr.fallbackUsed);
    }

    // ------------------------------------------------------------ 11. Verifier 接入

    @Test
    public void p1_verifier_cancelAndTimeoutDistinct() {
        android.content.ContextWrapper ctx = new android.content.ContextWrapper(null) {
            @Override
            public android.content.Context getApplicationContext() {
                return this;
            }
        };
        PerceptionProvider perception = new PerceptionProvider(ctx, 1);
        ConditionEvaluator evaluator = new ConditionEvaluator(perception);
        Verifier verifier = new Verifier(evaluator, perception, new EventWaiter(source));
        AgentModels.Condition c = new AgentModels.Condition();
        c.resourceId = "com.example:id/x"; // 虚拟屏立即返回「不支持 resource_id」的失败条件

        // 取消：返回「任务已取消」而不是超时
        long t0 = System.nanoTime();
        Verifier.VerifyResult rc = verifier.verifyWait(c, 5000, 250, () -> true);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertFalse(rc.success);
        assertEquals("任务已取消", rc.detail);
        assertTrue("取消应立即返回: " + elapsedMs, elapsedMs < 1000);
        assertEquals(0, source.listenerCount());

        // 超时：返回条件本身的 detail
        Verifier.VerifyResult rt = verifier.verifyWait(c, 60, 100, () -> false);
        assertFalse(rt.success);
        assertTrue(rt.detail != null && rt.detail.contains("不支持 resource_id"));
        assertEquals(0, source.listenerCount());

        // 空条件：立即成功，不注册监听
        int before = source.registerCount.get();
        Verifier.VerifyResult re = verifier.verifyWait(new AgentModels.Condition(), 1000, 250, () -> false);
        assertTrue(re.success);
        assertEquals(before, source.registerCount.get());
    }

    // ------------------------------------------------------------ 12. P1 取消主动唤醒与回调生命周期

    @Test
    public void p1_1_cancelSignal_wakesImmediatelyWithoutSlicePolling() throws Exception {
        // 旧式令牌切片故意设得很大（5s）：只有真正通过取消回调主动唤醒才能在远小于切片的时间内返回
        EventWaiter w = new EventWaiter(source, 10L, 20L, 5000L);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        Thread t = new Thread(() -> {
            sleep(60);
            token.cancel();
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = w.await(() -> false, EventWaiter.EventFilter.ALL,
                6000, token);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.CANCELLED, wr.status);
        assertEquals("cancelled", wr.detail);
        assertTrue("取消应通过回调主动唤醒，不等 5s 切片: " + elapsedMs, elapsedMs < 1500);
        assertEquals("退出路径应注销取消回调", 0, token.callbackCountForTest());
        assertEquals("退出路径应注销事件监听", 0, source.listenerCount());
        assertEquals(0, source.availabilityListenerCount());
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    @Test
    public void p1_1_cancelSignal_beforeWait_noRegisterNoCallbackLeak() {
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        assertTrue(token.cancel());
        assertFalse(token.cancel()); // 幂等
        AtomicInteger evals = new AtomicInteger();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return false;
        }, EventWaiter.EventFilter.ALL, 3000, token);
        assertEquals(EventWaiter.Status.CANCELLED, wr.status);
        assertEquals("cancelled_before_wait", wr.detail);
        assertEquals(0, evals.get());
        assertEquals(0, source.registerCount.get());
        assertEquals(0, token.callbackCountForTest());
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_1_cancelSignal_callbacksReleasedOnSatisfiedTimeoutInterrupt() throws Exception {
        // satisfied
        EventWaiter.CancellationToken.Signal s1 = new EventWaiter.CancellationToken.Signal();
        EventWaiter.WaitResult r1 = waiter.await(() -> true, EventWaiter.EventFilter.ALL, 100, s1);
        assertEquals(EventWaiter.Status.SATISFIED, r1.status);
        assertEquals(0, s1.callbackCountForTest());
        assertEquals(0, source.listenerCount());

        // timeout
        source.availabilityEvents = true;
        EventWaiter.CancellationToken.Signal s2 = new EventWaiter.CancellationToken.Signal();
        EventWaiter.WaitResult r2 = waiter.await(() -> false, EventWaiter.EventFilter.ALL, 40, s2);
        assertEquals(EventWaiter.Status.TIMEOUT, r2.status);
        assertEquals(0, s2.callbackCountForTest());
        assertEquals(0, source.listenerCount());
        assertEquals(0, source.availabilityListenerCount());

        // interrupt
        final CountDownLatch started = new CountDownLatch(1);
        final AtomicReference<EventWaiter.WaitResult> res = new AtomicReference<>();
        EventWaiter.CancellationToken.Signal s3 = new EventWaiter.CancellationToken.Signal();
        Thread t = new Thread(() -> {
            started.countDown();
            res.set(waiter.await(() -> false, EventWaiter.EventFilter.ALL, 5000, s3));
        });
        t.start();
        assertTrue(started.await(2, TimeUnit.SECONDS));
        sleep(60);
        t.interrupt();
        t.join(3000);
        assertFalse(t.isAlive());
        assertEquals(EventWaiter.Status.INTERRUPTED, res.get().status);
        assertEquals(0, s3.callbackCountForTest());
        assertEquals(0, source.listenerCount());
        assertEquals(0, source.availabilityListenerCount());
    }

    // ------------------------------------------------------------ 13. 事件竞态 / 取消与事件同时

    @Test
    public void p1_1_cancelSignal_andEventSimultaneous_cancelWinsNoLeak() throws Exception {
        final AtomicBoolean state = new AtomicBoolean(false);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        // 等待者在条件不满足时进入等待；随后条件已满足 + 事件到达 + 同时取消：取消优先
        Thread t = new Thread(() -> {
            sleep(60);
            state.set(true);
            token.cancel();
            source.fire(1);
        });
        t.start();
        EventWaiter.WaitResult wr = waiter.await(state::get, EventWaiter.EventFilter.ALL,
                3000, token);
        t.join(2000);
        assertEquals("取消与事件同时到达时应返回 CANCELLED，不得静默成功/超时",
                EventWaiter.Status.CANCELLED, wr.status);
        assertEquals(0, token.callbackCountForTest());
        assertEquals(0, source.listenerCount());
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    @Test
    public void p1_1_concurrentCancelAndEvent_neverTimeoutAndNoListenerLeak() throws Exception {
        for (int i = 0; i < 30; i++) {
            final AtomicBoolean state = new AtomicBoolean(false);
            final EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
            final EventWaiter w = new EventWaiter(source, 5L, 15L, 5L);
            final EventWaiter.WaitResult[] holder = new EventWaiter.WaitResult[1];
            Thread run = new Thread(() -> holder[0] = w.await(state::get,
                    EventWaiter.EventFilter.ALL, 1000, token));
            run.start();
            sleep(10);
            Thread a = new Thread(token::cancel);
            Thread b = new Thread(() -> {
                state.set(true);
                source.fire(1);
            });
            a.start();
            b.start();
            a.join(1000);
            b.join(1000);
            run.join(2000);
            assertFalse(run.isAlive());
            assertTrue(holder[0] != null);
            assertTrue("并发竞态只能是 CANCELLED 或 SATISFIED，绝不能 TIMEOUT: " + holder[0].status,
                    holder[0].status == EventWaiter.Status.CANCELLED
                            || holder[0].status == EventWaiter.Status.SATISFIED);
            assertEquals(0, token.callbackCountForTest());
            assertEquals(0, source.listenerCount());
        }
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    @Test
    public void p1_1_unrelatedEventDoesNotTriggerSuccess() throws Exception {
        final AtomicBoolean state = new AtomicBoolean(false);
        final AtomicInteger evals = new AtomicInteger();
        EventWaiter.EventFilter onlyType7 = (type, v) -> type == 7;
        Thread t = new Thread(() -> {
            sleep(25);
            // 状态已满足，但派发的是被过滤掉的无关事件类型（type=3）：等待者不应被它唤醒求值
            state.set(true);
            source.fire(3);
        });
        t.start();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return state.get();
        }, onlyType7, 120, EventWaiter.CancellationToken.NONE);
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("无关事件不得直接判定成功，只能在超时兜底求值时命中",
                "timeout_fallback_satisfied", wr.detail);
        assertEquals(0, wr.events);
        assertEquals(2, evals.get());
        assertEquals(0, source.listenerCount());
    }

    // ------------------------------------------------------------ 14. 可用性变化 / 降级标记 degraded_wait

    @Test
    public void p1_1_availabilityChange_wakesWaiterAndFallsBackToSatisfy() throws Exception {
        source.availabilityEvents = true;
        final AtomicBoolean state = new AtomicBoolean(false);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        Thread t = new Thread(() -> {
            sleep(50);
            source.setAvailable(false);   // 服务断开：可用性回调应立即唤醒等待者进入兜底
            sleep(60);
            state.set(true);              // 断连后条件在兜底轮询中变为满足
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(state::get, EventWaiter.EventFilter.ALL,
                5000, token, 15);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("fallback_poll_satisfied", wr.detail);
        assertTrue(wr.fallbackUsed);
        assertTrue("无推送能力/不可用应标记 degraded_wait=true", wr.degradedWait);
        assertTrue("可用性回调应唤醒等待者并转入低频兜底，而不是等满 5s: " + elapsedMs,
                elapsedMs < 1500);
        assertEquals(0, token.callbackCountForTest());
        assertEquals(0, source.listenerCount());
        assertEquals(0, source.availabilityListenerCount());
        assertTrue(source.registerCount.get() >= 1);
        assertEquals(source.registerCount.get(), source.unregisterCount.get());
    }

    @Test
    public void p1_1_unavailableAtTimeout_explicitSourceUnavailableAndDegraded() {
        source.available = false;
        source.availabilityEvents = true;
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                80, EventWaiter.CancellationToken.NONE);
        assertEquals(EventWaiter.Status.SOURCE_UNAVAILABLE, wr.status);
        assertEquals("source_unavailable", wr.detail);
        assertTrue(wr.fallbackUsed);
        assertTrue(wr.degradedWait);
        assertTrue(wr.toJson().optBoolean("degraded_wait"));
        JSONObject m = EventWaiter.metrics();
        assertEquals(1, m.optLong("event_wait_source_unavailable"));
        assertTrue(m.optLong("event_wait_degraded") >= 1);
        assertEquals(0, source.listenerCount());
        assertEquals(0, source.availabilityListenerCount());
    }

    @Test
    public void p1_1_pushIncapableSource_degradedWaitButTimeoutNotUnavailable() {
        source.pushCapable = false; // 可用但无法推送事件（如旧宿主虚拟屏）
        EventWaiter.WaitResult sat = waiter.await(() -> true, EventWaiter.EventFilter.ALL,
                60, EventWaiter.CancellationToken.NONE, 15);
        // 初始即满足：注册后立即求值成功，不算降级等待
        assertEquals(EventWaiter.Status.SATISFIED, sat.status);
        assertFalse(sat.degradedWait);

        final AtomicLong start = new AtomicLong(System.nanoTime());
        EventWaiter.WaitResult wr = waiter.await(
                () -> (System.nanoTime() - start.get()) / 1_000_000L >= 50,
                EventWaiter.EventFilter.ALL, 3000, EventWaiter.CancellationToken.NONE, 15);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("fallback_poll_satisfied", wr.detail);
        assertTrue(wr.fallbackUsed);
        assertTrue(wr.degradedWait);
        assertTrue(wr.toJson().optBoolean("degraded_wait"));

        EventWaiter.WaitResult to = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                70, EventWaiter.CancellationToken.NONE, 15);
        assertEquals("源本身可用但无推送能力：超时应为 TIMEOUT 而不是 SOURCE_UNAVAILABLE",
                EventWaiter.Status.TIMEOUT, to.status);
        assertTrue(to.degradedWait);
        assertEquals(0, source.listenerCount());
    }

    @Test
    public void p1_1_monotonicDeadline_timedWaitNotEarlyOrPolled() {
        final AtomicInteger evals = new AtomicInteger();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> {
            evals.incrementAndGet();
            return false;
        }, EventWaiter.EventFilter.ALL, 90, EventWaiter.CancellationToken.NONE);
        long elapsed = (System.nanoTime() - t0) / 1_000_000L;
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        assertEquals(2, evals.get());
        assertTrue("定时等待应等到 deadline 附近: " + elapsed, elapsed >= 75);
        assertTrue("不应被固定切片唤醒反复空转: " + elapsed, elapsed < 600);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
