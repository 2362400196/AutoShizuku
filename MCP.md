# MCP Server 使用说明

AutoShizuku 内置了一个局域网可访问的 **MCP（Model Context Protocol）服务器**。启动后，任何 MCP 客户端（Claude Desktop、Cursor、Cline、Cherry Studio 等）都可以调用手机上的截屏、点击、滑动、按键、文本输入、控件树等能力，让 AI 直接操控手机完成 UI 自动化。

> **v1.28 第三轮安全与稳定性改造要点（设备端决定能否执行）**
> - **授权闭环**：模型只能提出动作与风险提示，不能自授权限。需要确认的动作在 `NEED_CONFIRMATION` 时由设备端弹出确认卡片/通知（带倒计时），**只有真实用户在手机上点「允许一次」才会签发一次性授权**（绑定 task_id + plan_id + action_id + 动作摘要 + 设备端随机 nonce）。`agent_confirm_action` 已废弃、`agent_confirm_task(grant=true)` 被拒绝（只能取消）；`remember` / `remember_ms` / `ttl_ms` 等 MCP 参数不再能创建或扩大信任。
> - **任务身份唯一**：同一 `task_id` 全局唯一（`ACTIVE_IDS` 占位），并发/重复使用返回 `TASK_ALREADY_RUNNING`；计划防重放改为原子 `claim`（`PlanReplayGuard`）。
> - **版本强校验**：新协议计划必须带整数 `based_on_state_version`（缺失/非整数/负数 → `INVALID_PLAN`；与当前不一致 → `STALE_PLAN`）；执行中前台应用偏离计划预期 → 立即停止剩余动作并返回 `REPLAN_REQUIRED`。旧协议兼容开关在 App「设置」页（默认关闭，开启后也仅允许纯低风险动作）。
> - **信任分级 L0/L1/L2**：L1 应用白名单（按「包名 + 应用签名」绑定，重装/换签自动失效）、L2 受信任调用方令牌，都**只能豁免中低风险**的逐动作确认；发送/删除/支付/发布/授权/敏感输入/回车提交等不可逆高风险动作永不豁免（`matched_rule=high_risk_never_exempt`，`exempted=false`）。
> - **隐私统一**：审计 / 轨迹 / Trace / 目标摘要统一经 `PrivacySanitizer` 字段白名单 + 不可逆摘要，短文本（如「明天见」）也不留原文；轨迹保存输入原文必须由设备端用户在设置页授权（最长 24 小时），`save_input_text=true` 只是请求。审计保留 14 天、总量上限 8MB。
> - **设备端新入口**（App「设置」页）：允许旧协议计划（仅低风险）、允许轨迹保存输入原文（最长 24h）、一键撤销（会话信任/动作授权/待确认/应用白名单）。
>
> **v1.29 Skill 标准 v1 · 技能包与技能仓库（Skill Registry）**
> - **标准技能包**：`manifest.json`（id / semver / risk / permissions / min_runtime_version）+ `input.schema.json`（参数 Schema）+ `workflow.json`（动作模板 + precondition + fallback）+ `verifier.json`（终态校验）+ `skill.md`（说明），目录示例 `filesDir/skills/<id>/<version>/`；同 id 多版本并存，`current` 为当前生效版本。
> - **最小权限声明**：权限词表仅 `ui.launch` / `ui.automation` / `ui.gesture` / `ui.input` / `ui.navigation` / `ui.capture`（**无 Shell / 文件 / 网络权限**）；工作流中每个动作映射最小权限，用到的权限必须在 `manifest.permissions` 显式声明，否则安装被拒（`SKILL_PERMISSION_OR_PARAM_UNDECLARED`）。
> - **执行边界不变**：技能包只是计划模板 + 参数约束 + 权限声明；`agent_skill_run` 执行时仍走公共计划路径，逐动作 RiskPolicy、设备端确认卡片、AppGuard、状态版本校验、副作用保护与防重放全部保留。
> - 新增工具：`agent_skill_package_validate` / `_install` / `_list` / `_activate` / `_export` / `_uninstall`；`agent_skill_run` 对带 `input_schema` 的技能包先校验参数并补默认值，未知参数/缺参/类型范围不符返回 `SKILL_PRECONDITION_FAILED`。
>
> **v1.30 Skill Runtime 执行期语义闭环**（技能包与教入技能一致生效，详见 §8.9）
> - **总超时强制执行**：`workflow.timeout_ms` / `total_timeout_ms` 作为整次技能执行预算（覆盖计划执行、等待/确认、自动复位重试、verifier 校验），超时 `final_status=TOTAL_TIMEOUT`、`timeout_kind=total_timeout`，不自动重试。
> - **verifier 自动终态校验**：执行成功后按实际参数替换 `{param}` 并轮询校验终态条件；不通过 `final_status=SKILL_VERIFIER_FAILED`（`verifier_ok=false`、`verifier_detail`、`replan_hint`、`current_state`）并计入失败统计/熔断；verifier 配置非法在执行前拒绝。
> - **fallback.on_failure 生效**：`replan`（默认）→ `replan_required=true` + 技能级 `replan_hint`；`abort` → `aborted=true`、`replan_required=false`、禁用 `auto_reset_retry`（`auto_reset_retry_disabled=fallback_abort`）。
> - 技能重放成功不再自动生成 `recorded` 草稿（避免噪音草稿与"verifier 失败却记成功草稿"）。
>
> **v1.31 防重放占位生命周期修复（下一轮改进方案 P0）**
> - `PlanReplayGuard` 占位状态：`CLAIMED`（已占位、尚未派发任何动作）→ `DISPATCHED`（已派发动作）→ `COMPLETED`（全部成功）/ `UNCERTAIN`（已派发但结果不确定）；所有迁移/释放原子 compare-and-set，仅当前 owner（`task_instance_id`）可操作，TTL 过期与并发 claim/mark/release 无竞态。
> - **未派发即退出释放**：`DEVICE_BUSY`、风险/前置校验失败、未派发即取消/超时/异常等确定无副作用退出时 `releaseIfOwned` 释放占位，允许原样重提（不再被误判 `DUPLICATE_PLAN`）；`finally` 不再无条件释放。
> - **已派发不释放**：首次动作派发前 `markDispatched`（占位过期/被其他实例占据时拒绝派发并返回 `DUPLICATE_PLAN`，`plan_claim_lost` 审计）；已派发后的失败/取消/超时保留 `DISPATCHED`；派发调用抛异常或动作效果 `uncertain` 标 `UNCERTAIN`；全部成功且无不确定效果标 `COMPLETED`。重放同一指纹一律 `DUPLICATE_PLAN`（直到 TTL 过期）。
> - 任务结束写审计 `replay_finalize`（`outcome`：`released`/`completed`/`uncertain_dispatch_exception`/`uncertain_success`/`uncertain_failed`/`kept_dispatched`/`release_failed`）。
>
> **v1.32 隐私授权范围校验（下一轮改进方案 P1）**
> - 设备端轨迹保存输入原文的授权从「布尔开关」升级为四要素校验：**用户明确开启 + 未过期 + scope 完全匹配 + 用途一致**（fail-closed）；scope 由代码固定常量定义（`trajectory.input_text.raw` / `trajectory.ocr_text.raw` / `debug.screenshot.raw`），模型与 MCP 参数不能指定，`save_input_text=true` 仍只是请求。
> - **一个 scope 的授权不能放行另一个范围**：例如仅授权 `debug.screenshot.raw` 时请求 `trajectory.input_text.raw` 仍被拒绝；未知/空 scope、授权记录缺失或损坏、已过期、开关关闭一律拒绝；过期授权自动清理并恢复脱敏。
> - **旧记录兼容**：仅旧别名 `trajectory_input_text` 原地迁移为 `trajectory.input_text.raw`（用途 `trajectory_replay`），绝不迁移或放行其他范围。
> - 拒绝保存时写审计 `raw_text_save_denied`，带 `requested_scope` / `requested_scope_allowed` / 当前 `raw_input_scope` / `raw_input_purpose`（固定枚举元数据，不含原文）；新增 9 个 `PrivacyConsentTest` 单测覆盖范围匹配、跨范围拒绝、缺失/损坏记录、过期边界、关闭即拒、未知 scope、用途不符与旧别名迁移。
>
> **v1.33 动作确认授权签发边界收紧（下一轮改进方案 P1）**
> - **唯一签发链**：授权只能由真实设备端 `ConfirmationService.register` 登记的 Pending（绑定 `task_instance_id + plan_fingerprint + task_id + plan_id + action_id + action_index + action_digest`）经用户点卡片/通知按钮触发 `respondLocal`（`PENDING→GRANTING→GRANTED` 原子 CAS）后，由包内 `GrantIssuer` 调 `ActionGrants.grant(DeviceApproval, ttl, note)` 签发；`DeviceApproval` 构造器 private、`GrantIssuer` 无 public 入口。
> - **全维度绑定 + 单次消费**：`ActionGrants.Binding` 七维绑定（长度前缀拼接后 SHA-256 作为 key）；`consume` 原子 `remove` 仅成功一次（并发只赢一次）；跨任务实例、动作位置（`action_index`）变化、参数摘要（`action_digest`）变化、计划指纹变化、过期均不命中；TTL 上限 600 秒（默认 120 秒）。
> - **并发/拒绝/过期/撤销语义**：同一 Pending 并发重复响应（含同时允许/拒绝）只有一次成功；拒绝、过期（`purgeExpired`）、远程取消（`agent_cancel_confirmation` → `revokeTask/revokeAction`）后旧 Pending 不能再签发；签发失败按拒绝处理并回收授权；待确认项查询与卡片描述永不返回 nonce。
> - **任务实例复用窗口**：`reuseInstanceIdForTask` 只在本任务存在未结束 Pending 或已确认未消费 Grant（未过期）时复用其 `task_instance_id`，使「用户确认后原样重发」可命中绑定 Grant，其他任务/计划/动作不能复用；消费/拒绝/撤销后重新提交换新实例需重新确认。
> - **审计与单测**：`plan_action_approved` / `plan_action_denied` / `plan_action_approve_failed` / `plan_approval_revoked` / `plan_approval_expired` / `action_grant_consumed` / `grant_invalid` 均带绑定字段（`task_instance_id` / `plan_fingerprint` / `action_index` / `action_digest`），`SAFE_KEYS` 放行 `plan_fingerprint` / `action_index`；新增 `ConfirmationServiceTest` 9 例 + `ActionGrantsTest` 重写 9 例，全量 148 例 0 失败；真机 31 项确认链路验证通过。
>
> **v1.34 防重放占位容量保护（APERT Runtime 性能与可靠性改造 P0）**
> - **只清理过期、不淘汰活跃**：`PlanReplayGuard.claim` 先 `purgeExpired`（基于 `created_at + ttl` 的明确过期时间），不再按最早 `expiresAt` 无条件删除未过期记录；容量满时 `DISPATCHED` / `UNCERTAIN` / `COMPLETED` / `CLAIMED` 活跃占位全部保留，防重放保护不丢失。
> - **明确容量错误**：清理过期后仍达到容量上限（默认 256 条活跃记录）且新指纹没有可覆盖的过期占位时，`claim` 返回 `CAPACITY_EXCEEDED`；`AgentRuntime` 返回 `final_status=CAPACITY_EXCEEDED`、`replay_guard_capacity_exceeded=true`，写审计 `plan_claim_rejected`（`reason=capacity_exceeded`），不执行计划、不占 display，由 `finally` 释放任务实例占位。已有活跃占位的指纹仍返回 `DUPLICATE_PLAN`（不因容量满误报容量错误）。
> - **并发与状态机语义不变**：`claim` 的清理/重复判定/容量判定/写入在同一临界区完成（容量不超限、不误删活跃记录）；`releaseIfOwned` 仍为 owner 比较 + `CLAIMED` 状态 + 原子删除；禁止 `COMPLETED` / `UNCERTAIN` 回退为 `CLAIMED` 或释放。
> - **单测**：`PlanReplayGuardTest` 新增 7 例覆盖上述场景（含并发容量抢槽、旧 owner release 不影响新 owner、非法迁移拒绝），该测试类 18 例；全量 155 例 0 失败。
>
> **v1.35 统一事件等待 EventWaiter（APERT Runtime 性能与可靠性改造 P1）**
> - **单一实现**：`EventWaiter` 提供 `await(condition, filter, timeoutMs, cancellationToken)`，结果 `SATISFIED / TIMEOUT / CANCELLED / INTERRUPTED / SOURCE_UNAVAILABLE`；先注册监听再读版本基线并立即求值（不丢注册窗口内的事件）；事件只触发「重新检查」，是否满足由条件谓词判定；高频事件按 `debounce` 窗口合并。
> - **超时/取消/中断语义**：超时后仅做一次兜底感知（不恢复周期轮询）；取消与超时严格区分；线程中断返回 `INTERRUPTED` 并恢复中断标记；所有返回路径 `finally` 注销监听器。
> - **事件源不可用降级**：无障碍未连接 / 虚拟屏等场景使用低频、有上限（`MAX_FALLBACK_POLLS`）的兜底感知并记指标；达到上限仍不满足返回 `SOURCE_UNAVAILABLE`。
> - **真实调用链接入**：`UiTreeService` 新增无障碍事件订阅（`eventSource()` / `addEventListener` / `removeEventListener`）；`ActionDispatcher.waitEpochChange()`（移除 40ms 轮询）、`verifyEffect()`（按动作类型给等待预算，事件到达即返回）、`wait_until`（事件驱动，`poll_interval_ms` 仅作降级兜底间隔）、`Verifier.verifyWait()`（条件满足立即返回，不等 250ms 周期）统一复用 `EventWaiter`；`doLaunchApp` / `doInputText` 的盲睡改为可取消等待。
> - **单测**：新增 `EventWaiterTest` 22 例，全量 177 例 0 失败。
>
> **v1.36 本地批量编排 ActionBatchExecutor（APERT Runtime 性能与可靠性改造 P2）**
> - **单一编排器**：新增纯 Java 的 `ActionBatchExecutor` / `BatchExecutionContext` / `StepResult`，在 `AgentRuntime.executePlan()` 内接管多步动作的连续执行（统一校验、风险策略、确认授权、防重放与占位生命周期保持不变，`execute_plan` 仍是唯一执行入口）；同一 `BatchExecutionContext` 只允许执行一次，重复/并发执行直接抛错。
> - **步级记录**：每步记录 `step_id / action_type / status(PENDING/RUNNING/SUCCEEDED/FAILED/UNCERTAIN/SKIPPED) / action_digest / 开始结束时间 / dispatchLatencyMs / waitLatencyMs / verificationLatencyMs / beforeStateVersion / afterStateVersion / errorCode / errorMessage`；`execute_plan` 结果新增 `trace_id` 与 `step_results`，并写 `step_result` 审计；`action` 审计补充 `trace_id / step_index / state_version_before`。
> - **副作用保护**：有副作用动作派发超时（`TIMEOUT`）显式记 `effect_status=uncertain` 且不自动重试；上一步 `FAILED`/`UNCERTAIN` 后默认停止后续有副作用步骤（`on_failure=continue` 也只继续只读步骤），被阻断步骤记 `error_code=BLOCKED_AFTER_FAILURE`、整份计划以 `REPLAN_REQUIRED` 终止并写 `side_effect_blocked_after_failure` 审计；取消/deadline 在每步前与派发前各检查一次，命中后不再派发。
> - **单测**：新增 `ActionBatchExecutorTest` 14 例，全量 191 例 0 失败。
>
> **v1.37 感知分层缓存 PerceptionCache（APERT Runtime 性能与可靠性改造 P3）**
> - **分层按需获取**：复用 `PerceptionProvider`（不新建第二套状态缓存），语义层（轻量/无障碍控件树）与 OCR 层（截图+识别）分开缓存；控件树可用时 `source=a11y / completeness=tree`，仅当语义不足（树为空/不可用）才升级 `source=ocr / completeness=ocr`。
> - **事件精确失效**：`UiTreeService.windowStateEpoch()` 只在窗口切换事件递增；普通内容变化只失效语义层、不重复截屏+OCR；窗口切换失效 OCR 层；`ActionDispatcher` 派发后按动作类型失效（界面动作失效语义层，页面级动作同时失效 OCR 层，未提交的 `input_text` 只失效语义层）。
> - **任务隔离与元数据**：`Snapshot` 增加 `captured_at / source / completeness`；任务开始 `setTaskScope(instanceId)`、结束清空缓存并复位作用域，敏感文本不跨任务复用、不长期驻留；`snapshotFresh()` 清空两层。
> - **验收计数**：`snapshot_count / ui_tree_count / screenshot_count / ocr_count`（含 `cache_hits / cache_misses`）按任务差量写入 `perception_stats` 审计并在 `execute_plan` 结果返回。
> - **单测**：新增 `PerceptionCacheTest` 15 例，全量 206 例 0 失败。
>
> **v1.38 自适应执行策略选择层 ExecutionStrategySelector（APERT Runtime 性能与可靠性改造 P4）**
> - **策略选择**：`native`（系统 Intent/已授权 API，优先；`launch_app` 校验包名）→ `semantic`（无障碍控件树可用，UI 首选）→ `vision`（语义不足时升级截图/OCR 坐标模式）→ `recovery`（页面偏离/前置后置失败/不确定副作用时重新感知定位规划）；每步选择的 `strategy`/`strategy_reason` 写入 `step_results`、Trace 与 `action`/`step_result`/`strategy_selected` 审计。
> - **恢复预算**：同一 `task_id` 累计最多 3 次恢复（成功清零），预算耗尽或总 deadline 到期拒绝恢复；耗尽后新计划返回 `final_status=RECOVERY_LIMIT_EXCEEDED`（`recovery_budget_exhausted=true`）；`execute_plan` 结果新增 `recovery_count`/`recovery_required`；不随一次失败自动轮换策略，副作用动作恢复不降级确认授权。
> - **单测**：新增 `ExecutionStrategyTest` 11 例，全量 217 例 0 失败。
>
> **v1.39 性能指标与 Trace RuntimeMetrics（APERT Runtime 性能与可靠性改造 P5）**
> - **task/step 两级 + trace_id 贯穿**：12 项指标 `task_total_latency_ms / planning_latency_ms / model_call_count / snapshot_latency_ms / ui_tree_latency_ms / dispatch_latency_ms / event_wait_latency_ms / verification_latency_ms / replan_count / recovery_count / task_success_rate / uncertain_side_effect_count`，全部耗时用单调时钟（`uptimeMillis`），输出 count/total/avg 与 P50/P90/P95；旧字段（`tasks_total / success_rate / task_p50_ms / task_p95_ms / action_avg_ms` 等）保持兼容。
> - **真实调用链接入**：`PerceptionProvider` 记录快照/控件树耗时；`AgentRuntime` 在真实派发返回处记录 dispatch 耗时（含重试尝试）、完成条件验证耗时、恢复计数并写入 `runtime_metrics`；`EventWaiter` 记录事件/条件等待耗时；`planning_latency_ms` 取最近一次 `agent_get_state` 到本次 `execute_plan` 的间隔，`model_call_count` 每次计划提交记 1（技能重放 0）；计划可选 `task_type`，未提供时按动作组合推断。
> - **分组与标识一致**：`agent_metrics` 新增 `groups.by_task_type / by_device_model / by_android_version` 与 `recent_tasks`（按 `trace_id` 汇总任务指标与步骤明细）；`execute_plan` 结果、`TraceRecorder`、`AuditLog`（`task_end`/`perception_stats`/`step_result`）、轨迹录制摘要使用同一 `trace_id`。
> - **单测**：新增 `RuntimeMetricsTest` 15 例，全量 232 例 0 失败。

## 1. 快速开始

1. 安装最新 APK（v1.2.0），先在「概览」页完成 Shizuku 授权。
2. 打开底栏 **「设置」** 页面，点击 **「启动服务」**。
3. 页面会显示连接地址（如 `http://192.168.1.5:8765/mcp`）和访问令牌（首次启动自动生成）。
4. 确保手机与运行 MCP 客户端的电脑处于同一局域网（或使用下方 adb forward）。
5. 复制页面里的「客户端配置」到客户端即可。

服务由前台服务保活，通知栏常驻「MCP 服务运行中」，可直接在通知里停止服务。

## 2. 传输与端点

服务器监听 `0.0.0.0:8765`（端口可在「设置」页修改），同时支持两种 MCP 传输：

| 端点 | 说明 |
|---|---|
| `POST /mcp` | **Streamable HTTP**（MCP 2025-03-26 / 2025-06-18，推荐）。JSON-RPC 请求/响应，`initialize` 响应会返回 `Mcp-Session-Id` 请求头，后续请求原样带回。`GET /mcp` 返回 405，`DELETE /mcp` 结束会话。 |
| `GET /sse` + `POST /messages?sessionId=...` | 旧版 HTTP+SSE（MCP 2024-11-05）。SSE 流先推送 `endpoint` 事件，客户端向该地址 POST 消息，响应经 SSE 推送。 |
| `GET /health` | 健康检查，返回服务名、版本、端口、鉴权方式。 |
| `GET /` | 浏览器可读的信息页。 |

### 鉴权

除 `OPTIONS` 外的所有请求都会校验令牌（令牌为空时关闭鉴权）。支持三种传递方式：

- `Authorization: Bearer <token>`
- `X-Mcp-Token: <token>`
- URL 查询参数 `?token=<token>`（方便 EventSource 等无法自定义请求头的旧客户端）

令牌错误返回 `HTTP 401`。

### 调用方令牌（按模型 / 客户端区分权限）

除了页面上的**主访问令牌**，还可以在 App 「设置」页 →「调用方令牌（按模型区分是否免确认）」卡片里创建多个**调用方令牌**，每个令牌有名称（如「模型A」「模型B」）和「信任」开关。把某个令牌填进对应客户端的 `Authorization: Bearer <令牌>`（或 `X-Mcp-Token` / `?token=`）后，服务端会按令牌识别调用方：

- **受信任**（信任开关打开）的调用方令牌（`trust_level=L2`）：其请求中**仅中低风险**动作跳过逐动作风险确认（`RiskPolicy` 原风险等级仍保留审计），动作结果与审计日志标 `trusted_caller:true`、`caller:<名称>`；**高风险 / 有外部副作用的不可逆动作（发送、删除、支付、发布、授权、敏感输入、回车提交等）永不豁免**，仍返回 `NEED_CONFIRMATION` 由设备端用户确认；直接动作工具（`tap`/`text_input`/`actions` 等）直接执行；
- **主访问令牌（默认令牌）默认受信任（v1.26）**：App「设置」页新增「信任默认令牌」开关（默认开启）。开启时主令牌按受信任调用方处理，不再逐动作确认（结果/审计标 `trusted_caller:true`）；关闭后主令牌与未受信任令牌一致，走下面的 fail-closed 流程。该开关即时生效、无需重启服务；
- **未受信任**的调用方（关闭「信任默认令牌」时的主令牌、**未受信任**的调用方令牌、未携带令牌的未鉴权请求）：**fail-closed**（v1.23；v1.28 起确认闭环）——计划内除低风险动作（只读/`launch_app`/`press_back` 等）外的所有动作（含 `tap`/`swipe`/`scroll`/`click_node`/`input_text` 等中风险动作）都返回 `NEED_CONFIRMATION`，同时设备端在手机弹出确认卡片/通知，由用户在手机上点『允许一次』后原样重发（`agent_confirm_action` 已废弃、远程不能签发授权）；计划外直接调用会改变手机状态的工具（`tap`/`swipe`/`long_press`/`key`/`text_input`/`actions`/`ocr_find(click=true)`/`recording_play`/`recording_delete`）会在手机弹出确认卡片/通知并阻塞等待，45 秒内未确认或用户取消返回「安全拦截」**不执行**（见第 3 节「未受信任调用方的直接动作确认」）；
- **会话信任（`remember` / `remember_ms`）自 v1.28 起已禁用**：MCP 参数不能再创建或扩大信任（`agent_confirm_task` 已删除 `remember/remember_ms`，`agent_confirm_action` 已废弃）。调用方是否受信任只由设备端 App「设置」页的令牌「信任」开关（及「信任默认令牌」）决定，模型无法自我提权；
- **信任分级与豁免边界（v1.28）**：L0 未信任（除 low 外全部需确认）/ L1 应用白名单（`whitelisted:true`）/ L2 受信任调用方（`trusted_caller:true`），结果与审计带 `trust_level`、`policy_id`、`matched_rule`、`action_class`（`irreversible` = 高风险且有副作用）、`exempted`。L1/L2 只能豁免中低风险；不可逆高风险动作 `matched_rule=high_risk_never_exempt`、`exempted=false`；应用级护栏 `confirm` 覆盖一切信任（`app_guard_confirm`）；未受信任调用方的中风险动作 `untrusted_medium_fail_closed`；
- 调用方令牌只能在本机 App「设置」页创建 / 切换信任 / 删除（不提供 MCP 工具，模型无法自我提权），修改后即时生效、无需重启服务；删除后使用该令牌的客户端立即返回 `401`。令牌明文只保存在本机 `SharedPreferences`，审计只记录名称/ID/信任状态；
- **不受调用方信任影响的保护**：计划内显式 `request_confirmation` 确认门、`STALE_PLAN` 状态版本绑定、`DEVICE_BUSY` 同屏互斥、`DUPLICATE_PLAN` 防重放、技能重放安全校验与轨迹脱敏；
- 未受信任的调用方令牌只能 `agent_policy_whitelist(action="list")` 查看信任应用白名单，`add` / `remove` / `clear` 仅允许受信任调用方（默认受信任的主令牌或受信任令牌）执行（避免低权限调用方改白名单给自己提权）。

## 3. 可用工具

| 工具 | 参数 | 说明 |
|---|---|---|
| `screenshot` | `format`（`jpeg` 默认 / `png`）、`quality`（1–100，默认 80）、`maxWidth`（可选缩放）、`display`（可选） | 截取当前屏幕，返回 MCP ImageContent（base64）+ 尺寸说明。坐标与屏幕像素一致。 |
| `virtual_display` | `action`（`create` / `status` / `destroy`）、`width` / `height` / `dpi`（可选，默认与主屏同规格） | 管理离屏虚拟屏：创建后自动化在虚拟屏内运行、不占用主屏不抢焦点；创建后各感知与操控工具传 `display="virtual"` 即只作用于虚拟屏。 |
| `tap` | `x`, `y`、`highlight`（默认 false） | 点击坐标。`highlight=true` 时点击前在目标处闪红色高亮圈，便于肉眼确认点对了位置。 |
| `pick_element` | `timeout`（默认 30 秒，5–60） | **【需要悬浮球】** 手机屏幕出现提示条，请用户直接点按目标控件；返回点选坐标和该处控件信息（文本/desc/类名/边界，走无障碍）。适合"用户手动指出目标，AI 再精准点击"的协作场景。 |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `duration`（默认 300ms） | 滑动 / 滚动 / 拖拽。 |
| `long_press` | `x`, `y`, `duration`（默认 800ms）、`highlight`（默认 false） | 长按。`highlight=true` 时长按前闪红色高亮圈。 |
| `key` | `key` | 按键名（`back`、`home`、`recents`、`enter`、`delete`、`menu`、`power`、`volume_up`、`volume_down`、`wakeup`、`dpad_up/down/left/right`、`center`、`tab`、`escape`、`search`）或数字 keycode。 |
| `text_input` | `text`, `submit`（默认 false） | 向焦点输入框键入文本，支持中文（非 ASCII 通过剪贴板+粘贴键注入，输入框需已聚焦），可选回车提交。**输入前自动预检语音输入模式（v1.21）**：若输入框停留在语音输入模式（如微信聊天栏底部是「按住 说话」按钮，点击不弹键盘、文字会被静默丢弃），会先自动点击输入栏左侧的键盘切换按钮并聚焦输入框再输入，返回说明里带自动切换提示；无法自动切换时返回明确错误而不是假装成功。 |
| `find_element` | `text`（必填）、`regex`（默认 false，按正则匹配）、`limit`（默认 8，最多返回数） | **【需要无障碍服务】** 按文本 / content-desc 在控件树中查找元素并返回中心坐标，找到后可直接 tap 该坐标。走无障碍直读，无需等待界面空闲。**控件树为空（应用屏蔽无障碍，如微信）时自动改用屏幕 OCR 查找并返回坐标（v1.22）**，不视为失败；OCR 也没匹配时返回当前屏幕 OCR 文字清单并提示改用 `ocr_find` / `tap`，明确告知不要就此停止任务。 |
| `ui_dump` | `raw`（默认 false） | 导出控件树；默认返回精简列表（坐标范围、文本、`resource-id`、`content-desc`、`clickable` 等），`raw=true` 返回原始 XML。开启无障碍服务后直读更快（可选）。**控件树为空（应用屏蔽无障碍，如微信）时自动改用屏幕 OCR 返回文字及中心坐标清单并说明「不是空页面」（v1.22）**。 |
| `device_info` | 无 | 屏幕分辨率、密度、当前前台窗口/应用。 |
| `recording_list` | 无 | 列出已保存的触摸录制（悬浮球面板「录制」按钮产生），含名称、步骤数、创建时间。 |
| `recording_play` | `name`（必填）、`repeat`（循环次数 1–100，默认 1）、`screenshot`（默认 true） | 回放指定录制：按顺序执行其中的手势动作，可循环多次，结束截屏。适合复现用户手动演示的流程。 |
| `recording_get` | `name` | 读取录制的完整步骤 JSON（`actions` 格式），可修改后用 `actions` 执行。 |
| `recording_delete` | `name` | 删除指定录制。 |
| `agent_execute_plan` | `plan`（ActionPlan JSON，**必填整数 `based_on_state_version`**）、`display`（可选，按屏参数）、`save_input_text`（默认 false，**仅请求**保存输入原文，须设备端「设置」页另行授权） | **【Agent Runtime·推荐】** 提交受约束的动作计划（见第 8 节），手机端本地连续执行、逐步验证、失败即停并返回真实设备状态。缺失/非整数/负数的 `based_on_state_version` → `INVALID_PLAN`；版本过期 → `STALE_PLAN`；同一 `task_id` 并发 → `TASK_ALREADY_RUNNING`；执行中前台变化 → `REPLAN_REQUIRED`。高风险动作返回 `NEED_CONFIRMATION`（设备端同时弹确认卡片/通知，用户点『允许一次』后原样重发）。执行 SUCCESS 后自动录制**脱敏**轨迹入库（`recorded/<plan_id>`，7 天过期；原文未落库）。`display="virtual"` 时在虚拟屏执行（无控件树：感知走 dumpsys 前台包名 + 截图 OCR，动作走 `input -d` / `am start --display`）。 |
| `agent_skill_list` | 无 | **【轨迹库】** 列出已保存技能（skill_id、来源 taught/recorded、版本、参数、成功/失败统计、重放次数、连败、是否脱敏、过期时间、`review_state`；recorded 为 `draft` 待审阅）。 |
| `agent_skill_save` | `skill`（对象：`skill_id`、`app_package`、`intent_desc`、`params[]`、`steps[]`（动作模板，可含 `{param}` 占位）、`verify`（终态校验，执行成功后自动校验）、`precondition`（重放前页面条件）、`total_timeout_ms`、`fallback_on_failure`（`replan`\|`abort`，默认 `replan`）、`max_replays`（默认 50）、`max_fail_streak`（默认 3）、`auto_reset_retry`、`notes`） | 教入/覆盖一条参数化技能，本地 SQLite 持久化（跨重装保留）。 |
| `agent_skill_run` | `skill_id`，`params`（对象，按技能参数表传入；数值占位可放坐标），**`based_on_state_version`（v1.28 起必填）**，`task_id` / `plan_id`（可选，副作用技能重放建议传新值），`confirmed`（已废弃），`save_input_text`（仅请求），`display`（可选） | 按参数替换展开模板 → 校验参数完整性/过期/重放上限/熔断/前置条件/前台包名 → 走计划执行公共路径（副作用动作重走设备端 RiskPolicy）→（v1.30）执行期强制执行总超时（`TOTAL_TIMEOUT`）、成功后自动用 `verifier` 做终态校验（不通过 `SKILL_VERIFIER_FAILED` 并计入失败统计）、失败按 `fallback.on_failure` 输出 `replan_required`/`aborted`（abort 禁用 `auto_reset_retry`）→ 回写成功/失败统计；重放成功不再生成 recorded 草稿。`display="virtual"` 时整套技能在虚拟屏重放。 |
| `agent_skill_delete` | `skill_id` | 删除一条技能。 |
| `agent_skill_cleanup` | `keep_days`（可选，只保留最近 N 天的 recorded 轨迹；默认按 7 天过期清理） | 清理过期或超过 40 条的 recorded 自动录制轨迹；taught 技能不受影响。 |
| `agent_skill_adopt` | `draft_id`，`action`（`accept` / `discard`），`skill_id`（可选，accept 时改名），`intent_desc`（可选，accept 时改写意图），`auto_reset_retry`（可选） | **【技能草稿审阅】（v1.24）** 自动录制的 recorded 轨迹是技能草稿（`review_state=draft`，7 天保留）：`accept` 收下并转为长期 `taught` 技能（去保留期、版本 +1、重置重放计数/熔断），`discard` 丢弃删除。请先把草稿的意图/步骤/参数展示给用户并征得同意再调用；改动写审计 `skill_draft_review`。 |
| `agent_skill_package_validate` | `package`（对象：`{manifest, input_schema, workflow, verifier?, skill_md?}`） | **【Skill 标准 v1 · dry-run】（v1.29）** 只校验不落盘：结构、占位符与 input_schema 交叉引用、工作流权限是否被 manifest 声明、运行环境兼容性、是否已装/是否降级；返回 `valid`/`errors[]`/`warnings[]`、`manifest{id,name,version,risk,permissions,declared_required_permissions,steps,app_package,params,required_params,already_installed,would_downgrade,installed_versions}` 与 `required_permissions[]`。安装第三方包前先调用并展示权限/风险/步骤给用户确认。错误码：`SKILL_PACKAGE_INVALID` / `SKILL_MANIFEST_INVALID` / `SKILL_SCHEMA_INVALID` / `SKILL_WORKFLOW_INVALID` / `SKILL_PERMISSION_OR_PARAM_UNDECLARED` / `SKILL_RUNTIME_INCOMPATIBLE`。 |
| `agent_skill_package_install` | `package`（同上），`activate`（默认 true），`allow_downgrade`（默认 false） | **【Skill 包安装】** 完整校验（含 `min_runtime_version` / `compatibility.min_android_sdk`）→ 原子写入 `filesDir/skills/<id>/<version>/` 与 `registry.json` → 同步轨迹库镜像（`source=package`）。同 id 多版本并存；默认拒绝降级（`SKILL_VERSION_DOWNGRADE`），仅用户明确要求回退时传 `allow_downgrade=true`（更推荐 `activate` 已装旧版本）。`activate=false` 仅并存不切换。权限只是能力声明，不构成授权。 |
| `agent_skill_package_list` | 无 | **【Skill 包列表】** 按 skill_id 排序列出已安装技能包：`current`、`versions`、name/author/description/risk/permissions/tags、`app_package`、`steps`、`params`，并附执行统计（成功/失败/重放）。 |
| `agent_skill_package_activate` | `skill_id`，`version` | **【版本切换】** 切换当前生效版本（回退/灰度并存），并把该版本同步进轨迹库（重置重放计数与熔断）。 |
| `agent_skill_package_export` | `skill_id`，`version`（可选，省略=当前生效版本） | **【导出】** 输出标准包 JSON（`{manifest, input_schema, workflow, verifier, skill_md}`），可直接再分发给他人用 `agent_skill_package_install` 安装。 |
| `agent_skill_package_uninstall` | `skill_id`，`version`（可选，省略=整包卸载） | **【卸载】** 指定版本仅删该版本；删的是当前版本则自动切到剩余最高版本，无剩余则整包移除；同步清理/更新轨迹库镜像。 |
| `agent_get_state` | `display`（可选）、`selector`、`screenshot`、`since_version` | 获取结构化状态快照：前台应用包名、焦点输入框、可见文本列表、`state_version`（内容不变复用、变化才递增）与动作白名单说明。规划前先调用，并用返回的 `state_version` 作为计划的 `based_on_state_version`。`display="virtual"` 时返回虚拟屏前台包名与 OCR 可见文本（`text_source=ocr`，无焦点控件/控件树）。 |
| `agent_verify_condition` | `condition`（JSON 条件）、`display`（可选） | 本地验证一个状态条件是否成立（不操作设备），用于确认上一步是否真的生效。`display="virtual"` 时按虚拟屏 OCR 文本与前台包名求值（`resource_id`/`focused_edit` 不可用）。 |
| `agent_confirm_action` | `task_id`，`action_id`（`ttl_ms`/`remember` 等参数仅兼容保留，均已失效） | **【已废弃·仅兼容】（v1.28）** 远程工具不能再签发动作授权：调用一律返回「已废弃且不会生效」并审计 `agent_confirm_action_rejected`。需要确认的动作在 `NEED_CONFIRMATION` 时已由设备端弹出手机确认卡片/通知：请让用户在手机上点『允许一次』（设备端本地绑定 task_id + plan_id + action_id + 动作摘要签发一次性授权，默认 120 秒有效、单次消费），随后原样重发同一计划即可执行该动作。 |
| `agent_get_pending_confirmation` | `task_id`（可选，按任务过滤） | **【待确认查询】（v1.28）** 只读返回 `pending_approvals`（等待用户在手机确认卡片/通知上点『允许一次』的动作：task_id、plan_id、action_id、type、action_summary、policy_risk、action_digest、state、remaining_ms；**不含 nonce**）、`pending_confirmations`（`request_confirmation`/直接工具确认）与 `device_approval_required`。 |
| `agent_cancel_confirmation` | `task_id`（必填），`action_id`（可选） | **【远程取消】（v1.28）** 取消等待确认的动作/确认门（远程只能取消，不能放行）：对应待确认项置为 `EXPIRED` 并回收授权、关闭手机确认卡片，写审计 `confirmation_remote_cancel` / `plan_approval_revoked_remote`。 |
| `agent_cancel_task` | `task_id`，`display`（可选，校验任务所属屏） | 取消一个正在执行的任务计划（可在计划执行中并发调用）；传入 `display` 时若与任务所在屏不一致会拒绝取消。 |
| `agent_confirm_task` | `task_id`，`action_id`（可省），`grant`（仅 `false` 有效） | **【仅能取消】（v1.28）** `grant=true` 一律拒绝并审计 `agent_confirm_task_rejected`（远程不能放行任何确认或签发授权）；`grant=false` 按用户拒绝取消等待中的确认（`request_confirmation` / 直接动作安全拦截），等待中的动作级确认请改用 `agent_cancel_confirmation`。`remember` / `remember_ms` 已删除，不能再创建信任。 |
| `agent_task_status` | 可选 `task_id`（传则返回该任务详情） | 查询 Agent 任务状态：运行中任务列表（task_id、display_id、goal、状态 `RUNNING/WAITING_CONFIRMATION`、当前步/动作）、display 占用、等待中的确认（`pending_confirmations`）、等待用户手机点击的动作级确认（`pending_approvals`、`device_approval_required`）、未消费授权（`active_grants`，含 `source=device_ui`、`confirmation_nonce_sha`、有效期）。 |
| `agent_get_trace` | `limit`（默认 1，最多 5） | 查看最近任务的分段耗时轨迹（action/wait/verify 毫秒数、每步状态与失败原因）。 |
| `agent_metrics` | `action`（`snapshot` 默认 / `reset`） | 端到端运行指标：任务总数/成功/失败/取消、成功率、任务耗时 P50/P95、动作/验证/等待平均耗时、MCP 往返次数、截图次数、`DEVICE_BUSY`/`STALE_PLAN`/确认授予拒绝次数、重规划次数、技能重放次数，用于改造前后对比。 |
| `agent_policy_whitelist` | `action`（`list` 默认 / `add` / `remove` / `clear`）、`packages`（包名数组，也兼容逗号分隔字符串） | **【信任白名单·L1】** 管理设备端信任应用白名单（SharedPreferences 持久化，仅本机配置，计划/模型不能自声明）。`add`/`remove`/`clear` 仅主访问令牌或受信任调用方令牌可执行，未受信任调用方只能 `list`。**v1.28 起按「包名 + 应用签名 SHA-256」绑定**（重装/换签自动失效，`add` 仅接受已安装且可解析签名的应用）；白名单应用处于前台时**仅豁免中低风险动作**的逐动作确认（原风险等级保留审计，结果与审计标 `whitelisted=true`、`trust_level=L1`），发送/删除/支付/输入密码等高风险或有副作用动作永不豁免（`high_risk_never_exempt`）；`request_confirmation`、`STALE_PLAN`、`DEVICE_BUSY`、防重放与技能重放安全校验不受影响。 |
| `agent_app_guard` | `action`（`list` 默认 / `set` / `clear`）、`packages`（包名数组，也兼容逗号分隔字符串）、`rule`（`allow` / `confirm` / `user_only`，`set` 必填） | **【应用级护栏】（v1.24）** 按前台应用配置三档规则（SharedPreferences 持久化，仅本机配置，计划/模型不能自声明）。`allow` 照常由 RiskPolicy 判定；`confirm` 该应用前台时操作类动作（`click_node`/`long_click_node`/`input_text`/`scroll`/`tap`/`swipe`）强制逐动作确认，不受白名单与受信任调用方令牌豁免；`user_only` 设备端不自动代操作，计划预检/执行命中时返回 `NEEDS_USER`（附 `needs_user`、`handoff_hint`）交还用户。内置默认：系统设置/权限管理与支付金融类应用为 `user_only`，其余 `allow`。`set`/`clear` 仅主访问令牌或受信任调用方令牌可执行，改动写审计 `app_guard_change`。 |

所有工具由 Shizuku 提供的 shell（或 root）身份执行，底层对应 `screencap -p`、`input tap/swipe/keyevent/text`、`wm size`、`dumpsys window`、`uiautomator dump`。工具调用在服务端串行执行；失败时返回 `isError: true` 和错误说明。

**未受信任调用方的直接动作确认（v1.23，fail-closed；v1.26 起主访问令牌默认受信任，不再触发）**：关闭「信任默认令牌」时的主访问令牌、未开启「信任」的调用方令牌以及未鉴权请求调用以下直接动作工具时，工具不会立即执行，而是先弹手机**桌面悬浮确认卡片 + 高优先级通知**并阻塞等待：`tap`、`swipe`、`long_press`、`key`、`text_input`、`actions`、`ocr_find(click=true)`、`recording_play`、`recording_delete`。

- 用户点卡片「确认执行」→ 工具继续执行并返回正常结果；用户点「取消」→ 返回 `isError: true`「安全拦截（用户已取消）：未执行 <tool>…」；45 秒内无人确认 → 返回「安全拦截（45 秒内未确认，已超时拦截）…」，**不执行任何动作**；
- 等待期间 `agent_task_status` 的 `pending_confirmations` 会显示该项（`task_id` 形如 `direct-tap-1`、`action_id` 为工具名、附原因与动作摘要）；**v1.28 起远程工具不能放行**：`agent_confirm_task(grant=true)` 会被拒绝，只能由用户在手机确认卡片/通知上点「确认执行」放行，或由调用方 `agent_confirm_task(grant=false)` / `agent_cancel_confirmation` 取消；`remember` / `remember_ms` 已禁用，不能创建会话信任；
- 只读工具（`screenshot`、`device_info`、`agent_get_state`、`ui_dump`、`find_element`、`ocr_find`（不带 `click=true`）、`agent_task_status` 等）不受限，直接返回；
- 受信任调用方令牌、开启「信任默认令牌」的主访问令牌以及本机 App 内操作（非 MCP 线程）不受该拦截影响；注意应用白名单只作用于 `Agent` 计划内的 `RiskPolicy` 判定，不豁免直接动作工具的确认。拦截与放行/取消/超时均写入审计 `direct_action_guard`，`text_input` 摘要只显示长度与脱敏摘要、不回显原文。

**按屏参数 `display`**：`screenshot` / `tap` / `swipe` / `long_press` / `key` / `text_input` / `ocr_find` / `open_app` / `actions` 以及 Agent 工具（`agent_execute_plan` / `agent_skill_run` / `agent_get_state` / `agent_verify_condition`）均支持可选 `display`：省略 = App「设置」页「默认目标屏」设置（默认主屏；设为虚拟屏且虚拟屏运行中时解析为虚拟屏 displayId，虚拟屏未开启或关闭后自动回落主屏）；`main` / `0` = 主屏；`virtual` = 当前离屏虚拟屏；也可直接传数字 displayId。`actions` 可整组指定，也可在 steps 的某一步单独覆盖。

### 任务灵动岛胶囊（v1.27.2，手机顶部实时进度）

AI / MCP 在手机上执行任务时，屏幕顶部正中、状态栏正下方 6dp（不与时间、信号、电量等状态栏图标重叠）会出现一个黑色圆角胶囊（本应用自绘的悬浮窗，**不是小米超级岛 / 系统焦点通知**），用户不用看日志就知道 AI 正在做什么。无障碍服务在线时用 `TYPE_ACCESSIBILITY_OVERLAY` 从屏幕顶部定位挂载（窗口层级在状态栏 / 通知栏 / 系统超级岛之上，无需悬浮窗权限）；无障碍未连接时退回 `TYPE_APPLICATION_OVERLAY`（同样在状态栏正下方，需悬浮窗权限）：

- **执行中**：蓝色呼吸点 +「正在执行 2/5」+ 当前动作（如「点击控件「网吧」」「滑动」「等待页面」），目标太长时自动截断；
- **等待确认**：琥珀色点 +「等待确认」+ 确认摘要与事项（计划内 `request_confirmation`、未受信任调用方的动作级确认、直接动作工具的安全拦截都会触发）；
- **结果**：绿点「任务完成」/ 红点「执行失败 / 计划已过期 / 需你手动操作」/ 灰点「任务已取消」+ 耗时，约 **3.6 秒**后自动收起；
- 点击胶囊可展开/收起「目标：…」与用时提示（仅胶囊区域内响应触摸，不影响下方应用）。
- 隐私与隔离：胶囊窗口带 `FLAG_SECURE`，**系统截屏、屏幕 OCR、`screenshot`/`capture_screen`、投屏预览都不会包含胶囊**，不会污染识别结果或被误当成页面文字；也不进入无障碍/`uiautomator` 控件树。
- 开关：App「设置」页「灵动岛任务胶囊（顶部实时显示任务进度）」默认开启；关闭后立即收起且不再显示；无障碍未连接且没有悬浮窗权限时静默忽略（不报错、不影响任务）。该功能只做展示，不改变任何执行结果与返回协议。

### 虚拟屏（离屏运行）

需要自动化在后台跑、同时用户继续用主屏做别的事时使用：

1. `virtual_display(action="create")`：创建离屏虚拟屏（默认与主屏同分辨率/DPI，可传 `width` / `height` / `dpi`），返回 displayId。也可在 App「操控」页「虚拟屏（离屏运行）」卡片一键开关。
   也可以在 App「设置」页打开「默认目标屏：虚拟屏（AI / MCP）」：此后所有未显式传 `display` 的 AI/MCP 调用（含 Agent 路径）默认解析到虚拟屏；虚拟屏未开启或 `destroy` 后自动回落主屏，开关可随时关闭。
2. `open_app(package="...", display="virtual")` 把应用拉起在虚拟屏；`screenshot(display="virtual")`、`ocr_find(display="virtual", click=true)`、`tap/swipe/long_press/key/text_input/actions(display="virtual")` 全部只作用于虚拟屏，主屏的焦点、触摸、截图不受影响。
   **主屏输入法自动屏蔽**：向虚拟屏注入点击/按键/文本（MCP 工具与 Agent 计划、App 操控页虚拟屏点按均包含）前，应用会自动临时禁用本机已启用的输入法，避免虚拟屏里的输入框把键盘弹到主屏；最后一次虚拟屏输入约 6 秒后自动恢复原输入法和默认输入法（`text_input` 中文走剪贴板粘贴，不依赖输入法）。若进程异常退出遗留禁用状态，下次打开 App 时自动恢复。
   **Agent Runtime 在虚拟屏运行**：`agent_execute_plan(display="virtual")`、`agent_skill_run(display="virtual")`、`agent_get_state(display="virtual")`、`agent_verify_condition(display="virtual")`。虚拟屏无控件树：`agent_get_state` 的前台包名/窗口取自 `dumpsys` 对应 display，可见文本来自虚拟屏截图 OCR（JSON 中 `a11y_connected=false`、`text_source="ocr"`）；计划内 `launch_app`（`am start --display N -n 入口组件`）、`tap` / `swipe` / `scroll` / `press_back` / `input_text`（`input -d N`）、`capture_screen`（宿主 ImageReader 帧）、`wait_until` / `postcondition` / `completion`（`foreground_package`、`visible_text`、`visible_text_contains`、`text_gone`、`all` / `any` 等）均可用；`click_node` / `long_click_node` / `find_node` 及 `resource_id` / `focused_edit` 条件在虚拟屏不可用，会返回明确提示（改用 `agent_get_state` 的 OCR 文本 / `ocr_find` 取坐标后 `tap` / `swipe`）。
   也可以在 App「操控」页开启虚拟屏后点「在虚拟屏打开应用」从已安装应用列表里选 App（等价于 `open_app(display="virtual")`）；此时操控页的预览卡片会切到虚拟屏并约每秒自动刷新，在预览上点按/拖动以及「返回 / 主页 / 最近」按钮只作用于虚拟屏，关闭虚拟屏后预览自动回到主屏。
   还可以点 App「操控」页虚拟屏卡片的「悬浮小窗」：在主屏任意界面（桌面、其他应用）上方叠加一个可拖动的小窗，约 1.6 帧/秒显示虚拟屏实时画面；点标题栏尺寸标签展开「小 / 中 / 大 / 球」选择行直接点选（「球」与悬浮球同大，可拖动、点按恢复为进入球之前的小窗尺寸并仍可再选回球、长按关闭），「×」关闭；虚拟屏销毁后小窗自动收起。
3. `virtual_display(action="destroy")` 释放；应用进程退出/被杀时宿主会自动回收虚拟屏并退出。

注意事项：

- 虚拟屏内**没有无障碍控件树**（`ui_dump` / `find_element` / `click_node` / `find_node` 不适用），定位元素请用 `ocr_find`，Agent 路径用 `agent_get_state(display="virtual")` 返回的 OCR 可见文本 + `tap`/`swipe`。
- 默认创建为**私有屏**（未设 PUBLIC、宿主为 shell 身份），其它 App 通过 `DisplayManager` 枚举不到；但仍与主屏共享系统声音、通知、剪贴板、输入法、CPU/电量与同一份应用数据，DRM 版权视频可能黑屏。
- 隔离性：画面/触控/截图/OCR 是独立的（SurfaceFlinger 独立合成），主屏正在用的 App 不会被打断；但不要用它做高风险/违规批量操作，风控看的是行为特征而非是否虚拟屏。
- 实现上虚拟屏宿主是独立小 dex（源码 `vdhost/`，产物 `app/src/main/assets/vdhost.dex`），由 Shizuku 的 shell 身份通过 `app_process` 启动，不走 Shizuku UserService（部分 Android 16/17 的 HyperOS 上 UserService 启动会因 `LoadedApk.makeApplicationInner` 空指针崩溃）；宿主只监听 `127.0.0.1` 本地端口，客户端断开即自动释放并退出。

### 触摸录制（人手录制 → AI 回放）

悬浮球面板点 **「录制」** 后正常操作手机，App 通过 `getevent` 被动监听输入事件流（不拦截、不影响操作），把手势和系统按键还原成 `tap / swipe / long_press / wait / key` 步骤序列；停止后在弹窗里命名保存。录制只捕获**真人手指触摸和实体导航键**，`input` 命令注入的事件不会进入录制。

- 手机本地：「操控」页「录制回放」卡片可设**循环次数**（1–999，默认 1，持久化保存）后回放 / 删除，回放中按钮变「停止」可随时中断；悬浮球面板「回放」直接列表回放，沿用该循环次数
- MCP 客户端：`recording_list` 查看 → `recording_play`（可传 `repeat` 循环多次）回放 → `recording_get` 导出 JSON 二次加工
- 支持录制的按键：返回、主页、最近任务、音量加减（单指手势与按键不会同时录制）
- **手势导航**（全面屏手势）的「返回」是屏幕边缘横滑、不产生按键事件：录制器自动识别「距左右边缘 60px 内、横向主导的快速滑动」并记录为 `返回` 键步骤，回放走 `keyevent BACK`，比原样回放滑动更稳定；「回到桌面」（底部上滑）会按原样录成滑动步骤，回放同样有效
- 限制：最多 120 步；多指同时按下的手势无法还原（丢弃）；中文输入属输入法层面不在录制范围

> **无障碍服务**：只有 `find_element` 需要开启无障碍服务（设置 → 无障碍 → 已下载的应用 → AutoShizuku）。`ui_dump` 在无障碍开启时直读更快、未开启时自动回退 `uiautomator`，其余工具均不依赖无障碍。
>
> **无障碍自愈守护（v1.25）**：MIUI / HyperOS 常在后台把第三方无障碍从启用列表里移除（force-stop、省电清理、应用更新、系统自动关闭），`find_element` 随之失效。本应用只要开启过一次无障碍就会低频巡检（15 秒）：① 列表里消失 → 合并当前列表仅把 `com.shizuku.toolbox/com.shizuku.toolbox.service.UiTreeService` 补回并置 `accessibility_enabled=1`；② 已登记但超过 10 秒未绑定 → 「摘除本条目 → 间隔 1.2 秒 → 重新登记」（不移除其它应用、不关全局无障碍开关）；③ 连接稳定 60 秒重置退避计数，连续写入指数退避（5 秒起、上限 10 分钟、最多 8 次连写）。写入走 Shizuku shell 的 `settings put secure`，若通过 Shizuku 成功执行一次 `pm grant com.shizuku.toolbox android.permission.WRITE_SECURE_SETTINGS` 后则本进程直写（Shizuku 掉线时也能恢复）。从未开启过无障碍时不会自动写入；触发时机：开机、`MY_PACKAGE_REPLACED`、App 启动/回到前台、MCP 服务启动、无障碍连接与 30 秒自愈循环。「概览」页无障碍卡片显示守护状态，并可用「被系统关闭后自动恢复（自愈守护）」开关暂停。

## 4. 客户端配置

### 4.1 支持远程 MCP（Streamable HTTP）的客户端

Cursor、Cherry Studio、VS Code 等：

```json
{
  "mcpServers": {
    "autoshizuku": {
      "url": "http://192.168.1.5:8765/mcp",
      "headers": { "Authorization": "Bearer <访问令牌>" }
    }
  }
}
```

### 4.2 只支持 stdio 的客户端（如 Claude Desktop）

使用项目根目录的 `mcp_bridge.py`（纯 Python 3 标准库）把 stdio 桥接到手机 HTTP 服务：

```json
{
  "mcpServers": {
    "autoshizuku": {
      "command": "python",
      "args": [
        "C:/path/to/Shizuku-app/mcp_bridge.py",
        "--url", "http://192.168.1.5:8765/mcp",
        "--token", "<访问令牌>"
      ]
    }
  }
}
```

桥接脚本在 stdin/stdout 上收发换行分隔的 JSON-RPC，内部维护 `Mcp-Session-Id` 与 `MCP-Protocol-Version`，兼容返回 JSON 或 SSE 两种响应格式。

### 4.3 旧版 SSE 客户端

- SSE 地址：`http://192.168.1.5:8765/sse?token=<访问令牌>`
- 或在客户端配置中把 `sse` 地址指向该 URL。

## 5. 没有 Wi-Fi / 局域网时：adb forward

手机与电脑在同一局域网即可直连；如果没有局域网，可以用 USB 调试把端口转发到电脑：

```bash
adb forward tcp:8765 tcp:8765
```

然后客户端连接 `http://127.0.0.1:8765/mcp`（令牌不变）。这种方式只在本机电脑可用，适合 Cursor、Claude Desktop 等运行在同一台电脑上的客户端。

### 5.1 云端中继：通过你的服务器公网访问

手机在路由器后面没有公网 IP 时，可以让 AutoShizuku **主动出站**连接你自己的服务器（VPS），服务器把公网请求转发回手机。手机不需要端口映射，换 Wi-Fi / 流量都能自动重连。

```
MCP 客户端（任何地方） ──HTTP──▶ 服务器(公网) ──WebSocket──▶ 手机 AutoShizuku
```

**服务器端**（Docker 一分钟部署，代码在本仓库 `relay/` 目录）：

```bash
docker build -t autoshizuku-relay relay/
docker run -d --name autoshizuku-relay --restart unless-stopped \
  -p 8765:8765 -e RELAY_TOKEN='你的中继密钥' autoshizuku-relay
```

**手机端**：「设置」页 → 「云端中继」卡片 → 填服务器地址（如 `http://1.2.3.4:8765`）和中继密钥 → 「保存并连接中继」。启动 MCP 服务后自动连接，卡片会显示连接状态。

**息屏保活（保持中继一直在线）**：手机熄屏进入休眠后，系统会暂停应用网络与心跳，服务器约 30 秒收不到心跳就会断开连接，表现为「中继莫名其妙断了」。中继开启期间应用会持有 `PARTIAL_WAKE_LOCK` 保持心跳，但还需要在系统里**放开省电限制**：卡片中的「息屏保活」提示行会显示状态，未开启时点「去设置」——

- **HyperOS / MIUI**：在打开的「省电策略」页面选择「**无限制**」（默认「智能限制」会在熄屏后禁用唤醒锁、断开中继）；建议同时在「安全中心 → 应用管理 → 自启动」允许本应用自启动。
- **其他 Android**：在弹窗中允许「忽略电池优化」。

**断线自愈**：中继客户端在网络可用/切换时立即重连；看门狗每 12 秒巡检，连接卡死或重连任务丢失（如熄屏被冻结后恢复）会立刻重建连接；每次建连带代次编号，旧连接的迟到回调不会干扰新连接。

**客户端**：把 URL 换成 `http://服务器IP:8765/mcp`，**令牌仍然用手机上显示的访问令牌**（服务器只做转发，鉴权在手机端完成）。多台手机可各配不同「设备 ID」，用 `http://服务器IP:8765/d/<设备ID>/mcp` 分别访问。

**设备管理面板**：浏览器打开 `http://服务器IP:8765/admin?key=<RELAY_TOKEN>`——查看所有设备（在线状态、首次接入时间、最后调用时间、调用次数），并可一键把设备踢下线。密钥错误返回 401；面板每 5 秒自动刷新。

安全提示：公网暴露意味着任何拿到令牌的人都能操控手机——务必使用长随机令牌；生产环境建议在服务器上加 HTTPS（nginx/caddy 反代 + 域名）。

## 6. 手动验证（curl）

```bash
TOKEN="页面显示的令牌"
URL="http://127.0.0.1:8765/mcp"

# 1) initialize（记下响应头里的 Mcp-Session-Id）
curl -i -s "$URL" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl","version":"1.0"}}}'

# 2) tools/list
curl -s "$URL" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Mcp-Session-Id: <上一步返回的会话ID>" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# 3) 调用 tap
curl -s "$URL" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Mcp-Session-Id: <上一步返回的会话ID>" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"tap","arguments":{"x":540,"y":1200}}}'
```

## 7. 安全与注意事项

- **令牌泄露等于手机被操控**：默认自动生成随机令牌；仅在可信局域网使用，不要把端口暴露到公网。令牌留空会关闭鉴权。
- 服务仅在应用进程存活且前台服务运行时可用；手机关机、应用被强行停止后需重新打开应用启动服务。
- 手机必须先完成 Shizuku 授权；Shizuku 未运行或未授权时，工具会返回明确的错误提示。
- 在 Android 17 + Shizuku 13.6 上，应用会自动使用「Shizuku 远程进程」作为执行通道（UserService 在该环境不可用），不影响 MCP 工具功能。
- 若开启了「跨应用悬浮操控」悬浮球，截屏结果里可能会包含悬浮球；可先关闭悬浮球再自动化。
- 虚拟屏模式下自动化在离屏屏内运行，但与主屏共享声音/通知/剪贴板/应用数据，不等于多开分身；请遵守目标应用的使用条款。
- `text_input` 非 ASCII 文本（如中文）通过剪贴板+粘贴键注入，输入框必须已获得焦点。
- **语音输入模式自动切换（v1.21）**：微信等应用聊天输入栏若停留在语音输入模式（底部为「按住 说话」按钮），点输入框不会弹出键盘，直接输入文本会静默失效。`text_input`、`actions` 的 `text_input` 步骤与 Agent `input_text` 在输入前都会自动预检：主屏优先读无障碍控件树（输入框已聚焦且无语音按钮则跳过；存在语音提示则找同水平带的键盘切换控件点击并聚焦）；无障碍树为空（微信屏蔽）或虚拟屏时走截图 + 离线 OCR 识别底部「按住 说话」，再用像素聚类定位其左侧的键盘切换图标点击、点击语音按钮位置聚焦。切换成功时返回/动作结果带说明（MCP `text_input` 附带在返回文本括号里，`actions` 计入 log，Agent 结果写入 `note`）；确认无法切换时不伪造成功：`text_input` 返回错误、Agent `input_text` 返回 `PRECONDITION_FAILED` 并提示先手动点击输入框左侧键盘图标再重试。
- **控件树为空时的 OCR 自动兜底（v1.22）**：微信等应用屏蔽无障碍，控件树只有空节点（`node_count=1`），只看控件树的模型会把「没有控件节点」当成页面为空/找不到元素而直接停止任务。现在平台自动兜底（依赖独立 OCR 插件 App ShizukuOCR，未安装时错误里会给出提示）：
  - `agent_get_state`：检测到主屏控件树为空时自动截屏 OCR，填充 `visible_texts` 与 `visible_items`（每项 `{text, center_x, center_y}`，可直接 `tap`），并附带 `text_source="ocr"`、`a11y_tree_empty=true`、`hint` 与正文 ⚠ 提示（明确「不是空页面，不要停止任务」）；`visible_text` 系列条件与 `wait_until`/`postcondition` 仍可用（OCR 文本按包含匹配）。OCR 逐帧识别有抖动，此时 `state_hash`/`state_version` 只按前台包名计算（与改动前一致），避免无意义的 `STALE_PLAN`；页面是否变化请以 `visible_texts` / `visible_text` 条件为准。
  - `ui_dump`：控件树为空时不再返回空节点，而是返回说明 + 屏幕 OCR 文字及中心坐标清单（可直接 `tap`）。
  - `find_element`：控件树为空时自动改用 OCR 匹配 `text`/`regex` 并返回坐标；OCR 未匹配时给出 OCR 文字清单与「不要就此停止任务」的指引。
  - Agent 计划：`click_node` / `find_node` / `input_text.target_selector` 在空控件树上返回 `TARGET_NOT_FOUND`，错误详情与失败结果的 `replan_hint` 会明确说明是控件树为空、提示改用 `visible_items` 的坐标 `tap` 或 `ocr_find`，并在 `current_state` 中附带 OCR 文本与坐标。
  - 系统设置等控件树正常的应用完全走原路径，不受影响。
- 修改端口/令牌后点击「保存并重启服务」生效，运行中的客户端需要重新连接。

## 8. Agent Runtime：ActionPlan 协议（v1.0）

`agent_execute_plan` 接收一份**受约束的 JSON 计划**，在手机端本地连续执行。相比逐个调用 `tap`/`screenshot`，一次计划可完成「多步操作 + 条件等待 + 状态验证」，显著减少 MCP 往返与模型调用次数。

设计原则：模型只负责「决定做什么」，手机端执行器负责「快速可靠地做」，验证器负责「判断是否真的做成」。模型输出的不是任意 Shell 命令，而是经过白名单与参数校验的结构化计划；非法计划在进入执行器之前就会被拒绝（`INVALID_PLAN`）。

### 8.1 计划结构

```json
{
  "protocol_version": "1.0",
  "task_id": "task_demo",
  "plan_id": "plan_001",
  "goal": "打开设置并搜索蓝牙",
  "based_on_state_version": 12,
  "based_on_state_hash": "可选：agent_get_state 返回的 state_hash",
  "actions": [
    {
      "id": "a1",
      "type": "launch_app",
      "args": { "app": "设置" },
      "postcondition": { "foreground_package": "com.android.settings" },
      "timeout_ms": 8000,
      "risk": "low"
    },
    {
      "id": "a2",
      "type": "wait_until",
      "args": { "condition": { "visible_text_contains": "蓝牙" }, "timeout_ms": 5000, "poll_interval_ms": 250 }
    },
    {
      "id": "a3",
      "type": "input_text",
      "args": { "text": "蓝牙", "submit": false, "target_selector": { "class_name": "EditText" } }
    }
  ],
  "completion": { "visible_text_contains": "蓝牙" }
}
```

**状态版本绑定（P0，v1.28 强校验）**：`based_on_state_version` 必填**整数**，取 `agent_get_state` 返回值；`based_on_state_hash` 可选，提供时一并校验。缺失 / 非整数 / 负数 → `INVALID_PLAN`（`replan_required=true`，返回 `expected_state_version` 与 `state_binding_hint`）；仅当用户在设备端 App「设置」页显式开启「允许旧协议计划（仅低风险动作）」时，无绑定计划才允许通过校验，且计划中只要含任一非低风险动作（`policy_risk` 非 `low` 或 `side_effect`）仍返回 `INVALID_PLAN`（旧协议兼容不会扩大权限）。设备端在计划开始时对照当前屏幕状态：若版本/摘要不一致（页面已变化）→ 返回 `STALE_PLAN`，**不执行任何动作**，同时返回 `current_state`、`expected_state_version`、`actual_state_version`、`replan_required=true` 与 `replan_hint`，Planner 必须基于最新状态重新规划。**动作级状态校验**：执行循环记录计划预期的前台应用（初始快照，`launch_app` 成功后更新）；任一非 `launch_app` 动作执行前若真实前台已偏离预期 → 立即停止剩余动作，该步与整份计划返回 `REPLAN_REQUIRED`（审计 `replan_required`，带 `expected_foreground_package`/`actual_foreground_package`）。
主屏应用屏蔽无障碍（控件树为空，如微信）时快照文本来自 OCR，OCR 逐帧识别可能抖动，因此该情况下 `state_hash`/`state_version` 只按前台包名计算（不会因 OCR 文本抖动频繁 `STALE_PLAN`）；页面是否已变化请看 `visible_texts` 或使用 `visible_text` 条件判断。正常控件树应用（如系统设置）按前台 + 可见文本的**归一化集合**计算指纹（v1.26.1 起）：数字归一为 `#`，剔除控件状态描述与计数（`未点赞，喜欢N，按钮`、`已售N+`、`N人使用`）、相对时间（`N小时前`）、播放/直播态（`播放视频`、`直播中`、`弹幕`、`倍速` 等）、`@账号` 与超长文案（>24 字，属动态内容）；剩下的短文本去重排序后参与 MD5。这样抖音等信息流页面上自动轮播的视频、计数跳动不会让 `state_version` 每 1~2 秒递增（实测修复前 5 次采样 37→40），真正的换页/换应用/弹窗/输入变化仍会过期。
每个动作支持：`precondition`（前置条件，不满足立即停止）、`postcondition`（后置条件，本地轮询验证）、`timeout_ms`（500–90000）、`retry: {max_attempts, backoff_ms}`（最多 3 次重试，仅 FAILED/TIMEOUT 可重试；副作用动作强制最多 1 次并返回 `retry_capped`）、`on_failure`（replan/stop/continue，默认 replan）、`risk`（low/medium/high，**仅作模型侧提示**，不能降低设备端判定；自报 `high` 会升级设备端等级为 `high`，v1.23）、`optional`（v1.24：`true` 时目标不存在 `TARGET_NOT_FOUND` 或候选无法消歧 `AMBIGUOUS_MATCH` 记为 `SKIPPED` 继续后续动作，其他错误不跳过、确认照常）。

**动作效果核实（v1.24）**：主屏无障碍可用时，`launch_app`/`click_node`/`long_click_node`/`input_text`/`scroll`/`tap`/`swipe`/`press_back` 返回成功后会核实效果（`input_text` 回读输入框文本比对；其余观察窗口/内容变化；`wait_until` 观察到界面变化即提前唤醒）。动作结果带 `effect_status`：`confirmed`（核实生效，`verified=true`）、`uncertain`（返回成功但未核实到变化或输入回读不一致，`verified=false`）、`not_checked`（未开启无障碍或虚拟屏等不核实）。`uncertain` 动作列入 `uncertain_actions` 且不自动重试（附 `verification_hint`）：**必须先 `agent_get_state` 核实是否已生效，不要直接原样重放（防重复发送/支付/提交）**。`tap` 在主屏无障碍可用时优先走节点 `performAction`，失败再回退坐标注入。

**应用级护栏交还用户（v1.24）**：计划涉及 `user_only` 应用（默认含系统设置/权限管理/支付金融类，可由 `agent_app_guard` 调整）的动作时，设备端不执行任何动作，直接返回 `final_status=NEEDS_USER`、`needs_user`（动作/前台包/规则/原因）与 `handoff_hint`，请交还用户在手机上手动完成，不要绕过（例如改用坐标 `tap`/`swipe` 点同一应用）；只读观察（`agent_get_state`/`agent_find_node`/截图/条件校验）不受限。

### 8.2 动作白名单

| 动作 | 参数 | 说明 |
|---|---|---|
| `launch_app` | `package`（包名）或 `app`（应用名）；可选 `force_stop` | 打开应用。`force_stop=true` 先强杀再启动：热启动常停留在上次页面（用户主页/搜索残留页），需要确定初始状态时用冷启动 |
| `click_node` | `selector`；可选 `tap_offset_x`/`tap_offset_y` | 无障碍点击控件，失败自动回退坐标点击。设置偏移后强制坐标注入（相对节点中心），用于「锁定文本节点所在行，点行内其他区域」（如以「抖音号：xxx」锁定列表行后偏移点行左侧进主页）。 |
| `long_click_node` | `selector`，`duration_ms` | 长按控件 |
| `find_node` | `selector` | 只查找不操作，返回候选信息与坐标 |
| `input_text` | `text`，`submit`，`target_selector`（可选：先点输入框） | 输入文本，支持中文（剪贴板通道）；输入前自动预检语音输入模式并切回键盘聚焦（结果带 `note`；无法切换返回 `PRECONDITION_FAILED`） |
| `scroll` | `direction`(up/down/left/right)，`distance_px`，`container_selector` | 滚动 |
| `tap` | `x`, `y` | 坐标点击（视觉兜底；有节点时优先 click_node） |
| `swipe` | `x1,y1,x2,y2`，`duration_ms` | 手势滑动 |
| `press_back` | 无 | 返回键 |
| `wait_until` | `condition`，`timeout_ms`，`poll_interval_ms` | 本地轮询等待条件成立（代替固定 sleep） |
| `capture_screen` | `quality`，`maxWidth` | 截图（图片随计划结果返回） |
| `request_confirmation` | `reason`，`summary` | 高风险动作：暂停计划等待确认 |

计划硬上限：20 个动作、总耗时 180 秒；建议 5～8 步短计划，页面变化后滚动重新规划。

### 8.3 Selector 与条件

**Selector**（`click_node` / `find_node` / `input_text.target_selector` / `scroll.container_selector`）：

```json
{ "resource_id": "com.tencent.mm:id/send", "clickable": true, "index": 0 }
{ "text": "通讯录" }
{ "text_contains": "张三", "class_name": "TextView" }
```

字段：`text`（精确）、`text_contains`、`resource_id`（支持 `pkg:id/name` 或裸 name）、`content_description`、`class_name`、`clickable`、`editable`、`focused`、`index`（多匹配时取第 N 个，0 基）、`regex`。
多个匹配且未指定 `index` → 返回 `AMBIGUOUS_MATCH` 与候选列表，由 Planner 消歧，不会盲目点第一个。

**条件**（precondition / postcondition / wait_until.condition / completion / agent_verify_condition）：

```json
{ "visible_text": "发送" }
{ "visible_text_contains": "蓝牙", "foreground_package": "com.android.settings" }
{ "text_gone": "加载中" }
{ "any": [{ "visible_text": "发送" }, { "resource_id": "com.tencent.mm:id/send" }] }
```

字段：`visible_text`、`visible_text_contains`、`text_gone`、`text_equals`（v1.24：输入框或可见文本与目标**完全一致**，适合输入回读）、`resource_id`、`foreground_package`、`foreground_package_not`、`focused_edit`，以及嵌套 `all` / `any`。未知字段会被拒绝，防止条件拼错被静默忽略。

### 8.4 风险与确认（设备端 RiskPolicy，逐动作绑定）

- **设备端独立判定**：`agent_execute_plan` 不再信任计划里的 `risk` 字段；每个动作在设备端按 `RiskPolicy` 重新判定 `low/medium/high`。返回结果带 `policy_risk`（设备端判定）、`model_risk`（模型原标注）、`side_effect`、`semantic_unknown`。
- **判定规则**：
  - `launch_app` / `find_node` / `wait_until` / `capture_screen` / `press_back` → `low`；
  - `tap` / `swipe` / `scroll` / 通用 `click_node` / `long_click_node` → 至少 `medium`（坐标/滚动语义未知，标 `semantic_unknown`）；
  - `click_node` / `long_click_node` 的文字或 resource-id 含发送/删除/支付/转账/发布/授权/确认等副作用词 → `high`；在敏感应用（支付/银行/短信等）内无法判断语义的点击 → `high`；
  - `input_text` 含 `submit:true` 回车提交、文本含敏感输入词（密码/验证码/支付密码等）或前台为敏感应用 → `high`；
  - `request_confirmation` → 计划暂停等待用户确认（本身不计为需要额外授权）。
  - 模型给 `risk:"low"` 不能降低设备端 `high` 判定；模型自报 `risk:"high"` 时（v1.23）会把设备端等级升级为 `high`（只升不降，`side_effect:true`，`reasons` 注明「模型自报高风险（model_risk=high）…」）；`plan.confirmed:true` **已废弃**，仅是弱标记，不能放行任何需要确认的动作。
- **动作级设备端确认闭环（v1.28）**：计划执行前会逐动作预检。存在需要确认的动作且未获有效授权 → 返回 `NEED_CONFIRMATION`，附带 `pending_confirmations`（`task_id`、`plan_id`、`action_id`、`action_digest`、`action_summary`、`policy_risk`、`risk`、`model_risk`、`side_effect`、`reasons`、`trust_level`、`policy_id`、`matched_rule`、`action_class`、`device_approval_required=true`、`approval_state=PENDING`、`expires_in_ms` 等）与 `confirm_hint`，此时**不执行任何动作**；同时设备端在手机弹出**确认卡片 + 高优先级通知**（倒计时，过期自动作废）。
- **只有设备端真实用户点击才能签发授权**：用户在手机确认卡片/通知上点『允许一次』→ 设备端本地构造 `DeviceApproval`（含设备端随机 nonce）→ `ActionGrants.grant` 签发一次性授权：绑定 `task_id + plan_id + action_id + 动作内容摘要（SHA-256）+ nonce`，**逐动作、单次消费（执行后作废）、默认 120 秒（设备端上限 10 分钟）、任务结束统一回收**；动作参数被替换导致摘要变化时旧授权自动失效。`PlanApproval` 对同一 `taskId|planId|actionId|digest` 复用同一个待确认项不重复弹窗。远程 `agent_confirm_action` 已废弃、`agent_confirm_task(grant=true)` 被拒绝——MCP 工具层没有任何代码路径可以签发或放行授权（`DeviceApproval` 构造器包内可见）。用户允许后把原计划原样重发即可继续。
- 执行时若授权校验失败/过期 → 返回 `NEED_CONFIRMATION`（`grant_invalid` 审计记录）并停止，不会执行该动作；成功消费写 `action_grant_consumed` 审计。副作用动作重试次数强制为 1（`retry_capped`）。
- **设备侧确认（`request_confirmation` 动作）**：计划执行到该步时进入 `WAITING_CONFIRMATION` 状态，手机同时弹出**高优先级通知**与**桌面悬浮确认卡片**（居中的白色卡片：标题、原因、动作摘要、剩余倒计时 + 「取消」「确认执行」两个大按钮）；适配 HyperOS/MIUI 通知栏按钮折叠、不弹横幅的情况，用户直接点桌面卡片即可。远程侧可用 `agent_task_status` / `agent_get_pending_confirmation` 查看、`agent_cancel_confirmation` 或 `agent_confirm_task(grant=false)` 取消；**远程不能放行**（只能用手机点按钮），等待期间仍持有该 display 的占用；用户在 timeout 内未确认则返回 `NEED_CONFIRMATION` 并停止。
- **直接动作工具确认（v1.23，计划路径外同样 fail-closed；v1.26 起主访问令牌默认受信任，不再触发）**：未受信任调用方不经过 `agent_execute_plan`、直接调用会改变手机状态的工具（`tap`/`swipe`/`long_press`/`key`/`text_input`/`actions`/`ocr_find(click=true)`/`recording_play`/`recording_delete`）时，同样先弹手机悬浮确认卡片 + 高优先级通知并阻塞等待：用户点「确认执行」放行，点「取消」或 45 秒内未确认则返回「安全拦截（…）：未执行 <tool>」**不执行**；等待期间可用 `agent_task_status` 看到 `pending_confirmations`（`task_id` 形如 `direct-tap-1`、`action_id=<tool>`），用户同意后上游可 `agent_confirm_task(task_id, action_id, grant=true)` 放行（附 `remember_ms` 可记住本次会话信任，后续动作免再确认）。受信任调用方（受信任令牌、开启「信任默认令牌」的主令牌、会话信任有效期内）直接执行，只读工具不受限。详见第 3 节「未受信任调用方的直接动作确认」。
- **display 级互斥（P0）**：同一 display 同时只允许一个任务执行（含 `WAITING_CONFIRMATION` 等待确认期间）；并发提交另一个任务返回 `DEVICE_BUSY` 与 `running_task_id`、`display_id`，不执行任何动作。不同 display 相互独立：主屏任务与虚拟屏任务可并行，互不阻塞。取消任务时若传入 `display`，必须与任务所属 display 一致，否则拒绝。任务结束（成功/失败/取消/异常/超时）统一在 finally 释放占用、取消标记、剩余授权并更新任务状态。
- 防重放（v1.28 原子 `claim`）：同一 `task_id + plan_id + 动作序列` 的计划只能提交一次，重复提交返回 `DUPLICATE_PLAN`（重试请新 plan_id）；同一 `task_id` 同时只允许一个活跃任务实例，并发/重复使用返回 `TASK_ALREADY_RUNNING`（`task_instance_id` 为内部实例标识，外部只看 `task_id`）。
- **信任应用白名单（按「包名 + 应用签名」绑定，v1.20；v1.28 收紧为 L1 仅豁免中低风险）**：`agent_policy_whitelist(action="add", packages=["com.example.app"])` 把指定应用加入设备端白名单（`list` 查看、`remove` 移除、`clear` 清空）。**只能豁免中低风险动作**的逐动作确认（`requiresConfirmation=false`，`exempted=true`，`trust_level=L1`、结果/审计标 `whitelisted:true`），发送/删除/支付/发布/授权/敏感输入等高风险或副作用动作**永不豁免**（`matched_rule=high_risk_never_exempt`、`exempted=false`、`requiresConfirmation=true`）；原 `policy_risk`、`side_effect`、`reasons` 仍保留用于审计。预检会按计划内 `launch_app` 推演前台应用；实际执行时每步仍按真实前台重新判定，未命中白名单的应用仍走逐动作确认（fail-closed）。重装/换签后签名摘要变化，白名单自动不再生效。
  - 白名单只能在本机通过该工具配置（持久化在 App 私有 SharedPreferences），计划 JSON 与模型输出不能自行声明白名单，避免远程模型自我提权；改动写审计 `policy_whitelist_change`。
  - 白名单**不影响**：计划内显式 `request_confirmation` 确认门（仍弹通知 + 悬浮确认卡片等待用户）、`STALE_PLAN` 状态版本绑定、`DEVICE_BUSY` display 互斥、`DUPLICATE_PLAN` 防重放、技能重放安全校验（参数/前置条件/所属应用/熔断/次数）与轨迹脱敏。
- **调用方令牌（按模型 / 客户端区分权限，v1.20；v1.26 主令牌默认受信任；v1.28 仅豁免中低风险）**：App「设置」页可为不同模型创建独立调用方令牌（如「模型A」信任、「模型B」不信任）。受信任令牌与默认受信任的主访问令牌的请求**仅中低风险动作**跳过逐动作风险确认（结果/审计标 `trusted_caller:true`、`trust_level=L2`、`caller:<名称>`），不可逆高风险动作永不豁免；关闭「信任默认令牌」后的主令牌与未信任令牌仍需逐动作确认（中风险 fail-closed，`untrusted_medium_fail_closed`）。应用白名单与调用方信任是「或」关系（任一命中免中低风险确认），都不影响 `request_confirmation` 确认门、`STALE_PLAN`、`DEVICE_BUSY`、`DUPLICATE_PLAN`、技能重放安全校验与轨迹脱敏。未受信任调用方令牌不能修改应用白名单（仅 `list`），调用方令牌配置只能在本机 App 设置页完成。详见第 2 节「调用方令牌」。
- **未受信任调用方 fail-closed（v1.23）**：未受信任调用方（关闭「信任默认令牌」时的主访问令牌、未开启「信任」的调用方令牌、未鉴权请求，即 `!whitelisted && !callerTrusted` 且无有效会话信任）时，`RiskPolicy` 对 `MEDIUM` 动作同样设 `requiresConfirmation=true`（`reasons` 写明「调用方「X」未受信任：设备端中风险动作（含 tap/swipe/click_node 等语义不明动作与常规输入）同样需要逐动作确认，防止绕过确认门」）。因此计划内除 `low`（`launch_app` / `find_node` / `wait_until` / `capture_screen` / `press_back` 等只读或导航）与显式 `request_confirmation` 外，含坐标 `tap`、`swipe`、`scroll`、无标签 `click_node`、普通 `input_text`、`long_click_node` 在内的动作都会让计划返回 `NEED_CONFIRMATION` 并逐动作 `agent_confirm_action` 授权后才能执行——堵住「用坐标点击发送按钮等语义不明动作只判 medium、直接执行绕过确认门」的漏洞。受信任调用方或白名单应用仍只对 `HIGH` 要求确认；模型自报 `risk:"high"` 也会升级为 `HIGH`。技能重放的副作用判断（`stepsContainSideEffects`）按可信调用方求值，只判断动作固有副作用，不因上述规则把普通 tap 误判为副作用步骤。
- 审计：任务目标、每步动作、确认记录、验证结果持久化在应用私有目录 `audit/` 下（JSONL），敏感参数键自动打码、长文本脱敏并记录动作摘要，`input_text` 内容默认脱敏。

### 8.5 失败、生命周期与重规划

任务状态（`final_status`）：`QUEUED` → `RUNNING` / `WAITING_CONFIRMATION` → 以下终态之一：`SUCCESS`、`FAILED`；计划级拒绝/终止状态码：`CANCELLED`、`STALE_PLAN`、`DEVICE_BUSY`、`DUPLICATE_PLAN`、`TASK_ALREADY_RUNNING`、`REPLAN_REQUIRED`、`INVALID_PLAN`、`NEED_CONFIRMATION`、`PRECONDITION_FAILED`、`POSTCONDITION_FAILED`、`COMPLETION_UNVERIFIED`；技能重放另有 `SKILL_PRECONDITION_FAILED`、`SKILL_EXPIRED`、`SKILL_REPLAY_LIMIT`、`SKILL_CIRCUIT_OPEN`。无论成功、失败、取消还是异常，任务结束都会统一清理：释放 display 占用、清除运行状态与取消标记、回收未消费授权与待确认项、写入轨迹与审计。

任一步失败（`TARGET_NOT_FOUND` / `AMBIGUOUS_MATCH` / `TIMEOUT` / `POSTCONDITION_FAILED` / `PRECONDITION_FAILED` / `CANCELLED` 等）→ 后续动作不会执行；返回体带 `error`、完整每步 `results`，以及 `current_state`（停止时刻的前台应用、可见文本与 state_version）+ `replan_hint`。Planner 应基于 `current_state` 重新规划，而不是沿用旧计划继续盲跑。

`agent_get_state` 的 `state_version` 按屏维护：快照归一化内容不变时复用版本号，页面结构/稳定文本变化才递增（缓存命中返回副本，不污染缓存）；`since_version` 可判断自某版本以来是否变化。动态内容（计数、时间、弹幕、轮播文案）不参与主屏指纹。

### 8.6 典型用法（给 MCP 客户端的提示）

1. `agent_get_state` → 拿到真实状态与白名单说明；
2. 依状态生成 5～8 步短计划 → `agent_execute_plan`；
3. 计划结束时通过 `completion` 自动验证；失败读取 `current_state` 重新规划；
4. 需要时用 `agent_verify_condition` 单独复核；用 `agent_get_trace` 查看耗时瓶颈；长计划执行中可用 `agent_task_status` 看进度、`agent_cancel_task` 中途取消；
5. 高风险动作先向用户说明并获得确认：`NEED_CONFIRMATION` 时逐条展示 `pending_confirmations`，请用户在手机确认卡片/通知上点『允许一次』（远程不能放行；`agent_get_pending_confirmation` 查进度、`agent_cancel_confirmation` 取消），用户允许后原样重发同一计划；已在本机加入 `agent_policy_whitelist` 的应用（仅豁免中低风险，高风险永不豁免）与受信任调用方（`trust_level=L2`，同样只豁免中低风险）按上面的豁免边界执行（结果带 `whitelisted` / `trusted_caller` / `trust_level` / `matched_rule` / `exempted`）。未受信任调用方请勿用直接 `tap`/`text_input`/`actions` 绕过确认门：这些直接工具会弹手机确认卡片/通知阻塞等待（只能手机点确认），超时/取消返回「安全拦截」；推荐统一走 `agent_execute_plan` / `agent_skill_run`。

### 8.7 轨迹库（技能层）：秒级重放与云端/设备端分工

重复任务不要重新规划。首次成功执行会自动录制轨迹（`recorded/<plan_id>`），云端提炼为 `taught` 技能（`agent_skill_save` 参数化）后，同类请求用 `agent_skill_run` 秒级重放。

**意图层与技能层分工**：
- 意图层（云端）：「打开抖音」这类短指令意图不唯一（刷视频/搜索/进商城/进主页），云端负责消歧并选定技能、确定参数；
- 技能层（设备端）：原子技能自含完整前置（launch_app + wait 特征页），跑通到「可由明确 selector/坐标锁定」的最后一步。

**动态绑定约定（关键）**：
- 步骤模板中 `{param}` 会被 `params` 深度替换；**整串数值占位**（如 `"y": "{user_row_y}"`）支持类型透传，云端可把运行时识别的坐标传入；
- 设备端 a11y 树**看不到的内容**（如抖音列表行的用户名/抖音号/粉丝指数，只有关注按钮 desc 可见），技能无法自定位——这类「最后一跳」的坐标由云端从截图/find 结果识别后经 `params` 传入；
- 云端传入前必须用抖音号等唯一标识核对目标（同名账号陷阱），再从识别结果计算坐标。

**实测基准**（K40 / 1220x2712 / 抖音）：`douyin.search_profile` 技能热启动 ~2.6s、冷启动 ~4.5s（对比逐轮 MCP 往返规划的 4min+）。等待列表加载完成的可靠特征是列表内按钮 desc（如「关注按钮」），行内文本不可用作条件。

**失败自愈（v1.13.2）**：技能定义 `auto_reset_retry: true`（仅限无副作用技能：搜索/浏览/进主页；含点赞/发送等写操作的技能勿开，避免重复执行）时，`agent_skill_run` 首次失败后设备端自动 `force-stop` 目标应用冷启动并重跑整个技能，返回「首次失败后已自动复位重试成功」。统计只按最终结果记一次。这解决「热启动落在非预期页面 → 前置等待失败 → 任务停摆」的问题。云端侧铁律：技能/计划失败严禁直接放弃，返回体 `current_state` 是真实设备状态，必须基于它重新规划续作。

**轨迹脱敏与保留期（v1.20；v1.28 隐私统一）**：
- 自动录制（`recorded/*`）默认脱敏：`input_text` 原文替换为 `{text}` 占位并登记参数 `text`；**v1.28 起审计 / 轨迹 / Trace / 目标摘要统一经 `PrivacySanitizer`（字段白名单 + 不可逆摘要），短文本（如「明天见」）也不留原文**，`intent_desc` 存 `goal[len=N,sha=xxxxxxxx]`。
- **输入原文保存必须由设备端授权**：`save_input_text=true` 只是请求；未在手机 App「设置」页开启「允许轨迹保存输入原文（最长 24 小时）」时一律按脱敏保存（返回 `raw_text_authorized=false`，审计写 `raw_text_save_denied`）。授权过期自动失效；`agent_skill_list` 中标记「已脱敏」。
- 保留期：recorded 轨迹默认 7 天过期，每个技能最多保留 40 条（超出清理最旧），`agent_skill_list` 展示过期时间，`agent_skill_cleanup` 可手动清理；升级前遗留的旧 recorded 轨迹会迁移为已脱敏并补上过期时间。taught 技能不受影响。
- 审计日志保留 14 天、目录总量上限 8MB（`init` 与写入时自动轮转清理）；只读查看：`recorded` 轨迹可删除/清理，不会被自动冷启动重放。

**重放安全校验（v1.20，`agent_skill_run`）**：按顺序校验参数完整性 → 过期 → 重放上限（`replay_count >= max_replays` → `SKILL_REPLAY_LIMIT`）→ 连续失败熔断（`fail_streak >= max_fail_streak` → `SKILL_CIRCUIT_OPEN`）→ 技能 `precondition` 页面条件与前台包名 → 展开步骤走计划执行公共路径。含副作用的动作在重放时**重走设备端 RiskPolicy 与动作级确认**（`auto_reset_retry` 对副作用技能自动禁用并提示）；计划级拒绝（`STALE_PLAN`/`DEVICE_BUSY` 等）不计入技能失败统计。返回首行摘要包含 `replay_count`/`fail_streak`。v1.30 起执行期还强制总超时、自动做 verifier 终态校验并按 `fallback.on_failure` 处理失败（见 §8.9）。

**端到端指标（`agent_metrics`）**：`snapshot` 返回 `mcp_roundtrips`、`screenshot_count`、`action_count`、`wait_count`、`action_avg_ms`、`verify_avg_ms`、`wait_avg_ms`、`tasks_total/success/failed/cancelled`、`success_rate`、`task_p50_ms`/`task_p95_ms`、`device_busy`、`stale_plans`、`need_confirmation`、`confirm_granted`/`confirm_denied`、`replan_events`、`skill_replays`；`reset` 清零，用于改造前后对比与回归基线。

### 8.8 Skill 标准 v1：技能包（manifest / input.schema / workflow / verifier）与 Skill Registry

v1.29 起，设备端提供标准化的技能包格式与本地技能仓库（`SkillRegistry`，落盘 `filesDir/skills/`），用于承载「模型无关、接口标准、最小权限、本地执行」的扩展能力。技能包优点：**结构化校验、版本化、可分发、声明式权限、参数 Schema 校验**，且执行仍走公共计划路径（不绕过任何设备端安全边界）。

**标准包结构**（`agent_skill_package_install` 的 `package` 入参；目录布局同 `filesDir/skills/<id>/<version>/`）：

| 文件 | 说明 |
|---|---|
| `manifest.json` | 必填：`schema_version`=`"1.0"`、`id`（2~64，小写字母/数字与 `. _ -`）、`name`、`version`（semver，可 `-beta.1`/`+build`）、`runtime`=`"workflow"`、`permissions`（字符串数组，无权限写 `[]`）。可选：`author`、`description`（≤500）、`risk`（`low`/`medium`/`high`，默认 `medium`）、`tags`（≤10）、`min_runtime_version`（semver，低于当前 App 版本拒绝安装）、`compatibility{min_android_sdk, packages[]}`、`entry`（仅 `workflow.json`）。**未知字段直接拒绝**。 |
| `input.schema.json` | 严格 JSON Schema 子集：顶层 `type=object`，支持 `properties`/`required`/`additionalProperties`（默认 `false`，未知参数拒绝）、`type`（string/integer/number/boolean/array/object）、`enum`/`default`/`minLength`/`maxLength`/`pattern`/`minimum`/`maximum`/`minItems`/`maxItems`/`items`；未知关键字直接报错。 |
| `workflow.json` | `app_package`（可选）、`precondition`（可选，结构同 ActionPlan 条件）、`steps`（1~20 步，结构与 `agent_execute_plan.actions` 相同，可含 `{param}`）、`timeout_ms`（1000~180000）、`max_replays`（1~1000）、`max_fail_streak`（1~100）、`fallback{on_failure: replan|abort, auto_reset_retry}`（`abort` 与 `auto_reset_retry=true` 互斥）。 |
| `verifier.json` | 可选，终态校验条件（结构同 ActionPlan 条件；空对象表示不额外校验）。 |
| `skill.md` | 可选，Markdown 说明；缺省时按 manifest/workflow 自动生成占位说明（导出时带上）。 |

```json
{
  "manifest": {
    "schema_version": "1.0", "id": "demo.send_text", "name": "发送文本消息",
    "version": "1.0.0", "author": "example", "runtime": "workflow",
    "risk": "medium", "permissions": ["ui.launch", "ui.automation", "ui.input"],
    "min_runtime_version": "1.29.0", "description": "在指定应用找到输入框并输入文本"
  },
  "input_schema": {
    "type": "object",
    "properties": {
      "text": {"type": "string", "minLength": 1, "maxLength": 200},
      "app": {"type": "string", "default": "com.tencent.mm"}
    },
    "required": ["text"]
  },
  "workflow": {
    "app_package": "com.tencent.mm",
    "steps": [
      {"id": "s1", "type": "launch_app", "args": {"package": "{app}"}},
      {"id": "s2", "type": "click_node", "selector": {"text": "输入框", "editable": true}, "timeout_ms": 5000},
      {"id": "s3", "type": "input_text", "args": {"text": "{text}"}, "postcondition": {"text_equals": "{text}"}}
    ],
    "max_replays": 20, "max_fail_streak": 2, "fallback": {"on_failure": "replan"}
  },
  "verifier": {"foreground_package": "{app}"}
}
```

**权限词表与推导**（声明式最小权限，不提供 Shell / 文件 / 网络权限）：

| 权限 | 覆盖动作 |
|---|---|
| `ui.launch` | `launch_app` |
| `ui.automation` | `click_node` / `long_click_node` / `find_node` |
| `ui.gesture` | `scroll` / `tap` / `swipe` |
| `ui.input` | `input_text` |
| `ui.navigation` | `press_back` |
| `ui.capture` | `capture_screen` |

`wait_until`、`request_confirmation` 不需要权限。**校验规则**：① workflow（含 precondition）与 verifier 中出现的 `{param}` 必须在 `input_schema.properties` 声明；② 工作流用到的权限必须被 `manifest.permissions` 完整包含；违者安装被拒，返回 `SKILL_PERMISSION_OR_PARAM_UNDECLARED`（明细到字段）。

**Registry 生命周期**：`dryRun`（不落盘）→ `install`（写版本目录 → 原子替换 → 更新 `registry.json`；默认拒绝降级 `SKILL_VERSION_DOWNGRADE`）→ `activate`（在已装版本间切换 `current`）→ `uninstall`（按版本或整包；删当前版本自动切到剩余最高版本）→ `export`（标准包 JSON）。版本目录互不覆盖；路径片段经正则 + `getCanonicalFile` 校验，拒绝 `..` / 路径分隔符；`registry.json` 损坏时回退为空索引（可重新安装重建）。

**与轨迹库的关系**：技能包安装/激活后同步为 `source=package` 的技能记录（SQLite 镜像 + 执行统计），`agent_skill_run` 以当前生效版本执行：带 `input_schema` 时先校验参数并补默认值（错误明细 `param_errors`/`declared_params`/`required_params`，返回 `SKILL_PRECONDITION_FAILED`，不执行任何动作）。`agent_skill_save` / `agent_skill_delete` 不允许改写已安装技能包（文件包为源）。技能包同样受 `max_replays`、`max_fail_streak`、`precondition`、前台包名校验、副作用动作保护约束。

### 8.9 Skill Runtime 执行期语义（v1.30）：总超时 / verifier 终态校验 / fallback

v1.29 已定义并校验 `workflow.timeout_ms`、`verifier.json`、`fallback.on_failure`，但只在安装时校验与落库；**v1.30 起在 `agent_skill_run` 执行期真正生效**（技能包与教入技能走同一公共路径，语义一致）：

| 语义 | 运行时行为 | 结果字段 / 状态码 |
|---|---|---|
| 总超时（`workflow.timeout_ms` / `total_timeout_ms`，1000~180000ms） | 进入执行前建立整次技能执行的 `deadline`（`uptimeMillis` 预算）：计划执行、`wait_until` 等待、`request_confirmation` 等待、步骤后置验证、`completion` 校验、`auto_reset_retry` 二次执行与 verifier 终态校验都受同一预算约束；超时立即中止（AgentRuntime 取消谓词合并超时判定），不再自动重试；写审计 `total_timeout`（含 task_id/plan_id/action_id/phase/total_timeout_ms） | `final_status=TOTAL_TIMEOUT`、`status=TOTAL_TIMEOUT`、`timeout_kind=total_timeout`、`total_timeout_ms`；计入失败统计（fail_count/fail_streak） |
| verifier 终态校验（`verifier.json` / 教入技能 `verify`） | 执行成功后（含自动复位重试成功）用**实际参数**替换 `{param}` 占位符（`SkillParams`，整串单占位保留数值/布尔/对象类型），`Verifier.verifyWait` 轮询校验（最长 5s，且不超过剩余总超时预算）；通过 `verifier_ok=true` 并返回 `verifier{success,detail,waited_ms,level}`；不通过 `final_status=SKILL_VERIFIER_FAILED`、`verifier_ok=false`、`verifier_detail`、`replan_hint`、`current_state`，计入失败统计与熔断；verifier 模板非法则**执行前**拒绝（`SKILL_PRECONDITION_FAILED`，不产生动作） | `verifier_ok`、`verifier`、`verifier_detail`、`verifier_condition`；状态码 `SUCCESS` / `SKILL_VERIFIER_FAILED` / `TOTAL_TIMEOUT` |
| 失败恢复策略（`fallback.on_failure` / `fallback_on_failure`） | 仅在工作流执行失败且非前置拒绝（`STALE_PLAN`/`DEVICE_BUSY`/`DUPLICATE_PLAN`/`INVALID_PLAN`/未执行的 `NEED_CONFIRMATION` 不计入）时生效：`replan`（默认）→ 返回 `replan_required=true` 并在 `replan_hint` 前加技能级说明（保留 `current_state` 供重新规划）；`abort` → 返回 `aborted=true`、`replan_required=false`，`replan_hint` 替换为中止说明，且禁用 `auto_reset_retry`（`auto_reset_retry_disabled=fallback_abort`），需用户确认后再发起 | `fallback_on_failure`、`fallback_action`、`replan_required`、`aborted`、`replan_hint` |

**实现要点**：

- 轨迹库 DB 升到 **v5**，`skills` 表新增 `fallback_on_failure TEXT NOT NULL DEFAULT 'replan'`（旧库 `ALTER TABLE` 原地升级，旧技能自动按 `replan` 处理）；技能包 `toSkillRecord` 写入该字段；`agent_skill_save` 支持同名可选字段（未知值 fail-safe 回落 `replan`）。
- 取消谓词合并：`cancel = 用户取消 || 总超时`，因此所有阻塞点（动作等待、确认等待、postcondition、completion、verifier）都能被总超时打断；超时结果带 `timeout_kind=total_timeout`，用户取消仍为 `CANCELLED`。
- `agent_skill_run` 成功执行**不再自动录制 `recorded` 草稿**（技能本身已在库中；也避免 verifier 终态未通过的执行被记成「成功草稿」）；自动录制仅保留给 `agent_execute_plan`。
- 本文档中 `agent_skill_run` 的所有前置校验（参数 Schema、保留期、重放上限、熔断、precondition、前台包名、副作用保护、逐动作 RiskPolicy/确认）顺序与语义不变，架构仍是"公共计划路径 + Skill 层策略"。

### 视觉定位（无控件树应用）

微信等应用的无障碍窗口不可读（`agent_get_state` 返回 node_count=1，原生 `uiautomator dump` 也只有空根节点），无法使用 `find_element`/`click_node`。**v1.22 起平台在控件树为空时会自动用屏幕 OCR 兜底**（`agent_get_state` 填 `visible_texts`/`visible_items` 并标 `a11y_tree_empty`、`ui_dump` 返回 OCR 坐标清单、`find_element` 自动 OCR 匹配），模型不需要也不应该因为「控件树没有」而停止；仍可显式用下列方式：

| 工具 | 说明 |
|---|---|
| `ocr_find` | **【设备端离线 OCR·ML Kit 中文·由 ShizukuOCR 插件提供】** 截屏→把截图经 AIDL 发给独立插件 App（com.shizuku.ocrplugin）识别→按关键词返回文字块像素坐标。`text=all` 返回全屏文字清单；`click=true` 找到后立即点击首个匹配中心（找+点一步完成）；未匹配时附带前 30 行可用文字。插件未安装/被自启动管控拦截时会返回明确的解决提示 |
| `text_input` | 中文注入（剪贴板粘贴），输入框需先用坐标 tap 聚焦；若输入栏处于语音输入模式（底部「按住 说话」）会自动点左侧键盘切换按钮并聚焦后再输入（v1.21） |
| `key` (delete) | 输入法级退格，可逐字清除输入框内容 |

微信实操要点（K40/主力机通用经验）：
1. 会话列表/搜索结果用 `ocr_find("联系人名", click=true)` 直达聊天页；
2. 发消息流程：tap 输入框（若输入栏是语音模式会自动切键盘）→ `text_input` → **按一次 back 收起键盘**（否则输入法窗口遮挡发送按钮区域，注入点击落在 IME 透明区被吞）→ `ocr_find("发送", click=true)`；
3. 微信「回车键发送」默认关闭，`key 66` 只会换行；
4. ⚠️ HyperOS 的「USB调试（安全设置）」未开启时，对微信发送按钮的注入点击（tap/swipe）会被系统层静默拦截（同屏其他按钮正常）——开启路径：设置 → 更多设置 → 开发者选项 → USB调试（安全设置）；
5. OCR 架构（v1.15.0 起）：识别走独立插件 App **ShizukuOCR**（com.shizuku.ocrplugin，内置 ML Kit 中文 bundled 模型），主包与模型解耦。**MIUI/HyperOS 必须给插件开「自启动」**（设置 → 应用管理 → ShizukuOCR 插件 → 自启动），否则插件进程未运行时跨应用绑定被拦截；插件进程存活期间绑定正常。冷启动绑定+模型初始化约 4.6s，稳态约 400-650ms；中文识别整体准确率高，个别小字有误但坐标恒准（定位用途不受影响）。
