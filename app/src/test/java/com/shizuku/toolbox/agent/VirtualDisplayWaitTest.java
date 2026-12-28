package com.shizuku.toolbox.agent;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

/**
 * APERT Runtime P1：虚拟屏独立事件等待源（VirtualDisplayEventSource）测试。
 * 覆盖：帧到达事件驱动满足、超时、Signal 主动取消唤醒、宿主断连 SOURCE_UNAVAILABLE、
 * 断连唤醒后转低频兜底、旧宿主（无推送能力）degraded_wait 标记、按 displayId 隔离不串扰、
 * WATCH 订阅钩子随监听者增减触发、Verifier 虚拟屏默认等待源与明确 SOURCE_UNAVAILABLE。
 */
public class VirtualDisplayWaitTest {

    @Before
    public void setUp() {
        VirtualDisplayEventSource.resetForTest();
        EventWaiter.resetMetricsForTest();
    }

    @After
    public void tearDown() {
        VirtualDisplayEventSource.resetForTest();
        EventWaiter.resetMetricsForTest();
    }

    @Test
    public void p1_2_virtualDisplay_frameArrives_satisfiesViaEventSource() throws Exception {
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        VirtualDisplayEventSource.onDisplayState(7, true, true);
        assertTrue(vd.isAvailable());
        assertTrue(vd.pushCapable());
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5L);
        final boolean[] state = {false};
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        Thread t = new Thread(() -> {
            sleep(60);
            state[0] = true;
            VirtualDisplayEventSource.onFrame(7, 1);
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> state[0], EventWaiter.EventFilter.ALL,
                3000, token);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("event_triggered_satisfied", wr.detail);
        assertTrue(wr.events >= 1);
        assertFalse(wr.fallbackUsed);
        assertFalse("有推送能力的事件源满足不应标记降级", wr.degradedWait);
        assertTrue("帧事件到达后应尽快返回: " + elapsedMs, elapsedMs < 1500);
        assertEquals(0, vd.listenerCount());
        assertEquals(0, vd.availabilityListenerCount());
        assertEquals(0, token.callbackCountForTest());
    }

    @Test
    public void p1_2_virtualDisplay_noFrame_timesOutNotSatisfy() {
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        VirtualDisplayEventSource.onDisplayState(7, true, true);
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5L);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                80, token);
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        assertEquals("timeout", wr.detail);
        assertFalse(wr.fallbackUsed);
        assertFalse(wr.degradedWait);
        assertEquals(0, vd.listenerCount());
        assertEquals(0, vd.availabilityListenerCount());
        assertEquals(0, token.callbackCountForTest());
    }

    @Test
    public void p1_2_virtualDisplay_cancelSignal_wakesImmediately() throws Exception {
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        VirtualDisplayEventSource.onDisplayState(7, true, true);
        // 旧令牌切片设大，证明取消不依赖切片轮询
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5000L);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        Thread t = new Thread(() -> {
            sleep(60);
            token.cancel();
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                6000, token);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.CANCELLED, wr.status);
        assertEquals("cancelled", wr.detail);
        assertTrue("取消应主动唤醒虚拟屏等待者: " + elapsedMs, elapsedMs < 1500);
        assertEquals(0, token.callbackCountForTest());
        assertEquals(0, vd.listenerCount());
        assertEquals(0, vd.availabilityListenerCount());
    }

    @Test
    public void p1_2_virtualDisplay_hostDisconnect_returnsSourceUnavailable() throws Exception {
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        VirtualDisplayEventSource.onDisplayState(7, true, true);
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5L);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        Thread t = new Thread(() -> {
            sleep(50);
            VirtualDisplayEventSource.onHostUnavailable();
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> false, EventWaiter.EventFilter.ALL,
                150, token, 15);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.SOURCE_UNAVAILABLE, wr.status);
        assertEquals("source_unavailable", wr.detail);
        assertTrue(wr.fallbackUsed);
        assertTrue(wr.degradedWait);
        assertFalse(vd.isAvailable());
        assertTrue(wr.toJson().optBoolean("degraded_wait"));
        assertTrue("断连后应尽快给出明确结果: " + elapsedMs, elapsedMs < 1500);
        assertEquals(0, token.callbackCountForTest());
        assertEquals(0, vd.listenerCount());
        assertEquals(0, vd.availabilityListenerCount());
    }

    @Test
    public void p1_2_virtualDisplay_disconnectWakesWaiter_fallbackSatisfiesBeforeLongTimeout()
            throws Exception {
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        VirtualDisplayEventSource.onDisplayState(7, true, true);
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5L);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        final boolean[] state = {false};
        Thread t = new Thread(() -> {
            sleep(50);
            VirtualDisplayEventSource.onHostUnavailable(); // 断连回调应立即唤醒等待者进入兜底
            sleep(70);
            state[0] = true;
        });
        t.start();
        long t0 = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(() -> state[0], EventWaiter.EventFilter.ALL,
                5000, token, 15);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("fallback_poll_satisfied", wr.detail);
        assertTrue(wr.fallbackUsed);
        assertTrue(wr.degradedWait);
        assertTrue("断连唤醒后应转入低频兜底而非等满 5s: " + elapsedMs, elapsedMs < 1500);
        assertEquals(0, vd.listenerCount());
        assertEquals(0, vd.availabilityListenerCount());
        assertEquals(0, token.callbackCountForTest());
    }

    @Test
    public void p1_2_virtualDisplay_oldHostWithoutPush_degradedWaitMarked() {
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        // 旧宿主（VDHOST/1）：虚拟屏存在但无帧事件推送能力
        VirtualDisplayEventSource.onDisplayState(7, true, false);
        assertTrue(vd.isAvailable());
        assertFalse(vd.pushCapable());
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5L);
        final long start = System.nanoTime();
        EventWaiter.WaitResult wr = waiter.await(
                () -> (System.nanoTime() - start) / 1_000_000L >= 50,
                EventWaiter.EventFilter.ALL, 3000, EventWaiter.CancellationToken.NONE, 15);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("fallback_poll_satisfied", wr.detail);
        assertTrue(wr.fallbackUsed);
        assertTrue("旧宿主无推送能力必须标记 degraded_wait=true", wr.degradedWait);
        JSONObject m = EventWaiter.metrics();
        assertTrue(m.optLong("event_wait_degraded") >= 1);
        assertEquals(0, vd.listenerCount());
    }

    @Test
    public void p1_2_virtualDisplay_isolatedPerDisplayIdAndFromMainEpoch() {
        VirtualDisplayEventSource vd1 = VirtualDisplayEventSource.forDisplay(1);
        VirtualDisplayEventSource vd2 = VirtualDisplayEventSource.forDisplay(2);
        assertNotSame(vd1, vd2);
        VirtualDisplayEventSource.onDisplayState(1, true, true);
        VirtualDisplayEventSource.onDisplayState(2, true, true);
        long v1 = vd1.currentVersion();
        long v2 = vd2.currentVersion();
        VirtualDisplayEventSource.onFrame(1, 10);
        assertTrue("display 1 的帧事件应递增 display 1 版本", vd1.currentVersion() > v1);
        assertEquals("display 1 的帧事件不得影响 display 2 版本", v2, vd2.currentVersion());
        assertEquals(10, vd1.lastFrameSeq());

        // display 2 的等待者不应被 display 1 的事件满足
        EventWaiter waiter2 = new EventWaiter(vd2, 10L, 20L, 5L);
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        EventWaiter.WaitResult wr = waiter2.await(() -> false, EventWaiter.EventFilter.ALL,
                80, token);
        assertEquals(EventWaiter.Status.TIMEOUT, wr.status);
        assertEquals(0, wr.events);
    }

    @Test
    public void p1_2_virtualDisplay_eventSources_byDisplayId_noMainStateEpochMixed() {
        EventWaiter.EventSource s1 = EventSources.forDisplay(1);
        EventWaiter.EventSource s2 = EventSources.forDisplay(2);
        assertTrue(s1 instanceof VirtualDisplayEventSource);
        assertTrue(s2 instanceof VirtualDisplayEventSource);
        assertEquals(1, ((VirtualDisplayEventSource) s1).displayId());
        assertEquals(2, ((VirtualDisplayEventSource) s2).displayId());
        assertNotSame(s1, s2);
    }

    @Test
    public void p1_2_virtualDisplay_watchHookTracksListenerLifecycle() throws Exception {
        final List<Boolean> watches = new CopyOnWriteArrayList<>();
        VirtualDisplayEventSource.setWatchHookForTest(watches::add);
        VirtualDisplayEventSource vd = VirtualDisplayEventSource.forDisplay(7);
        VirtualDisplayEventSource.onDisplayState(7, true, true);
        EventWaiter waiter = new EventWaiter(vd, 10L, 20L, 5L);
        final boolean[] state = {false};
        Thread t = new Thread(() -> {
            sleep(40);
            state[0] = true;
            VirtualDisplayEventSource.onFrame(7, 1);
        });
        t.start();
        EventWaiter.WaitResult wr = waiter.await(() -> state[0], EventWaiter.EventFilter.ALL,
                2000, new EventWaiter.CancellationToken.Signal());
        t.join(2000);
        assertEquals(EventWaiter.Status.SATISFIED, wr.status);
        assertEquals("首个监听者注册应触发 WATCH 1，最后监听者注销应触发 WATCH 0",
                java.util.Arrays.asList(Boolean.TRUE, Boolean.FALSE), new ArrayList<>(watches));
        assertEquals(0, vd.listenerCount());
    }

    @Test
    public void p1_2_verifierVirtualDisplay_defaultWaiterAndExplicitSourceUnavailable() {
        android.content.ContextWrapper ctx = new android.content.ContextWrapper(null) {
            @Override
            public android.content.Context getApplicationContext() {
                return this;
            }
        };
        PerceptionProvider perception = new PerceptionProvider(ctx, 1);
        ConditionEvaluator evaluator = new ConditionEvaluator(perception);
        // 默认 waiter：按 perception.display()=1 选择虚拟屏独立事件源
        Verifier verifier = new Verifier(evaluator, perception);
        AgentModels.Condition c = new AgentModels.Condition();
        c.resourceId = "com.example:id/x"; // 虚拟屏立即返回「不支持 resource_id」的失败条件

        VirtualDisplayEventSource.onDisplayState(1, true, true);
        long t0 = System.nanoTime();
        Verifier.VerifyResult rt = verifier.verifyWait(c, 70, 100, () -> false);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertFalse(rt.success);
        assertEquals("TIMEOUT", rt.waitStatus);
        assertFalse(rt.degradedWait);
        assertTrue(rt.detail != null && rt.detail.contains("不支持 resource_id"));
        assertTrue("虚拟屏事件驱动等待应等到超时预算: " + elapsedMs, elapsedMs >= 50);
        EventWaiter.EventSource vdSource = EventSources.forDisplay(1);
        assertEquals(0, ((VirtualDisplayEventSource) vdSource).listenerCount());

        // 取消：Signal 主动唤醒
        EventWaiter.CancellationToken.Signal token = new EventWaiter.CancellationToken.Signal();
        token.cancel();
        Verifier.VerifyResult rc = verifier.verifyWaitWithToken(c, 3000, 100, token);
        assertFalse(rc.success);
        assertEquals("任务已取消", rc.detail);
        assertEquals("CANCELLED", rc.waitStatus);

        // 断连：明确指出 SOURCE_UNAVAILABLE，不得静默成功/只报超时
        VirtualDisplayEventSource.onHostUnavailable();
        Verifier.VerifyResult ru = verifier.verifyWaitWithToken(c, 100, 100,
                new EventWaiter.CancellationToken.Signal());
        assertFalse(ru.success);
        assertEquals("SOURCE_UNAVAILABLE", ru.waitStatus);
        assertTrue(ru.sourceUnavailable);
        assertTrue(ru.degradedWait);
        assertTrue(ru.detail != null && ru.detail.contains("SOURCE_UNAVAILABLE"));
        JSONObject j = ru.toJson();
        assertTrue(j.optBoolean("source_unavailable"));
        assertTrue(j.optBoolean("degraded_wait"));
        assertEquals(0, ((VirtualDisplayEventSource) vdSource).listenerCount());
        assertEquals(0, ((VirtualDisplayEventSource) vdSource).availabilityListenerCount());
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
