package com.shizuku.toolbox.agent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * P1 第三阶段（授权签发边界收紧）验收场景：
 * 1) 只有真实设备端 Pending + 用户确认才能产生一次性 Grant；
 * 2) MCP / 模型 / 远程调用无法签发（无 nonce、无公开签发入口、凭据不可伪造）；
 * 3) Grant 绑定 taskInstanceId / planFingerprint / actionIndex / actionDigest / nonce / expiresAt；
 * 4) 不能跨任务实例 / 动作位置 / 计划 / 参数复用；
 * 5) 有效期：Pending 过期不能签发、Grant 过期不能消费、TTL 上限；
 * 6) 单次消费，并发消费只成功一次；
 * 7) Pending 并发重复响应（允许/拒绝）只成功一次；
 * 8) 拒绝 / 撤销 / 过期后的旧 Pending 不能签发，新确认需新 Pending；
 * 9) 确认窗口内同一任务实例复用（用户确认后原样重发计划可命中绑定 Grant）。
 */
public class ConfirmationServiceTest {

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

    private static ConfirmationService.RegisterResult register(String inst, String fp, String task,
                                                               String plan, int idx, String actionId,
                                                               String digest) {
        return ConfirmationService.register(inst, fp, task, plan, idx, action(actionId), digest,
                "high", null, "reason-text");
    }

    // ------------------------------------------------------------ 场景 1 / 2

    @Test
    public void a1_onlyPendingPlusUserConfirmIssuesGrant() throws Exception {
        ConfirmationService.RegisterResult rr = register("inst-1", "fp-1", "t1", "p1", 0, "a1", "d1");
        ConfirmationService.Pending p = rr.pending;
        assertTrue(rr.created);
        assertEquals("PENDING", p.stateName());
        assertEquals("确认前不得存在任何授权", 0, ActionGrants.size());
        assertFalse(ActionGrants.isGranted(p.binding()));

        ConfirmationService.RespondResult res = ConfirmationService.respondLocal(p.nonce(), true);
        assertEquals("granted", res.status);
        assertEquals("GRANTED", p.stateName());
        assertEquals(1, ActionGrants.issuedCount());
        assertEquals(1, ActionGrants.size());
        assertTrue(ActionGrants.isGranted(p.binding()));
        // 真实确认后签发的授权携带完整绑定
        JSONArray active = ActionGrants.activeGrants();
        JSONObject g = active.getJSONObject(0);
        assertEquals("inst-1", g.optString("task_instance_id"));
        assertEquals("fp-1", g.optString("plan_fingerprint"));
        assertEquals(0, g.optInt("action_index", -1));
        assertEquals("t1", g.optString("task_id"));
        assertEquals("p1", g.optString("plan_id"));
        assertEquals("a1", g.optString("action_id"));
        assertEquals("d1", g.optString("action_digest"));
        assertTrue(g.has("confirmation_nonce_sha"));
        assertFalse("授权描述不得回显 nonce 原文", active.toString().contains(p.nonce()));
        assertTrue(g.optLong("expires_at") > System.currentTimeMillis());
        assertTrue(g.optLong("ttl_ms") > 0 && g.optLong("ttl_ms") <= ActionGrants.MAX_TTL_MS);
    }

    @Test
    public void a2_remoteOrModelCannotIssueGrant() throws Exception {
        // 无 nonce / 伪造 nonce：一律 not_found，不产生授权
        assertEquals("not_found", ConfirmationService.respondLocal(null, true).status);
        assertEquals("not_found", ConfirmationService.respondLocal("", true).status);
        assertEquals("not_found", ConfirmationService.respondLocal("00000000000000000000000000000000", true).status);
        assertEquals(0, ActionGrants.size());
        assertEquals(0, ActionGrants.issuedCount());

        // 查询接口不泄露 nonce（远程即使拿到 pending 描述也无法构造确认）
        ConfirmationService.RegisterResult rr = register("inst-1", "fp-1", "t1", "p1", 0, "a1", "d1");
        String nonce = rr.pending.nonce();
        assertFalse(ConfirmationService.pendingList().toString().contains(nonce));
        assertFalse(rr.pending.describe().toString().contains(nonce));
        assertFalse(rr.pending.queryJson().toString().contains(nonce));

        // 无公开签发入口：ConfirmationService 无 grant/issue 类公开方法，GrantIssuer 无公开方法
        for (Method m : ConfirmationService.class.getDeclaredMethods()) {
            if (!Modifier.isPublic(m.getModifiers())) continue;
            String n = m.getName().toLowerCase();
            assertFalse("ConfirmationService 不应暴露公开签发入口：" + m.getName(),
                    n.contains("grant") || n.contains("issue"));
        }
        for (Method m : GrantIssuer.class.getDeclaredMethods()) {
            assertFalse("GrantIssuer 不应暴露公开方法：" + m.getName(), Modifier.isPublic(m.getModifiers()));
        }
        assertEquals(0, ActionGrants.size());
    }

    // ------------------------------------------------------------ 场景 3 / 4

    @Test
    public void a3_a4_grantBoundToAllDimensions() throws Exception {
        ConfirmationService.RegisterResult rr = register("inst-A", "fp-A", "tA", "pA", 2, "aA", "dgA");
        assertEquals("granted", ConfirmationService.respondLocal(rr.pending.nonce(), true).status);

        // 任一绑定维度变化（跨任务实例 / 跨计划指纹 / 跨动作位置 / 参数摘要变化 / 跨 action/plan/task）均不能消费
        ActionGrants.Binding wrongInst = new ActionGrants.Binding("inst-B", "fp-A", "tA", "pA", "aA", 2, "dgA");
        ActionGrants.Binding wrongFp = new ActionGrants.Binding("inst-A", "fp-B", "tA", "pA", "aA", 2, "dgA");
        ActionGrants.Binding wrongIdx = new ActionGrants.Binding("inst-A", "fp-A", "tA", "pA", "aA", 1, "dgA");
        ActionGrants.Binding wrongDigest = new ActionGrants.Binding("inst-A", "fp-A", "tA", "pA", "aA", 2, "dgB");
        ActionGrants.Binding wrongAction = new ActionGrants.Binding("inst-A", "fp-A", "tA", "pA", "aB", 2, "dgA");
        ActionGrants.Binding wrongPlan = new ActionGrants.Binding("inst-A", "fp-A", "tA", "pB", "aA", 2, "dgA");
        ActionGrants.Binding wrongTask = new ActionGrants.Binding("inst-A", "fp-A", "tB", "pA", "aA", 2, "dgA");

        assertFalse("跨任务实例不得消费", ActionGrants.consume(wrongInst));
        assertFalse("跨计划指纹不得消费", ActionGrants.consume(wrongFp));
        assertFalse("跨动作位置不得消费", ActionGrants.consume(wrongIdx));
        assertFalse("参数摘要变化不得消费", ActionGrants.consume(wrongDigest));
        assertFalse("跨动作 id 不得消费", ActionGrants.consume(wrongAction));
        assertFalse("跨 plan_id 不得消费", ActionGrants.consume(wrongPlan));
        assertFalse("跨 task_id 不得消费", ActionGrants.consume(wrongTask));
        assertEquals("失败的尝试不得消耗掉正确授权", 1, ActionGrants.size());

        ActionGrants.Binding right = new ActionGrants.Binding("inst-A", "fp-A", "tA", "pA", "aA", 2, "dgA");
        assertTrue(ActionGrants.consume(right));
        assertFalse(ActionGrants.consume(right));
        assertEquals(0, ActionGrants.size());
    }

    // ------------------------------------------------------------ 场景 5

    @Test
    public void a5_expiryBlocksPendingAndGrant() throws Exception {
        // Pending 过期后不能签发（用户点击也不会产生 Grant）
        ConfirmationService.setTtlForTest(80L);
        ConfirmationService.RegisterResult expired = register("inst-1", "fp-e", "tE", "pE", 0, "aE", "dE");
        Thread.sleep(150);
        ConfirmationService.RespondResult res = ConfirmationService.respondLocal(expired.pending.nonce(), true);
        assertNotEquals("过期的 Pending 不能签发授权", "granted", res.status);
        assertEquals("过期后不得产生任何授权", 0, ActionGrants.size());
        assertFalse(expired.pending.isPending());

        // purgeExpired 明确标记 EXPIRED，重复响应被拒
        ConfirmationService.RegisterResult expired2 = register("inst-1", "fp-e2", "tE2", "pE2", 0, "aE2", "dE2");
        Thread.sleep(150);
        assertTrue(ConfirmationService.purgeExpired() >= 1);
        assertEquals("EXPIRED", expired2.pending.stateName());
        assertEquals("already_resolved", ConfirmationService.respondLocal(expired2.pending.nonce(), true).status);
        assertEquals(0, ActionGrants.size());

        // Grant 过期后不能消费
        ConfirmationService.resetForTest();
        ActionGrants.resetStatsForTest();
        ConfirmationService.setTtlForTest(200L);
        ConfirmationService.RegisterResult ok = register("inst-2", "fp-g", "tG", "pG", 0, "aG", "dG");
        assertEquals("granted", ConfirmationService.respondLocal(ok.pending.nonce(), true).status);
        assertEquals(1, ActionGrants.size());
        Thread.sleep(260);
        assertFalse(ActionGrants.consume(ok.pending.binding()));
        assertEquals(0, ActionGrants.size());

        // TTL 上限 600s（即使 Pending 有效期被拉长）
        ConfirmationService.resetForTest();
        ActionGrants.resetStatsForTest();
        ConfirmationService.setTtlForTest(99_000_000L);
        ConfirmationService.RegisterResult big = register("inst-3", "fp-big", "tBig", "pBig", 0, "aBig", "dBig");
        assertEquals("granted", ConfirmationService.respondLocal(big.pending.nonce(), true).status);
        JSONObject g = ActionGrants.activeGrants().getJSONObject(0);
        assertEquals(ActionGrants.MAX_TTL_MS, g.optLong("ttl_ms"));
    }

    // ------------------------------------------------------------ 场景 6 / 7

    @Test
    public void a6_concurrentConsumeOnlyOneWins() throws Exception {
        ConfirmationService.RegisterResult rr = register("inst-1", "fp-c", "tC", "pC", 0, "aC", "dC");
        assertEquals("granted", ConfirmationService.respondLocal(rr.pending.nonce(), true).status);
        ActionGrants.Binding b = rr.pending.binding();
        int n = 12;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger wins = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    if (ActionGrants.consume(b)) wins.incrementAndGet();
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

    @Test
    public void a7_concurrentDuplicateResponseOnlyOneWins() throws Exception {
        ConfirmationService.RegisterResult rr = register("inst-1", "fp-r", "tR", "pR", 0, "aR", "dR");
        String nonce = rr.pending.nonce();
        int n = 16;
        ExecutorService pool = Executors.newFixedThreadPool(n);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        AtomicInteger granted = new AtomicInteger();
        AtomicInteger resolved = new AtomicInteger();
        for (int i = 0; i < n; i++) {
            pool.submit(() -> {
                try {
                    start.await();
                    String st = ConfirmationService.respondLocal(nonce, true).status;
                    if ("granted".equals(st)) {
                        granted.incrementAndGet();
                    } else if ("already_resolved".equals(st)) {
                        resolved.incrementAndGet();
                    }
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            });
        }
        start.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals("并发重复点『允许一次』只能成功一次", 1, granted.get());
        assertEquals(n - 1, resolved.get());
        assertEquals("只能签发一条授权", 1, ActionGrants.issuedCount());
        assertEquals(1, ActionGrants.size());
        assertEquals("GRANTED", rr.pending.stateName());
    }

    // ------------------------------------------------------------ 场景 8

    @Test
    public void a8_deniedRevokedExpiredPendingCannotIssue() {
        // 拒绝后旧 Pending 不能再签发
        ConfirmationService.RegisterResult r1 = register("inst-1", "fp-1", "t1", "p1", 0, "a1", "d1");
        String nonce1 = r1.pending.nonce();
        assertEquals("denied", ConfirmationService.respondLocal(nonce1, false).status);
        assertEquals("DENIED", r1.pending.stateName());
        assertEquals(0, ActionGrants.size());
        assertEquals("already_resolved", ConfirmationService.respondLocal(nonce1, true).status);
        assertEquals("拒绝后旧 Pending 不得签发", 0, ActionGrants.size());
        assertEquals(0, ActionGrants.issuedCount());

        // 同一绑定重新登记必须生成新的 Pending（新 nonce），不能复用已拒绝的旧 Pending
        ConfirmationService.RegisterResult r2 = register("inst-1", "fp-1", "t1", "p1", 0, "a1", "d1");
        assertTrue(r2.created);
        assertNotEquals("拒绝后重提必须生成新 nonce", nonce1, r2.pending.nonce());
        assertEquals("PENDING", r2.pending.stateName());

        // 撤销（任务级）后旧 Pending 不能签发
        ConfirmationService.revokeTask("t1");
        assertEquals("EXPIRED", r2.pending.stateName());
        assertEquals("already_resolved", ConfirmationService.respondLocal(r2.pending.nonce(), true).status);
        assertEquals(0, ActionGrants.size());

        // 撤销（动作级）后旧 Pending 不能签发
        ConfirmationService.RegisterResult r3 = register("inst-1", "fp-2", "t2", "p2", 0, "a2", "d2");
        assertEquals(1, ConfirmationService.revokeAction("t2", "a2"));
        assertEquals("EXPIRED", r3.pending.stateName());
        assertEquals("already_resolved", ConfirmationService.respondLocal(r3.pending.nonce(), true).status);
        assertEquals(0, ActionGrants.size());

        // 撤销后已签发但未消费的 Grant 被回收
        ConfirmationService.RegisterResult r4 = register("inst-1", "fp-3", "t3", "p3", 0, "a3", "d3");
        assertEquals("granted", ConfirmationService.respondLocal(r4.pending.nonce(), true).status);
        assertEquals(1, ActionGrants.size());
        ConfirmationService.revokeTask("t3");
        assertEquals(0, ActionGrants.size());
        assertFalse(ActionGrants.consume(r4.pending.binding()));
    }

    // ------------------------------------------------------------ 补充：绑定校验 / 实例复用

    @Test
    public void a9_registerRejectsIncompleteBindingAndDeduplicates() {
        assertThrows(IllegalArgumentException.class, () -> register("", "fp", "t", "p", 0, "a", "d"));
        assertThrows(IllegalArgumentException.class, () -> register("inst", "", "t", "p", 0, "a", "d"));
        assertThrows(IllegalArgumentException.class, () -> register("inst", "fp", "", "p", 0, "a", "d"));
        assertThrows(IllegalArgumentException.class, () -> register("inst", "fp", "t", "p", 0, "", "d"));
        assertThrows(IllegalArgumentException.class, () -> register("inst", "fp", "t", "p", 0, "a", ""));
        assertThrows(IllegalArgumentException.class, () -> register("inst", "fp", "t", "p", -1, "a", "d"));
        assertEquals("非法绑定不得创建任何 Pending", 0, ConfirmationService.pendingList().length());

        ConfirmationService.RegisterResult r1 = register("inst", "fp", "t", "p", 1, "a", "d");
        ConfirmationService.RegisterResult r2 = register("inst", "fp", "t", "p", 1, "a", "d");
        assertFalse("同绑定未处理完时复用同一 Pending（不重复弹窗）", r2.created);
        assertEquals(r1.pending.nonce(), r2.pending.nonce());
        // 同动作但不同计划 / 实例 / 位置 → 不同 Pending
        ConfirmationService.RegisterResult other = register("inst", "fp", "t", "p", 2, "a", "d");
        assertTrue(other.created);
        assertNotEquals(r1.pending.nonce(), other.pending.nonce());
        assertEquals(2, ConfirmationService.pendingList().length());
    }

    @Test
    public void a10_instanceReusedOnlyWithinConfirmationWindow() {
        ConfirmationService.RegisterResult rr = register("inst-X", "fp-X", "tX", "pX", 0, "aX", "dX");
        // 待确认期间：同任务重发计划复用实例 X，其他任务不复用
        assertEquals("待确认期间复用任务实例", "inst-X",
                ConfirmationService.reuseInstanceIdForTask("tX", "new-1"));
        assertEquals("其他任务必须使用新实例", "new-2",
                ConfirmationService.reuseInstanceIdForTask("tOther", "new-2"));

        // 用户确认后（Grant 未消费）：仍复用实例 X，重发计划才能命中绑定 Grant
        assertEquals("granted", ConfirmationService.respondLocal(rr.pending.nonce(), true).status);
        assertEquals("已确认待消费时复用任务实例", "inst-X",
                ConfirmationService.reuseInstanceIdForTask("tX", "new-3"));
        assertTrue(ActionGrants.consume(rr.pending.binding()));

        // 授权已消费且无待确认项：下一次执行使用新实例
        assertEquals("确认窗口结束后使用新实例", "new-4",
                ConfirmationService.reuseInstanceIdForTask("tX", "new-4"));

        // 拒绝后不再复用
        ConfirmationService.RegisterResult r2 = register("inst-Y", "fp-Y", "tY", "pY", 0, "aY", "dY");
        assertEquals("inst-Y", ConfirmationService.reuseInstanceIdForTask("tY", "new-5"));
        assertEquals("denied", ConfirmationService.respondLocal(r2.pending.nonce(), false).status);
        assertEquals("拒绝后使用新实例", "new-6",
                ConfirmationService.reuseInstanceIdForTask("tY", "new-6"));
    }

    private static void assertThrows(Class<? extends Throwable> type, Runnable r) {
        try {
            r.run();
            fail("期望抛出 " + type.getSimpleName());
        } catch (Throwable t) {
            if (!type.isInstance(t)) {
                fail("期望 " + type.getSimpleName() + "，实际 " + t);
            }
        }
    }
}
