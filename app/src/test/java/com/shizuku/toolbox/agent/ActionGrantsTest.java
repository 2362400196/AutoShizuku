package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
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
 * 授权闭环（SEC-001/002/003）自动化测试 —— 按 P1 签发边界收紧后的绑定式 API 更新：
 * SEC-001 授权只能由设备端确认凭据签发（GrantIssuer.DeviceApproval 私有构造，仅 GrantIssuer 可创建）；
 * SEC-002 授权一次性消费（并发只成功一次）；
 * SEC-003 绑定维度变化 / 过期 / 撤销后不可用。
 */
public class ActionGrantsTest {

    @Before
    public void setUp() {
        ActionGrants.resetStatsForTest();
        ConfirmationService.resetForTest();
    }

    @After
    public void tearDown() {
        ActionGrants.resetStatsForTest();
        ConfirmationService.resetForTest();
    }

    private static AgentModels.Action action(String id) {
        AgentModels.Action a = new AgentModels.Action();
        a.id = id;
        a.type = "input_text";
        a.args = new JSONObject();
        return a;
    }

    /** 通过真实 Pending + 用户确认流程签发绑定完整的 Grant，返回绑定 */
    private static ActionGrants.Binding issued(String inst, String fp, String taskId, String planId,
                                               String actionId, int index, String digest) {
        ConfirmationService.RegisterResult rr = ConfirmationService.register(inst, fp, taskId, planId,
                index, action(actionId), digest, "high", null, "test");
        assertEquals("granted", ConfirmationService.respondLocal(rr.pending.nonce(), true).status);
        return rr.pending.binding();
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
            assertEquals(GrantIssuer.DeviceApproval.class, m.getParameterTypes()[0]);
            assertEquals(long.class, m.getParameterTypes()[1]);
            assertEquals(String.class, m.getParameterTypes()[2]);
        }
        assertEquals("不应存在其它可直接签发授权的公开重载", 1, grantOverloads);
    }

    @Test
    public void sec001_deviceApprovalCannotBeForged() throws Exception {
        Constructor<?>[] ctors = GrantIssuer.DeviceApproval.class.getDeclaredConstructors();
        assertEquals(1, ctors.length);
        assertTrue("DeviceApproval 构造器必须为 private（仅 GrantIssuer 可在用户确认后创建）",
                Modifier.isPrivate(ctors[0].getModifiers()));
        assertTrue(Modifier.isFinal(GrantIssuer.DeviceApproval.class.getModifiers()));
        // GrantIssuer 的签发入口不得是公开方法（只有同包 ConfirmationService 在用户确认后调用）
        for (Method m : GrantIssuer.class.getDeclaredMethods()) {
            assertFalse("GrantIssuer 不应暴露公开签发方法：" + m.getName(),
                    Modifier.isPublic(m.getModifiers()));
        }
    }

    @Test
    public void sec001_grantRejectsNullAndUnconfirmedPending() throws Exception {
        try {
            ActionGrants.grant(null, 0, null);
            fail("null 凭据必须被拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("设备端"));
        }
        // 未经过用户确认（仍为 PENDING）的 Pending 不能直接签发
        ConfirmationService.RegisterResult rr = ConfirmationService.register("inst-1", "fp-1",
                "t1", "p1", 0, action("a1"), "d1", "high", null, null);
        try {
            GrantIssuer.issue(rr.pending, 60_000L, "forge");
            fail("未确认的 Pending 必须拒绝签发");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("GRANTING"));
        }
        assertEquals("拒绝签发后不得产生任何授权", 0, ActionGrants.size());
        assertEquals("未确认的待确认项仍保持 PENDING", "PENDING", rr.pending.stateName());
    }

    // ------------------------------------------------------------ SEC-002

    @Test
    public void sec002_grantIsSingleUseAndExposesBinding() throws Exception {
        ActionGrants.Binding b = issued("inst-1", "fp-1", "t1", "p1", "a1", 0, "digest-1");
        JSONArray active = ActionGrants.activeGrants();
        assertEquals(1, active.length());
        JSONObject g = active.getJSONObject(0);
        assertTrue(g.optBoolean("granted", true));
        assertEquals("device_ui", g.optString("source"));
        assertEquals("inst-1", g.optString("task_instance_id"));
        assertEquals("fp-1", g.optString("plan_fingerprint"));
        assertEquals(0, g.optInt("action_index", -1));
        assertEquals("t1", g.optString("task_id"));
        assertEquals("p1", g.optString("plan_id"));
        assertEquals("a1", g.optString("action_id"));
        assertEquals("digest-1", g.optString("action_digest"));
        assertTrue(g.has("confirmation_nonce_sha"));
        assertTrue(g.optLong("expires_at") > System.currentTimeMillis());

        assertTrue(ActionGrants.isGranted(b));
        assertTrue(ActionGrants.consume(b));
        assertFalse("一次性授权第二次消费必须失败", ActionGrants.consume(b));
        assertFalse(ActionGrants.isGranted(b));
        assertEquals(0, ActionGrants.size());
        assertEquals(1, ActionGrants.issuedCount());
        assertEquals(1, ActionGrants.consumedCount());
    }

    @Test
    public void sec002_concurrentConsumeOnlyOneWins() throws Exception {
        ActionGrants.Binding b = issued("inst-1", "fp-c", "t1", "p1", "a1", 0, "digest-c");
        int n = 12;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger wins = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (ActionGrants.consume(b)) {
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
        issued("inst-1", "fp-1", "t1", "p1", "a1", 0, "digest-good");
        ActionGrants.Binding tampered = new ActionGrants.Binding("inst-1", "fp-1", "t1", "p1", "a1", 0,
                "digest-tampered");
        assertFalse("动作参数被替换（摘要变化）后必须拒绝", ActionGrants.consume(tampered));
        ActionGrants.Binding ok = new ActionGrants.Binding("inst-1", "fp-1", "t1", "p1", "a1", 0, "digest-good");
        assertTrue("原摘要仍应可用", ActionGrants.consume(ok));
    }

    @Test
    public void sec003_revokeActionAndTask() throws Exception {
        ActionGrants.Binding b1 = issued("inst-1", "fp-1", "t1", "p1", "a1", 0, "d1");
        ActionGrants.Binding b2 = issued("inst-1", "fp-2", "t1", "p2", "a2", 0, "d2");
        ActionGrants.Binding b3 = issued("inst-2", "fp-3", "t2", "p3", "a3", 0, "d3");

        ActionGrants.revokeAction(b1);
        assertFalse(ActionGrants.consume(b1));
        assertTrue(ActionGrants.isGranted(b3));

        ActionGrants.revokeTask("t1");
        assertFalse(ActionGrants.isGranted(b2));
        assertTrue(ActionGrants.isGranted(b3));

        JSONArray active = ActionGrants.activeGrants();
        assertEquals(1, active.length());
        assertEquals("t2", active.getJSONObject(0).optString("task_id"));

        ActionGrants.revokeAll();
        assertEquals(0, ActionGrants.size());
    }

    @Test
    public void sec003_expiredGrantCannotBeConsumed() throws Exception {
        ConfirmationService.setTtlForTest(150L);
        ActionGrants.Binding b = issued("inst-1", "fp-exp", "t1", "p1", "a1", 0, "d-exp");
        Thread.sleep(250);
        assertFalse(ActionGrants.consume(b));
        assertFalse(ActionGrants.isGranted(b));
    }

    @Test
    public void sec003_ttlIsCappedAtMaximum() throws Exception {
        ConfirmationService.setTtlForTest(99_000_000L);
        ActionGrants.Binding b = issued("inst-1", "fp-ttl", "t1", "p1", "a1", 0, "d-ttl");
        JSONArray active = ActionGrants.activeGrants();
        assertEquals(1, active.length());
        long ttl = active.getJSONObject(0).optLong("ttl_ms");
        assertTrue("TTL 不得超过 MAX_TTL_MS", ttl <= ActionGrants.MAX_TTL_MS);
        assertEquals(ActionGrants.MAX_TTL_MS, ttl);
        assertNotNull(b);
    }
}
