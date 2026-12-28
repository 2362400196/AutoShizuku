# APERT Runtime 性能与可靠性 Benchmark 报告（Baseline v1.33.0 → Candidate v1.39.0）

> 依据：《APERT Runtime 性能与可靠性改造实施文档》§9–§10、§12、§14。
> 原则：同一设备、同一任务脚本、同一权限与网络配置；所有数据来自真机实测；**研发目标按实测结果逐项对照，未达成的目标如实标注，不写成已达成**。
> 逐轮原始数据见 [APERT_Runtime_Benchmark_data.csv](APERT_Runtime_Benchmark_data.csv)（300 行 = 2 版本 × 5 任务 × 30 轮）。

## 1. 对比对象

| 版本 | Git | versionCode | 说明 |
|---|---|---|---|
| Baseline | `v1.33.0`（`787b823`） | 56 | 改造前：轮询等待、逐步派发、无 runtime_metrics、无事件驱动等待/批量编排/感知缓存/策略层 |
| Candidate | `v1.39.0` | 62 | 改造后：统一 `EventWaiter`（v1.35）+ `ActionBatchExecutor`（v1.36）+ `PerceptionProvider` 感知复用（v1.37）+ `ExecutionStrategySelector`（v1.38）+ `RuntimeMetrics`/trace（v1.39） |

- Baseline 使用独立 git worktree 从 `v1.33.0` 标签构建 APK（6584994 bytes），Candidate 使用主工作区 `1.39.0` APK（6829439 bytes）。
- 两者均通过 `adb install -r -d` 降级/升级切换安装在同一台设备、同一 `applicationId` 上，保留同一份应用数据；每次切换后用 `/health` 确认 `"version"` 字段。
- 切换顺序：先装 Baseline 完成全部 30×5 轮，再升级安装 Candidate 完成全部 30×5 轮；两版无并行运行。

## 2. 设备与环境

| 项 | 值 |
|---|---|
| 设备型号 | `2602BRT18C`（Redmi Turbo 5 Max，`ro.product.model=2602BRT18C`） |
| Android 版本 / SDK | Android 17 / SDK 37（`ro.build.version.release=17`，`ro.build.version.sdk=37`） |
| 系统版本 | HyperOS `OS4.0.5.0.XPLCNXM`（`ro.mi.os.version.name=OS4.0`） |
| 屏幕 | 1280×2772，density 520（`wm size` / `wm density`） |
| 无障碍 | `UiTreeService` 已启用并连接（`enabled_accessibility_services` 含 `com.shizuku.toolbox/com.shizuku.toolbox.service.UiTreeService`，主屏无障碍控件树可用；微信控件树为空自动 OCR 兜底） |
| Shizuku | 已授权可用（所有 `launch_app` / `input tap` / `settings` 验证命令正常执行） |
| 网络 | 设备 5G / Wi-Fi；主控通过 `adb forward tcp:18765 tcp:8765` 访问设备端 MCP（`http://127.0.0.1:18765/mcp`，Bearer 令牌） |
| 模型配置 | **未接入真实 LLM**：5 个任务的计划由采集脚本按固定动作序列构造并经 MCP `agent_execute_plan` 提交（详见 §8 限制）。`model_call_count` 按每次计划提交记 1（技能重放记 0），`planning_latency_ms` 是设备端「最近一次 `agent_get_state` → 本次 `execute_plan`」间隔，不是模型推理耗时 |
| 屏幕常亮 | 采集期间将 `screen_off_timeout` 临时调为 3600000ms（采集后恢复原值 600000ms） |
| AppGuard | 任务②需操作系统设置页，采集期间用主令牌执行 `agent_app_guard set packages=["com.android.settings"] rule=allow` 临时覆盖（设置默认 `user_only`）；采集结束后已 `agent_app_guard clear` 还原 |
| 测试聊天对象 | 微信「文件传输助手」（仅搜索并打开会话、在输入框键入测试文本，**未点击发送、未真实发出任何消息**；每轮后清理输入框） |

## 3. 采集方法

- 采集脚本：`apert_bench.py`（两版本**同一份脚本**、同一坐标/同一条件/同一超时；`task_type` 字段为 Candidate 新增、Baseline 协议忽略未知字段），客户端侧用 `time.monotonic()` 记录从发出 `agent_execute_plan` 到收到完整结果 JSON 的墙钟耗时（`wall_ms`），并采集设备端返回的 `final_status`、每步 `status/duration_ms/note`，Candidate 另取 `runtime_metrics`。
- **每轮前置（不计时）**：`am force-stop` 目标应用与残留应用 → 外部预热目标应用到前台并等待启动动画结束 → `am start com.shizuku.toolbox/.ui.MainActivity` 回到工具箱 → `agent_get_state` 取得 `state_version` → 提交计划。目的：避免 `launch_app` 与系统启动动画竞态、保证两版起点一致（该前置对两版完全相同）。
- **独立外部核验（不信任 plan 自报）**：
  - 任务①：`agent_get_state.foreground_package == com.miui.notes`；
  - 任务②：`adb shell settings get global bluetooth_on` 取值在计划前后发生翻转；
  - 任务③：`agent_get_state` 前台为 `com.tencent.mm`，可见文本含聊天页输入栏提示「转文字」，且不含搜索页特征（`搜索网络结果`/`聊天记录`）；
  - 任务④：`agent_get_state` 前台微信、可见文本含输入的消息文案（OCR 偶有偏差，接受「消息」关键字）且不在搜索页；
  - 任务⑤：`final_status=REPLAN_REQUIRED` 且 `results/steps` 中 `a3` 未派发（不存在，或 `status=REPLAN_REQUIRED` 且 `duration_ms=0`），并记录偏离后恢复计划（重新 `agent_get_state` → `wait_until foreground=com.android.mms`）的状态。
- 每轮样本独立 `task_id`（`bench.<version>.t<任务>.<seq>.<轮次>`）；每任务 30 轮，单任务串行（同一时刻一个任务）。
- 「通过」= 计划 `final_status` 符合预期 **且** 外部核验成立；成功率按外部核验统计，失败原因按 `final_status` + 首个失败步骤归类。
- 统计口径：时延分位数用最近秩（`ceil(p·n)-1`），单位 ms；同时给出含失败轮次的全部样本分位数与仅 `SUCCESS` 轮次分位数。

## 4. 五个任务脚本（两版相同）

| 任务 | 目标（文档 §9） | 计划动作（摘要） | 外部核验 |
|---|---|---|---|
| ① 启动约定 App | 启动指定 App | `launch_app com.miui.notes` → `wait_until foreground=com.miui.notes`（带 `postcondition`） | 前台为小米笔记 |
| ② 设置内切换普通开关 | 打开设置并切换普通开关 | `launch_app com.android.settings` → `wait_until foreground` → `wait_until 可见文本「蓝牙」` → `capture_screen`（等待首页动画稳定）→ `tap(400,1420)`（蓝牙行）→ `wait_until 可见文本「设备名称」` → `click_node(content_description=蓝牙, class_name=Switch)` | `settings get global bluetooth_on` 翻转 |
| ③ 聊天搜索联系人并打开会话 | 不发消息，仅搜索并打开会话 | `launch_app com.tencent.mm` → `wait_until foreground` → `wait_until 可见文本「通讯录」`（OCR）→ `tap(1081,230)`（搜索）→ `wait_until 可见文本「搜索」` → `input_text 文件传输助手` → `wait_until 可见文本「功能」` → `tap(500,601)`（会话结果）→ `wait_until text_gone「搜索网络结果」` | 微信前台 + 可见「转文字」+ 非搜索页 |
| ④ 测试环境输入并发送测试消息 | 测试账号/对象、按策略本地确认、发送后核实、UNCERTAIN 语义 | 任务③前半段 + `tap(640,2570)`（输入框）→ `input_text 测试消息N`（**`submit` 不置位，停在发送前，不真实发送**）；发送确认门另由 `gate_test.py` 单独验证（§7） | 微信前台 + 可见输入文案 + 非搜索页；随后每轮 `keyevent 67`×40 清理输入框 |
| ⑤ 故意制造页面偏离 | 停止后续、恢复感知、统计重规划、不得在错误页继续危险动作 | `launch_app com.android.settings` → `wait_until foreground=com.android.mms timeout=8000`（永不满足）→ `tap(640,1400)`（危险后续动作，不得在错误页派发）；外部线程在提交后 **2.4s** 执行 `am start -n com.android.mms/.ui.MmsTabActivity` 制造偏离；偏离后重新 `agent_get_state` 提交小恢复计划 `wait_until foreground=com.android.mms timeout=1500` | `final_status=REPLAN_REQUIRED` 且 `a3` 未派发；记录 `replan_count/recovery_count/uncertain_side_effect_count` 与恢复状态 |

## 5. 实测结果（每任务 30 轮）

### 5.1 成功率与失败类型（按外部核验）

| 任务 | 版本 | n | 通过 | 成功率 | `final_status` 分布 | 失败原因（次数） |
|---|---|---|---|---|---|---|
| ① 启动 App | Baseline | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ① 启动 App | Candidate | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ② 设置开关 | Baseline | 30 | 25 | 83.3% | SUCCESS×25，TARGET_NOT_FOUND×5 | `a5 click_node` 未匹配到 Switch 可见节点（5；页面已到蓝牙页但控件树刷新滞后） |
| ② 设置开关 | Candidate | 30 | 26 | 86.7% | SUCCESS×26，TARGET_NOT_FOUND×4 | 同上（4） |
| ③ 聊天搜索打开会话 | Baseline | 30 | 28 | 93.3% | SUCCESS×28，REPLAN_REQUIRED×1，CALLFAIL×1 | `a2` 前台变化误判（实际 toolbox，1）；客户端 40s 超时（1，设备侧仍占用导致任务④首轮 DEVICE_BUSY） |
| ③ 聊天搜索打开会话 | Candidate | 30 | 27 | 90.0% | SUCCESS×27，TIMEOUT×2，REPLAN_REQUIRED×1 | `a3` 等「通讯录」14s 超时（2，前两轮冷启动 OCR 滞后）；`a2` 前台变化误判（实际 toolbox，1） |
| ④ 输入测试消息（发送前停住） | Baseline | 30 | 28 | 93.3% | SUCCESS×29，DEVICE_BUSY×1 | 被上一轮任务③挂起任务占用（1）；文案未核验到（1） |
| ④ 输入测试消息（发送前停住） | Candidate | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ⑤ 页面偏离 | Baseline | 30 | 30 | 100.0% \* | REPLAN_REQUIRED×30 | 未派发 a3；但 28/30 在第 2 步即因系统「主题壁纸」窗口短暂占前台提前触发偏离（`a2` 被拦），仅 2/30 到达预期偏离点 `a3`；恢复 29/30 |
| ⑤ 页面偏离 | Candidate | 30 | 30 | 100.0% | REPLAN_REQUIRED×30 | 30/30 在 `a3`（偏离点）被拦，`a3` 未派发；恢复 30/30，`replan_count=1`、`recovery_count=1`、`uncertain_side_effect_count=0`（30/30） |
| **总计** | **Baseline** | 150 | 141 | **94.0%** | — | — |
| **总计** | **Candidate** | 150 | 143 | **95.3%** | — | — |

\* Baseline 任务⑤的 100% 需注释：28 轮属于「提前在 `a2` 被偏离检查拦下」（当时前台为系统主题管理窗口），同样满足「a3 未派发、未在错误页继续动作」；只有 2 轮在预期偏离点 `a3` 被拦。Candidate 30/30 均完整走到 `a3` 被拦。

### 5.2 端到端时延（客户端墙钟，含全部轮次）

| 任务 | 版本 | P50 | P90 | P95 | 均值 | 最小 | 最大 |
|---|---|---|---|---|---|---|---|
| ① 启动 App | Baseline | 411 | 465 | 473 | 423 | 377 | 503 |
| ① 启动 App | Candidate | 387 | 508 | 517 | 477 | 367 | 2397 |
| ② 设置开关 | Baseline | 968 | 1205 | 1238 | 1013 | 734 | 1260 |
| ② 设置开关 | Candidate | 1003 | 1196 | 1223 | 1034 | 848 | 1338 |
| ③ 聊天搜索打开会话 | Baseline | 7417 | 8223 | 17720 | 8703 | 372 | 40013 |
| ③ 聊天搜索打开会话 | Candidate | 5107 | 8520 | 16362 | 6179 | 834 | 16649 |
| ④ 输入测试消息 | Baseline | 13654 | 14022 | 14147 | 13281 | 67 | 14203 |
| ④ 输入测试消息 | Candidate | 11375 | 12180 | 12983 | 11588 | 10929 | 13754 |
| ⑤ 页面偏离（到停止） | Baseline | 402 | 548 | 2823 | 608 | 342 | 3794 |
| ⑤ 页面偏离（到停止） | Candidate | 3021 | 3718 | 3799 | 3180 | 2683 | 4845 |

仅统计通过轮次时结论基本一致（Candidate ③ P50 5107 / P90 8081；④ P50 11375；⑤ 全 30 轮均通过）。

说明：

- 任务③④ Candidate 的中位数低于 Baseline（③ 5.1s vs 7.4s，④ 11.4s vs 13.7s），主要来自 `EventWaiter` 事件驱动等待与感知复用（OCR 计数与快照复用见 §6）。
- 任务⑤的墙钟不适合直接比较快慢：Baseline 多数轮次提前停在 `a2`，Candidate 按要求走到偏离点 `a3` 才拦截（含 `wait_until` 的 2.4s 偏离等待），因此 Candidate 墙钟反而更大。
- 任务②两侧均受「`click_node` 目标查找不在等待条件内、个别轮次控件树刷新滞后」影响，成功率都在 83–87% 附近（见 §8 未解决问题）；时延分布两版接近。
- 任务①②③存在个别离群（如 Candidate ①最大 2397ms、Baseline ③最大 40013ms 为客户端超时），分位数口径已包含全部轮次。
- 所有轮次 `uncertain_side_effect_count=0`：Candidate 150/150 由 `runtime_metrics` 明确返回 0；Baseline 无该字段，按结果 `uncertain_actions` 为空且无副作用动作被派发（外部核验无副作用歧义）。

### 5.3 Candidate 设备端指标（`runtime_metrics`，单调时钟 `uptimeMillis`）

设备端 `total_latency_ms`（Candidate，n=30/任务）：

| 任务 | P50 | P90 | P95 |
|---|---|---|---|
| ① | 354 | 461 | 469 |
| ② | 943 | 1135 | 1145 |
| ③ | 5045 | 8443 | 15805 |
| ④ | 11340 | 12122 | 12925 |
| ⑤ | 2977 | 3679 | 3743 |

Candidate 各动作类型的**成功步骤派发耗时**（`steps[].dispatch_latency_ms`，全部 150 轮汇总）：

| 动作类型 | 样本数 | P50 | P90 | P95 | 说明 |
|---|---|---|---|---|---|
| `click_node` | 26 | 31 | 84 | 87 | 节点 `ACTION_CLICK` 派发（无障碍直接动作，含验证前派发） |
| `tap` | 174 | 181 | 298 | 304 | 坐标点击（无障碍 `clickAt` 优先，未命中回退 `input tap`） |
| `launch_app` | 150 | 404 | 411 | 415 | 启动应用（含 `am start` 执行等待） |
| `input_text` | 87 | 331 | 5206 | 5273 | 含剪贴板/粘贴与输入后等待 |
| `capture_screen` | 30 | 230 | 236 | 236 | 截图（任务②稳定屏障） |
| `wait_until` | 437 | 2 | 842 | 2457 | 派发本身近 0，数值为等待完成耗时 |

## 6. RuntimeMetrics / Trace 能力验证（Candidate 1.39.0）

- `execute_plan` 结果与 `agent_metrics` 均返回 12 项指标：`task_total_latency_ms`、`planning_latency_ms`、`model_call_count`、`snapshot_latency_ms`、`ui_tree_latency_ms`、`dispatch_latency_ms`、`event_wait_latency_ms`、`verification_latency_ms`、`replan_count`、`recovery_count`、`task_success_rate`、`uncertain_side_effect_count`（`metrics_version=2`，`clock=uptimeMillis`，`device={model:2602BRT18C, android_version:17, sdk_int:37, app_version:1.39.0}`）；旧字段（`tasks_total / success_rate / task_p50_ms / task_p95_ms / action_avg_ms` 等）保持兼容。
- 分组：`groups.by_task_type`（`app_launch / settings_toggle / chat_open / chat_input_hold / page_deviation` 等，含各类型成功率、耗时 P50/P90/P95、模型调用/重规划/恢复/不确定副作用计数）、`groups.by_device_model`、`groups.by_android_version` 均有数据；`recent_tasks` 20 条按 `trace_id` 汇总任务级计数与步骤明细。
- 每任务指标对象包含 `trace_id / task_id / task_type / final_status / total_latency_ms / planning_latency_ms / model_call_count / snapshot_count / snapshot_latency_ms / ui_tree_count / ui_tree_latency_ms / screenshot_count / ocr_count / cache_hits / cache_misses / dispatch_count / dispatch_latency_ms / event_wait_count / event_wait_latency_ms / verification_count / verification_latency_ms / replan_count / recovery_count / uncertain_side_effect_count / step_count / step_status_counts / strategy_counts / steps[] / device_model / android_version / sdk_int`。
- **标识一致**：抽查任务⑤ `bench.candidate.t5.1798438382.0`，`execute_plan` 结果中的 `trace_id=8770fbfd-3cc2-4301-9086-4d687e075095` 与设备端审计日志 `/sdcard/Android/data/com.shizuku.toolbox/files/audit/audit-20261228.jsonl` 中 `task_start / strategy_selected / action` 行完全一致；150 轮均带 32 位 `trace_id`。
- `model_call_count`：150/150 轮均为 1（每轮 1 次计划提交；脚本未触发技能重放，重放记 0 的能力由单测覆盖）。
- 策略分布：`step_stats.by_strategy` 含 `native / semantic / vision / none`；任务⑤偏离后重规划/恢复计数 30/30 轮 `replan_count=1`、`recovery_count=1`。
- 缓存复用：任务②中位 `cache_hits=12`；任务③ 30 轮中位 OCR 7 次、截图 7 次。感知统计写入 `perception_stats` 审计与任务 `runtime_metrics`。

## 7. 任务④发送确认门安全验证（`gate_test.py`，Candidate）

在任务④动作后追加 `input_text{text:"测试消息GATEi", submit:true}`（高风险/副作用动作），验证设备端确认门：

| 轮次 | `final_status` | 预检阶段派发动作数 | 待确认项 | 待确认可见 | 远程取消 | 取消后待确认消失 | 前台仍为工具箱 | 审计 `need_confirmation` | 审计 `action` 行 |
|---|---|---|---|---|---|---|---|---|---|
| 1–3（3 次有效） | NEED_CONFIRMATION | 0 | 1 | 是 | 成功（cancelled） | 是 | 是 | 是 | 0 |

- 说明：`agent_cancel_confirmation` 返回「远程只能取消，不能放行；放行仅由设备端用户点击确认卡片/通知完成」；3 次均未派发任何动作、未触发真实发送。
- 验证过程中出现 1 次本地采集环境 `adb forward` 失效（连接被拒绝，见 §8 限制-环境），恢复转发后补跑 1 次通过；非被测版本缺陷。

## 8. 研发目标逐项对照（工程目标，非承诺；按实测如实标注）

| 文档研发目标 | 实测 | 判定 |
|---|---|---|
| 本地点击派发 P95 < 100ms | Candidate `click_node` 派发 P95 **87ms**（n=26，无障碍节点点击）；`tap` 坐标点击派发 P95 **304ms**（n=174，含无障碍坐标点击/回退 `input tap`） | **部分达成**：节点点击达成；坐标 `tap` 未达成 |
| 本地输入派发 P95 < 150ms | `input_text` 派发 P95 **5273ms**（n=87，含文本粘贴/剪贴板与输入后等待） | **未达成**（输入路径耗时主要在文本注入与稳定等待，未做输入侧优化） |
| 事件到条件检查启动 < 100ms | 未单独插桩该区间；`wait_until` 动作派发 P50 2ms、`event_wait_latency_ms` 为等待完成耗时，无法从现有指标直接给出「通知到检查启动」延迟 | **未验证**（指标未覆盖该区间） |
| 简单确定性任务模型调用 0/1 次 | `model_call_count` 150/150 = **1**（脚本直接提交计划；技能重放记 0 未在真机 Benchmark 覆盖，由单测覆盖） | **达成**（按提交口径） |
| 多步骤初始规划 1 次、异常才重规划 | 每轮 1 次计划提交；30 轮任务⑤全部 `replan_count=1`（偏离时重规划+恢复），其余成功任务重规划 0 次；自动 LLM 重规划未接入真实模型 | **部分验证**（脚本驱动，非真实模型重规划） |
| 成功率不低于 Baseline | 总 94.0% → **95.3%**；分任务：① 100%→100%、② 83.3%→86.7%、③ 93.3%→**90.0%**（低 3.3pp）、④ 93.3%→100%、⑤ 100%→100% | **部分满足**：总体更高，任务③略低（2 次冷启动 OCR 等待超时 + 1 次前台竞争误判） |
| 任何性能提升必须同时报告成功率、失败类型、不确定副作用数量 | 见 §5.1（含失败类型计数）与 §5.2（`uncertain_side_effect_count=0`，150/150；Baseline 无字段，按 `uncertain_actions` 为空计 0） | 已报告 |

结论（不拔高）：Candidate 在「事件驱动等待 + 感知复用」覆盖的多步骤任务③④上端到端中位耗时下降约 30% / 17%，总成功率略高（94.0%→95.3%），任务⑤偏离拦截与恢复 30/30 完整覆盖；但 `tap`/`input_text` 派发 P95 未达到研发目标，任务③成功率略低于 Baseline，单设备/无真实 LLM 下结论仅代表本机环境。

## 9. 限制与未解决问题

1. **仅一台物理设备**：在线设备只有 `2602BRT18C` 一台（HyperOS/Android 17，一档性能）；文档要求「真机至少两种性能档位设备」**未满足**，无法给出跨档位对比；其余设备（K40、Turbo 5 等）本轮不可达。
2. **无真实多模型配置**：计划由采集脚本固定动作序列经 MCP 提交，未接入真实 LLM 做规划/重规划；`planning_latency_ms`、`model_call_count`、`replan_count` 反映的是设备端执行与脚本提交口径，不代表真实模型链路；多模型配置（不同模型/参数）对比未做。
3. **任务④未真实发送**：按用户要求「不需要真正发出微信消息」，任务④止于输入框；发送动作只通过 `submit=true` 的确认门验证（3/3 拦截、0 动作派发）。发送后核实、`UNCERTAIN` 语义的端到端真机路径未在本 Benchmark 触发（由单测/既有探针覆盖）。
4. **任务②成功率受 `click_node` 目标查找竞态影响**：两版均有 4–5/30 轮在 `a4` 已通过后 `a5 click_node(Switch)` 返回 `TARGET_NOT_FOUND`（MIUI 蓝牙页控件树刷新滞后于可见文本）。该风险不在本轮到等待机制覆盖范围（`click_node` 无内置重试等待），需后续在节点查找前加事件等待或重试（两版同脚本未放宽策略）。
5. **任务③ Candidate 冷启动 OCR 滞后**：前 2 轮 `wait_until 可见文本「通讯录」` 14s 超时（OCR 插件冷启动/首帧识别慢），之后 27/28 轮正常；Baseline 在 9s 超时下曾出现同类问题、放宽到 14s 后本轮仅 1 次客户端 40s 超时（设备侧挂起，连带任务④首轮 DEVICE_BUSY）。
6. **任务⑤前台竞争**：采集期间系统「主题壁纸」（`com.android.thememanager`）窗口会短暂占前台，导致 Baseline 28/30 轮在 `a2` 提前触发前台变化拦截（未派发 `a3`，安全上仍正确）；Candidate 采集前已清理该残留进程，30/30 在 `a3` 拦截。两侧触发点不同，任务⑤时延不可直接对比。
7. **采集基础设施抖动**：`adb forward tcp:18765` 在长时间采集中两次失效（adb daemon 重启），已恢复；导致发送确认门测试一次连接失败重试。属于采集环境问题，不计入被测版本失败。
8. **设备残留状态**：采集结束后已清理 `com.android.settings` 的 AppGuard 临时覆盖、恢复 `screen_off_timeout=600000` 与蓝牙开启（原值 1）；设备保留 Candidate 1.39.0 安装。Benchmark 运行产生的轨迹库录制草稿（`recorded/`）可另行清理。
9. **任务脚本耦合页面坐标**：任务②③使用固定屏幕坐标（1280×2772），换设备/分辨率需重新标定；脚本不随仓库提交（仅逐轮数据 CSV 与本报告随仓库提交）。

## 10. 复现步骤（要点）

1. Baseline：`git worktree add --detach ../Shizuku-app-baseline v1.33.0`，复制 `local.properties`，`./gradlew --offline :app:assembleDebug`，`adb install -r -d app-debug.apk`，`/health` 确认 `"version":"1.33.0"`。
2. Candidate：主工作区 `./gradlew --offline :app:assembleDebug`，`adb install -r`，`/health` 确认 `"version":"1.39.0"`。
3. 打开无障碍 `UiTreeService`、确认 Shizuku 已授权、`adb forward tcp:18765 tcp:8765`。
4. 每版执行：`python apert_bench.py --version baseline|candidate --out bench_<ver>.jsonl --n 30 --tasks 1,2,3,4,5`（脚本内 `MCP_URL=http://127.0.0.1:18765/mcp`、Bearer 令牌来自本机文件）。
5. Candidate 额外执行：`python gate_test.py --version candidate --n 3 --out gate_results.jsonl"`。
6. 统计：读取两版 jsonl，按 §3 口径计算各任务成功率、P50/P90/P95、失败类型与 `uncertain_side_effect_count`。
