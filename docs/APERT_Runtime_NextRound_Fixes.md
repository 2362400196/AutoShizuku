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

---

## P1 EventWaiter 主动唤醒 / 事件竞态 / 虚拟屏独立等待源

### 变更清单

- `app/src/main/java/com/shizuku/toolbox/agent/EventWaiter.java`（重构等待循环与令牌能力）：
  - `CancellationToken` 保持函数式接口兼容旧 lambda，新增默认方法 `cancel()/register(Runnable)/unregister(Runnable)/supportsWakeup()`；
    新增 `CancellationToken.Signal`：`cancel()` 设置取消标记并同步执行已注册唤醒回调（幂等），
    `register/unregister` 管理唤醒回调，`supportsWakeup()=true`；`cancel()` 主动 `notifyAll` 等待线程，
    正常等待不再依赖固定 ~20ms cancel slice 轮询（仅不支持回调的旧式 lambda 令牌保留有界重检间隔）。
  - deadline 用单调时钟 `System.nanoTime()` + `Object.wait(ms, nanos)` 定时等待；`waitUntilNanos` 按剩余时间精确等待。
  - 事件只触发条件重检查；取消与事件同时到达时取消优先；未被过滤接受的无关事件不触发求值/不直接成功。
  - 源可用性变化回调（`EventSource.addAvailabilityListener/removeAvailabilityListener/supportsAvailabilityEvents`）：
    主屏无障碍连接/断开、虚拟屏创建/销毁/宿主断连时主动唤醒等待者；服务断开/源不可用且条件未满足时
    显式返回 `SOURCE_UNAVAILABLE("source_unavailable")`，不静默成功；`!pushCapable` 的可用源按同一路径降级。
  - 降级兜底：源不可用或无推送能力时使用低频、有上限（`MAX_FALLBACK_POLLS`）兜底轮询；
    `WaitResult` 新增 `degradedWait` 与 JSON `degraded_wait=true`，`metrics()` 新增 `event_wait_degraded`。
  - 所有退出路径（满足/超时/取消/中断/异常）在 `finally` 注销取消回调、可用性监听与事件监听，无泄漏。
- `app/src/main/java/com/shizuku/toolbox/agent/VirtualDisplayEventSource.java`（新增，纯 Java）：
  - 按 `displayId` 独立维护版本/可用性/推送能力/监听者/可用性监听者；生命周期事件（创建/销毁/断连）
    与帧到达事件（`EVENT_FRAME`）独立版本递增，绝不使用主屏 `UiTreeService.stateEpoch`。
  - 首个监听者注册触发 `WATCH 1`、最后一个注销触发 `WATCH 0`（`WatchHook` 由 `ShellManager` 注入），
    避免无等待者时宿主持续推送占满 socket；`pushCapable=false`（旧宿主 VDHOST/1 或未确认）时由 EventWaiter 标记 `degraded_wait=true`。
- `app/src/main/java/com/shizuku/toolbox/agent/EventSources.java`（新增）：`forDisplay(displayId)` 主屏→`UiTreeService.eventSource()`，
  虚拟屏→`VirtualDisplayEventSource.forDisplay(displayId)`。
- `vdhost/src/com/shizuku/toolbox/vd/VdHost.java` + 重新编译 `app/src/main/assets/vdhost.dex`：
  - 握手升级为 `OK VDHOST/2`（客户端兼容 `/1` 旧宿主）；新增 `WATCH 1|0` 命令；
  - 帧消费线程在新帧到达时按最小间隔 40ms 推送 `EVENT FRAME <displayId> <seq>`；
  - 引入 `WRITE_LOCK` 串行化响应与推送事件写入（FRAME 头+JPEG 载荷原子写出，避免事件行插入二进制载荷）。
- `app/src/main/java/com/shizuku/toolbox/ShellManager.java`：
  - 握手解析宿主版本并记录 `vdPushCapable`；`vdRequestLocked/vdShotLocked` 统一经 `readVdResponseLine`
    跳过/分发 `EVENT` 行；新增 `handleVdEventLine` → `VirtualDisplayEventSource.onFrame`；
  - 创建/状态/销毁/关闭连接时更新虚拟屏事件源状态（active/pushCapable/宿主不可用）；
  - 构造时注入 `VirtualDisplayEventSource.setWatchHook(this::vdSetWatch)`，重连时若有等待者自动补发 `WATCH 1`。
- `app/src/main/java/com/shizuku/toolbox/service/UiTreeService.java`：
  - 事件源新增可用性监听（`supportsAvailabilityEvents=true`）；`onServiceConnected/onUnbind/onDestroy`
    主动通知可用性变化，唤醒等待者（不再靠轮询发现无障碍断开）。
- `app/src/main/java/com/shizuku/toolbox/agent/Verifier.java`：
  - `defaultWaiter` 按 `perception.display()` 选择 `EventSources.forDisplay`（虚拟屏不再直接退化为 `UNAVAILABLE_SOURCE`）；
  - 新增 `verifyWaitWithToken(cond, timeoutMs, pollMs, CancellationToken)`；旧 `BooleanSupplier` 签名保持兼容；
  - `VerifyResult` 增加 `waitStatus/degradedWait/sourceUnavailable`，`toJson` 输出 `wait_status/degraded_wait/source_unavailable`；
    源不可用返回明确 `SOURCE_UNAVAILABLE` 详情，不伪装成超时/成功。
- `app/src/main/java/com/shizuku/toolbox/agent/ActionDispatcher.java`：
  - 按 `display` 构造 `waitSource = EventSources.forDisplay(display)`，`waiter` 使用该源；
  - `waitEpochChange` 读 `waitSource.currentVersion()`（主屏=stateEpoch，虚拟屏=虚拟屏独立版本），不再对虚拟屏直接返回 false；
  - 虚拟屏在源可用且 `pushCapable` 时纳入动作效果核实（帧到达事件确认，`input_text` 焦点回读仍仅主屏）；
  - `settleAfterChange` 虚拟屏走虚拟屏事件源等待（帧变化或超时，可被取消唤醒），不读主屏 `stateEpoch`；
  - 新增 `setCancellation(CancellationToken)`，等待使用主动唤醒令牌（未设置时退回旧式 `cancelHook` lambda）；
  - `wait_until` 对 `SOURCE_UNAVAILABLE` 显式返回 `FAILED` + `SOURCE_UNAVAILABLE` 原因；`degradedWait` 记录到 `DispatchResult` 与备注。
- `app/src/main/java/com/shizuku/toolbox/agent/AgentRuntime.java`：
  - 新增 `CANCEL_SIGNALS`（taskId→`CancellationToken.Signal`）：任务注册时绑定，`requestCancel` 成功时立即 `cancel()` 主动唤醒
    同任务事件等待者；finally 清理；`dispatcher.setCancellation(cancelSignal)`；
  - 后置条件 / completion 验证改用 `verifyWaitWithToken(..., cancelSignal)`，等待预算按任务剩余总 deadline 截断。
- 测试：
  - `EventWaiterTest` 新增 10 例：Signal 主动取消不等大切片、取消前直接返回无注册无回调泄漏、
    满足/超时/中断路径回调与监听释放、取消与事件同时到达取消优先、并发取消/事件竞态无超时无泄漏、
    无关事件不触发成功、可用性断开唤醒转兜底、源不可用显式 `SOURCE_UNAVAILABLE` + `degraded_wait`、
    可用源无推送能力降级标记（超时为 TIMEOUT 而非 SOURCE_UNAVAILABLE）、单调时钟定时等待精度。
  - 新增 `VirtualDisplayWaitTest`（10 例）：虚拟屏帧事件满足、无帧超时、Signal 取消主动唤醒、
    宿主断连返回 `SOURCE_UNAVAILABLE`、断连唤醒转低频兜底提前满足、旧宿主无推送能力 `degraded_wait`、
    按 displayId 版本隔离、`EventSources` 按 displayId 选择独立源、WATCH 钩子随监听者生命周期触发、
    Verifier 虚拟屏默认等待源 + 取消 + 断连显式 `SOURCE_UNAVAILABLE`/`degraded_wait` JSON。
  - 说明：`VirtualDisplayWindowService` 是主屏悬浮小窗 UI（约 600ms 轮询抓帧显示），本身不产生状态事件源；
    虚拟屏状态变化源改由 VdHost 帧推送 + ShellManager 生命周期/断连状态提供，旧宿主自动降级并标记 `degraded_wait=true`。

### 测试命令与结果

```bash
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:testDebugUnitTest \
  --tests "com.shizuku.toolbox.agent.EventWaiterTest" \
  --tests "com.shizuku.toolbox.agent.VirtualDisplayWaitTest"
# EventWaiterTest 32 tests, VirtualDisplayWaitTest 10 tests，0 失败

JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# tests=277 failures=0 errors=0 skipped=0
```

### 未解决问题 / 后续阶段

- P4 真机验收时需确认设备侧旧 `autoshizuku_vd.dex` 被新资产替换（宿主进程退出/重启后握手为 `VDHOST/2`，
  帧事件推送生效；若仍是旧宿主则以 `degraded_wait=true` 低频兜底运行，行为安全但非事件驱动）。
- `EventWaiter` 选择 `degraded_wait` 目前体现在 `WaitResult`/`EventWaiter.metrics()`/`DispatchResult`/`VerifyResult`，
  任务级指标汇聚（含 `degraded_wait` 统计）在 P3 统一接入 `MetricsContext`。
- `McpCore.applySkillVerifier` 仍使用旧 `BooleanSupplier` 取消签名（按剩余总超时截断等待预算）；
  其等待由 deadline 预算截断，不依赖长取消切片。

---

## P2：Adaptive Execution 真正控制执行路径（策略 → 适配器 → 统一安全边界）

### 变更清单

- 新增 `app/src/main/java/com/shizuku/toolbox/agent/`（纯 Java，可 JVM 单测）：
  - `ExecutionAdapter.java`：执行适配器接口（`name()/strategy()/execute(AdapterContext)`）。
  - `AdapterContext.java`：适配器上下文 + 端口接口（`ActionDispatch`、`VisionLocate`、`RecoveryProbe`、`RecoveryBudget`）；
    `DEFAULT_BUDGET` 直接委托 `ExecutionStrategySelector` 的任务级恢复计数，不新建重复预算缓存。
  - `AdapterResult.java`：适配器执行结果（策略/适配器/是否派发/改写动作/定位失败/恢复结果/重新感知状态等）与 `toJson()`。
  - `NativeActionAdapter.java`：Native 策略（`launch_app` 包名校验纵深防御、`press_back/key/capture_screen/wait_until` 等），
    经统一派发端口委托既有 `ActionDispatcher`。
  - `SemanticActionAdapter.java`：Semantic 策略（无障碍节点/文本/资源 ID 定位），派发委托 `ActionDispatcher`；
    `TARGET_NOT_FOUND`/`AMBIGUOUS_MATCH` 标记 `locateFailed`。
  - `VisionActionAdapter.java`：Vision 策略（截图/OCR 文本定位中心坐标）；对 `click_node/long_click_node/find_node`
    按 selector 文本 OCR 定位并改写为既有 `tap`/`swipe` 坐标动作（保留 id/前后置条件/超时/重试/风险标记）后统一派发；
    `find_node` 只读返回坐标不派发；OCR 未命中返回真实 `TARGET_NOT_FOUND`，不猜测坐标。
  - `RecoveryCoordinator.java`：Recovery 策略（重新感知核实、恢复预算/deadline 守卫、副作用 UNCERTAIN 禁止自动重派、
    明确返回 `BLOCKED_UNCERTAIN_SIDE_EFFECT / DENIED_LIMIT / DENIED_DEADLINE / PROBE_UNAVAILABLE / RECOVERED /
    REPLAN_REQUIRED / RECOVERY_ERROR`）。
  - `RecoveryState.java`：重新感知摘要（版本/前台/语义可用性，不保留页面文本原文）。
  - `ExecutionAdapterRegistry.java`：策略 → 适配器注册表（Native/Semantic/Vision/Recovery）；
    未知策略回退 Semantic，Semantic 缺失时返回 `FailClosedAdapter`（`PRECONDITION_FAILED`，不静默成功）；支持测试注入替身。
  - `AdaptiveExecutionController.java`：自适应执行控制器（调用选择器 → 注册表解析适配器 → 真实执行；
    统一失败类型映射 `classifyFailure`；副作用强制不自动重试；语义定位失败按规则切 Vision 一次；
    恢复预算与最大派发次数/总 deadline/取消/占位校验守卫；输出逐轮 `DecisionRecord`）。
- 修改 `ExecutionStrategySelector.java`：`Context` 新增 `previousStrategy`；新增 `isLocateFailure`；
  Recovery 分支新增「上一策略 semantic 且语义定位失败（UI 动作）→ 切换 Vision（deadline 到期/预算耗尽则明确拒绝）」。
- 修改 `StepResult.java`、`TraceRecorder.java`：新增并输出 `adapter / failure_kind / recovery_result / recovery_count`。
- 修改 `AgentRuntime.java`：
  - `StepDriver.dispatchStep` 原有「仅选择策略记日志 + 自建重试循环」替换为 `AdaptiveExecutionController` 真实执行；
    Hooks 接入既有 `PlanReplayGuard.markDispatched`（派发前占位校验）、`dispatcher.dispatch(action, cancelled)`、
    派发计数/等待退避/取消、Vision OCR 定位（复用 `PerceptionProvider` OCR 快照或 `ScreenOcr.read` 显式截屏识别）、
    重新感知（`PerceptionProvider.snapshotLight`）。
  - 真实失败路径填充 `failureKind/recoveryResult`：派发失败（控制器映射）、语义/视觉定位失败、副作用 UNCERTAIN、
    后置条件失败/超时、无后置条件 UNCERTAIN、前置条件失败、页面偏离 `REPLAN_REQUIRED`、占位/租约丢失、
    取消/总超时、确认授权缺失/超时/拒绝、`NEEDS_USER`、`BLOCKED_AFTER_FAILURE`；写入 `StepResult`、`TraceRecorder.Step`、
    `action`/`recovery_result`/`strategy_selected`/`step_result` 审计与动作结果 JSON。
  - 恢复预算记账调和：控制器/`RecoveryCoordinator` 在真实失败路径已记账时不重复 `recordRecovery`/`recordRecovery` 指标；
    `DENIED_LIMIT` 直接输出 `recovery_budget_exhausted` 与明确拒绝原因（不静默继续、不无限重试）。
- 测试 `AdaptiveExecutionTest.java`（24 例，含原 21 例 + 并发/集成 3 例）。

### 关键实现语义（对应任务书 §5）

- 策略不再只写日志：每次决策记录 `strategy / strategy_reason / adapter`，并进入对应适配器真实执行；
  单测通过注册表注入记录型替身证明「只调用对应适配器、其余端口 0 次」。
- Native / Semantic / Vision 均经 `AdapterContext.ActionDispatch` → `ActionDispatcher.dispatch` 统一派发，
  `AgentRuntime` 的校验、风险策略、授权、防重放占位、审计、取消边界保持不变（不建第二入口）。
- 语义定位失败（`TARGET_NOT_FOUND`/`AMBIGUOUS_MATCH`）且上一策略为 semantic：下一轮切 Vision 仅一次；
  Vision 仍定位失败 → Recovery 重新感知并按要求重新规划（`REPLAN_REQUIRED`），不无限重试语义/视觉。
- 副作用动作任何失败/效果 UNCERTAIN：不自动重派同一动作；Recovery 先重新感知核实，返回
  `BLOCKED_UNCERTAIN_SIDE_EFFECT` + `replan_required=true`，不消耗恢复预算但保留明确失败/不确定结果。
- 每任务恢复次数达上限或总 deadline 到期：Recovery 明确返回 `DENIED_LIMIT`/`DENIED_DEADLINE`，
  控制器停止循环并保留失败状态；任务终态输出 `recovery_budget_exhausted` 与原因。
- 任务级恢复预算并发隔离：不同 `taskId` 使用各自独立计数（并发测试验证互不消耗/串扰）。

### 测试命令与结果

```bash
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:testDebugUnitTest \
  --tests "com.shizuku.toolbox.agent.AdaptiveExecutionTest"
# 24 tests, 0 failed（含 3 例并发/集成：5 类策略×25 轮并发路由不串扰、
# 6 任务并发真实恢复预算隔离、真实组件跨重规划恢复预算 3 次后 DENIED_LIMIT）

JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# tests=301 failures=0 errors=0 skipped=0
```

### 未解决问题 / 后续阶段

- 任务书 §5 要求「策略选择原因、适配器名称、失败类型和恢复结果写入 Trace」已落到 `StepResult`、
  `TraceRecorder.Step`（JSON 字段 `strategy/strategy_reason/adapter/failure_kind/recovery_result/recovery_count`）与审计日志；
  任务级汇总指标（`recovery_count`/`replan_count`/`uncertain_side_effect_count` 等按任务隔离统计）在 P3 统一接入 `MetricsContext`。
- Vision 适配器当前为 OCR 文本定位（复用 `ScreenOcr`/感知快照），未引入视觉模型坐标推理；仅按任务书允许的截图/OCR/坐标方式执行。
- 真机行为（OCR 冷启动、虚拟屏事件等待、语义→Vision 真实切换）需在 P4 真机 Benchmark 中按固定任务集验证并如实记录。

---

## P3：统一单调时钟与任务级指标隔离（MetricsContext）

### 变更清单

- 新增 `app/src/main/java/com/shizuku/toolbox/agent/MetricsContext.java`（纯 Java，可 JVM 单测）：
  - 每个 `taskInstanceId / traceId` 拥有独立上下文实例，持有任务类型、设备维度、单调时钟起点、
    规划/感知/截图/OCR/UI Tree/缓存/派发/等待/验证/重规划/恢复/不确定副作用/步骤明细；
  - 所有记账方法在**发生时**由 `RuntimeMetrics` 直接写入当前线程绑定上下文（`synchronized` 保证同一任务
    跨线程并发记账不丢更新）；任务结束 `close()` 后拒绝迟到写入；
  - 线程绑定与显式跨线程传递：`current()`、`runWith(ctx, Runnable)`、`callWith(ctx, Callable)`、
    `wrap(ctx, Runnable/Callable)`；未显式传递的线程只影响全局总览，不写入任何任务级统计。
- 重构 `RuntimeMetrics.java`：
  - 移除内部 `TaskStat`，`ACTIVE_TASKS` 改为 `ConcurrentHashMap<String, MetricsContext>`，
    线程绑定改由 `MetricsContext` 维护；新增 4 参 `beginTask(traceId, taskInstanceId, taskId, taskType)`
    （3 参重载兼容，实例 ID 回退为 taskId），返回创建的任务上下文；
  - 新增发生时直接记账接口：`recordSnapshot(ms)`、`recordUiTree(ms)`、`recordScreenshot()`、
    `recordOcr(ms)`、`recordCache(hit)`；`recordDispatch/recordEventWait/recordVerify/recordPlanning/
    recordReplan/recordRecovery/recordUncertain/recordStep/incScreenshot` 统一路由到当前 `MetricsContext`；
  - 全局 `DurationBucket` 增加 `ocr_latency_ms`，`snapshot()` 输出 `metrics_version=3`、
    `ocr_latency_ms`、`ocr_count`（`screenshot_count` 现同时统计感知截图与 `capture_screen`）；
  - 任务摘要新增 `task_instance_id`、`task_total_latency_ms`（与 `total_latency_ms` 同值）、
    `ocr_latency_ms`、`started_at_monotonic_ms`、`started_at_wall_clock_ms`，步骤明细输出 `duration_ms`；
    任务类型分组 `groups.by_task_type.*.success_rate` 保持不变；
  - `attachPerceptionCounts` 标记 `@Deprecated` 仅作兼容/单测保留，执行路径不再调用。
- 修改 `PerceptionProvider.java`：
  - 感知计时统一改用 `RuntimeMetrics.nowMs()`（与缓存 TTL/快照 `capturedAt` 同口径）；
  - `snapshotLight()` 命中/未命中时直接调用 `recordSnapshot/recordUiTree/recordCache`，不再依赖全局计数器差值；
  - `applyOcrFallbackLayered` 在 OCR 层未命中、真实调用 `ScreenOcr.read` 时直接调用
    `recordScreenshot()` 与计时后的 `recordOcr(elapsedMs)`（覆盖截图 + 识别往返耗时）；
  - `PerceptionCache` 的全局计数保留，仅作为感知组件自身的系统总览指标。
- 修改 `AgentRuntime.java`：
  - `RuntimeMetrics.beginTask(traceId, instanceId, taskId, taskTypeLabel)` 在实例 ID 确定后绑定；
  - 删除 `perceptionStart = PerceptionProvider.counterSnapshot()` 与 finally 中的全局差值计算，
    `perception_stats` 直接读取当前任务上下文摘要（并补充 `ocr_latency_ms/snapshot_latency_ms/ui_tree_latency_ms`）；
  - `visionLocateByText` 显式截屏 OCR 路径同样直接记入截图次数与 OCR 耗时；
  - 全部 `SystemClock.uptimeMillis()` 改为 `RuntimeMetrics.nowMs()`；`trace` 步骤同步
    `startedAtMonotonicMs/endedAtMonotonicMs/wallClockTimestamp`，`step_result` 审计新增单调起止与 `duration_ms`；
  - `task_end` 审计补充 `screenshot_count/ocr_count/ocr_latency_ms`。
- 修改 `ActionBatchExecutor.java`、`StepResult.java`：
  - 步骤起止改用上下文注入的单调时钟：`startedAtMonotonicMs/endedAtMonotonicMs/durationMs`；
    `wallClockTimestamp`（及兼容字段 `startedAtMs/endedAtMs`）仅作展示/关联，不参与耗时计算；
  - `StepResult.toJson()` 输出 `started_at_monotonic_ms/ended_at_monotonic_ms/wall_clock_timestamp/duration_ms`。
- 修改 `TraceRecorder.java`：`TaskTrace.startedAtMonotonicMs` + `finish()` 的 `total_ms` 改用单调时钟；
  `Step` 新增单调起止与 `duration_ms` 输出。
- 修改 `BatchExecutionContext.java`：默认时间源统一为 `RuntimeMetrics.nowMs()`；
- 修改 `ActionDispatcher.java`、`Verifier.java`：耗时/等待统一使用 `RuntimeMetrics.nowMs()`。
- 测试：新增 `MetricsP3Test.java`（7 例，先写测试确认红灯后再实现），原有 `RuntimeMetricsTest`/`ActionBatchExecutorTest` 保持通过。

### 关键实现语义（对应任务书 §6）

- §6.1 单调时钟：所有 duration（任务总耗时、步耗时、Trace 总耗时、派发/等待/验证/OCR/感知耗时）都来自
  `RuntimeMetrics.nowMs()` 或 `BatchExecutionContext.nowUptimeMs()`（AgentRuntime 注入 `RuntimeMetrics::nowMs`）；
  墙上时钟仅出现在 `started_at_ms/started_at/wall_clock_timestamp/updated_at` 等展示/关联字段。
- §6.2 任务级隔离：每个任务独立 `MetricsContext`，感知/截图/OCR/UI Tree/动作/等待/验证/重规划/恢复/不确定副作用
  发生时直接记入当前任务上下文；并发任务的计数互不串扰（6 线程 × 8 任务不同数量/耗时段精确断言）；
  跨线程通过 `MetricsContext.runWith/callWith/wrap` 显式传递（测试验证携带线程计入、未携带线程不污染任务）；
  同一上下文被多线程并发记账 4×50 次无丢失；任务结束后迟到写入被忽略。
- §6.3 指标输出：任务摘要输出 `task_total_latency_ms / planning_latency_ms / model_call_count /
  snapshot_latency_ms / screenshot_count / ui_tree_latency_ms / ui_tree_count / ocr_latency_ms / ocr_count /
  dispatch_latency_ms / event_wait_latency_ms / verification_latency_ms / replan_count / recovery_count /
  uncertain_side_effect_count`，`groups.by_task_type` 按任务类型输出 `success_rate`；
  全局 `snapshot()` 保留 12 项指标并新增 `ocr_latency_ms/ocr_count`（`metrics_version=3`）。

### 测试命令与结果

```bash
# 先补测试确认红灯（编译失败：缺少 MetricsContext/新字段/新接口），再实现
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:testDebugUnitTest \
  --tests "com.shizuku.toolbox.agent.MetricsP3Test" --tests "com.shizuku.toolbox.agent.RuntimeMetricsTest" \
  --tests "com.shizuku.toolbox.agent.ActionBatchExecutorTest"
# MetricsP3Test 7 / RuntimeMetricsTest 15 / ActionBatchExecutorTest 20：0 failed

JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# tests=308 failures=0 errors=0 skipped=0
# APK: app/build/outputs/apk/debug/app-debug.apk 6926762 bytes
```

### 未解决问题 / 后续阶段

- `ocr_latency_ms` 统计口径为 `ScreenOcr.read` 单次调用耗时（截图 + 识别往返）；当前 `ScreenOcr` 未拆分
  截图与识别两段耗时，如需分别统计需在 `ScreenOcr` 内部进一步埋点。
- `EventWaiter` 内部仍用 `System.nanoTime()` 做高精度等待与主动唤醒（只对自身起止做差分、换算毫秒后记入
  `recordEventWait`），未与 `uptimeMillis` 数值混算；若后续统一为单一时钟源可再替换。
- 当前 Agent 执行链路无独立异步工作线程（感知/派发/验证/等待均在任务线程同步执行），
  `MetricsContext` 已提供显式跨线程传递原语并测试；MCP 其他入口（如独立请求线程上的 `agent_get_state`）
  未绑定任务上下文时只计入全局总览，符合任务级隔离要求。
- 真机并发任务与 OCR 冷启动下的指标表现需在 P4 真机 Benchmark 中按固定任务集验证并如实记录。

---

## P4：真机对照 Benchmark 与版本收口（v1.40.0）

### 变更清单

- `app/build.gradle`：`versionCode 62→63`、`versionName "1.39.0"→"1.40.0"`（本轮无功能代码改动，Candidate 即 P0-1/P0-2/P1/P2/P3 提交合入后的版本）。
- 新增 `docs/APERT_Runtime_Benchmark_P4.md`：按任务书 §7.3 格式的 Baseline v1.39.0 vs Candidate v1.40.0 真机对照报告（设备/Android/Commit/版本/模型与网络配置、任务、轮次、P50/P90/P95、模型调用均值、截图/UI Tree/OCR 次数、派发/等待/验证耗时、成功率、失败分类、UNCERTAIN 副作用、Trace/日志、限制声明）。
- 新增 `docs/APERT_Runtime_Benchmark_P4_data.csv`（283 数据行 = Baseline 150 + Candidate 133）与 `docs/benchmark_p4/` 下原始 JSONL 及采集日志（`bench_p4_baseline.jsonl`、`bench_p4_candidate.jsonl`、两份 `.log`）。

### 实测结果摘要（真机 2602BRT18C / Android 17 / HyperOS OS4.0.5.0.XPLCNXM，固定脚本驱动、无真实 LLM）

- Baseline（v1.39.0，`a08774e`）：5 任务 ×30 轮完成 150 行；成功 148/150（98.7%）。分任务成功率：① 30/30、② 28/30、③ 30/30、④ 30/30、⑤ 30/30。
- Candidate（v1.40.0）：133 行（① 30、② 30、③ 30、④ 13、⑤ 30）；成功 125/133（94.0%；不含任务④ 117/120=97.5%）。分任务：① 30/30、② 29/30、③ 28/30、④ 8/13（中止）、⑤ 30/30。
- 端到端墙钟（P50/P90/P95，ms）：
  - ① Baseline 383/466/486，Candidate 388/402/405；
  - ② Baseline 996/1210/1254，Candidate 1008/1152/1192；
  - ③ Baseline 5120/5263/5280，Candidate 5033/7486/8813（通过样本 28 轮：5033/7486/7535；含 1 轮 40006ms 客户端超时与 7 轮 6.6–8.8s 长尾）；
  - ④ Baseline 14718/15170/15591；Candidate 仅 13 行（15522/18431/19469），不完整不对比；
  - ⑤ Baseline 2870/2881/2889，Candidate 2828/4192/5328（7/30 轮 >3.5s）。
- 全部样本 `uncertain_side_effect_count=0`；任务⑤两版均 30/30 `REPLAN_REQUIRED`、`a3` 未派发、恢复 30/30；模型调用均值恒为 1（脚本每次计划提交记 1）。
- 结论如实标注：**未观察到稳定时延收益，不宣称达到性能目标**；任务③/⑤长尾回归、任务②失败提示变为 P2 视觉兜底路径提示、Candidate 过程出现 1 次 CALLFAIL 并靠自愈恢复。

### 事故与中止说明（重要）

- 任务④按设计真实发送测试消息到「文件传输助手」（自发自收），因按「每任务 30 个样本」连续真实外发（Baseline 30 条 + 探针 3 条 + Candidate 9 条，短时间高频），导致用户个人微信账号触发风控被限制。发现后立即终止采集，**Candidate 任务④停在 13 行、不再补测**（8 通过 / 1 次 s4 成功但 OCR 未确认 / 1 次输入前置失败 / 3 次打开会话失败；实际确认点击 9 次）；任务⑤在不涉及微信发送的前提下单独补跑完成。
- 这是测试设计错误（把统计样本量等同于真实外发次数、未先征得个人账号使用同意、未使用独立测试账号），后续若需补测必须使用独立测试账号并严格限频/分批，或在确认门前停止。
- 采集期间设备 18:00 左右无线调试掉线且应用无响应，首次残缺 Candidate 数据已弃用；19:07 重连后重跑完整 Candidate，脚本自愈逻辑（`recover_app`：force-stop OCR 插件/工具箱并重启 + MCP 重新 initialize）在任务③第 8 轮 CALLFAIL 时触发 1 次并恢复后续采集。

### 测试命令与结果

```bash
cd C:/Users/23624/Desktop/Shizuku-app
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# exit=0
# app/build/outputs/apk/debug/app-debug.apk 6677546 bytes（versionCode 63 / versionName 1.40.0）
# app/build/test-results/testDebugUnitTest/*.xml 汇总：tests=308 failures=0 errors=0 skipped=0
```

- 设备请求 `/health` 返回 `{"status":"ok","name":"autoshizuku","version":"1.40.0",...}`。
- 设备已还原：`agent_app_guard clear`（显式覆盖 `{}`）、`screen_off_timeout=600000`、`bluetooth_on=1`；保留 Candidate 1.40.0 安装；Baseline worktree 已移除。

### 未解决问题 / 后续

- Candidate 任务③ 1 次 `CALLFAIL`（40s 客户端超时后 `agent_get_state` 同步超时，重启 OCR 插件/工具箱恢复）根因未定位，需排查 OCR 插件/MCP 服务或 P1–P3 是否引入阻塞；任务③ 7/28 轮通过样本耗时 6.6–8.8s（Baseline 最大 5459ms）、任务⑤ 7/30 轮 >3.5s，长尾原因未定位。
- 任务② Candidate 失败信息「视觉模式需要 selector.text / selector.text_contains 文本定位（click_node）」暴露 P2 视觉兜底对 `content_description/class_name` 选择器不兼容，建议补充 `desc` 匹配或节点查找重试等待。
- 任务④ Candidate 仅 13/30 轮，不满足任务书「≥30 次」完整采集；如需完整数据，需在独立测试账号与限频方案下由用户明确同意后补测，不得在个人账号高频外发。
- 仍为单设备、脚本驱动、无真实 LLM、固定坐标脚本；跨设备/多模型配置结论未覆盖。
- 单测 308 通过仅覆盖 JVM 逻辑，真机长尾、OCR 冷启动与异常恢复仍需继续观察。
