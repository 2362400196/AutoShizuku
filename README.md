# AutoShizuku

基于 [Shizuku](https://shizuku.rikka.app/) 的安卓手机自动化工具箱：把截屏、点按、滑动、按键、中文输入、控件查找等能力封装成 **MCP（Model Context Protocol）服务器**，让 Claude Desktop、Cursor、Cline、Cherry Studio 等任意 MCP 客户端通过局域网直接操控你的手机，完成 UI 自动化。

> 本应用基于开源项目 Shizuku 构建，与 Shizuku 官方无隶属关系。

## 功能

- **Shizuku shell 工具箱**：以 shell 身份执行命令、截屏、读写系统属性
- **UI 自动化**：tap / swipe / long_press / key / text_input（支持中文，剪贴板注入；输入前自动检测语音输入模式「按住 说话」并切回键盘聚焦，避免点输入框不弹键盘导致静默失败）
- **MCP 服务器**：Streamable HTTP + 旧版 SSE 双传输，Bearer 令牌鉴权，端口/令牌可配；**云端中继**可穿透内网远程访问，支持息屏保活（省电策略「无限制」/ 忽略电池优化 + 唤醒锁，「设置」页有状态提示与一键跳转）与断线自愈（网络切换 / 看门狗巡检立即重连）
- **Agent Runtime**：`agent_execute_plan` 提交受约束的动作计划，手机端本地连续执行、逐步验证（wait_until/postcondition）、失败即停并返回真实设备状态；执行期间可并发查询进度、随时取消；设备端 RiskPolicy 独立判定风险、逐动作确认绑定（task+plan+action+摘要，单次消费）、display 级互斥与 `state_version` 绑定防过期执行、统一任务生命周期清理；需确认的高风险动作在手机桌面弹出悬浮确认卡片（取消 / 允许一次 + 倒计时），不依赖系统通知栏样式
- **第三轮安全与稳定性改造（v1.28）**：模型只能提出动作与风险提示，**设备端决定能否执行**：
  - **授权闭环**：只有用户在手机确认卡片/通知上点『允许一次』，设备端才构造含随机 nonce 的 `DeviceApproval` 并签发一次性授权（绑定 task_id+plan_id+action_id+动作摘要，默认 120 秒）；`agent_confirm_action` 已废弃、`agent_confirm_task(grant=true)` 被拒绝（只能取消）；`remember`/`remember_ms`/`ttl_ms` 等 MCP 参数不能再创建或扩大信任；新增 `agent_get_pending_confirmation` / `agent_cancel_confirmation`
  - **任务身份唯一**：同一 `task_id` 全局唯一，并发/重复返回 `TASK_ALREADY_RUNNING`；计划防重放改为原子 `claim`（`PlanReplayGuard`）
  - **版本强校验 + 动作级状态校验**：新协议计划必须带整数 `based_on_state_version`（缺失/非整数/负数 → `INVALID_PLAN`；过期 → `STALE_PLAN`）；执行中前台应用偏离计划预期立即停止剩余动作并返回 `REPLAN_REQUIRED`；旧协议兼容开关在设置页（默认关闭，开启后也仅允许纯低风险动作）
  - **信任分级 L0/L1/L2**：L1 应用白名单（按「包名 + 应用签名 SHA-256」绑定，重装/换签自动失效）、L2 受信任调用方令牌都**只能豁免中低风险**；发送/删除/支付/发布/授权/敏感输入/回车提交等不可逆高风险动作永不豁免（`matched_rule=high_risk_never_exempt`）；应用护栏 `confirm` 覆盖一切信任
  - **隐私统一**：审计 / 轨迹 / Trace / 目标摘要统一经 `PrivacySanitizer` 白名单 + 不可逆摘要，短文本（如「明天见」）也不留原文；轨迹保存输入原文必须由设备端用户在设置页授权（最长 24 小时），审计保留 14 天 / 上限 8MB
  - **设备端设置页新入口**：允许旧协议计划（仅低风险）、允许轨迹保存输入原文（最长 24h）、一键撤销（会话信任/动作授权/待确认/应用白名单）；新增 45 个纯 JVM 单元测试（`./gradlew :app:testDebugUnitTest`）覆盖授权闭环、隐私、任务隔离、版本绑定与信任分级
- **Skill 标准 v1 · 技能包与技能仓库（v1.29）**：把「技能」从零散 SQLite 记录升级为**可分发、可版本化、最小权限**的标准技能包（目录示例：`manifest.json` / `input.schema.json` / `workflow.json` / `verifier.json` / `skill.md`），第三方无需改核心代码即可扩展能力：
  - **Skill Registry（`filesDir/skills/`）**：`registry.json` 索引 + `<id>/<version>/` 版本隔离并存；`current` 指向当前生效版本，可安装新版本、切回旧版本（`activate`）、按版本或整包卸载；默认**拒绝降级安装**（`SKILL_VERSION_DOWNGRADE`，显式 `allow_downgrade=true` 才回退）；写入为临时目录 → 原子替换，索引损坏自动回退为空并重建
  - **Manifest 强校验**：必填 `schema_version`(1.0)/`id`(2~64，小写字母数字 `. _ -`)/`name`/`version`(semver)/`runtime`(workflow)/`permissions`（数组，无权限写 `[]`），可选 `author`/`description`/`risk`(low/medium/high，默认 medium)/`tags`/`min_runtime_version`/`compatibility{min_android_sdk, packages}`/`entry`；**严格拒绝未知字段**
  - **声明式最小权限**：权限词表仅 `ui.launch` / `ui.automation` / `ui.gesture` / `ui.input` / `ui.navigation` / `ui.capture`（**没有 Shell / 文件 / 网络权限**）；每个动作映射最小权限，工作流用到的权限必须由 manifest 显式声明，否则安装失败（`SKILL_PERMISSION_OR_PARAM_UNDECLARED`）
  - **Input Schema（严格 JSON Schema 子集）**：object/string/integer/number/boolean/array 嵌套、required、enum、default、minLength/maxLength/pattern、minimum/maximum、minItems/maxItems/items，未知关键字直接报错；`agent_skill_run` 执行带 schema 的技能包时先校验并**补齐默认值**，未知参数/缺参/类型或范围不符返回 `SKILL_PRECONDITION_FAILED`（拒绝执行）
  - **Workflow / 前后置条件 / 失败策略**：步骤模板与 `agent_execute_plan.actions` 同构（1~20 步，可含 `{param}`），支持 `precondition`、步级 `postcondition`、`verifier.json` 终态校验、`fallback{on_failure: replan|abort, auto_reset_retry}`、`timeout_ms`/`max_replays`/`max_fail_streak`；`{param}` 在 workflow/precondition/verifier 中出现但未在 input_schema 声明即拒绝安装
  - **安全边界不变**：技能包只是「计划模板 + 参数约束 + 权限声明」，执行仍走 `agent_skill_run` → 公共计划路径，逐动作 RiskPolicy、设备端确认卡片、AppGuard、状态版本校验、副作用保护与防重放全部保留，**技能包不能绕过授权或自我提权**；`agent_skill_save`/`agent_skill_delete` 不能改写已安装技能包（文件包为源，须走技能包工具）
  - **工具与单测**：新增 `agent_skill_package_validate`（dry-run）/`_install`/`_list`/`_activate`/`_export`/`_uninstall`；新增 64 个 Skill 标准 JVM 单元测试（版本、Manifest、Input Schema、Workflow、SkillPackage 交叉校验、SkillRegistry 生命周期与路径穿越防护）
- **Skill Runtime 执行期语义闭环（v1.30）**：把 v1.29 只做校验/存储的三项标准语义真正落到运行时（`agent_skill_run` 路径，技能包与教入技能一致生效）：
  - **总超时强制执行**：`workflow.timeout_ms` / `total_timeout_ms`（1000~180000ms）作为整次技能执行的预算，覆盖计划执行、等待/确认、`auto_reset_retry` 重试与 verifier 终态校验；超时立即中止（取消谓词合并超时判定），`final_status=TOTAL_TIMEOUT`、`timeout_kind=total_timeout`，不再自动重试，并写审计 `total_timeout`
  - **`verifier.json` 执行后自动终态校验**：执行成功后按实际参数替换 `{param}` 占位符并轮询校验终态条件（最多 5s，且受总超时预算约束）；通过则 `verifier_ok=true`；不通过 `final_status=SKILL_VERIFIER_FAILED`、`verifier_ok=false`、带 `verifier_detail` 与 `replan_hint`、返回 `current_state`，并计入失败统计与熔断；verifier 配置非法则在执行前拒绝（不产生任何动作）
  - **`fallback.on_failure` 实际生效**：`replan`（默认）失败返回 `replan_required=true` 与技能级 `replan_hint`（提示基于 `current_state` 重新观察规划）；`abort` 返回 `aborted=true`、`replan_required=false`、替换为中止说明，并禁用 `auto_reset_retry`（`auto_reset_retry_disabled=fallback_abort`），需用户确认后再发起；技能包 `fallback.on_failure` 落库到 `fallback_on_failure`（轨迹库 DB v5，旧库原地升级默认 `replan`）
  - **技能重放不再生成噪音草稿**：`agent_skill_run` 成功执行不再自动录成 `recorded` 草稿（技能已在库中；也避免 verifier 未通过的执行被记成"成功草稿"），自动录制仅保留给 `agent_execute_plan`
  - 新增 14 个 JVM 单元测试（`SkillParamsTest` 占位符替换/类型透传、`SkillRuntimePolicyTest` fallback 语义与 verifier 模板替换、`SkillWorkflowTest` 的 `fallback_on_failure` 断言）
- **防重放占位生命周期修复（v1.31，下一轮改进方案 P0）**：`PlanReplayGuard` 升级为带状态的占位生命周期（`CLAIMED` 已占位未派发 → `DISPATCHED` 已派发动作 → `COMPLETED` 全部成功 / `UNCERTAIN` 结果不确定），所有迁移与释放均原子 compare-and-set、仅当前 owner（`task_instance_id`）可操作：
  - **未派发任何动作即退出可安全释放**：`DEVICE_BUSY`、预检失败、未派发即取消/超时/异常 → `releaseIfOwned` 原子 compare-and-remove，释放后允许原样重提（不再误报 `DUPLICATE_PLAN`）
  - **已派发动作绝不释放**：首次动作派发前先 `markDispatched`（失败则拒绝派发，防占位过期/被抢占后继续执行）；已派发后的失败/取消/超时保留 `DISPATCHED`；派发抛异常或动作效果未核实标 `UNCERTAIN`；全部成功且无不确定效果标 `COMPLETED` 并保留记录阻止重放
  - **竞态安全**：TTL 过期与并发 `claim` / `mark*` / `releaseIfOwned` 无竞态（同一 key 原子 compute）；`finally` 不再无条件释放；写审计 `replay_finalize`（`outcome`=`released`/`completed`/`uncertain_*`/`kept_dispatched`/`release_failed`）；新增 6 个 JVM 单元测试（非 owner/已派发不可释放、状态迁移仅 owner、`UNCERTAIN` 粘滞、过期不可迁移、release 与 markDispatched 互斥、过期并发 claim 竞态）
- **隐私授权范围校验（v1.32，下一轮改进方案 P1）**：`PrivacyConsent` 从「单一开关」升级为「开关 + 固定范围（scope）+ 用途（purpose）+ 期限」四要素校验，所有原始数据访问必须显式传入 scope：
  - **固定 scope 常量**：`trajectory.input_text.raw`（轨迹保存 input_text 原文）/ `trajectory.ocr_text.raw` / `debug.screenshot.raw`，由代码定义，模型与远程参数不能指定；`isRawInputAllowed(context, requestedScope)` 对 null/空/未知 scope 直接拒绝（`setRawInputConsent` 对未知 scope 拒绝写入）
  - **fail-closed 规则**：用户明确开启、未过期（过期即清理陈旧授权并恢复脱敏）、scope 完全匹配（一个 scope 不能放行另一个）、用途与 scope 固定用途一致；记录缺失/损坏/缺 purpose/缺 expires_at 一律拒绝
  - **旧记录迁移**：仅旧别名 `trajectory_input_text`（v1.30 及之前）原地迁移为 `trajectory.input_text.raw`（用途 `trajectory_replay`），绝不映射或放行其他范围
  - **调用方全部显式传 scope**：`TrajectoryStore.recordRun`、设置页开关/状态回显；拒绝保存时写审计 `raw_text_save_denied`（含 `requested_scope`、`requested_scope_allowed`、`raw_input_scope`/`raw_input_purpose`/`raw_input_expires_at` 固定枚举元数据，不含原文）；新增 10 个 JVM 单元测试（`PrivacyConsentTest` 9 例 + 审计白名单 1 例）
- **动作确认授权签发边界收紧（v1.33，下一轮改进方案 P1）**：计划动作级授权从 `PlanApproval` 内联逻辑拆出并收紧为「设备端 Pending + 用户本地确认」唯一签发链（纯 Java 状态机可 JVM 单测）：
  - **ConfirmationService 状态机**：`Pending` 状态 `PENDING → GRANTING → GRANTED / DENIED / EXPIRED` 全原子 CAS；`register` 必须携带完整绑定 `task_instance_id + plan_fingerprint + task_id + plan_id + action_id + action_index + action_digest`，缺失/非法直接拒绝（`IllegalArgumentException`），同绑定并发去重（`REGISTER_LOCK`）复用同一 Pending；`respondLocal(nonce, allow)` 是设备端用户点击卡片/通知按钮的唯一状态入口，并发重复响应（含同时允许/拒绝）只有一次成功；拒绝 / 过期 / 撤销后旧 Pending 不能再签发；`describe/queryJson/pendingList` 永不返回 nonce
  - **GrantIssuer 唯一签发人**：`DeviceApproval` 构造器 private、`GrantIssuer` 无 public 方法/构造器，只能由 `ConfirmationService` 在 `PENDING→GRANTING` CAS 成功后在同一流程内调用签发；签发失败按拒绝处理并回收授权（`plan_action_approve_failed`）；远程 MCP 工具（`agent_confirm_action` 已废弃、`agent_confirm_task` 只能取消）无法签发或放行
  - **一次性授权绑定全部维度**：`ActionGrants.Binding(taskInstanceId, planFingerprint, taskId, planId, actionId, actionIndex, actionDigest)`，key 为长度前缀拼接后 SHA-256；`consume` 原子 `remove(k, g)` 单次消费（并发仅一个成功）；过期 / 摘要不符 / 跨任务实例 / 动作位置变化 / 参数变化 / 计划指纹变化均无法命中；TTL 上限 600 秒（默认 120 秒）
  - **任务实例复用窗口**：`ConfirmationService.reuseInstanceIdForTask` 仅在同一任务存在未结束 Pending（PENDING/GRANTING）或已确认未消费 Grant 且未过期时复用其 `task_instance_id`，保证用户确认后原样重发计划可命中绑定 Grant；其他任务/计划/动作/位置不能复用，消费/拒绝/撤销后恢复新实例；`AgentRuntime` 预检、授权消费与审计（`action_grant_consumed` / `grant_invalid` / `plan_action_approved` / `plan_action_denied`）接入同一 `Binding`，`PrivacySanitizer.SAFE_KEYS` 增加 `plan_fingerprint` / `action_index`
  - **单测与真机**：`ActionGrantsTest` 重写 9 例、新增 `ConfirmationServiceTest` 9 例（覆盖 8 个验收场景：仅设备确认签发、远程不可签发、全维度绑定、过期/上限、并发消费、并发重复响应、拒绝/撤销/过期不可签发、实例复用窗口），全量 148 例 0 失败；真机 31 项确认链路验证通过（NEED_CONFIRMATION → 卡片点允许/拒绝/远程取消 → 原样重发单次消费 → 跨任务/动作位置/参数变更不命中）
- **防重放占位容量保护（v1.34，APERT Runtime 性能与可靠性改造 P0）**：`PlanReplayGuard` 修复「容量满时按最早 `expiresAt` 淘汰活跃记录」的缺陷（此前超过 256 条未过期记录会无条件删除最早的占位，可能使 `DISPATCHED`/`UNCERTAIN`/`COMPLETED` 计划失去防重放保护）：
  - **只清理过期**：`claim` 仅通过 `purgeExpired`（基于 `created_at + ttl` 的明确过期时间）删除已过期记录，绝不再按时间淘汰任何未过期占位；`CLAIMED` 的回收只有 `releaseIfOwned`（owner 校验 + `CLAIMED` 状态 + 原子移除）与过期清理两条明确规则
  - **明确容量错误**：清理过期后仍达容量上限（默认 256 条活跃记录）且目标指纹无活跃占位时，`claim` 返回新增的 `CAPACITY_EXCEEDED`；已有活跃占位仍优先返回 `DUPLICATE`；`AgentRuntime` 将容量失败映射为 `final_status=CAPACITY_EXCEEDED`（附 `replay_guard_capacity_exceeded=true`）并写审计 `plan_claim_rejected`（`reason=capacity_exceeded`），不进入执行、不占用 display、实例占位由 `finally` 正常释放
  - **容量与登记原子**：`claim` 的「清理过期 → 重复判定 → 容量判定 → 写入」在同一临界区完成，并发下不超上限、不误删活跃记录；`releaseIfOwned`/`mark*` 保持 owner 比较与原子迁移，禁止 `COMPLETED`/`UNCERTAIN` 回退或释放
  - **单测**：`PlanReplayGuardTest` 新增 7 例（容量满保护活跃 `DISPATCHED`/`UNCERTAIN`/`COMPLETED`、过期清理后新 claim 成功、活跃占满返回 `CAPACITY_EXCEEDED` 且已有指纹仍是 `DUPLICATE`、旧 owner release/mark 不影响新 owner、并发同指纹仅一个成功、非法状态迁移拒绝、并发容量不淘汰不超限），该测试类 18 例；全量 155 例 0 失败
- **统一事件等待 EventWaiter（v1.35，APERT Runtime 性能与可靠性改造 P1）**：把运行时里「固定间隔轮询」的等待统一替换为单一实现的 `EventWaiter`（纯 Java，可 JVM 单测），事件只表示「需要重新检查」，是否满足一律由调用方传入的条件判定：
  - **不丢事件**：先读注册前版本 → 注册监听 → 读注册后基线 → 立即求值一次；注册窗口内的版本变化/事件通过基线比较与立即求值捕获；事件到达后按 `debounce` 静默窗口合并同一批高频事件，只触发一次条件求值
  - **结果语义严格区分**：`SATISFIED / TIMEOUT / CANCELLED / INTERRUPTED / SOURCE_UNAVAILABLE`；超时后仅做**一次**兜底感知（不恢复周期轮询）；取消优先于超时；线程中断返回 `INTERRUPTED` 并恢复中断标记；`finally` 始终注销监听器
  - **事件源不可用降级**：主屏无障碍断连/虚拟屏等场景降级为低频（`fallback interval`）、**有上限**（`MAX_FALLBACK_POLLS`）的兜底感知，并记 `event_wait_source_unavailable` / `event_wait_fallback_used` 指标；达到上限仍不满足返回 `SOURCE_UNAVAILABLE`
  - **接入真实调用链**：`UiTreeService` 新增事件订阅（窗口状态/内容变化时递增 `STATE_EPOCH` 并通知 `EventWaiter.Listener`）；`ActionDispatcher.waitEpochChange()`（删除 40ms 轮询）、`verifyEffect()`（按动作类型给等待预算：`launch_app` 1500ms、`press_back/scroll/swipe` 600ms、其余 800ms；到达即返回）、`wait_until`（事件驱动，`poll_interval_ms` 仅作事件源不可用兜底间隔）、`AgentRuntime` 后置验证 `Verifier.verifyWait()`（条件满足立即返回，不再等下一个 250ms 周期）全部复用同一 `EventWaiter`；`doLaunchApp`/`doInputText` 的盲睡改为可取消、可被事件提前唤醒的等待
  - **单测**：新增 `EventWaiterTest` 22 例（事件先于等待/等待先于事件/无关事件过滤/事件后条件不满足继续等待/去抖合并/超时仅一次兜底/取消与超时区分/中断恢复标记/各路径监听器释放/事件源不可用降级与有上限兜底/指标/`Verifier` 取消与超时语义），全量 177 例 0 失败
- **本地批量编排 ActionBatchExecutor（v1.36，APERT Runtime 性能与可靠性改造 P2）**：把计划内多步动作的连续执行收敛到单一编排器，协调既有组件而非复制第二套状态机（`AgentRuntime.executePlan()` 仍是唯一入口，统一校验/风险/授权/防重放不变）：
  - **步级状态机**：新增纯 Java 的 `BatchExecutionContext`（`taskInstanceId/planFingerprint/traceId/basedOnStateVersion/deadlineUptimeMs/cancellationToken/stateVersion/stepResults/dispatchedSideEffect/recoveryRequired`，同一上下文只允许执行一次，重复/并发直接拒绝）、`StepResult`（`stepId/actionType/status PENDING/RUNNING/SUCCEEDED/FAILED/UNCERTAIN/SKIPPED/actionDigest/起止时间/dispatchLatencyMs/waitLatencyMs/verificationLatencyMs/beforeStateVersion/afterStateVersion/errorCode/errorMessage`，`toJson` 摘要脱敏）与 `ActionBatchExecutor`（`StepDriver` 驱动 `prepare→dispatch→verify→record`，`Flow CONTINUE/SKIP/STOP`）；`AgentRuntime` 原动作 `for` 循环整体迁移为 `StepDriver` 实现，每步依次做取消/deadline 检查 → 前置条件 → 风险策略/确认授权 → 派发 → 后置条件验证
  - **副作用保护**：有副作用动作派发返回 `TIMEOUT` 时显式记 `effect_status=uncertain`（派发超时 ≠ 动作未发生），不自动重试；上一步 `FAILED`/`UNCERTAIN` 后默认停止后续有副作用步骤（`on_failure=continue` 也只允许继续只读步骤），被阻断步骤记 `BLOCKED_AFTER_FAILURE` 并把整份计划终止为 `REPLAN_REQUIRED`（`side_effect_blocked_after_failure` 审计）；取消/deadline 在步前与派发前各检查一次，命中即不再派发；重试退避改为可取消切片等待
  - **步级可观测**：每任务分配 `trace_id` 贯穿 `step_result` 审计与 `action` 审计；`execute_plan` 结果新增 `trace_id` 与 `step_results`（每步 `step_id/action_type/status/action_digest/开始结束时间/各阶段延迟/state_version_before/after/error_code/error_message`）；`TraceRecorder.Step` 同步补充对应字段
  - **单测**：新增 `ActionBatchExecutorTest` 14 例（顺序执行与步级记录/前置失败不派发/后置失败停止/步前取消不派发/准备阶段取消/步前 deadline/中途 deadline/派发失败默认停止/`continue` 后只读继续且副作用阻断/UNCERTAIN 不重试且阻断后续副作用/上下文不可重复执行/空计划/异常传播），全量 191 例 0 失败
- **感知分层缓存与复用 PerceptionCache（v1.37，APERT Runtime 性能与可靠性改造 P3）**：复用 `PerceptionProvider` 作为唯一感知入口（不新建第二套状态缓存），把状态按「语义层（轻量/控件树）/ OCR 层（截图+识别）」分层缓存并精确失效：
  - **分层按需升级**：默认只走轻量 + 无障碍控件树（`source=a11y`、`completeness=tree`）；仅当控件树不可用或为空（语义不足，如微信等屏蔽无障碍应用）时才升级截图 + OCR（`source=ocr`、`completeness=ocr`）；OCR 结果独立成层、TTL 更长（1s，虚拟屏 800ms）
  - **事件精确失效**：`UiTreeService` 新增 `windowStateEpoch()`（仅 `TYPE_WINDOW_STATE_CHANGED` 递增）；普通内容变化事件只失效语义层，不会每次都重建截图+OCR；窗口切换才失效 OCR 层；`ActionDispatcher` 派发后调用 `PerceptionProvider.invalidateAfterAction()`——界面动作失效语义层，页面级动作（切页/点击/滑动/滚动/提交输入）同时失效 OCR 层（未提交的 `input_text` 只失效语义层）
  - **状态元数据与作用域**：`Snapshot` 新增 `capturedAt`（单调时钟，缓存命中保持原始采集时间）、`source`、`completeness` 并输出到状态 JSON；任务开始时 `setTaskScope(instanceId)`、结束时清空并复位作用域，任务间互不复用缓存、敏感文本不长期驻留；`snapshotFresh()` 同时清空两层
  - **验收计数**：`snapshot_count / ui_tree_count / screenshot_count / ocr_count`（另含 `cache_hits / cache_misses`）按任务差量写入 `perception_stats` 审计，并在 `execute_plan` 结果中返回 `perception_stats`
  - **单测**：新增 `PerceptionCacheTest` 15 例（语义层 TTL/epoch/窗口纪元/动作代数失效、OCR 层跨内容事件保持命中且 TTL/窗口/页面动作失效、动作分类表、静态失效代数推进、任务作用域隔离、清空、8 线程并发读写安全、验收计数、快照字段 copy/JSON），全量 206 例 0 失败
- **自适应执行策略选择层 ExecutionStrategySelector（v1.38，APERT Runtime 性能与可靠性改造 P4）**：只做策略选择与恢复预算守卫，不新增并行执行引擎（真正执行仍走既有 `ActionDispatcher`/`PerceptionProvider`/`AgentRuntime`）：
  - **四种策略**：`native`（系统 Intent/已授权 API：`launch_app` 校验包名、`press_back`/`key`/`capture_screen`/`wait_until` 等，优先）→ `semantic`（无障碍控件树可用，UI 首选）→ `vision`（控件树为空/不可用等语义不足时升级截图/OCR 坐标模式，不每步调用视觉模型）→ `recovery`（页面偏离/前置后置失败/不确定副作用 → 重新感知定位规划）
  - **禁止无限切模式**：同一页面状态选择结果确定、不随一次失败自动轮换策略；恢复受任务级预算约束（同一 `task_id` 跨重规划累计最多 3 次，成功清零），预算耗尽或总 deadline 到期即拒绝继续恢复并返回原因；耗尽后新计划直接返回 `RECOVERY_LIMIT_EXCEEDED`（`recovery_budget_exhausted=true`、`recovery_limit_hint`）
  - **接入真实调用链**：每步派发前选择策略并把 `strategy`/`strategy_reason` 写入 `StepResult`、`step_results`、`TraceRecorder.Step`、`action`/`step_result` 审计与 `strategy_selected` 审计；`execute_plan` 结果返回 `recovery_count`/`recovery_required`；副作用动作恢复时保留副作用保护（授权确认不降级）
  - **单测**：新增 `ExecutionStrategyTest` 11 例（native 优先/非法包名降级/语义首选/语义不足升级 vision/恢复预算内允许/预算耗尽与 deadline 拒绝/单次失败不轮换策略/动作分类/null 安全恢复预算生命周期/决策与步级 JSON），全量 217 例 0 失败
- **性能指标与 Trace（v1.39，APERT Runtime 性能与可靠性改造 P5）**：`RuntimeMetrics` 升级为 task/step 两级、`trace_id` 贯穿（模型/规划 → 感知 → 派发 → 事件等待 → 验证 → 恢复 → 步骤明细）：
  - **12 项指标**：`task_total_latency_ms / planning_latency_ms / model_call_count / snapshot_latency_ms / ui_tree_latency_ms / dispatch_latency_ms / event_wait_latency_ms / verification_latency_ms / replan_count / recovery_count / task_success_rate / uncertain_side_effect_count`，均给出 count/total/avg 与 P50/P90/P95（保留旧字段 `tasks_total / success_rate / task_p50_ms / task_p95_ms / action_avg_ms` 等兼容）
  - **单调时钟**：所有耗时改用 `SystemClock.uptimeMillis()`（总耗时、审计 `total_ms`、任务状态 `total_ms`、`TaskIsland` 同步改为单调时钟差值；时间戳字段仍为墙上时钟仅作绝对定位）
  - **真实调用链接入**：感知耗时在 `PerceptionProvider.snapshotLight()` 内按命中（近 0）/重建记录并单列控件树采集耗时；派发耗时在 `AgentRuntime` 实际 `dispatcher.dispatch` 返回处记录（含每次重试尝试）；事件等待耗时由 `EventWaiter.finish()` 记录（动作 settle / wait_until / 后置验证等待）；验证耗时含步骤后置条件与 `completion` 终态验证；`planning_latency_ms` 为设备端观测的最近一次 `agent_get_state` 到本次 `execute_plan` 间隔，`model_call_count` 按每次计划提交记 1（技能重放不调用模型记 0）；任务可按计划可选 `task_type` 或按动作组合推断（`app_launch / ui_flow / text_input / message_send / wait / confirmation / general`）
  - **分组与关联**：`agent_metrics` 返回 `groups.by_task_type / by_device_model / by_android_version`（各含成功率、耗时 P50/P90/P95、模型调用/恢复/不确定副作用计数）与 `recent_tasks`（按 `trace_id` 汇总任务级全部计数与步骤明细）；`execute_plan` 结果新增 `runtime_metrics`（与 `task_end`/`perception_stats`/`step_result` 审计、`TraceRecorder`、轨迹录制摘要同一 `trace_id`）；`agent_metrics action=reset` 同步清空全部新旧统计
  - **单测**：新增 `RuntimeMetricsTest` 15 例（单调时钟总耗时、12 项指标与 trace 关联、P50/P90/P95、样本窗口截断但计数不丢、按任务类型/设备型号/Android 版本分组、8 线程并发无损、线程上下文不串任务、规划间隔武装/消费一次与过期窗口、提前失败计入成功率、任务外记录只入全局、步骤状态与策略分布、旧字段兼容与重置、task_type 清洗），全量 232 例 0 失败
  - **Benchmark**：见 `docs/APERT_Runtime_Benchmark.md`（Baseline/Candidate 对比、设备环境、成功率与限制说明）
- **轨迹库（技能层）**：计划执行成功自动录制**脱敏**轨迹（7 天过期/40 条上限，`input_text` 默认不落原文）；可提炼为参数化技能 `agent_skill_save`，用 `agent_skill_run` 秒级重放（实测抖音搜索进主页热启动 ~2.6s / 冷启动 ~4.5s）；重放前校验参数完整性/前置条件/重放上限/连续失败熔断，副作用动作重走风险确认；支持无副作用技能失败自动复位重试（auto_reset_retry）；`agent_metrics` 提供端到端指标与 P50/P95
- **离线 OCR 视觉定位**：`ocr_find` 通过独立插件 App（**ShizukuOCR**，内置 ML Kit 中文模型，bundled 离线无需联网/GMS）完成识别，截屏全屏识别返回文字像素坐标，支持一步找+点——微信等无障碍窗口不可读的应用也能自动化；模型体积（~44MB）独立在插件内，主包保持 ~6MB
- **控件树为空自动 OCR 兜底（v1.22）**：微信等屏蔽无障碍的应用控件树只有空节点，模型容易误判「页面为空/找不到控件」而停止；现在 `agent_get_state` 自动用 OCR 填充 `visible_texts`/`visible_items`（带可点击坐标，`a11y_tree_empty=true`、`text_source=ocr`）、`ui_dump` 返回 OCR 坐标清单、`find_element` 自动改用 OCR 匹配，Agent 失败结果的 `replan_hint` 也会提示改用坐标 `tap`，系统设置等正常应用不受影响
- **安全拦截 fail-closed（v1.23；v1.26 主令牌默认受信任；v1.28 确认闭环）**：未受信任调用方（关闭「信任默认令牌」时的主访问令牌、未开启「信任」的调用方令牌、未鉴权调用方）——计划内除只读/`launch_app`/`press_back` 外的动作（含 `tap`/`swipe`/`scroll`/`click_node`/`input_text` 等中风险动作）一律返回 `NEED_CONFIRMATION`，设备端同时弹确认卡片/通知，由用户在手机上点『允许一次』后原样重发（远程工具不能签发或放行授权）；模型自报 `risk:"high"` 会把设备端等级升级为 `high`（只升不降）；计划外直接动作工具（`tap`/`swipe`/`long_press`/`key`/`text_input`/`actions`/`ocr_find(click=true)`/`recording_play`/`recording_delete`）会弹手机确认卡片/通知并阻塞等待，45 秒未确认或用户取消返回「安全拦截」**不执行**；受信任调用方（受信任令牌、默认受信任的主令牌）与白名单应用仅跳过**中低风险**动作的逐动作确认，高风险/副作用动作永不豁免；只读工具不受限。堵住「用坐标点击发送按钮等语义不明动作只判 medium、直接执行绕过确认门」的漏洞
- **调用方令牌（v1.20/v1.26；v1.28 收紧）**：主访问令牌（默认令牌）默认按受信任调用方处理——App「设置」页「信任默认令牌（主访问令牌免逐动作确认）」开关（默认开启，关闭后主令牌恢复逐动作校验，即时生效）；可为每个模型创建独立调用方令牌并分别设置「信任」开关。受信任调用方仅豁免中低风险动作的逐动作确认（`trust_level=L2`，高风险永不豁免）；v1.28 起 `remember`/`remember_ms` 会话信任已禁用，调用方是否受信任只由设备端令牌「信任」开关决定；`agent_get_state` 会显示当前调用方是否受信任。只影响动作确认，不改白名单/护栏等管理权限，`request_confirmation`、状态过期、同屏互斥、防重放与技能安全校验不变
- **任务灵动岛顶部胶囊（v1.27；1.27.1/1.27.2 贴近状态栏正下方）**：AI / MCP 执行任务期间，屏幕顶部正中、状态栏正下方 6dp（不与时间、信号、电量等状态栏图标重叠）显示黑色圆角胶囊——执行中蓝色呼吸点 +「正在执行 2/5」+ 当前动作（如「点击控件「网吧」」）；等待用户确认时变琥珀色「等待确认」+ 确认摘要（覆盖计划 `request_confirmation`、动作级确认与直接动作安全拦截）；结束显示绿/红/灰点结果（任务完成 / 执行失败 / 任务已取消 / 计划已过期）与耗时，约 3.6 秒后自动收起；点胶囊可展开任务目标与用时。**本胶囊是本应用自绘的悬浮窗（模仿灵动岛样式），并非小米超级岛 / 系统焦点通知**：无障碍服务在线时用 `TYPE_ACCESSIBILITY_OVERLAY` 从屏幕顶部定位并位于窗口最顶层（无需悬浮窗权限），未连接无障碍时退回普通应用悬浮窗（需悬浮窗权限）；带 `FLAG_SECURE`，**不进入系统截屏、屏幕 OCR、capture_screen 与投屏预览**，不遮挡识别也不污染画面；App「设置」页有「灵动岛任务胶囊（顶部实时显示任务进度）」开关（默认开启）
- **应用级护栏 + 动作后验（v1.24）**：`agent_app_guard` 按前台应用分三档——`user_only`（系统设置/权限管理/支付金融类默认）不自动代操作，计划返回 `NEEDS_USER` 并交还用户；`confirm` 强制每步确认（不受白名单/受信任令牌豁免）；`allow` 照常。计划动作返回后核实效果（主屏无障碍可用时输入框回读/窗口变化），动作结果带 `effect_status`（`confirmed`/`uncertain`），未核实的列入 `uncertain_actions` 且不自动重试，要求先 `agent_get_state` 核实、不要直接重放（防重复发送/支付）；点击优先走无障碍节点 `performAction`，失败回退坐标注入；`wait_until` 观察到界面变化即唤醒；计划动作支持 `optional:true`（目标缺失/无法唯一确定时记为 `SKIPPED` 继续）、条件新增 `text_equals`；成功录制的 recorded 轨迹视为技能草稿（`review_state=draft`），由用户审阅后用 `agent_skill_adopt` 收下（转长期 `taught`）或丢弃
- **无障碍自愈守护（v1.25）**：MIUI / HyperOS 常把第三方无障碍从系统「已启用无障碍服务」列表里移除（force-stop、清理、升级安装、系统自动关闭都会），导致 `find_element` / `ui_dump` 失效。本应用一旦开启过无障碍就记住并低频巡检（15 秒）：列表里被移除 → 用 Shizuku shell（或经 Shizuku 一次性 `pm grant WRITE_SECURE_SETTINGS` 后本进程直写）合并原列表只把本服务补回并打开总开关；已登记但 10 秒未绑定 → 「摘除 → 间隔 1.2 秒 → 重新登记」触发重绑；连接稳定 60 秒重置指数退避（5 秒起、上限 10 分钟、连续 8 次封顶）；只增删本应用条目、不动其它应用的无障碍，从未开启过不会擅自替用户开启。开机 / 应用更新 / 回到前台 / 无障碍连接时都会检查，「概览」页无障碍卡片显示守护状态并带「被系统关闭后自动恢复（自愈守护）」开关可随时暂停
- **无障碍找元素**：`find_element` 按文字/描述定位控件坐标，无需等待界面空闲（需开启无障碍服务）
- **跨应用悬浮球**：截屏点按、返回/主页，随手操控；支持**手势录制与回放**（getevent 捕获真实触摸，生成 tap/swipe/long_press/key 脚本；「操控」页可设**循环次数**，回放时按次数重复、可随时点「停止」中断）
- **离屏虚拟屏**：自动化可跑在独立虚拟屏里（`virtual_display` 创建 / 所有操控与感知工具与 Agent Runtime 传 `display="virtual"`），截图、OCR、点击、启动 App、Agent 计划都在离屏屏完成，不占主屏、不抢焦点，手机主屏可同时正常使用；虚拟屏输入时自动临时屏蔽主屏输入法（避免键盘弹到主屏，空闲约 6 秒自动恢复）；App「操控」页可直接开启、点「在虚拟屏打开应用」选 App，预览与点按/拖动/按键会自动切到虚拟屏并持续刷新画面；App「设置」页可设 **默认目标屏 = 虚拟屏**，未传 `display` 的 AI/MCP 调用自动作用于虚拟屏（关闭或未开启时回落主屏）；操控页点「悬浮小窗」可在桌面 / 其他应用上方叠加一个可拖动、可缩放（点标题栏尺寸标签展开「小 / 中 / 大 / 球」选择行，直接点选目标尺寸；「球」与悬浮球同大，点球恢复为进入球之前的小窗、可再点标签选回球；长按球关闭）的小窗实时查看虚拟屏画面
- **插件管理**：内置「插件」页，实时从 GitHub Releases 检查 ShizukuOCR 插件的最新版本并支持下载安装（调起系统安装器）

## MCP 工具一览（v1.30，共 45 个）

**基础操控**

| 工具 | 说明 |
|---|---|
| `screenshot` | 截屏，返回图片（JPEG/PNG） |
| `virtual_display` | 管理离屏虚拟屏（`action=create/status/destroy`），自动化在后台虚拟屏运行、不占用主屏 |
| `tap` / `swipe` / `long_press` | 坐标级触控注入 |
| `key` | 系统按键（back/home/recents/数字 keycode 等） |
| `text_input` | 输入文本（支持中文），可回车提交；输入前自动检测并切回键盘输入（语音输入模式兼容，v1.21） |
| `find_element` | 【需要无障碍】按文字/描述查找控件并返回中心坐标；控件树为空（如微信）时自动改用屏幕 OCR 查找 |
| `ocr_find` | 【离线 OCR·依赖 ShizukuOCR 插件】截屏识别文字并返回像素坐标，`click=true` 一步找+点，适合无控件树的应用 |
| `ui_dump` | 导出控件树（无障碍开启时毫秒级直读）；控件树为空时自动返回屏幕 OCR 文字及坐标清单 |
| `device_info` | 分辨率、密度、前台应用 |
| `actions` | 一次调用批量执行多步操作并附带截图 |
| `open_app` | 按应用名/包名直接打开应用（支持 `force_stop` 强制冷启动） |
| `shell_command` / 应用管理类 | shell 执行、应用列表、强制停止、权限管理等 |

> 以上感知与操控工具（`screenshot` / `tap` / `swipe` / `long_press` / `key` / `text_input` / `ocr_find` / `open_app` / `actions`）以及 Agent 工具（`agent_get_state` / `agent_execute_plan` / `agent_skill_run` / `agent_verify_condition`）都支持可选参数 `display`：省略 = App「设置」页的默认目标屏设置（默认主屏），`main`/`0` = 主屏，`virtual` = 当前离屏虚拟屏，也可直接传数字 displayId。虚拟屏内没有无障碍控件树，定位文字请用 `ocr_find` 或 `agent_get_state` 的 OCR 文本；详细用法与限制见 [MCP.md](MCP.md)。

**Agent Runtime（推荐入口）**

| 工具 | 说明 |
|---|---|
| `agent_execute_plan` | 提交 ActionPlan（须带 `based_on_state_version`，selector 定位、wait_until 验证、失败即停），手机端本地连续执行；同屏互斥、状态过期返回 `STALE_PLAN`、高风险动作逐动作授权；支持 `display="virtual"`（虚拟屏感知走 dumpsys+OCR，动作走按屏 input/am start） |
| `agent_get_state` | 当前前台应用 + 可见文本 + `state_version`（内容不变复用、结构变化才递增；计数/时间/弹幕/按钮态/长文案等动态内容已从指纹剔除，抖音等信息流页不会频繁过期）+ 动作白名单（AI 规划依据） |
| `agent_get_trace` | 查看历史执行轨迹（每步状态/分段耗时），失败定位 |
| `agent_task_status` / `agent_cancel_task` | 并发查询执行进度/占用/待确认/待用户点击的动作级确认（`pending_approvals`、`device_approval_required`）/有效授权（`active_grants`） / 取消执行中的计划（可校验 display） |
| `agent_confirm_action` | **【已废弃·仅兼容】** 远程不能签发动作授权：调用只返回废弃说明并写审计；需用户在手机确认卡片/通知上点『允许一次』，随后原样重发计划 |
| `agent_get_pending_confirmation` / `agent_cancel_confirmation` | 查询等待确认的动作与确认门（不含 nonce）/ 远程取消待确认项并回收授权（远程只能取消，不能放行） |
| `agent_confirm_task` | 仅 `grant=false` 有效（按拒绝取消 `request_confirmation` 或直接动作安全拦截）；`grant=true` 被拒绝并写审计 |
| `agent_metrics` | 端到端指标：成功率、任务耗时 P50/P95、动作/等待/验证耗时、MCP 往返、截图、互斥/过期/确认/重规划次数 |
| `agent_policy_whitelist` | 设备端信任应用白名单（仅本机配置）：按「包名+应用签名」绑定，重装/换签自动失效；白名单在前台时**仅豁免中低风险动作**的逐动作确认（原风险等级保留审计，标 `whitelisted:true`、`trust_level:L1`），高风险永不豁免；`request_confirmation`/`STALE_PLAN`/`DEVICE_BUSY`/防重放仍生效。`add`/`remove`/`clear` 仅主令牌或受信任调用方令牌可执行 |
| `agent_app_guard` | 应用级操作护栏（仅本机配置）：`allow` 照常 / `confirm` 该应用前台时操作类动作强制逐动作确认（不受白名单/受信任令牌豁免）/ `user_only` 不自动代操作（计划返回 `NEEDS_USER`+`needs_user`+`handoff_hint` 交还用户）；系统设置/权限管理与支付金融类应用默认 `user_only`。`set`/`clear` 仅主令牌或受信任调用方令牌可执行 |
| `debug_shizuku_apps` | 检查 Shizuku 授权状态 |

**轨迹库（技能层）**

| 工具 | 说明 |
|---|---|
| `agent_skill_list` | 列出已沉淀技能（taught=教入的参数化技能 / recorded=自动录制的轨迹），含版本/重放/连败/脱敏/过期与 `review_state`（recorded 为 `draft` 待审阅） |
| `agent_skill_adopt` | 技能草稿审阅：`action=accept` 把 recorded 草稿收下转为长期 taught 技能（去 7 天保留期、版本 +1、可带 `skill_id`/`intent_desc` 改写），`action=discard` 丢弃草稿；请先向用户展示并征得同意 |
| `agent_skill_save` | 保存/覆盖参数化技能（步骤模板支持 `{param}` 占位符，可配 `precondition`/`verify`/`fallback_on_failure`(replan\|abort)/`max_replays`/`max_fail_streak`/`total_timeout_ms`） |
| `agent_skill_run` | 传参秒级重放技能；校验参数/过期/重放上限/熔断/前置条件，副作用动作重走风险确认；运行时强制执行技能总超时（`TOTAL_TIMEOUT`）、执行成功后自动用 `verifier` 做终态校验（不通过 `SKILL_VERIFIER_FAILED` 并计入失败统计）、失败按 `fallback.on_failure` 返回 `replan_required` 或 `aborted`（abort 时禁用 `auto_reset_retry`）；`auto_reset_retry` 仅对无副作用技能生效 |
| `agent_skill_delete` / `agent_skill_cleanup` | 删除技能 / 清理过期与超量的 recorded 轨迹 |
| `agent_skill_package_validate` | **Skill 标准 v1 技能包** dry-run 校验（不落盘）：返回 `valid`/`errors`/`warnings`、manifest 摘要（id/version/risk/permissions/steps/params）、`required_permissions`、`already_installed`/`would_downgrade`；安装第三方包前先调用并展示权限与风险给用户确认 |
| `agent_skill_package_install` | 安装（或同版本覆盖）技能包到 `filesDir/skills/<id>/<version>/`；`activate=false` 仅并存不切换，`allow_downgrade=true` 才允许回退；安装后同步轨迹库镜像，执行仍走设备端 RiskPolicy |
| `agent_skill_package_list` / `_activate` / `_export` / `_uninstall` | 列出已安装技能包（版本/权限/参数/统计） / 切换生效版本 / 导出标准包 JSON / 按版本或整包卸载 |

## 快速开始

**直接使用**：到 [Releases](https://github.com/2362400196/AutoShizuku/releases/latest) 下载两个 APK——`AutoShizuku-vX.Y.Z.apk`（主 App）与 `ShizukuOCR-vX.Y.Z.apk`（OCR 插件，可选，`ocr_find` 需要）。

1. 安装 [Shizuku](https://shizuku.rikka.app/download/) 并启动（无线调试或 root）
2. 安装 AutoShizuku，在「概览」页完成 Shizuku 授权
3. （可选，OCR 功能需要）安装 **ShizukuOCR 插件**，并在系统设置中为其开启「自启动」——MIUI/HyperOS 会拦截未开自启动的跨应用服务绑定；插件进程存活期间（打开过一次）绑定不受此限制
4. 打开「设置」页，点击「启动服务」，页面会显示局域网地址和访问令牌
5. 在 MCP 客户端中添加配置：

```json
{
  "mcpServers": {
    "autoshizuku": {
      "url": "http://<手机IP>:8765/mcp",
      "headers": { "Authorization": "Bearer <访问令牌>" }
    }
  }
}
```

只支持 stdio 的客户端（如 Claude Desktop）可使用仓库根目录的 `mcp_bridge.py` 桥接。

详细说明见 [MCP.md](MCP.md)。

## 建议

- 重复任务优先用 `agent_execute_plan` / `agent_skill_run`（本地连续执行、逐步验证），比逐个调用单步工具快一个数量级
- 使用 `find_element` 前先在系统设置中开启「AutoShizuku · 界面读取」无障碍服务（同时提供后台保活）；开启过一次后 v1.25 自愈守护会在系统把它从启用列表移除或掉线时自动恢复（只补回本应用条目，需 Shizuku 运行；「概览」页可查看状态或暂停）
- 无控件树的应用（如微信）用 `ocr_find` 视觉定位替代 `find_element`；`agent_get_state`/`ui_dump`/`find_element` 在控件树为空时也会自动用 OCR 兜底，不需要因为「控件树没有」而停止任务
- 需要一边让自动化跑任务、一边正常使用手机时，用虚拟屏：`virtual_display(action=create)`，后续工具传 `display="virtual"`（Agent 计划同样支持）；也可在 App「操控」页开启后点「在虚拟屏打开应用」直接选 App（预览与点按会自动切到虚拟屏），点「悬浮小窗」则把虚拟屏画面缩小叠加到主屏任意界面（可拖动 / 调整大小，便于切到桌面或其他应用时继续观察），或在 App「设置」页打开「默认目标屏：虚拟屏（AI / MCP）」让所有未指定 display 的调用默认走虚拟屏
- 需要某应用免逐动作风险确认时，在手机本机配置信任白名单：`agent_policy_whitelist(action="add", packages=["com.example.app"])`（仅本机持久化，按包名+应用签名绑定；计划/模型不能自声明；只豁免中低风险动作，高风险永不豁免；`request_confirmation`、状态过期、同屏互斥与防重放保护不受影响）
- 需要按模型 / 客户端区分权限（如「模型A 免确认、模型B 需确认」）时，在 App「设置」页的「调用方令牌」卡片为每个客户端新建令牌并设置「信任」开关，把对应令牌填到该客户端的 `Authorization: Bearer <令牌>` 即可；受信任令牌与默认受信任的主令牌仅豁免**中低风险**动作（结果/审计标 `trusted_caller:true`、`trust_level:L2`），发送/删除/支付等高风险动作仍需用户在手机确认卡片/通知上点『允许一次』（远程工具不能放行）；「信任默认令牌」关闭或使用未受信任令牌时，计划内除低风险外的中/高风险动作都返回 `NEED_CONFIRMATION`，直接动作工具会弹手机确认卡片/通知等待确认，超时或取消即返回「安全拦截」不执行；`remember`/`remember_ms` 等 MCP 参数自 v1.28 起不能创建或扩大信任；令牌只能本机配置、删除立即 401，且 `request_confirmation`、状态过期、同屏互斥与防重放保护同样不受影响
- 在可信局域网内使用，不要把服务端口暴露到公网

## 构建

```bash
./gradlew :app:assembleDebug :ocr:assembleDebug
# 纯 JVM 单元测试（第三轮安全与稳定性 45 例 + v1.29 Skill 标准 v1 技能包 64 例 + v1.30 Skill Runtime 14 例 + v1.31 防重放生命周期 6 例 + v1.32 隐私授权范围校验 10 例 + v1.33 确认授权签发边界 ConfirmationService 9 例 + v1.34 防重放占位容量保护 7 例 + v1.35 统一事件等待 EventWaiter 22 例 + v1.36 本地批量编排 ActionBatchExecutor 14 例 + v1.37 感知分层缓存 PerceptionCache 15 例 + v1.38 自适应执行策略 ExecutionStrategySelector 11 例 + v1.39 性能指标与 Trace RuntimeMetrics 15 例，共 232 例）
./gradlew :app:testDebugUnitTest
```

要求：Android Studio / JDK 17，compileSdk 33，minSdk 26。

产物：`app`（主 App，~6MB）与 `ocr`（ShizukuOCR 插件，~47MB，含 ML Kit 中文模型）；`ocr-api` 为两者共享的 AIDL 契约模块。

虚拟屏宿主是独立的小 dex（源码 `vdhost/`，产物 `app/src/main/assets/vdhost.dex`），由 Shizuku 的 shell 身份用 `app_process` 拉起，不依赖 Shizuku UserService。修改宿主源码后需重新生成：

```bash
bash vdhost/build.sh
```

## License

MIT
