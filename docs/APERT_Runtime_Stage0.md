# APERT Runtime 性能与可靠性改造 · 阶段 0 现状梳理

> 依据：《APERT Runtime 性能与可靠性改造实施文档》阶段 0。
> 范围：以当前源码（`v1.33.0`，`787b823`）为唯一事实依据，梳理真实调用链、线程/锁/事件模型、文档类名与代码的对应关系、风险清单，以及每阶段计划修改/新增的文件。**本阶段不改代码。**

## 1. 真实调用链

### 1.1 入口 → 计划执行

```
[外部 MCP 客户端]
   │  HTTP /mcp (/sse, /messages)
   ▼
McpServer
   ├─ 线程 "mcp-accept-<port>"          （McpServer.java:97,125-144）
   └─ ExecutorService pool = newCachedThreadPool()  （McpServer.java:61）
        └─ handleConnection(socket)                  （McpServer.java:148）
             ├─ 鉴权 / CallerContext.set(...)         （McpServer.java:170）
             └─ McpCore.dispatchTool(name, args)
                  ├─ 非 agent 直连工具：synchronized (toolLock) 串行  （McpCore.java:877）
                  └─ agent_* 工具：不在 toolLock 内，可并发
                       ├─ agent_execute_plan → toolAgentExecutePlan  （McpCore.java:1485）
                       └─ agent_skill_run    → toolAgentSkillRun     （McpCore.java:1566）
                            └─ 共同路径 executePlanJson(...)          （McpCore.java:1515-1563）
                                 ├─ AgentModels.parsePlan(planJson)   （McpCore.java:1521）
                                 ├─ agentRuntime.executePlan(plan, display[, totalTimeoutMs])  （McpCore.java:1527-1529）
                                 └─ 成功后 TrajectoryStore.recordRun(...)  （McpCore.java:1536）
```

说明：`executePlan` 在 **MCP 连接线程（cached pool 线程）上同步执行**，一份计划执行期间占用该线程；不同任务由不同连接线程并发进入，通过 `AgentRuntime` 的全局静态表做互斥。

### 1.2 `AgentRuntime.executePlan(plan, display, totalTimeoutMs)`（AgentRuntime.java:347）

```
0) 初始化：TraceRecorder.begin(taskId) / planFingerprint / ConfirmationService.reuseInstanceIdForTask
   ACTIVE_IDS.putIfAbsent(taskId, instanceId)                 L396  （同一 task_id 全局唯一）
1) PlanValidator.validate(plan, legacyAllowed)                L413  （版本绑定 / 旧协议 / 白名单动作）
   PerceptionProvider.Snapshot s0 = perception.snapshotLight() L434
2) 状态版本绑定校验 based_on_state_version / state_hash        L442-472 → STALE_PLAN
3) RiskPolicy.evaluate 逐动作预检 + AppGuard（user_only → NEEDS_USER）  L474-540
   PlanApproval.ensure(...) → ConfirmationService.register     L542-576
   pending>0 且无已签发 Grant → NEED_CONFIRMATION              L577-597
4) PlanReplayGuard.claim(planFp, instanceId, taskId, TTL)     L601-614 → DUPLICATE_PLAN
5) DISPLAY_OWNER.putIfAbsent(display, taskId)                 L617-632 → DEVICE_BUSY
6) CANCEL_FLAGS / ACTIVE_TASKS / TaskIsland / dispatcher.setCancelHook  L635-663
   task_start 审计；trace 记 state 步骤                               L665-680
7) 动作循环 for (i = 0 .. actions.size()-1)                    L684-1131
   ├─ 总超时 / 取消检查（cancelled = cancelFlag || timedOut）    L685-694
   ├─ 每步 perception.snapshotLight() 取最新前台应用             L702-706
   ├─ 前台应用偏离计划预期 → REPLAN_REQUIRED 并停止               L710-733
   ├─ RiskPolicy.evaluate（动作级重算）                          L734-739
   ├─ AppGuard user_only → NEEDS_USER                            L744-772
   ├─ request_confirmation 动作 → AgentConfirmation.await        L775-825
   ├─ requiresConfirmation → ActionGrants.isGranted && consume   L828-866（失败 grant_invalid）
   ├─ 前置条件 → Verifier.verifyNow（立即求值，不等待）           L869-881
   ├─ 重试循环（sideEffect 强制 maxAttempts=1；uncertain 不重试）  L885-929
   │    ├─ PlanReplayGuard.markDispatched                      L902
   │    ├─ ActionDispatcher.dispatch(a, cancelled)              L908
   │    └─ 重试退避 Thread.sleep(backoffMs)                     L927
   ├─ 可选步骤跳过 / 结果组装 / AuditLog.write("action")          L944-1072
   ├─ 失败策略（onFailure=continue 或停止）                       L1083-1099
   └─ 后置条件 → Verifier.verifyWait(post, timeoutMs, 250, cancelled)  L1102-1130
8) completion 验证 → Verifier.verifyWait(completion, 5000, 300) L1135-1148
9) finally 统一清理                                           L1149-1243
   ├─ DISPLAY_OWNER.remove / CANCEL_FLAGS.remove / ACTIVE_TASKS.remove
   ├─ AgentConfirmation.cancelAllForTask / PlanApproval.revokeTask / ActionGrants.revokeTask
   ├─ RuntimeMetrics.recordTask / TaskIsland.taskEnd
   ├─ ACTIVE_IDS.remove(taskId, instanceId)
   ├─ 防重放终态：markCompleted / markUncertain / releaseIfOwned / 保持 DISPATCHED  L1190-1225
   ├─ TraceRecorder.finish(trace)
   └─ AuditLog.write("task_end")
```

### 1.3 动作派发 `ActionDispatcher.dispatch`（ActionDispatcher.java:94）

```
dispatch(action, cancelled)
 ├─ trackEffect = display<=0 && UiTreeService.isConnected() && isEffectTracked(type)   L98
 ├─ epochBefore = trackEffect ? UiTreeService.stateEpoch() : -1L                         L100
 ├─ switch(type): launch_app / click_node / long_click_node / find_node / input_text /
 │                scroll / tap / swipe / press_back / capture_screen / wait_until /
 │                request_confirmation                                                   L102-150
 │    ├─ tap：无障碍 UiTreeService.clickAt(800ms) 优先，失败回退 `input tap`              L540-552
 │    ├─ click_node：无障碍 performAction 优先，失败回退 `input tap`                      L349-407
 │    ├─ launch_app：可选 force-stop 后 Thread.sleep(600)                                 L300-303
 │    ├─ input_text：可选点输入框后 Thread.sleep(350)；submit 前 Thread.sleep(120)          L431-477
 │    ├─ wait_until：本地循环 evaluate + sleepOrWake(poll, epoch)                         L624-654
 │    └─ capture_screen：ShellManager.screenshot / vdScreenshotSync                     L567-622
 ├─ 效果核实 verifyEffect(action, r, epochBefore)（仅 SUCCESS 且 trackEffect）             L160-161,195-238
 │    ├─ input_text（非 submit）：waitEpochChange(250) + UiTreeService.focusedInputText(500)
 │    └─ 其它：settleMs = launch_app?1500:700 → waitEpochChange(epochBefore, settleMs)
 │         └─ waitEpochChange：Thread.sleep(40) 轮询 stateEpoch()                         L241-260
 └─ durationMs = uptimeMillis - t0
```

`runShell` 走 `ShellManager.exec(command, timeoutSec, callback)` + `CountDownLatch.await(timeoutSec+6)`（ActionDispatcher.java:676-704）；`ShizukuState.isReady()` 不满足时直接 `PERMISSION_DENIED`。

### 1.4 状态验证与感知

```
Verifier.verifyNow / verifyWait(c, timeoutMs, pollMs, cancelled)   Verifier.java:45-99
  └─ 固定轮询：evaluator.evaluate(c) → Thread.sleep(poll)           poll=clamp(80..1000, 默认250)
  └─ ConditionEvaluator.evaluate(c)                                  ConditionEvaluator.java:43-125
        ├─ perception.snapshotLight()（foregroundPackage/visibleText/...）  L81-84
        ├─ 长文本兜底：UiTreeService.rootOrNull(1500) + containsText   L185-201
        └─ resource_id / selector：ConditionEvaluator.find → rootOrNull(2500) + walkFind(600 节点预算)

PerceptionProvider.snapshotLight()                                   PerceptionProvider.java:61-78
  ├─ now = SystemClock.uptimeMillis()
  ├─ epoch = display<=0 ? UiTreeService.stateEpoch() : 0
  ├─ 命中：cache!=null && now-cacheAt<ttl && epoch==cacheEpoch         ttl=300ms(主屏)/800ms(虚拟屏)
  │    返回 cache.copy()，rememberHash
  └─ 未命中：buildSnapshot()
        ├─ 主屏：UiTreeService.rootOrNull(2500) → collect/walk(300 节点)
        │        nodeCount<=1 → a11yEmpty + applyOcrFallback(ScreenOcr.read)
        ├─ 虚拟屏：dumpsys activity/window + ScreenOcr.read
        ├─ assignVersion：全局 VERSION_LOCK 按 display 对比 LAST_HASH，变化才递增 STATE_VERSION
        └─ stateHash：前台包名 + 归一化可见文本（stableTextForHash 过滤动态内容）
```

### 1.5 授权与确认（v1.33 已建立）

```
ConfirmationService（纯 Java 状态机，PENDING→GRANTING→GRANTED/DENIED/EXPIRED，CAS）
  ├─ PlanApproval.ensure → ConfirmationService.register（去重、复用）
  ├─ UI 卡片/通知「允许一次」→ PlanApproval.respondLocal → ConfirmationService.respondLocal
  │     └─ CAS PENDING→GRANTING → GrantIssuer.issue(pending, ttl, "device_ui") → ActionGrants.grant
  │        异常 → DENIED + ActionGrants.revokeAction + 审计 plan_action_approve_failed
  └─ revokeAction/revokeTask/purgeExpired → 审计 + ActionGrants.revoke*
ActionGrants：七维 Binding(instanceId, planFingerprint, taskId, planId, actionId, actionIndex, digest)
  key=SHA-256；consume 原子 remove(k,g) 单次消费；MAX_TTL_MS=600_000
GrantIssuer.issue：唯一签发入口（校验 GRANTING/未过期/binding 合法）
```

## 2. 线程、锁与事件模型

### 2.1 线程

| 线程 | 产生位置 | 职责 |
|---|---|---|
| `mcp-accept-<port>` | `McpServer.java:97` | accept 连接，交给线程池 |
| MCP cached pool 线程（按连接） | `McpServer.java:61,131` | `handleConnection` 同步处理一次 HTTP 请求；`executePlan` 执行线程即此线程 |
| ShellManager 单线程 executor | `ShellManager.java:104` | `executor.execute`（identity/同步类任务）；`exec` 为回调式，回调线程依赖 Binder/服务实现 |
| Android 主线程 | `UiTreeService`（AccessibilityService）、`PlanApproval` 悬浮窗 | 接收无障碍事件；执行 `rootOrNull/clickAt/focusedInputText`（`MAIN.post` 后调用方 `CountDownLatch` 阻塞等待）；卡片 UI |
| 其它 | `CloudRelayClient` 调度线程、`ImeGuard`/`TouchRecorder` 等工具线程、`ShellUserService` reader | 与本改造关系不大 |

### 2.2 锁与并发结构

| 组件 | 并发结构 | 说明 |
|---|---|---|
| `AgentRuntime` | `ACTIVE_IDS`/`CANCEL_FLAGS`/`DISPLAY_OWNER`/`ACTIVE_TASKS` ConcurrentHashMap；`RECENT_TASKS` 同步 LinkedHashMap；`taskRec` 上 `synchronized` | task_id 占位、display 互斥、取消标记、状态快照 |
| `PlanReplayGuard` | `CLAIMS` ConcurrentHashMap + `compute/computeIfPresent`；**无全局容量锁** | 单 fingerprint 原子；容量判断与插入不在同一临界区 |
| `ConfirmationService` | `REGISTER_LOCK` + Pending `state` CAS + `AtomicBoolean settled` 等 | 实例注册去重；状态迁移 |
| `ActionGrants` | `GRANTS` ConcurrentHashMap + compute；单次消费原子 remove | 授权绑定与消费 |
| `PerceptionProvider` | 实例方法 `synchronized`（`snapshotLight`/`snapshotFresh`）+ 全局 `VERSION_LOCK` + `hashHistory` ConcurrentHashMap | 每屏幕实例串行快照；全局版本分配串行 |
| `RuntimeMetrics` | `AtomicLong` 计数器 + `TASK_DURATIONS`（synchronized Deque，KEEP=200） | 全全局、无任务/步骤维度关联 |
| `TraceRecorder` | `TRACES`（synchronized Deque，KEEP=5） | 内存保留最近 5 个任务轨迹 |
| `AuditLog` | 无锁，逐条 `FileOutputStream` 追加外部私有目录 `audit/audit-YYYYMMDD.jsonl` | 同步写 IO，在调用线程上执行 |
| `UiTreeService` | `STATE_EPOCH` AtomicLong；无监听器注册表 | 只有计数，没有订阅/等待/事件类型机制 |

### 2.3 事件来源（当前唯一）

- `UiTreeService.onAccessibilityEvent(AccessibilityEvent)`（UiTreeService.java:303-311）：仅当 `TYPE_WINDOW_STATE_CHANGED` 或 `TYPE_WINDOW_CONTENT_CHANGED` 时 `STATE_EPOCH.incrementAndGet()`。
- 没有任何**订阅/监听/等待** API：`ActionDispatcher.waitEpochChange`、`sleepOrWake`、`PerceptionProvider` 缓存失效均靠**读计数器 + 轮询**。
- 事件不携带来源/类型/页面信息；`TYPE_WINDOW_CONTENT_CHANGED` 在视频/动画/列表播放时也会高频触发（会带来不必要的缓存失效与唤醒）。
- 连接状态：`UiTreeService.isConnected()`（`instance != null`）；`onUnbind` 置空但不通知任何等待者。

## 3. 文档类名 ↔ 实际代码映射

| 文档中的名称 | 实际代码 | 现状与差距 |
|---|---|---|
| `AgentRuntime` | `com.shizuku.toolbox.agent.AgentRuntime` | 存在；唯一计划执行入口 `executePlan`（3 个重载，AgentRuntime.java:331/339/347）；未拆出独立编排器 |
| `ActionDispatcher` | `ActionDispatcher.java` | 存在；含轮询 `waitEpochChange`、固定 `settleMs`、盲睡（600/350/120ms）、`sleepOrWake` |
| `Verifier` | `Verifier.java` | 存在；`verifyWait` 固定 `Thread.sleep(poll)` 轮询（默认 250ms） |
| `ConditionEvaluator` | `ConditionEvaluator.java` | 存在；`evaluate(Condition)` 同步求值 + selector 查找 |
| `PerceptionProvider` | `PerceptionProvider.java` | 存在但并非“感知提供者”抽象：单类内缓存（TTL+epoch）、缺失分层状态（`stateVersion/capturedAt/source/completeness`）、无 `snapshot_count/ui_tree_count/screenshot_count/ocr_count` 计数、无事件驱动失效 |
| `PlanReplayGuard` | `PlanReplayGuard.java` | 存在；`MAX_ENTRIES=256`，`claim` 中 `purgeExpired` 后 `size>MAX` 时 `pruneOldest()` 按最早 `expiresAt` 无条件删除（**会淘汰活跃 DISPATCHED/UNCERTAIN/COMPLETED 记录**）；无容量失败返回 |
| `ConfirmationService` | `ConfirmationService.java` | 存在（v1.33）；`register/respondLocal/revoke*/purgeExpired` 状态机完善 |
| `GrantIssuer` | `GrantIssuer.java` | 存在（v1.33）；`issue(Pending, ttl, note)` 唯一签发 |
| `ActionGrants` / `PlanApproval` | 同名文件 | 存在（v1.33） |
| `RuntimeMetrics` | `RuntimeMetrics.java` | 存在；全局计数器 + 任务时长 P50/P95；缺文档 13 项中的绝大多数（见 §5）；无 `trace_id`；任务耗时用 `System.currentTimeMillis()`（墙钟） |
| `TraceRecorder` | `TraceRecorder.java` | 存在；每任务 steps（action_ms/wait_ms/verify_ms/status/attempts/error），仅内存最近 5 条；无 `trace_id` 关联审计/指标 |
| `AuditLog` | `AuditLog.java` | 存在；JSONL + `PrivacySanitizer` 脱敏；同步写 |
| `TrajectoryStore` | `TrajectoryStore.java` | 存在；SQLite 技能库/录制草稿 |
| `McpCore` | `com.shizuku.toolbox.mcp.McpCore` | 存在；`executePlanJson` 公共执行路径；`toolAgentSkillRun` 等 |
| **`EventWaiter`** | **不存在** | 需新增（P1）；当前等价物为 `ActionDispatcher.waitEpochChange` / `sleepOrWake` / `Verifier.verifyWait` 三处独立轮询 |
| **`ActionBatchExecutor`** | **不存在** | 需新增（P2）；当前即 `AgentRuntime.executePlan` 内的 `for` 循环（L684-1131） |
| **`BatchExecutionContext`** | **不存在** | 需新增（P2）；现有 `AgentRuntime` 局部变量 `results/uncertainActions/handoffActions/replayFingerprint` |
| **`StepResult`** | **不存在** | 需新增（P2）；现有 `TraceRecorder.Step`（仅耗时/状态）+ `ActionDispatcher.DispatchResult`（无 step_id/state_version/trace_id） |
| **`Adaptive Execution` 四模式** | **不存在** | 需新增（P4）；现有策略散落在 `doTap`/`doClickNode` 的“无障碍优先→坐标兜底”与 `PerceptionProvider` 的“OCR fallback” |
| Skill 标准/Runtime | `agent/skill/*`（SkillInputSchema/SkillManifest/SkillPackage/SkillParams/SkillRegistry/SkillRuntimePolicy/SkillVersions/SkillWorkflow） | 存在；`toolAgentSkillRun`（McpCore.java:1566）前置校验后进入同一 `executePlanJson` 路径 |
| 确认等待 | `AgentConfirmation.await` | 存在；`latch.await(min(remain,500))` 500ms 粒度轮询（AgentConfirmation.java:130） |

## 4. 风险清单

### R1（P0，严重）`PlanReplayGuard` 容量满时淘汰活跃记录
`claim()` 在 `purgeExpired(now)` 后若 `CLAIMS.size() > MAX_ENTRIES` 调用 `pruneOldest()`（PlanReplayGuard.java:107-109, 275-287），按最小 `expiresAt` 删除且**不区分状态**。在大量计划涌入（>256 个未过期 fingerprint）时，最早到期的活跃占位（可能是 `DISPATCHED` / `UNCERTAIN` / `COMPLETED`）会被删除，导致防重放保护丢失、已产生副作用的计划可被重新提交执行；且清理与插入之间无容量原子约束、调用方只区分 `CLAIMED/DUPLICATE`。

### R2（P0，中）`PlanReplayGuard.claim` 无明确容量错误
无 `CAPACITY_EXCEEDED` 语义；调用方 `AgentRuntime.executePlan`（L601-612）把一切非 `CLAIMED` 都归类为 `DUPLICATE_PLAN`，无法区分“重复计划”与“占位表满”，诊断信息不足。

### R3（P1，高）等待全部基于轮询/固定 sleep，时延与精度差
- `ActionDispatcher.waitEpochChange`：40ms 轮询（L241-260）；
- `ActionDispatcher.verifyEffect`：统一 `settleMs = launch_app ? 1500 : 700`（L228）——成功动作平均白白多等 0.7~1.5s，且未观察变化还被标 `uncertain`；
- `doWait` / `sleepOrWake`：默认 250ms 轮询、40ms 粒度切片（L635,660-672）；
- `Verifier.verifyWait`：默认 250ms 固定 `Thread.sleep`（L67,89）；
- 盲睡：`doLaunchApp` 600ms（L302）、`doInputText` 350ms（L442）/120ms（L475）；
- `AgentRuntime` 重试退避 `Thread.sleep(backoffMs)`（L927）不可被取消打断。

### R4（P1，高）无障碍事件没有订阅机制，且事件语义过粗
`STATE_EPOCH` 只是全局单调计数器，无 listener/条件通知/去抖/合并；先读后等存在丢事件窗口（只能靠 40ms 轮询兜底）；`TYPE_WINDOW_CONTENT_CHANGED` 在动画/视频/列表刷新时高频触发，导致缓存频繁失效并使等待被无意义唤醒；`onUnbind` 不通知，等待者无法区分“超时”与“事件源不可用”。

### R5（P2，高）执行编排耦合、超时/副作用语义不完全一致
动作循环直接写在 `AgentRuntime.executePlan`，策略、授权、前置/后置、重试、审计耦合；动作返回 `TIMEOUT` 且非 `sideEffect` 时当前会进入重试（`retryable = FAILED||TIMEOUT && !uncertain`，AgentRuntime.java:918），而 `verifyEffect` 只在 `SUCCESS` 时执行（L160-161），因此被追踪动作超时无法得知副作用是否发生仍可能重试；缺少统一 `BatchExecutionContext/StepResult` 与明确的 `UNCERTAIN` 升级规则；`onFailure=continue` 在失败后继续派发后续有副作用步骤（L1095-1097，当前由上游计划显式声明，但缺少默认停止的安全边界表达）。

### R6（P3，中）感知层非分层、缓存元数据与计数缺失
`PerceptionProvider` 仅有 300/800ms TTL + epoch 缓存；`snapshotLight` 每次都走 `buildSnapshot` 全树（300 节点）或 OCR；`a11yEmpty` 时立即截图 OCR（在 `synchronized` 内，阻塞同实例其它调用）；`Snapshot` 无 `capturedAt/source/completeness`；无 `snapshot_count/ui_tree_count/screenshot_count/ocr_count` 计数；缓存与 `hashHistory` 实例内保存但无跨任务隔离/敏感文本约束说明；`snapshotFresh` 直接置空缓存。

### R7（P4，中）无自适应执行策略选择与恢复预算
无 `Native/Semantic/Vision/Recovery` 模式判定层；当前 `doTap`/`doClickNode` 的“无障碍优先→坐标兜底”是隐式规则，失败原因与选择理由不写 Trace；`REPLAN_REQUIRED` 只停止并交给上游模型，没有任务级恢复次数/总 deadline/副作用保护的本地恢复模式。

### R8（P5，中）指标与 Trace 维度不足
`RuntimeMetrics` 只有全局计数和任务 P50/P95：缺 `task_total_latency_ms`、`planning_latency_ms`、`model_call_count`、`snapshot_latency_ms`、`ui_tree_latency_ms`、`dispatch_latency_ms`、`event_wait_latency_ms`、`verification_latency_ms`、`replan_count`（有 `replan_events` 近似）、`recovery_count`、`uncertain_side_effect_count`（有 `uncertain_actions` 近似）等结构化分布；无 P90；无按任务类型/设备型号/Android 版本分组；`recordTask` 用墙钟；`TraceRecorder`/`AuditLog`/`RuntimeMetrics` 无统一 `trace_id` 关联。

### R9（一般/运维）其它
- `AuditLog.write` 同步文件 IO 在任务线程；`TraceRecorder` 仅内存 5 条；
- 主线程阻塞：`UiTreeService.rootOrNull/clickAt/focusedInputText` 通过 `MAIN.post` + latch 等待，主线程繁忙时延迟放大；
- `AgentConfirmation.await` 500ms latch 轮询（P1 可选纳入事件化）；
- `AgentRuntime` 中 `perception.snapshotLight()` 在每步开始与条件求值中多次触发；事件高频时 epoch 变化使缓存几乎失效。

## 5. 每阶段将修改/新增的文件与既有实现关系

### P0 · PlanReplayGuard 容量与生命周期（独立提交）
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/PlanReplayGuard.java`
  - 新增 `CAPACITY_EXCEEDED` 常量；
  - `claim` 只清理已过期记录；仍达容量上限且目标 fingerprint 不存在可覆盖的过期记录时，**不淘汰任何未过期记录**，返回 `CAPACITY_EXCEEDED`；
  - 容量检查与登记在同一临界区（新增静态 `CLAIM_LOCK`），保证并发下不超上限、不误删活跃记录；`CLAIMED` 的回收仅走 `releaseIfOwned`（owner 校验 + `CLAIMED` 状态 + 原子 remove）与 `purgeExpired`（基于 `expiresAt` 的明确 TTL）；禁止 `COMPLETED/UNCERTAIN → CLAIMED`；
  - 新增测试用容量配置 `setMaxEntriesForTest(int)` / `resetCapacityForTest()` 与 `size()/capacity()` 只读接口（不改变生产默认 256）。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/AgentRuntime.java`
  - `PlanReplayGuard.claim` 返回 `CAPACITY_EXCEEDED` 时：`finalStatus = "CAPACITY_EXCEEDED"`（兼容 `final_status`），错误信息区分于 `DUPLICATE_PLAN`；写审计 `plan_claim_rejected`（reason=capacity_exceeded）；不将占位视为已建立（`replayClaimed=false`），由 finally 正常释放 `ACTIVE_IDS`；
  - 其余终态迁移语义保持不变。
- 修改 `app/src/test/java/com/shizuku/toolbox/agent/PlanReplayGuardTest.java`
  - 必增 7 项：①容量满时 DISPATCHED/UNCERTAIN（及 COMPLETED）不被清理；②过期记录清理后新 claim 成功；③活跃占满时新 claim 返回 `CAPACITY_EXCEEDED`；④旧 owner `releaseIfOwned` 不影响新 owner 占位；⑤并发 claim 同一 fingerprint 仅一个成功；⑥`markDispatched/markCompleted/markUncertain` 非法迁移被拒绝（含 `COMPLETED→UNCERTAIN`、`UNCERTAIN→DISPATCHED`）；⑦容量并发安全（多线程抢容量上限不超限、不淘汰活跃记录）。

### P1 · EventWaiter 统一事件驱动等待（独立提交）
- 新增 `app/src/main/java/com/shizuku/toolbox/agent/EventWaiter.java`
  - 纯 Java（JVM 可测）；`WaitResult await(WaitCondition, EventFilter, timeoutMs, CancellationToken)` → `SATISFIED/TIMEOUT/CANCELLED/INTERRUPTED/SOURCE_UNAVAILABLE`；
  - 先注册监听再取基线（或版本号订阅）避免丢事件；事件仅表示“需重新检查”，由 `ConditionEvaluator` 判定；支持去抖/合并；超时后仅一次兜底求值；`finally` 必注销；区分取消与超时；事件源不可用时降级低频有上限兜底并回写指标；
  - 通过抽象事件源接口（`EventSource`: 注册/注销/可用性/版本号）与 `CancellationToken` 解耦 Android，便于单测注入假事件源。
- 修改 `app/src/main/java/com/shizuku/toolbox/service/UiTreeService.java`
  - 增加进程内订阅注册表（`CopyOnWriteArrayList` 或并发集合）+ 版本号事件源；`onAccessibilityEvent` 触发时向订阅者发通知（合并/去抖在 EventWaiter 侧做）；`onUnbind`/`onDestroy` 时标记源不可用并唤醒等待者；对外暴露可注入的 `EventSource` 适配与 `isConnected` 可用性检查。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/ActionDispatcher.java`
  - 删除 `waitEpochChange` 的 40ms 轮询与 `sleepOrWake` 切片轮询；`verifyEffect` 按动作类型对应条件使用 EventWaiter（去掉统一 settle 1500/700，改为带超时的条件/事件等待，仍保留 `focusedInputText` 回读）；`doWait` 复用同一 `EventWaiter`；`doLaunchApp`/`doInputText` 中可事件化的盲睡改为事件/条件等待（保留不可事件化时的有上限兜底）；注入取消令牌。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/Verifier.java`
  - `verifyWait` 改为复用 `EventWaiter`（条件满足立即返回，不必等下一个 250ms 周期），对外签名兼容保留；提供可注入 EventWaiter 构造器便于测试。
- 修改 `app/src/main/java/com/shizuku/toolbox/agent/AgentRuntime.java` / `ConditionEvaluator.java`
  - 构造并传递 `EventWaiter`（含 display/无障碍可用性）；`ConditionEvaluator` 保持条件求值职责不变，必要时暴露为 `WaitCondition` 适配。
- 新增 `app/src/test/java/com/shizuku/toolbox/agent/EventWaiterTest.java`
  - 覆盖：事件先于等待、等待先于事件、无关事件不误判 SATISFIED、超时、取消、中断、监听器释放、事件源不可用降级、去抖/合并；条件谓词判定正确性。

### P2 · ActionBatchExecutor 本地连续执行（独立提交）
- 新增 `ActionBatchExecutor.java`、`BatchExecutionContext.java`、`StepResult.java`（纯 Java 核心，Android 相关经注入接口）
  - 复用现有 `RiskPolicy`/`AppGuard`/`ActionGrants`/`PlanReplayGuard`/`ActionDispatcher`/`Verifier`，不建第二套状态机；在 `AgentRuntime.executePlan` 内经统一校验/授权/防重放后调用；
  - 每步检查 cancel/deadline/状态版本、前置条件、上步依赖验证、结果记录、关键动作后置条件、失败/未知默认停止后续副作用步骤、取消后不再派发、授权不降级；派发超时/异常显式 `UNCERTAIN` 且不盲重试；
  - `BatchExecutionContext` 字段：`taskInstanceId/planFingerprint/traceId/basedOnStateVersion/currentStepIndex/deadlineUptimeMs/cancellationToken/lastKnownState/stateVersion/stepResults/dispatchedSideEffect/recoveryRequired`；`StepResult` 字段：`stepId/actionType/status(PENDING/RUNNING/SUCCEEDED/FAILED/UNCERTAIN/SKIPPED)/dispatchLatencyMs/waitLatencyMs/verificationLatencyMs/beforeStateVersion/afterStateVersion/errorCode/errorMessage`；
  - 每步记录到 Trace/Audit（含 `step_id/action_digest/时间/结果/失败原因/state_version/trace_id`）。
- 修改 `AgentRuntime.java`：将 L684-1131 动作循环迁移为对执行器的编排调用，保持既有输出结构、审批、防重放与安全语义兼容。
- 新增 `ActionBatchExecutorTest.java`（顺序/前后置失败/取消/deadline/步骤超时/失败停止/UNCERTAIN 不重试/权限）及集成验证（MCP 唯一入口、Skill 不能绕过等真机回归）。

### P3 · PerceptionProvider 感知复用（独立提交）
- 修改 `PerceptionProvider.java`
  - 状态分层：轻量快照 / 控件树 / 截图 / OCR 按需获取；无障碍事件使对应缓存失效，不因任意事件重建截图+OCR；`Snapshot` 增加 `capturedAt/source/completeness`；缓存带 TTL/失效/并发安全；批量任务复用有效状态、动作改变目标页时失效；敏感文本不跨任务长期缓存；
  - 记录并暴露 `snapshot_count/ui_tree_count/screenshot_count/ocr_count`（接入 RuntimeMetrics）；
  - 抽出纯 Java 缓存策略/键（便于 JVM 单测）。
- 新增 `PerceptionCacheTest.java`（命中/事件失效/过期/并发/跨任务隔离/分层按需）；回归现有行为。

### P4 · Adaptive Execution 策略选择（独立提交）
- 新增 `ExecutionStrategySelector.java`（纯 Java 规则引擎：Native/Semantic/Vision/Recovery；依据动作类型/页面状态/控件可访问性/历史成功率/风险；每任务最大恢复次数/总 deadline/副作用保护；选择原因可写 Trace/审计）。
- 修改 `ActionDispatcher.java`（按策略执行并记录 useStrategy/reason）、`AgentRuntime.java`（恢复计数、`recovery_count`、`replan_count`、策略原因写入 Trace/Audit）。
- 新增 `ExecutionStrategyTest.java`（规则优先级、禁止一次失败无限切模式、恢复预算与副作用保护）。

### P5 · RuntimeMetrics 与 Benchmark（独立提交）
- 修改 `RuntimeMetrics.java`：task/step 两级统计、13 项指标（`task_total_latency_ms`、`planning_latency_ms`、`model_call_count`、`snapshot_latency_ms`、`ui_tree_latency_ms`、`dispatch_latency_ms`、`event_wait_latency_ms`、`verification_latency_ms`、`replan_count`、`recovery_count`、`success_rate`、`uncertain_side_effect_count` 等按文档 13 项命名）、`trace_id`、P50/P90/P95、单调时钟、按任务类型/设备型号/Android 版本分组。
- 修改 `TraceRecorder.java`/`AuditLog.java`/`McpCore.java`：`trace_id` 贯穿计划执行/感知/派发/验证/恢复/审计；`agent_metrics` 暴露新指标。
- 新增 `RuntimeMetricsTest.java`；编写 Benchmark 脚本（Baseline v1.33.0 vs Candidate）与报告 `docs/APERT_Runtime_Benchmark.md`（5 必测任务、设备/环境/成功率/失败分类/不确定副作用数、每任务重复 30+ 次 P50/P90/P95）。
- README/MCP.md 更新。

## 6. 阶段执行约定
- 每阶段：先补测试/先出设计 → 修改代码 → `:app:compileDebugJavaWithJavac` → `:app:testDebugUnitTest` → 独立提交 → 真机回归 → 文档更新与汇报。
- 不重写 `AgentRuntime`、不另建第二执行入口；不删除前置/后置/风险确认/授权；不把超时一律当未发生；不新建重复 UIStateCache；不以增大超时/减少验证换假提速；所有性能收益以真实基准为准。
