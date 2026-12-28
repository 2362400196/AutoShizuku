# APERT Runtime 下一轮改造记录（P0–P3）

对应文档：《APERT 下一轮 Runtime 改造任务书》（资料库节点 `DYtAfHHbct1h547SzUgQjc`）。
基线：v1.39.0（commit `a08774e`）。每个阶段独立提交，测试命令与结果见各节。

---

## P0-1 UNCERTAIN 状态不被无 postcondition 分支覆盖

### 变更清单

- 新增 `app/src/main/java/com/shizuku/toolbox/agent/StepVerifyPolicy.java`：纯 Java 的后置验证阶段状态迁移策略，
  由 `AgentRuntime.verifyStep` 与 `ActionBatchExecutor` 共同调用（非第二套执行入口，不绕过任何安全校验）。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/AgentRuntime.java`：
  - `verifyStep` 删除「无 postcondition 直接 `sr.status = SUCCEEDED`」分支，改为调用 `StepVerifyPolicy.noPostcondition`，
    只保留 Dispatcher 已给出的状态；
  - 新增独立终态常量 `ST_UNCERTAIN = "UNCERTAIN"`，纳入 `isRecoveryStatus`（UNCERTAIN 进入恢复预算与审计）；
  - 有 postcondition 时：验证通过按状态机收敛为 `SUCCEEDED`（原派发效果为 UNCERTAIN 时从待核实列表移除并写
    `uncertain_resolved` 审计）；验证失败时原派发状态为 UNCERTAIN 则保持步骤/任务 `UNCERTAIN` 并说明原因，
    否则保持 `POSTCONDITION_FAILED`；总超时返回 `TOTAL_TIMEOUT`；
  - `finally` 防重放终态：`final_status=UNCERTAIN` 时 `PlanReplayGuard.markUncertain`（保留占位，不释放、不视为完成）。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/ActionBatchExecutor.java`：
  - 验证阶段结束后步骤仍为 `RUNNING/PENDING`（驱动未给出终态）时，不再兜底改为 `SUCCEEDED`，
    改为按 `StepVerifyPolicy.unresolvedStatus` 标记 `UNCERTAIN`（`VERIFY_STATUS_UNRESOLVED`）并停止计划
    （`stopPhase=verify_unresolved`）。
- 测试：新增 `StepVerifyPolicyTest`（9 例），扩充 `ActionBatchExecutorTest`（6 例）。

### 状态迁移说明

| 场景 | Dispatcher 结果 | 后置条件 | 步骤终态 | 计划终态 | 后续步骤 |
| --- | --- | --- | --- | --- | --- |
| 普通无 postcondition 动作 | `SUCCEEDED` / `SKIPPED` | 无 | 保留原状态 | 沿用 | 继续 |
| 效果未核实（`effect_status=uncertain`） | `UNCERTAIN` | 无 | `UNCERTAIN`（`EFFECT_UNCERTAIN_UNVERIFIED`） | `UNCERTAIN` | 停止 |
| 派发失败 | `FAILED` | 无 | `FAILED` | `FAILED` | 停止 |
| 验证结束仍未决 | `RUNNING`/`PENDING`/空 | 无 | `UNCERTAIN`（`VERIFY_STATUS_UNRESOLVED`） | `UNCERTAIN` | 停止 |
| 重新感知后后置条件通过 | 任意（含先 `UNCERTAIN`） | 有 | `SUCCEEDED` | 沿用（收敛） | 继续 |
| 后置条件未通过且原派发未核实 | 原 `UNCERTAIN` | 有 | `UNCERTAIN`（`POSTCONDITION_FAILED`） | `UNCERTAIN` | 停止 |
| 后置条件未通过且原派发已确认 | 原 `SUCCEEDED` | 有 | `FAILED`（`POSTCONDITION_FAILED`） | `POSTCONDITION_FAILED` | 停止 |
| 后置验证期间总超时 | 任意 | 有 | `FAILED`（`TOTAL_TIMEOUT`） | `TOTAL_TIMEOUT` | 停止 |

说明：`ActionBatchExecutor` 仍保留通用安全边界——任一步骤 `FAILED/UNCERTAIN` 后，后续有副作用步骤默认
`BLOCKED_AFTER_FAILURE` 停止；本阶段在此之上把 `UNCERTAIN` 自身升级为显式终态并停止后续全部步骤。
任务结果对象包含 `final_status=UNCERTAIN`、`error`（可诊断原因）、`uncertain_actions` 与 `verification_hint`，
不把「动作超时/效果未核实」等同于「动作未发生」。

### 测试命令与结果

```bash
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:testDebugUnitTest \
  --tests "com.shizuku.toolbox.agent.ActionBatchExecutorTest" \
  --tests "com.shizuku.toolbox.agent.StepVerifyPolicyTest"
# 修改前（仅新增测试）：29 tests completed, 1 failed（verifyLeavesRunning 被旧执行器补成 SUCCEEDED）
# 修改后：通过

JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# tests=247 failures=0 errors=0 skipped=0
```

---

## P0-2 PlanReplayGuard 活跃任务 TTL 生命周期

### 变更清单

- 重构 `app/src/main/java/com/shizuku/toolbox/agent/PlanReplayGuard.java`：
  - 状态机保留 `CLAIMED / DISPATCHED / COMPLETED / UNCERTAIN`，三类时间语义分离：
    - claim TTL（`CLAIMED` 短有效期，默认 30s，`DEFAULT_CLAIM_TTL_MS`）；
    - 执行租约（`DISPATCHED`，默认 60s，`DEFAULT_EXECUTION_LEASE_MS`）与最大执行生命周期
      （默认 10min，`DEFAULT_MAX_EXECUTION_MS`）；
    - 保留期：`COMPLETED` 从 `completedAt` 起算 10min；`UNCERTAIN` 从首次进入 `uncertainAt` 起算 15min。
  - 新增 `renewLease(fingerprint, instanceId)`：仅当前 owner 可续租；`DISPATCHED` 在最大生命周期内延长租约，
    超最大生命周期 / 租约过期时先转为可诊断 `UNCERTAIN`（`uncertain_reason=execution_lifetime_exceeded`
    / `execution_lease_expired`）再返回 false；`CLAIMED` owner 续期仍限于未派发阶段的 claim TTL。
  - `markDispatched`：`CLAIMED→DISPATCHED` 建立租约与最大生命周期；`DISPATCHED`（owner）幂等并续租；
    `COMPLETED/UNCERTAIN` 不可回退；非 owner / 过期返回 false。
  - `markCompleted`：从完成时间计算防重放保留期；已 `COMPLETED` 幂等且不延长保留期；不可回退。
  - `markUncertain`：从首次进入 UNCERTAIN 时间计算保留期；重复标记幂等且不延长；不可当普通失败释放。
  - 过期清理 `sweepLocked`：仅清理满足各自状态策略的记录；过期 DISPATCHED 先转 UNCERTAIN 保留，
    不静默删除；容量满时新 claim 返回 `CAPACITY_EXCEEDED`，绝不淘汰活跃/不确定记录。
  - 并发：claim / 状态迁移 / 续租 / 释放 / 过期清理统一在一把锁内原子完成；新增可注入时钟与时长测试钩子
    （`setClockForTest` / `setTimingsForTest`，仅同包单测使用）。
  - `describe()` 输出分阶段字段：`claim_ttl_ms/claim_expires_at/dispatched_at/lease_expires_at/
    max_execution_at/lease_renewals/completed_at/replay_retention_expires_at/uncertain_at/
    uncertain_expires_at/uncertain_reason`，并保留 `expires_at` 为当前阶段有效期以兼容旧调用。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/AgentRuntime.java`：
  - `claim` 使用 `DEFAULT_CLAIM_TTL_MS`（短 claim TTL）；
  - `prepareStep` 每步开始调用 `PlanReplayGuard.renewLease` 续租执行租约；续租失败（租约过期/超最大生命周期）
    立即停止后续动作，终态显式 `UNCERTAIN`（占位已为 UNCERTAIN）或 `DUPLICATE_PLAN`，写 `plan_lease_lost` 审计；
  - `dispatchStep` 中 `markDispatched` 失败区分占位状态：已转 UNCERTAIN 时步骤/计划终态为 UNCERTAIN
    （`PLAN_LEASE_LOST`），否则保持 `DUPLICATE_PLAN`；`plan_claim_lost` 审计补充占位状态与 describe 详情。
- 测试：`PlanReplayGuardTest` 新增 10 例（DISPATCHED 跨 claim TTL 仍防重放、owner/非 owner 续租、
  租约过期转可诊断 UNCERTAIN 而非删除、超最大生命周期转 UNCERTAIN、UNCERTAIN 保留期从进入时间起算且幂等不延长、
  COMPLETED 保留期从完成时间起算、旧 owner 不能释放/续租/覆盖新 owner、容量满保护活跃 DISPATCHED/UNCERTAIN、
  并发 claim/续租/清理无重复 owner、并发租约到期竞争不产生新 owner），既有 18 例全部保持通过。

### 生命周期状态迁移说明

| 当前状态 | 触发 | 结果 | 说明 |
| --- | --- | --- | --- |
| 无 / CLAIMED 已过 claim TTL | `claim` | `CLAIMED`（短 TTL） | 容量满且无过期可清 → `CAPACITY_EXCEEDED` |
| `CLAIMED` | owner `releaseIfOwned` | 移除 | 仅未派发阶段可安全释放；非 owner 拒绝 |
| `CLAIMED` | owner `markDispatched` | `DISPATCHED` + 租约/最大生命周期 | 初始 claim TTL 对 DISPATCHED 不再生效 |
| `DISPATCHED` | owner `renewLease` / `markDispatched` | 租约延长（封顶 maxExecutionAt） | 非 owner 拒绝 |
| `DISPATCHED` 租约到期 | 任意读取/清理/续租 | `UNCERTAIN`（`execution_lease_expired`） | 不静默删除；保留期从 `uncertainAt` 起算 |
| `DISPATCHED` 超最大生命周期 | 任意读取/清理/续租 | `UNCERTAIN`（`execution_lifetime_exceeded`） | 同上 |
| 任意未完成状态 | owner `markCompleted` | `COMPLETED`（保留期从 `completedAt` 起算） | `COMPLETED` 不可回退/释放；幂等不延长 |
| `CLAIMED/DISPATCHED/UNCERTAIN` | owner `markUncertain` | `UNCERTAIN`（保留期从首次进入起算） | 幂等不延长；不可当普通失败释放 |
| `COMPLETED/UNCERTAIN` 保留期到期 | 任意读取/清理 | 移除 | 仅按各自保留策略清理 |

### 测试命令与结果

```bash
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:testDebugUnitTest \
  --tests "com.shizuku.toolbox.agent.PlanReplayGuardTest"
# 28 tests completed（修正一处测试断言后通过）

JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# tests=257 failures=0 errors=0 skipped=0
```
