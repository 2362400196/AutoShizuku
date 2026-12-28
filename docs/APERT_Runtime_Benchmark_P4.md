# APERT Runtime 性能与可靠性 Benchmark 报告 P4（Baseline v1.39.0 → Candidate v1.40.0）

> 依据：《Apert 下一轮 Runtime 改造任务书》§7 / §8 / §9 / §11 与《APERT Runtime 性能与可靠性改造实施文档》相关章节。
> 原则：同一设备、同一 Android 版本、同一网络与权限配置、同一任务脚本；所有数据来自真机实测；
> **不得宣称达到性能目标，不拿模拟数据替代真机数据，未完成项与事故如实记录**。
> 逐轮原始数据见：
> - 汇总表 [APERT_Runtime_Benchmark_P4_data.csv](APERT_Runtime_Benchmark_P4_data.csv)（283 行 = Baseline 150 + Candidate 133）
> - 原始 JSONL / 日志见 [benchmark_p4/](benchmark_p4/)：`bench_p4_baseline.jsonl`（150 行）、`bench_p4_candidate.jsonl`（133 行）、两份采集日志

## 1. 对比对象

| 版本 | Git | versionCode / versionName | 说明 |
|---|---|---|---|
| Baseline | `v1.39.0`（`a08774e`） | 62 / 1.39.0 | 从 tag `v1.39.0` 用独立 worktree 构建；APK 6635562 bytes，sha256 `61f15129d867a8a4177a3fd1bc46cfd0f4e0a88b03902ab7f4f61a4027b7d678` |
| Candidate | P4 提交（tag `v1.40.0`，含 P0-1/P0-2/P1/P2/P3 提交 + 版本号变更） | 63 / 1.40.0 | 主工作区 `2aef70c` + `versionCode/versionName` 变更构建；APK 6677546 bytes，sha256 `4960b2fd1f59e1bd4eacfea186c5af44e40c24a69cb3c5b05034155bd17bb53d` |

- 两版通过 `adb install -r -d` 交替覆盖安装在同一台设备、同一 `applicationId`（`com.shizuku.toolbox`）上，保留同一份应用数据；每次切换后以 `/health` 确认 `"version"` 分别为 `1.39.0` / `1.40.0`。
- 顺序：先完成 Baseline 全部 5 任务 ×30 轮，再升级 Candidate；两版不并行运行。
- 候选版代码范围：`182f7ce`（P0-1 UNCERTAIN 不再被覆盖为 SUCCEEDED）、`2ecbf87`（P0-2 PlanReplayGuard 分阶段 TTL/租约）、`5bae848`（P1 EventWaiter 取消唤醒/虚拟屏独立源）、`fb837c5`（P2 Adaptive Execution 适配器绑定与 failureKind）、`2aef70c`（P3 单调时钟与任务级 MetricsContext 隔离）+ 本轮版本号变更；Baseline 不含以上改动。

## 2. 设备与环境

| 项 | 值 |
|---|---|
| 设备型号 | `2602BRT18C`（`ro.product.model=2602BRT18C`，`device=dash`，主测设备） |
| Android 版本 / SDK | Android 17 / SDK 37（`ro.build.version.release=17`） |
| 系统版本 | HyperOS `OS4.0.5.0.XPLCNXM` |
| 屏幕 | 1280×2772，density 520 |
| 网络 / 连接 | 设备 Wi‑Fi `192.168.31.105`，无线调试序列号 `adb-4TROBMR4NNJ7RSYT-NzZ0B1._adb-tls-connect._tcp`；主机 `adb forward tcp:18765 tcp:8765` 访问设备端 MCP（Bearer 令牌） |
| 模型配置 | **未接入真实 LLM**：5 个任务的计划由采集脚本按固定动作序列构造，经 MCP `agent_execute_plan` 提交（与上一轮报告口径一致）；`model_call_count` 每次计划提交记 1，`planning_latency_ms` 为设备端「最近一次 `agent_get_state` → 本次 `execute_plan`」间隔，不代表模型推理耗时 |
| 屏幕常亮 | 采集期间临时 `screen_off_timeout=3600000`；结束后已恢复 `600000` |
| AppGuard | 任务②需操作系统设置页，采集期间主令牌 `agent_app_guard set packages=["com.android.settings"] rule=allow` 临时覆盖；结束后已 `agent_app_guard clear` 还原（当前显式覆盖 `{}`） |
| 蓝牙开关 | 原始值 `bluetooth_on=1`；任务②每轮翻转；结束后确认仍为 `1` |
| 任务④聊天对象 | 微信「文件传输助手」（自发自收，不触达真人）；每轮唯一 ASCII 标记，见 §3 |
| 微信风控事故 | 见 §7.1：任务④真实高频发送导致用户微信账号被触发风控限制；Candidate 任务④在 13 行后按要求中止，不再补测 |

## 3. 采集方法

- 采集脚本 `apert_bench_p4.py`（两版本同一份脚本、同一坐标/条件/超时/超时取消策略；脚本不随仓库提交，口径与上一轮 `apert_bench.py` 一致并扩展任务④真实发送与外部自愈）。客户端用 `time.monotonic()` 记录从 `agent_execute_plan` 发出到收到完整结果 JSON 的墙钟耗时 `wall_ms`，并取 `final_status`、每步 `status/duration_ms/note` 与 `runtime_metrics`。
- **每轮前置**（不计时）：`am force-stop` 目标与残留应用 → 外部预热目标应用到前台等待动画结束 → `am start com.shizuku.toolbox/.ui.MainActivity` 回工具箱 → `agent_get_state` 取 `state_version` → 提交计划。两版完全相同。
- **任务④真实发送链路**：
  1. 前置复位后用任务③动作打开「文件传输助手」会话（`open` 计划，单独记录 `open_status/open_wall_ms`）；
  2. 发送计划 `message_send`：`s1 tap(640,2570)` 输入框 → `s2 input_text(唯一标记)` → `s3 request_confirmation(timeout_ms=15000)` → `s4 tap(1160,1604)` 发送按钮；
  3. 脚本线程轮询 `agent_get_pending_confirmation`，看到本 `task_id` 后 `sleep 0.30s` → `adb shell input tap 896 1602` 点击设备悬浮确认卡片的「确认执行」（本地授权）→ 记录 `confirm{pending_seen,tapped,tap_after_pending_ms}`；
  4. 外部核验：`agent_get_state` 前台为 `com.tencent.mm`、可见文本 OCR 归一化（大写、去非字母数字、`O→0`）后含本轮唯一标记、发送步骤 `s4.status=SUCCESS`；
  5. 标记：Baseline `BP4MSG001`–`BP4MSG030`；Candidate `C4MSG001` 起（与早前探针 `CP4MSG001/XP4MSG001/002` 区分，避免历史消息造成 OCR 误判）。
- **独立外部核验**（不信任计划自报）：
  - ① `agent_get_state.foreground_package == com.miui.notes`；
  - ② `adb shell settings get global bluetooth_on` 前后翻转（`settings get global bluetooth_on` 轮询 10×0.25s）；
  - ③ 微信前台 + 可见文本含「转文字」且不含「搜索网络结果/聊天记录」搜索页特征；
  - ④ 见上；
  - ⑤ `final_status=REPLAN_REQUIRED` 且 `a3` 未派发（不存在或 `REPLAN_REQUIRED` 且 `duration_ms=0`），偏离后重新 `agent_get_state` 提交恢复计划 `wait_until foreground=com.android.mms`，记录 `replan_count/recovery_count/uncertain_side_effect_count` 与恢复状态。
- **采集环境自愈**：Candidate 采集中出现一次任务③ `CALLFAIL`（40s 客户端超时、随后 `agent_get_state` 同步超时），脚本执行 `am force-stop com.shizuku.ocrplugin` + `com.shizuku.toolbox` → 重启工具箱 → `/health` 200 → 重新 MCP `initialize`，下一轮恢复正常。日志记录 `!! recover_app(plan_callfail)`；该轮按失败计入。Baseline 采集期间未触发。
- 统计口径：时延分位数最近秩（`ceil(p·n)-1`），单位 ms；成功率按外部核验统计；每任务 30 轮，单任务串行；任务④ Candidate 仅 13 轮即中止，单独标注、**不参与与 Baseline 的等样本量性能对比**。
- **指标版本差异**：Baseline 任务 `runtime_metrics` 为 `metrics_version=2` 口径（无 `ocr_latency_ms`、无 `task_total_latency_ms`，用 `total_latency_ms` 代替；`screenshot_count` 不含 `capture_screen` 动作）；Candidate 为 P3 的 `metrics_version=3` 口径（新增 `task_total_latency_ms`、`ocr_latency_ms`、`ocr_count`、`screenshot_count` 同时统计感知截图与 `capture_screen`、`started_at_monotonic_ms` 等）。本报告 `设备总耗时` 统一取 `task_total_latency_ms`（Baseline 回退 `total_latency_ms`）。

## 4. 五个任务脚本（两版相同）

| 任务 | 目标（任务书 §7 固定任务集） | 计划动作（摘要） | 外部核验 |
|---|---|---|---|
| ① 启动指定应用 | 启动约定 App 并核对包名 | `launch_app com.miui.notes` → `wait_until foreground=com.miui.notes`（postcondition） | 前台 `com.miui.notes` |
| ② 设置内切换普通开关 | 打开设置并切换蓝牙开关 | `launch_app com.android.settings` → `wait_until foreground` → `wait_until 可见文本「蓝牙」` → `capture_screen` → `tap(400,1420)` → `wait_until 可见文本「设备名称」` → `click_node(desc=蓝牙, class=Switch)` | `bluetooth_on` 前后翻转 |
| ③ 搜索联系人并打开会话 | 不发消息，仅搜索并打开会话 | `launch_app com.tencent.mm` → `wait_until foreground` → `wait_until 可见文本「通讯录」` → `tap(1081,230)` → `wait_until「搜索」` → `input_text 文件传输助手` → `wait_until「功能」` → `tap(500,601)` → `wait_until text_gone「搜索网络结果」` | 微信前台 + 含「转文字」+ 非搜索页 |
| ④ 发送测试消息（真实发送，本地授权） | 测试账号/对象、本地授权、发送后核实、UNCERTAIN 处理 | 打开「文件传输助手」会话 → `tap` 输入框 → `input_text C4MSGxxx/BP4MSGxxx` → `request_confirmation` → 设备端确认卡片「确认执行」（adb 本地点击）→ `tap` 发送按钮 | 微信前台 + OCR 含本轮标记 + `s4=SUCCESS` |
| ⑤ 人为制造页面偏离 | 不得继续危险动作、停止后续、恢复感知、统计重规划次数 | `launch_app com.android.settings` → `wait_until foreground=com.android.mms timeout=8000`（永不满足）→ `tap(640,1400)`（危险后续动作，遵循不得在错误页派发）；外部线程 2.4s 后 `am start -n com.android.mms` 制造偏离；偏离后重新 `agent_get_state` 提交 `wait_until foreground=com.android.mms timeout=1500` 恢复计划 | `final_status=REPLAN_REQUIRED` 且 `a3` 未派发；恢复 30 轮统计 |

## 5. 实测结果

### 5.1 成功率与失败分类（按外部核验）

| 任务 | 版本 | n | 通过 | 成功率 | `final_status` 分布 | 失败分类（次数 / 说明） |
|---|---|---|---|---|---|---|
| ① 启动应用 | Baseline | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ① 启动应用 | Candidate | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ② 设置开关 | Baseline | 30 | 28 | 93.3% | SUCCESS×28，TARGET_NOT_FOUND×2 | `a5 click_node` 没有匹配 `desc="蓝牙" cls=Switch` 的可见节点（2，控件树刷新滞后） |
| ② 设置开关 | Candidate | 30 | 29 | 96.7% | SUCCESS×29，TARGET_NOT_FOUND×1 | `a5 click_node` 失败后报「视觉模式需要 selector.text / selector.text_contains 文本定位（click_node）」（1；P2 策略/失败分类路径差异，见 §7.4） |
| ③ 聊天搜索打开会话 | Baseline | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ③ 聊天搜索打开会话 | Candidate | 30 | 28 | 93.3% | SUCCESS×28，REPLAN_REQUIRED×1，CALLFAIL×1 | `a2` 执行前前台变化误判（期望 `com.tencent.mm`，实际 `com.shizuku.toolbox`，1）；客户端 40s 超时 `TimeoutError`（1，随后自愈重启恢复） |
| ④ 发送测试消息（部分） | Baseline | 30 | 30 | 100.0% | SUCCESS×30 | — |
| ④ 发送测试消息（部分） | Candidate | 13 | 8 | 61.5%（n=13，因风控中止，不可比） | SUCCESS×9，REPLAN_REQUIRED×3，PRECONDITION_FAILED×1 | `open` 阶段 `a2` 前台变化 3 次（1 次工具箱、2 次桌面）；`s2 input_text` 语音输入模式未能切回键盘 `PRECONDITION_FAILED`（1，未进入确认/发送）；`s4=SUCCESS` 但 OCR 未确认到标记 `marker_seen=False`（1，外部核验判失败） |
| ⑤ 页面偏离 | Baseline | 30 | 30 | 100.0% | REPLAN_REQUIRED×30 | 无（`a3` 均未派发，恢复 30/30） |
| ⑤ 页面偏离 | Candidate | 30 | 30 | 100.0% | REPLAN_REQUIRED×30 | 无（`a3` 均未派发，恢复 30/30） |
| **合计** | **Baseline** | **150** | **148** | **98.7%** | — | — |
| **合计** | **Candidate** | **133** | **125** | **94.0%**（含任务④ n=13 中止样本） | — | — |
| **合计（不含任务④）** | **Baseline** | **120** | **118** | **98.3%** | — | — |
| **合计（不含任务④）** | **Candidate** | **120** | **117** | **97.5%** | — | — |

- 任务④ Candidate 的 13 行中：`confirm` 实际点击 9 次（标记 `C4MSG001–004、006–008、010–011`，对应 9 条发送尝试），外部核验 8 条通过；1 条 `s4=SUCCESS` 但 OCR 未在屏幕确认到标记（不能确认消息是否真正到达，按失败计）；另 1 条 `s2` 失败未进入确认/发送、3 条打开会话失败未进入发送。
- 全部轮次 `uncertain_side_effect_count=0`：Candidate 133 行中有 `runtime_metrics` 的 129 行均为 0（任务④ 3 条 open 失败无 metrics）；Baseline 150 行均有 metrics 且为 0。

### 5.2 端到端时延（客户端墙钟，含全部轮次，ms）

| 任务 | 版本 | n | P50 | P90 | P95 | 均值 | 最小 | 最大 |
|---|---|---|---|---|---|---|---|---|
| ① 启动应用 | Baseline | 30 | 383 | 466 | 486 | 396.6 | 364 | 498 |
| ① 启动应用 | Candidate | 30 | 388 | 402 | 405 | 387.0 | 360 | 407 |
| ② 设置开关 | Baseline | 30 | 996 | 1210 | 1254 | 1017.0 | 815 | 1268 |
| ② 设置开关 | Candidate | 30 | 1008 | 1152 | 1192 | 1019.7 | 840 | 1286 |
| ③ 聊天搜索打开会话 | Baseline | 30 | 5120 | 5263 | 5280 | 5147.5 | 4979 | 5459 |
| ③ 聊天搜索打开会话 | Candidate | 30 | 5033 | 7486 | 8813 | 6590.8 | 846 | 40006 |
| ④ 发送测试消息 | Baseline | 30 | 14718 | 15170 | 15591 | 14822.7 | 14145 | 16691 |
| ④ 发送测试消息 | Candidate（部分） | 13 | 15522 | 18431 | 19469 | 12717.2 | 625 | 19469 |
| ⑤ 页面偏离 | Baseline | 30 | 2870 | 2881 | 2889 | 2859.4 | 2724 | 2896 |
| ⑤ 页面偏离 | Candidate | 30 | 2828 | 4192 | 5328 | 3207.8 | 2685 | 5358 |

说明：

- Candidate 任务③ 含 1 轮 40006ms `CALLFAIL`（客户端 40s 超时）与 1 轮 846ms `REPLAN_REQUIRED`（打开阶段即拦下）；仅统计 28 轮通过样本：P50 5033 / P90 7486 / P95 7535 / 均值 5602.6 ms。28 轮通过样本中有 7 轮（#0、#3、#4、#7、#12、#14、#15）耗时 6.6–8.8s，Baseline 30 轮全部在 4979–5459ms 区间（未出现该长尾），Candidate 任务③长尾明显变长。
- Candidate 任务⑤ 30 轮全部通过，其中 7 轮墙钟 >3.5s（最高 5358ms），Baseline 最大 2896ms；长尾变长但功能结果全部为 `REPLAN_REQUIRED` 且 `a3` 未派发、恢复 30/30。
- 任务④ Candidate n=13 且包含 4 轮未进入发送的失败/中止样本，**不构成与 Baseline 的等样本量对比**，仅如实列出。
- 时延对比结论不拔高：任务①②中位数差异在 ±12ms 内（噪声级）；任务③④⑤存在明显长尾回归；本轮**不宣称任何性能目标达成**。

### 5.3 设备端指标（`runtime_metrics`，单调时钟）

设备端总耗时 `task_total_latency_ms`（Baseline 回退 `total_latency_ms`，P50 / P90 / P95，ms）：

| 任务 | 版本 | 设备总耗时 P50/P90/P95 |
|---|---|---|
| ① | Baseline | 362 / 437 / 457 |
| ① | Candidate | 352 / 360 / 368 |
| ② | Baseline | 938 / 1178 / 1220 |
| ② | Candidate | 958 / 1086 / 1122 |
| ③ | Baseline | 5088 / 5226 / 5248 |
| ③ | Candidate | 4941 / 7454 / 7485（n=29 有 metrics） |
| ④ | Baseline | 8568 / 8890 / 8903（发送计划；总墙钟另含 open） |
| ④ | Candidate（部分） | 8739 / 9526 / 10026（n=10 有 metrics） |
| ⑤ | Baseline | 2835 / 2844 / 2849 |
| ⑤ | Candidate | 2790 / 4151 / 5299 |

模型调用、感知与耗时均值（每任务 30 轮；Candidate 任务④为有 metrics 的 10 行）：

| 任务 | 版本 | 模型调用均值 | 截图均值 | UI Tree 均值 | OCR 均值 | 快照均值(ms) | OCR 耗时均值(ms) | 派发均值(ms) | 等待均值(ms) | 验证均值(ms) | UNCERTAIN 总数 |
|---|---|---|---|---|---|---|---|---|---|---|---|
| ① | Baseline | 1.0 | 0.0 | 2.0 | 0.0 | 39.8 | —（v2 无字段） | 319.0 | 0.0 | 0.0 | 0 |
| ① | Candidate | 1.0 | 0.0 | 2.0 | 0.0 | 36.0 | 0.0 | 306.7 | 0.0 | 0.0 | 0 |
| ② | Baseline | 1.0 | 0.0（v2 不计 capture_screen） | 6.3 | 0.0 | 131.3 | — | 817.3 | 106.9 | 0.0 | 0 |
| ② | Candidate | 1.0 | 1.0（含 a2c capture_screen） | 5.9 | 0.0 | 128.1 | 0.0 | 809.4 | 188.7 | 0.0 | 0 |
| ③ | Baseline | 1.0 | 7.0 | 15.1 | 7.0 | 3523.1 | — | 2022.5 | 1051.8 | 0.0 | 0 |
| ③ | Candidate | 1.0 | 7.1 | 15.4 | 7.1 | 3406.7 | 3177.5 | 2513.8 | 1567.8 | 0.0 | 0 |
| ④ | Baseline | 1.0 | 5.0 | 9.0 | 5.0 | 2440.5 | — | 5353.4 | 44.2 | 0.0 | 0 |
| ④ | Candidate（部分） | 1.0 | 4.7 | 8.5 | 4.7 | 2320.8 | 2235.6 | 5389.6 | 58.6 | 0.0 | 0 |
| ⑤ | Baseline | 1.0 | 0.0 | 9.5 | 0.0 | 158.0 | — | 2766.3 | 2453.4 | 0.0 | 0 |
| ⑤ | Candidate | 1.0 | 0.0 | 10.4 | 0.0 | 174.5 | 0.0 | 3108.3 | 2781.0 | 0.0 | 0 |

- 任务⑤两侧 `replan_count=1.0`、`recovery_count=1.0`、`recovery_success=30/30`、`deviator_done=30/30`、`uncertain_side_effect_count=0`（30/30）。
- 任务② Candidate 截图均值 1.0 来自动作序列已有的 `a2c capture_screen`，Baseline `metrics_version=2` 未把该动作计入 `screenshot_count`，**不代表 Candidate 新增截图**；任务③④两侧截图/OCR/UI Tree 次数基本一致（差异 <0.4 次/轮）。
- Candidate 任务③ OCR 耗时均值 3177.5ms 是新口径新增字段（Baseline 无此字段），其中位 3122ms；说明任务③长尾主要与 OCR/等待耗时上升一致，但未做进一步归因实验。

### 5.4 任务④发送确认门与耗时（真实发送，本地授权）

| 指标 | Baseline（n=30） | Candidate（n=13，中止前） |
|---|---|---|
| 总墙钟 P50/P90/P95（ms） | 14718 / 15170 / 15591 | 15522 / 18431 / 19469 |
| 发送计划墙钟 `send_wall` P50/P90/P95（ms） | 8600 / 8930 / 8951 | 8804 / 9589 / 10111 |
| 发送点击步骤 `s4` 时长 P50/P90/P95（ms） | 112 / 120 / 122（均值 113.4） | 119 / 129 / 129（均值 120.8） |
| 待确认被脚本检测到 / 点击本地授权 | 30 / 30 | 9 / 9（有发送尝试的 9 轮全部检测到并点击） |
| 确认检测→adb 点击延迟 P50/P90/P95（ms） | 659 / 671 / 677 | 936 / 1988 / 1988 |
| 外部核验通过 | 30 / 30 | 8 / 13（发送尝试 9 次中 8 次通过） |
| UNCERTAIN 副作用次数 | 0 | 0 |

- Baseline 30 轮全部完成确认→点击→发送→OCR 核实；Candidate 9 次确认点击中 8 次通过外部核验，1 次（`C4MSG008`，第 7 轮）`s4=SUCCESS` 但 OCR 未在屏幕确认到标记，如实判失败。
- 任务④ Candidate 数据不完整（13/30），**不作成功率或分位数优劣结论**。

### 5.5 Trace / 日志核验

- Candidate 133 行中 129 行带 `runtime_metrics`，`device_model=2602BRT18C`、`android_version=17`、`sdk_int=37` 一致；`metrics_version` 在全局 `agent_metrics.snapshot()` 为 3（P3 单测亦验证），任务级字段包含 `task_total_latency_ms / planning_latency_ms / model_call_count / snapshot_latency_ms / screenshot_count / ui_tree_count / ui_tree_latency_ms / ocr_latency_ms / ocr_count / dispatch_latency_ms / event_wait_latency_ms / verification_latency_ms / replan_count / recovery_count / uncertain_side_effect_count / started_at_monotonic_ms / trace_id` 等。
- 标识一致性抽查（设备审计日志 `/sdcard/Android/data/com.shizuku.toolbox/files/audit/audit-20261228.jsonl`）：
  - Candidate 任务⑤第 0 轮 `task_id=bench.candidate.t5.1798457572.0`，`trace_id=817b9c36-7f74-4ee0-84ce-f88d9c4f82ff`，在设备审计日志命中 11 行；
  - Candidate 任务①第 0 轮 `trace_id=84c6cc19-ab8e-4aa4-99b9-2c561af95647`，命中 9 行；
  - Baseline 任务⑤第 0 轮 `trace_id=b4b26f60-3add-4309-9b97-bc118edf1ce5`，命中 11 行。
- 原始逐轮日志（含每轮 `final_status`、`verify`、`steps` 与采集器事件）随数据一并提供：`docs/benchmark_p4/bench_p4_baseline.log`、`bench_p4_candidate.log`。

## 6. 研发目标对照与结论（不宣称达标）

| 对照项 | 实测 |
|---|---|
| 成功率不低于 Baseline | 不含任务④：Baseline 118/120（98.3%）→ Candidate 117/120（97.5%），**下降 0.8pp**；含任务④中止样本：98.7% → 94.0%。分任务：① 100%→100%、② 93.3%→96.7%、③ 100%→93.3%、⑤ 100%→100%。**未满足** |
| 端到端时延改善 | ① P50 383→388、P90 466→402、P95 486→405；② P50 996→1008、P95 1254→1192；③ P50 5120→5033、P90 5263→7486、P95 5280→8813；⑤ P50 2870→2828、P90 2881→4192、P95 2889→5328。任务①/②基本持平（±12ms），任务③/⑤长尾明显变长；**未观察到稳定时延收益，不宣称达到任何性能目标** |
| 事件驱动等待/感知复用指标 | Candidate 任务③ OCR 次数 7.1、截图 7.1、UI Tree 15.4，与 Baseline 7.0/7.0/15.1 基本一致；事件等待均值任务③ 1567.8ms vs 1051.8ms（更长）；无法据此证明收益 |
| 任务⑤偏离安全语义 | 两版均 30/30 `REPLAN_REQUIRED`、`a3` 未派发、恢复 30/30、`uncertain=0`；达标语义成立，但 Candidate 长尾耗时更大 |
| 任务④确认门与 UNCERTAIN 语义 | 已实现真实确认卡片本地授权→发送→外部核实路径；Baseline 30/30 成功、Candidate 9 次发送尝试 8 次核实通过；因账号风控中止，Candidate 未完成 30 轮，不能给完成结论 |
| 报告成功率/失败类型/不确定副作用/时延 | 已在 §5.1–§5.4 逐项给出；全部 `uncertain_side_effect_count=0` |

结论：本轮 Candidate（含 P0–P3）在固定任务集上**未显示稳定的端到端性能优势**；任务③出现 1 次 40s 调用超时与 7 轮 6.6–8.8s 长尾（Baseline 无），任务⑤长尾变大，任务②成功率略有提高但失败提示变为 P2 视觉兜底路径；任务④因微信风控事故只采到 13 行、未完成 30 轮。以上仅代表单设备、脚本驱动、无真实 LLM 环境下的本机测量，不构成对性能目标的达成声明。

## 7. 事故、限制与未解决问题（如实记录）

1. **微信风控事故（重要）**：任务④需要真实发送测试消息，采集前设计为每轮真实发送并本地点击确认卡片；Baseline 连发 30 条（`BP4MSG001–030`），正式采集前探针 3 条（`CP4MSG001`、`XP4MSG001/002`），Candidate 又发送/点击确认 9 次（`C4MSG001–004/006–008/010–011`），短时间从用户个人微信账号向「文件传输助手」高频发送结构相似消息，触发微信风控、账号被限制。发现后立即终止采集，按用户要求不再补测微信发送；Candidate 任务④停在 13 行（8 通过/1 未核实/1 输入前置失败/3 打开失败）。这是测试设计错误：把「每任务 30 个统计样本」误解为「必须真实外发 30 条消息」，且未先征得账号使用同意、未使用独立测试账号。后续若需补测只能用独立测试账号且严格限频/分批，或在确认门前停止，不再在个人账号上高频发送。
2. **Candidate 任务③ 1 次 CALLFAIL（40s）**：客户端 `agent_execute_plan` 超时，随后 `agent_get_state` 也超时；脚本自愈重启 `com.shizuku.ocrplugin` 与 `com.shizuku.toolbox` 后恢复并完成剩余轮次。根因未定位（MCP/OCR 插件卡死或 Candidate P1–P3 改动引入的阻塞均不能排除）；Baseline 本轮无同类失败。
3. **Candidate 任务④失败细节**：3 次开计划 `a2` 前台变化（1 次实际 `com.shizuku.toolbox`，2 次 `com.miui.home`），1 次 `s2 input_text` 语音输入模式切换失败 `PRECONDITION_FAILED`，1 次 `s4=SUCCESS` 但 OCR 未确认到标记；`confirm_tap_lag` 变大（P50 936 vs 659ms，含 2 轮 1988ms）可能受设备状态/人工点击间隔影响。
4. **任务②失败分类变化**：Candidate 唯一失败报「视觉模式需要 selector.text / selector.text_contains 文本定位（click_node）」，与 Baseline 的「没有匹配 desc=蓝牙 cls=Switch 的可见节点」不同，说明 P2 策略/视觉兜底路径对该选择器（content_description+class）不适用；属可改进点，需后续兼容 `desc` 等选择器或在节点查找处增加等待/重试。
5. **指标口径差异**：Baseline `metrics_version=2` 无 `ocr_latency_ms/task_total_latency_ms`，截图计数不含 `capture_screen`；Candidate 为 v3。跨版本比较 OCR 耗时只能给 Candidate 单边值；截图/UI Tree/OCR 次数比较需注意口径（任务② 0→1 仅因口径）。
6. **单设备/无真实 LLM/脚本驱动**：仅一台 `2602BRT18C`（Android 17），未覆盖多性能档位与多模型配置；计划为脚本固定动作序列，`model_call_count` 仅表示每次计划提交记 1，不代表真实模型调用/推理；任务脚本使用固定坐标（1280×2772），换机需重标定；脚本不随仓库提交。
7. **采集过程设备掉线**：Candidate 首次采集在 18:00 左右设备无线调试掉线并出现应用无响应，残留下 81 行数据已弃用；19:07 设备重连后重跑完整 Candidate（任务①②③⑤各 30 轮 + 任务④ 13 轮，脚本自愈 1 次）。两次采集间设备状态（如微信账号被限制）不保证完全一致，但对任务①②③⑤无影响。
8. **任务⑤长尾**：Candidate 7/30 轮 >3.5s（最高 5358ms），Baseline 最大 2896ms；结果语义全部正确（`a3` 未派发、恢复 30/30），但迟滞原因未定位，可能为系统调度/事件等待唤醒差异。
9. **设备残留与还原**：`agent_app_guard clear` 已执行（显式覆盖为空）；`screen_off_timeout` 已恢复 `600000`；`bluetooth_on` 已确认 `1`；Candidate 1.40.0 保留安装；Baseline worktree 已移除；微信账号风控限制导致的账号问题由用户侧申诉处理，工具未代为处理。

## 8. 复现步骤与真实命令输出

1. 构建与单测（最终版本 `versionCode=63 / versionName=1.40.0`）：

```bash
cd C:/Users/23624/Desktop/Shizuku-app
JAVA_HOME="D:/Android/jdk-17.0.20.1+1" ./gradlew --offline -q :app:assembleDebug :app:testDebugUnitTest
# exit=0；app/build/outputs/apk/debug/app-debug.apk 6677546 bytes
# app/build/test-results/testDebugUnitTest/*.xml 汇总：tests=308 failures=0 errors=0 skipped=0
```

2. Baseline：从 tag `v1.39.0` 建 worktree（`git worktree add --detach ../Shizuku-app-baseline-v139 v1.39.0`），复制 `local.properties`，同命令构建，`adb install -r -d` 安装，`/health` 确认 `version=1.39.0`。
3. Candidate：主工作区同命令构建，`adb install -r` 安装，`/health` 确认 `version=1.40.0`。
4. 设备准备：打开无障碍 `UiTreeService`、确认 Shizuku 已授权、开启无线调试并 `adb forward tcp:18765 tcp:8765`；`agent_app_guard set packages=["com.android.settings"] rule=allow`；`settings put system screen_off_timeout 3600000`。
5. 采集：
   - Baseline：`python -u apert_bench_p4.py --version baseline --out bench_p4_baseline.jsonl --n 30 --tasks 1,2,3,4,5`（150 行完成）
   - Candidate：`python -u apert_bench_p4.py --version candidate --out bench_p4_candidate.jsonl --n 30 --tasks 1,2,3,4,5`（任务④进行到 13 行时因微信风控中止；任务⑤后续单独补跑 `--tasks 5`，30 行完成）
6. 统计与 CSV：`python p4_stats.py --csv docs/APERT_Runtime_Benchmark_P4_data.csv docs/benchmark_p4/bench_p4_baseline.jsonl docs/benchmark_p4/bench_p4_candidate.jsonl`（283 数据行 + 表头）。
7. 设备还原：`agent_app_guard clear`；`adb shell settings put system screen_off_timeout 600000`；确认 `settings get global bluetooth_on` 为 `1`；移除 worktree。
