package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 第三轮 Stage 1（授权闭环）自动化测试：
 * SEC-001 授权只能由设备端确认凭据签发；
 * SEC-002 授权一次性消费；
 * SEC-003 摘要变化 / 过期 / 撤销后不可用。
 */
public class ActionGrantsTest {

    @After
    public void tearDown() throws Exception {
        ActionGrants.resetStatsForTest();
    }

    private static ActionGrants.DeviceApproval approval(String taskId, String planId, String actionId,
                                                        String digest) throws Exception {
        return new ActionGrants.DeviceApproval(ActionGrants.newNonce(), taskId, planId, actionId,
                digest, System.currentTimeMillis());
    }

    // ------------------------------------------------------------ SEC-001

    @Test
    public void sec001_grantOnlyAcceptsDeviceApproval() throws Exception {
        int grantOverloads = 0;
        for (Method m : ActionGrants.class.getDeclaredMethods()) {
            if (!"grant".equals(m.getName()) || !Modifier.isPublic(m.getModifiers())) {
                continue;
            }
            grantOverloads++;
            assertEquals("grant 只能接受设备端确认凭据", 3, m.getParameterCount());
            assertEquals(ActionGrants.DeviceApproval.class, m.getParameterTypes()[0]);
            assertEquals(long.class, m.getParameterTypes()[1]);
            assertEquals(String.class, m.getParameterTypes()[2]);
        }
        assertEquals("不应存在其它可直接签发授权的公开重载", 1, grantOverloads);
    }

    @Test
    public void sec001_deviceApprovalCannotBeForgedOutsidePackage() throws Exception {
        Constructor<?>[] ctors = ActionGrants.DeviceApproval.class.getDeclaredConstructors();
        assertEquals(1, ctors.length);
        assertFalse("DeviceApproval 构造器必须包内可见（MCP 工具层无法伪造）",
                Modifier.isPublic(ctors[0].getModifiers()));
        assertTrue(Modifier.isFinal(ActionGrants.DeviceApproval.class.getModifiers()));
    }

    @Test
    public void sec001_grantRejectsNullAndIncompleteApproval() throws Exception {
        try {
            ActionGrants.grant(null, 0, null);
            fail("null 凭据必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("设备端"));
        }
        // nonce 过短
        try {
            ActionGrants.grant(new ActionGrants.DeviceApproval("short", "t1", "p1", "a1", "d1",
                    System.currentTimeMillis()), 0, null);
            fail("短 nonce 必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("nonce"));
        }
        // 缺 task_id
        try {
            ActionGrants.grant(new ActionGrants.DeviceApproval(ActionGrants.newNonce(), " ", "p1", "a1", "d1",
                    System.currentTimeMillis()), 0, null);
            fail("空 task_id 必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("task_id"));
        }
        // 缺 action_digest
        try {
            ActionGrants.grant(new ActionGrants.DeviceApproval(ActionGrants.newNonce(), "t1", "p1", "a1", "",
                    System.currentTimeMillis()), 0, null);
            fail("空摘要必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("digest"));
        }
    }

    // ------------------------------------------------------------ SEC-002

    @Test
    public void sec002_grantIsSingleUse() throws Exception {
        ActionGrants.resetStatsForTest();
        ActionGrants.DeviceApproval ap = approval("t1", "p1", "a1", "digest-1");
        JSONObject out = ActionGrants.grant(ap, ActionGrants.DEFAULT_TTL_MS, "测试");
        assertTrue(out.optBoolean("granted"));
        assertEquals("device_ui", out.optString("source"));
        assertFalse("授权描述不得回显 nonce 原文",
                out.toString().contains(ap.nonce));
        assertTrue(out.has("confirmation_nonce_sha"));

        assertTrue(ActionGrants.isGranted("t1", "p1", "a1", "digest-1"));
        assertTrue(ActionGrants.consume("t1", "p1", "a1", "digest-1"));
        assertFalse("一次性授权第二次消费必须失败", ActionGrants.consume("t1", "p1", "a1", "digest-1"));
        assertFalse(ActionGrants.isGranted("t1", "p1", "a1", "digest-1"));
        assertEquals(0, ActionGrants.size());
        assertEquals(1, ActionGrants.issuedCount());
        assertEquals(1, ActionGrants.consumedCount());
    }

    @Test
    public void sec002_concurrentConsumeOnlyOneWins() throws Exception {
        ActionGrants.resetStatsForTest();
        ActionGrants.grant(approval("t1", "p1", "a1", "digest-c"), ActionGrants.DEFAULT_TTL_MS, null);
        int n = 12;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger wins = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (ActionGrants.consume("t1", "p1", "a1", "digest-c")) {
                        wins.incrementAndGet();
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
        assertEquals("并发消费同一授权只能成功一次", 1, wins.get());
    }

    // ------------------------------------------------------------ SEC-003

    @Test
    public void sec003_digestMismatchCannotConsume() throws Exception {
        ActionGrants.grant(approval("t1", "p1", "a1", "digest-good"), ActionGrants.DEFAULT_TTL_MS, null);
        assertFalse("动作参数被替换（摘要变化）后必须拒绝",
                ActionGrants.consume("t1", "p1", "a1", "digest-tampered"));
        assertTrue("原摘要仍应可用", ActionGrants.consume("t1", "p1", "a1", "digest-good"));
    }

    @Test
    public void sec003_revokeActionAndTask() throws Exception {
        ActionGrants.grant(approval("t1", "p1", "a1", "d1"), ActionGrants.DEFAULT_TTL_MS, null);
        ActionGrants.grant(approval("t1", "p2", "a2", "d2"), ActionGrants.DEFAULT_TTL_MS, null);
        ActionGrants.grant(approval("t2", "p3", "a3", "d3"), ActionGrants.DEFAULT_TTL_MS, null);

        ActionGrants.revokeAction("t1", "p1", "a1", "d1");
        assertFalse(ActionGrants.consume("t1", "p1", "a1", "d1"));
        assertTrue(ActionGrants.isGranted("t2", "p3", "a3", "d3"));

        ActionGrants.revokeTask("t1");
        assertFalse(ActionGrants.isGranted("t1", "p2", "a2", "d2"));
        assertTrue(ActionGrants.isGranted("t2", "p3", "a3", "d3"));

        JSONArray active = ActionGrants.activeGrants();
        assertEquals(1, active.length());
        assertEquals("t2", active.getJSONObject(0).optString("task_id"));

        ActionGrants.revokeAll();
        assertEquals(0, ActionGrants.size());
    }

    @Test
    public void sec003_expiredGrantCannotBeConsumed() throws Exception {
        ActionGrants.grant(approval("t1", "p1", "a1", "d-exp"), 1L, null);
        Thread.sleep(15);
        assertFalse(ActionGrants.consume("t1", "p1", "a1", "d-exp"));
        assertFalse(ActionGrants.isGranted("t1", "p1", "a1", "d-exp"));
    }

    @Test
    public void sec003_ttlIsCappedAtMaximum() throws Exception {
        JSONObject out = ActionGrants.grant(approval("t1", "p1", "a1", "d-ttl"), 99_000_000L, null);
        long ttl = out.optLong("ttl_ms");
        assertTrue("TTL 不得超过 MAX_TTL_MS", ttl <= ActionGrants.MAX_TTL_MS);
        assertEquals(ActionGrants.MAX_TTL_MS, ttl);
        assertNotNull(out.optString("action_digest"));
    }
}
