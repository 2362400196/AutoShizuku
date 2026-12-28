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
