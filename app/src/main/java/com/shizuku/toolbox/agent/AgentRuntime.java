package com.shizuku.toolbox.agent;

import android.content.Context;

import com.shizuku.toolbox.mcp.McpConfig;
import com.shizuku.toolbox.service.TaskIsland;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Agent Runtime 编排器（TaskManager + FailurePolicy 边界，第三轮安全与稳定性改造版）：
 * executePlan = 任务实例占位（同一 task_id 全局唯一）→ 计划校验（版本绑定/旧协议仅低风险）
 *              → 设备端 RiskPolicy 逐动作风险与信任分级 → 设备端确认卡片/通知（PlanApproval）
 *              → 状态版本强校验 → 原子防重放（PlanReplayGuard）→ display 级互斥锁
 *              → 动作循环（动作级状态变化检测 → 执行 → 后置验证 → 失败策略）→ completion 验证
 *              → 释放锁/回收授权/清理状态。
 *
 * 第三轮关键约束：
 * - 模型只能提出动作与风险提示，不能自授权限：授权只由设备端用户确认（PlanApproval.respondLocal）
 *   构造 DeviceApproval 后签发，MCP 远程工具（agent_confirm_action / agent_confirm_task）不能签发或放行；
 * - 同一 task_id 全局唯一（ACTIVE_IDS 占位），冲突返回 TASK_ALREADY_RUNNING；
 * - 新协议计划必须绑定 based_on_state_version（缺失/过期返回 INVALID_PLAN / STALE_PLAN）；
 *   执行中前台应用偏离计划预期返回 REPLAN_REQUIRED 并停止剩余动作；
 * - 信任按 L0/L1/L2 分级，普通信任（应用白名单/受信任调用方）只能豁免中低风险，
 *   不可逆高风险动作（发送/删除/支付/发布/授权/敏感输入等）永不豁免；
 * - 审计/轨迹/Trace/目标摘要统一经过 PrivacySanitizer（短文本也不留原文）。
 */
public final class AgentRuntime {

    public static final String ST_QUEUED = "QUEUED";
    public static final String ST_RUNNING = "RUNNING";
    public static final String ST_WAITING_CONFIRMATION = "WAITING_CONFIRMATION";
    public static final String ST_SUCCESS = "SUCCESS";
    public static final String ST_FAILED = "FAILED";
    public static final String ST_CANCELLED = "CANCELLED";
    public static final String ST_STALE_PLAN = "STALE_PLAN";
    public static final String ST_DEVICE_BUSY = "DEVICE_BUSY";
    /** 应用级护栏判定需用户本人操作（系统设置/权限/支付金融等）：停止并交还用户 */
    public static final String ST_NEEDS_USER = "NEEDS_USER";
    /** 同一外部 task_id 已有活跃任务实例（第三轮改造 Stage 3：全局唯一身份） */
    public static final String ST_TASK_ALREADY_RUNNING = "TASK_ALREADY_RUNNING";
    /** 动作执行过程中关键上下文（前台应用）变化，剩余动作停止，要求重新观察规划（Stage 4） */
    public static final String ST_REPLAN_REQUIRED = "REPLAN_REQUIRED";
    /** 旧协议兼容（允许缺失 stateVersion 的计划）：仅低风险动作可执行，否则 INVALID_PLAN */
    public static final String ST_INVALID_PLAN = "INVALID_PLAN";
    /** 技能总超时（total_timeout_ms）到达：停止剩余动作并返回结构化超时状态 */
    public static final String ST_TOTAL_TIMEOUT = "TOTAL_TIMEOUT";

    /** 外部 task_id → 当前活跃任务实例 ID（UUID）；putIfAbsent 原子占位，finally 按实例释放 */
    private static final ConcurrentHashMap<String, String> ACTIVE_IDS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, AtomicBoolean> CANCEL_FLAGS =
            new ConcurrentHashMap<>();
    /** displayId → 当前持有执行权的 taskId（原子 putIfAbsent，try/finally 释放） */
    private static final ConcurrentHashMap<Integer, String> DISPLAY_OWNER =
            new ConcurrentHashMap<>();
    /** taskId → 任务状态快照（运行中） */
    private static final ConcurrentHashMap<String, JSONObject> ACTIVE_TASKS =
            new ConcurrentHashMap<>();
    /** 最近完成的任务状态（最多 32 条，LRU） */
    private static final Map<String, JSONObject> RECENT_TASKS =
            Collections.synchronizedMap(new LinkedHashMap<String, JSONObject>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, JSONObject> eldest) {
                    return size() > 32;
                }
            });

    private final PerceptionProvider perception;
    private final ConditionEvaluator evaluator;
    private final ActionDispatcher dispatcher;
    private final Verifier verifier;
    private final Context appContext;
    /** 虚拟屏感知层实例缓存（保持快照缓存与版本历史） */
    private final ConcurrentHashMap<Integer, PerceptionProvider> perceptionByDisplay =
            new ConcurrentHashMap<>();

    // 防重放：改为原子 PlanReplayGuard.claim（见 planFingerprint / executePlan）

    public AgentRuntime(Context appContext) {
        this.appContext = appContext.getApplicationContext();
        this.perception = new PerceptionProvider(appContext);
        this.evaluator = new ConditionEvaluator(perception);
        this.dispatcher = new ActionDispatcher(appContext, evaluator);
        this.verifier = new Verifier(evaluator, perception);
        AuditLog.init(appContext);
        TrajectoryStore.init(appContext);
    }

    // ------------------------------------------------------------ 任务状态查询

    /** 当前是否有任务在执行 */
    public boolean isTaskRunning(String taskId) {
        return taskId != null && ACTIVE_TASKS.containsKey(taskId);
    }

    /** 当前运行任务状态（兼容旧接口：返回首个活跃任务；无任务返回空对象） */
    public static JSONObject runningTask() {
        for (JSONObject t : ACTIVE_TASKS.values()) {
            return copyJson(t);
        }
        return new JSONObject();
    }

    /** 全部活跃任务 */
    public static JSONArray runningTasks() {
        JSONArray arr = new JSONArray();
        for (JSONObject t : ACTIVE_TASKS.values()) {
            arr.put(copyJson(t));
        }
        return arr;
    }

    /** 按 taskId 查询任务状态（活跃中优先，其次最近完成） */
    public static JSONObject taskStatus(String taskId) {
        if (taskId == null || taskId.isEmpty()) {
            return null;
        }
        JSONObject rec = ACTIVE_TASKS.get(taskId);
        if (rec != null) {
            return copyJson(rec);
        }
        JSONObject done = RECENT_TASKS.get(taskId);
        return done == null ? null : copyJson(done);
    }

    /** 当前各 display 的占用情况 */
    public static JSONObject displayOwners() {
        JSONObject o = new JSONObject();
        try {
            for (Map.Entry<Integer, String> e : DISPLAY_OWNER.entrySet()) {
                o.put(String.valueOf(e.getKey()), e.getValue());
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    private static JSONObject copyJson(JSONObject src) {
        if (src == null) {
            return new JSONObject();
        }
        synchronized (src) {
            try {
                return new JSONObject(src.toString());
            } catch (Exception e) {
                return new JSONObject();
            }
        }
    }

    private static void putQuiet(JSONObject o, String k, Object v) {
        if (o == null) {
            return;
        }
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }

    /** 把当前 MCP 请求的调用方身份写入风险上下文（非 MCP 线程视为不信任；会话信任有效期内的调用方按受信任处理） */
    private static void putCaller(JSONObject ctx) {
        CallerContext.Caller c = CallerContext.get();
        if (c == null) {
            putQuiet(ctx, "trusted_caller", false);
            putQuiet(ctx, "caller_name", "");
        } else {
            boolean trusted = CallerContext.isTrusted(c);
            putQuiet(ctx, "trusted_caller", trusted);
            putQuiet(ctx, "caller_name", c.name);
            if (trusted && !c.trusted) {
                putQuiet(ctx, "session_trusted", true);
            }
        }
    }

    private static void touchTask(JSONObject rec, String status, int stepIndex, String actionId,
                                  String actionType) {
        if (rec == null) {
            return;
        }
        synchronized (rec) {
            putQuiet(rec, "status", status);
            putQuiet(rec, "step_index", stepIndex);
            putQuiet(rec, "current_action_id", actionId == null ? "" : actionId);
            putQuiet(rec, "current_type", actionType == null ? "" : actionType);
            putQuiet(rec, "updated_at", System.currentTimeMillis());
        }
    }

    private static void setTaskStatus(JSONObject rec, String status) {
        if (rec == null) {
            return;
        }
        synchronized (rec) {
            putQuiet(rec, "status", status);
            putQuiet(rec, "updated_at", System.currentTimeMillis());
        }
    }

    // ------------------------------------------------------------ 任务取消

    /**
     * 请求取消任务（校验 taskId 所属 display，避免误取消其他任务）。
     * displayCheck 为 null 表示不校验 display。
     * 返回 {ok, error?, display_id?, task_id}
     */
    public JSONObject requestCancel(String taskId, Integer displayCheck) {
        JSONObject out = new JSONObject();
        try {
            out.put("task_id", taskId == null ? "" : taskId);
            if (taskId == null || taskId.trim().isEmpty()) {
                out.put("ok", false).put("error", "缺少 task_id");
                return out;
            }
            JSONObject rec = ACTIVE_TASKS.get(taskId);
            if (rec == null) {
                out.put("ok", false).put("error", "任务未在运行（可能已完成或已取消）");
                return out;
            }
            int taskDisplay;
            synchronized (rec) {
                taskDisplay = rec.optInt("display_id", 0);
            }
            out.put("display_id", taskDisplay);
            if (displayCheck != null && displayCheck.intValue() != taskDisplay) {
                out.put("ok", false).put("error", "task_id 属于 display " + taskDisplay
                        + "，与传入 display " + displayCheck + " 不一致，拒绝取消");
                return out;
            }
            AgentConfirmation.cancelAllForTask(taskId);   // 清掉等待中的确认（一次性置为拒绝）
            PlanApproval.revokeTask(taskId);              // 撤销设备端待确认项
            ActionGrants.revokeTask(taskId);               // 回收未消费的授权
            AtomicBoolean f = CANCEL_FLAGS.get(taskId);
            boolean ok = f != null && f.compareAndSet(false, true);
            out.put("ok", ok);
            if (!ok) {
                out.put("error", "任务已在取消中或已结束");
            } else {
                out.put("message", "已请求取消任务 " + taskId + "（当前步结束后停止）");
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    /** 兼容旧调用：不校验 display */
    public boolean requestCancel(String taskId) {
        JSONObject r = requestCancel(taskId, null);
        return r.optBoolean("ok", false);
    }

    public PerceptionProvider perception() {
        return perception;
    }

    public ConditionEvaluator evaluator() {
        return evaluator;
    }

    /** 按目标屏获取感知层：主屏复用实例，虚拟屏按 displayId 缓存（保留快照与版本历史） */
    public PerceptionProvider perception(int display) {
        if (display <= 0) {
            return perception;
        }
        PerceptionProvider p = perceptionByDisplay.get(display);
        if (p == null) {
            p = new PerceptionProvider(appContext, display);
            PerceptionProvider old = perceptionByDisplay.putIfAbsent(display, p);
            if (old != null) {
                p = old;
            }
        }
        return p;
    }

    public ConditionEvaluator evaluator(int display) {
        if (display <= 0) {
            return evaluator;
        }
        return new ConditionEvaluator(perception(display));
    }

    public Verifier verifier(int display) {
        if (display <= 0) {
            return verifier;
        }
        PerceptionProvider p = perception(display);
        return new Verifier(new ConditionEvaluator(p), p);
    }

    // ------------------------------------------------------------ 防重放

    private static String planFingerprint(AgentModels.ActionPlan plan) {
        StringBuilder sb = new StringBuilder(plan.taskId).append('|')
                .append(plan.planId == null ? "" : plan.planId).append('|');
        for (AgentModels.Action a : plan.actions) {
            sb.append(a.id).append(':').append(a.type).append(':')
                    .append(RiskPolicy.canonical(a.args)).append(';');
        }
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            byte[] d = md.digest(sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                hex.append(String.format("%02x", d[i]));
            }
            return hex.toString();
        } catch (Throwable t) {
            return sb.toString();
        }
    }

    /**
     * 计划指纹：task_id + plan_id + 动作序列（id/type/args）摘要。
     * 防重放登记交给原子 PlanReplayGuard.claim（检查与登记合并，无竞态）。
     */

    // ------------------------------------------------------------ 主流程

    public JSONObject executePlan(AgentModels.ActionPlan plan) throws Exception {
        return executePlan(plan, 0, 0L);
    }

    /**
     * 按目标屏执行计划：display=0 主屏（无障碍控件树）；display>0 虚拟屏
     * （无控件树：感知走 dumpsys + OCR，动作走 input -d N / am start --display N / 宿主截屏）。
     */
    public JSONObject executePlan(AgentModels.ActionPlan plan, int display) throws Exception {
        return executePlan(plan, display, 0L);
    }

    /**
     * @param totalTimeoutMs 总超时预算（毫秒，≤0 表示不限制）。来自技能包 workflow.timeout_ms：
     *                       到期后取消等待/确认/验证并在剩余动作前停止，final_status=TOTAL_TIMEOUT。
     */
    public JSONObject executePlan(AgentModels.ActionPlan plan, int display, long totalTimeoutMs) throws Exception {
        display = Math.max(0, display);
        final long totalTimeoutBudgetMs = Math.max(0L, totalTimeoutMs);
        final PerceptionProvider perception = perception(display);
        final ConditionEvaluator evaluator = evaluator(display);
        final ActionDispatcher dispatcher = display <= 0
                ? this.dispatcher : new ActionDispatcher(appContext, evaluator, display);
        final Verifier verifier = display <= 0
                ? this.verifier : new Verifier(evaluator, perception);

        TraceRecorder.TaskTrace trace = TraceRecorder.begin(plan.taskId, plan.goal);
        final String taskId = trace.taskId;
        plan.taskId = taskId;
        final String planId = plan.planId == null ? "" : plan.planId;
        final long startedAt = System.currentTimeMillis();
        final long uptimeDeadline = totalTimeoutBudgetMs > 0
                ? android.os.SystemClock.uptimeMillis() + totalTimeoutBudgetMs : 0L;
        final java.util.function.BooleanSupplier timedOut = () -> uptimeDeadline > 0
                && android.os.SystemClock.uptimeMillis() >= uptimeDeadline;
        // 计划指纹在执行前即可确定（仅依赖 task/plan 与动作序列），用于授权绑定与防重放
        final String planFp = planFingerprint(plan);
        // 任务实例：若本任务存在未处理完的确认 Pending 或已确认待消费的 Grant，则复用其 task_instance_id
        // （用户确认后原样重发计划才能命中绑定在本实例上的 Grant）；否则使用新实例 ID。
        final String instanceId = ConfirmationService.reuseInstanceIdForTask(taskId,
                java.util.UUID.randomUUID().toString());
        final boolean legacyAllowedByDevice = McpConfig.isLegacyPlanAllowed(appContext);

        JSONArray results = new JSONArray();
        List<String> images = new ArrayList<>();
        String finalStatus = ST_FAILED;
        String finalError = null;
        boolean lockAcquired = false;
        boolean taskRegistered = false;
        boolean instanceRegistered = false;
        AtomicBoolean cancelFlag = new AtomicBoolean(false);
        JSONObject taskRec = new JSONObject();
        JSONArray pendingExpired = new JSONArray();
        JSONArray uncertainActions = new JSONArray();
        JSONArray handoffActions = new JSONArray();
        boolean legacyNoBinding = false;
        // 防重放生命周期（P0）：占位成功后只有在「尚未派发任何动作」时才能安全释放；
        // 已派发动作（或派发抛异常）必须保留占位（DISPATCHED / UNCERTAIN），避免重跑已产生副作用的动作。
        String replayFingerprint = null;
        boolean replayClaimed = false;
        boolean actionDispatched = false;
        boolean dispatchThrew = false;

        try {
            // ---- 0) 任务实例占位：同一外部 task_id 全局唯一（Stage 3，禁止并发/重复使用同一 task_id）
            String prevInstance = ACTIVE_IDS.putIfAbsent(taskId, instanceId);
            if (prevInstance != null) {
                finalStatus = ST_TASK_ALREADY_RUNNING;
                finalError = "任务 " + taskId + " 已有活跃实例在运行（同一 task_id 全局唯一，禁止并发或重复提交）";
                AuditLog.write("task_already_running", new JSONObject().put("task_id", taskId)
                        .put("plan_id", planId).put("display_id", display));
                JSONObject o = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
                o.put("error", finalError);
                o.put("replan_required", false);
                return o;
            }
            instanceRegistered = true;

            // ---- 1) 校验（非法计划不进入执行器）
            // 新协议：based_on_state_version 必填整数（缺失/类型错误/负数 → INVALID_PLAN）；
            // 旧协议（allow_legacy_plans，仅设备端设置可开，默认关）仅允许纯低风险动作，见下方预检。
            try {
                PlanValidator.validate(plan, legacyAllowedByDevice);
            } catch (PlanValidator.ValidationException e) {
                finalStatus = ST_INVALID_PLAN;
                finalError = e.getMessage();
                AuditLog.write("plan_rejected", new JSONObject().put("task_id", taskId)
                        .put("plan_id", planId).put("task_instance_id", instanceId)
                        .put("reason", e.getMessage()));
                JSONObject o = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
                o.put("error", e.getMessage());
                if (plan.stateBindingError != null && !plan.stateBindingError.isEmpty()) {
                    o.put("expected_state_version", plan.basedOnStateVersion >= 0
                            ? plan.basedOnStateVersion : JSONObject.NULL);
                    o.put("replan_required", true);
                    o.put("state_binding_hint", "新协议要求计划顶层必须携带整数 based_on_state_version"
                            + "（取自 agent_get_state 的 state_version），缺失/非整数/负数一律拒绝执行；"
                            + "请重新观察状态后重新规划（不要在设备端未授权的情况下沿用旧计划）。");
                }
                return o;
            }

            // 先获取当前快照（版本校验与风险预检共用同一观察）
            PerceptionProvider.Snapshot s0 = perception.snapshotLight();
            JSONObject ctx = new JSONObject();
            String initialFg = s0.foregroundPackage == null ? "" : s0.foregroundPackage;
            putQuiet(ctx, "foreground_package", initialFg);
            putQuiet(ctx, "trusted_package", AgentPolicy.isTrusted(appContext, initialFg));
            putQuiet(ctx, "app_rule", AppGuard.ruleFor(appContext, initialFg));
            putCaller(ctx);
            // ---- 2) 状态版本绑定校验（过期计划在任何动作执行前拒绝，先于确认提示）
            legacyNoBinding = !plan.stateVersionProvided || plan.basedOnStateVersion < 0;
            if (legacyNoBinding) {
                // 仅设备端显式开启 allow_legacy_plans 才可能走到这里（默认关闭时上面已 INVALID_PLAN）
                AuditLog.write("legacy_plan_allowed", new JSONObject().put("task_id", taskId)
                        .put("plan_id", planId).put("display_id", display)
                        .put("state_binding_error", plan.stateBindingError == null ? "" : plan.stateBindingError));
            } else {
                boolean versionMismatch = s0.stateVersion != plan.basedOnStateVersion;
                boolean hashMismatch = plan.basedOnStateHash != null && !plan.basedOnStateHash.isEmpty()
                        && !plan.basedOnStateHash.equals(s0.stateHash);
                if (versionMismatch || hashMismatch) {
                    finalStatus = ST_STALE_PLAN;
                    finalError = "计划基于的状态版本已过期（based_on_state_version="
                            + plan.basedOnStateVersion + "，当前 state_version=" + s0.stateVersion
                            + "，state_hash=" + s0.stateHash + "）";
                    RuntimeMetrics.recordStalePlan();
                    AuditLog.write("plan_stale", new JSONObject().put("task_id", taskId)
                            .put("plan_id", planId)
                            .put("expected_state_version", plan.basedOnStateVersion)
                            .put("actual_state_version", s0.stateVersion));
                    JSONObject o = planResult(taskId, plan, finalStatus, results, s0, display, instanceId);
                    o.put("error", finalError);
                    o.put("expected_state_version", plan.basedOnStateVersion);
                    o.put("actual_state_version", s0.stateVersion);
                    o.put("replan_required", true);
                    o.put("current_state", s0.toJson());
                    o.put("replan_hint", "设备状态已变化：以上 current_state 为最新观察（state_version="
                            + s0.stateVersion + "），请基于它（及新的 state_version）重新规划，不要执行旧计划。");
                    return o;
                }
            }

            // ---- 3) 设备端风险策略：逐动作预检（模型 risk 与 plan.confirmed 均不能放行）
            JSONArray pending = new JSONArray();
            JSONArray handoff = handoffActions;
            String preFg = initialFg;
            RiskPolicy.Decision[] preDecisions = new RiskPolicy.Decision[plan.actions.size()];
            boolean anyNonLowRisk = false;
            for (int i = 0; i < plan.actions.size(); i++) {
                AgentModels.Action a = plan.actions.get(i);
                // 预检时按计划内 launch_app 推演前台应用，便于白名单应用在「从桌面 launch → 操作」计划中生效
                if ("launch_app".equals(a.type)) {
                    String lp = a.argString("package", "").trim();
                    if (!lp.isEmpty()) {
                        preFg = lp;
                    }
                }
                JSONObject preCtx = new JSONObject();
                putQuiet(preCtx, "foreground_package", preFg);
                putQuiet(preCtx, "trusted_package", AgentPolicy.isTrusted(appContext, preFg));
                putQuiet(preCtx, "app_rule", AppGuard.ruleFor(appContext, preFg));
                putCaller(preCtx);
                RiskPolicy.Decision d = RiskPolicy.evaluate(a, preCtx);
                preDecisions[i] = d;
                if (!RiskPolicy.LOW.equals(d.level) || d.sideEffect) {
                    anyNonLowRisk = true;
                }
                if (d.handoffToUser) {
                    JSONObject h = new JSONObject();
                    putQuiet(h, "task_id", taskId);
                    putQuiet(h, "plan_id", planId);
                    putQuiet(h, "action_id", a.id);
                    putQuiet(h, "type", a.type);
                    putQuiet(h, "foreground_package", preFg);
                    putQuiet(h, "app_rule", d.appRule);
                    putQuiet(h, "reasons", new JSONArray(d.reasons));
                    putQuiet(h, "action_summary", RiskPolicy.summary(a));
                    handoff.put(h);
                }
            }
            // 旧协议兼容（缺失 based_on_state_version）：仅设备端显式允许且全为低风险动作才可执行
            if (legacyNoBinding && (anyNonLowRisk || handoff.length() > 0)) {
                finalStatus = ST_INVALID_PLAN;
                finalError = "旧协议兼容计划（缺少 based_on_state_version）只允许纯低风险动作；"
                        + "本计划含中/高风险、有副作用或需用户本人操作的动作，已拒绝。"
                        + "请重新观察设备状态，并在计划中携带新的 based_on_state_version 重新规划。";
                AuditLog.write("legacy_plan_rejected", new JSONObject().put("task_id", taskId)
                        .put("plan_id", planId).put("display_id", display)
                        .put("reason", "legacy plan has non-low-risk actions"));
                JSONObject o = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
                o.put("error", finalError);
                o.put("legacy_no_state_binding", true);
                o.put("replan_required", true);
                return o;
            }
            // 应用级护栏 user_only：存在需用户本人操作的应用动作时，计划不进入执行，直接交还用户
            if (handoff.length() > 0) {
                finalStatus = ST_NEEDS_USER;
                finalError = "应用级护栏判定 " + handoff.length()
                        + " 个动作涉及需用户本人操作的应用（user_only：系统设置/权限/支付金融等），设备端不自动代操作，已交还用户";
                AuditLog.write("needs_user", new JSONObject()
                        .put("task_id", taskId).put("plan_id", planId)
                        .put("actions", handoff).put("phase", "precheck"));
                JSONObject o = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
                o.put("error", finalError);
                o.put("needs_user", handoff);
                o.put("handoff_hint", handoffHint());
                return o;
            }
            // 需确认动作：设备端创建待确认项（弹手机确认卡片/通知）；授权只能由设备端用户点击签发
            for (int i = 0; i < plan.actions.size(); i++) {
                AgentModels.Action a = plan.actions.get(i);
                RiskPolicy.Decision d = preDecisions[i];
                if (d == null || d.handoffToUser || !d.requiresConfirmation) {
                    continue;
                }
                String digest = RiskPolicy.actionDigest(a);
                ActionGrants.Binding gb = new ActionGrants.Binding(instanceId, planFp, taskId, planId,
                        a.id, i, digest);
                if (ActionGrants.isGranted(gb)) {
                    continue;
                }
                JSONArray reasonsArr = new JSONArray();
                for (String rs : d.reasons) {
                    reasonsArr.put(rs);
                }
                String reasonText = "设备端 RiskPolicy 判定该动作（" + a.type + "）为 " + d.level + " 风险"
                        + (d.sideEffect ? "（有外部副作用）" : "")
                        + (d.reasons.isEmpty() ? "" : "：" + String.join("；", d.reasons));
                JSONObject p = PlanApproval.ensure(appContext, instanceId, planFp, taskId, planId, i, a,
                        digest, d.level, reasonsArr, reasonText);
                if (d.modelRisk != null && !d.modelRisk.isEmpty()) {
                    putQuiet(p, "model_risk", d.modelRisk);
                }
                if (d.semanticUnknown) {
                    putQuiet(p, "semantic_unknown", true);
                }
                putQuiet(p, "reason", a.reason == null ? "" : a.reason);
                putQuiet(p, "summary", a.summary == null ? "" : a.summary);
                putQuiet(p, "trust_level", d.trustLevel);
                putQuiet(p, "policy_id", d.policyId);
                putQuiet(p, "matched_rule", d.matchedRule);
                putQuiet(p, "action_class", d.actionClass);
                pending.put(p);
            }
            if (pending.length() > 0) {
                finalStatus = "NEED_CONFIRMATION";
                finalError = "设备端 RiskPolicy 判定 " + pending.length() + " 个动作需逐动作确认";
                RuntimeMetrics.recordNeedConfirmation();
                AuditLog.write("need_confirmation", new JSONObject()
                        .put("task_id", taskId).put("plan_id", planId)
                        .put("pending", pending.length())
                        .put("model_confirmed_ignored", plan.confirmed)
                        .put("actions", pending));
                JSONObject o = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
                o.put("pending_confirmations", pending);
                o.put("device_approval_required", true);
                o.put("confirm_hint", "以上动作需要逐条确认（设备端 RiskPolicy 判定）：已在手机端弹出确认卡片/通知。"
                        + "请把 pending_confirmations 中每条 action_summary/reasons 展示给用户，"
                        + "由用户在手机确认卡片或通知上点『允许一次』（拒绝或超时自动撤销；远程工具无法放行）。"
                        + "用户允许后原样重发本计划（相同 task_id 与 plan_id；若原计划未带 task_id/plan_id，"
                        + "请把本次返回的 task_id/plan_id 填入重发）。"
                        + "agent_confirm_action / agent_confirm_task 已不能签发授权或放行（只能查询/取消）。"
                        + "一个动作的确认不能授权其他动作。");
                return o;
            }

            // ---- 4) 防重放：原子 claim（检查与登记一步完成，同一指纹并发只放行一个）
            String fingerprint = planFp;
            String claim = PlanReplayGuard.claim(fingerprint, instanceId, taskId,
                    PlanReplayGuard.DEFAULT_TTL_MS);
            if (!PlanReplayGuard.CLAIMED.equals(claim)) {
                boolean capacityExceeded = PlanReplayGuard.CAPACITY_EXCEEDED.equals(claim);
                finalStatus = capacityExceeded ? PlanReplayGuard.CAPACITY_EXCEEDED : "DUPLICATE_PLAN";
                if (capacityExceeded) {
                    // 占位表清理过期后仍满：明确失败，不淘汰任何活跃（DISPATCHED/UNCERTAIN/COMPLETED）记录
                    finalError = "防重放占位表已达容量上限（仅清理过期记录，不淘汰活跃占位）："
                            + "本次计划未开始执行，请稍后重试或先等待已有任务结束/过期。";
                    AuditLog.write("plan_claim_rejected", new JSONObject().put("task_id", taskId)
                            .put("plan_id", planId).put("task_instance_id", instanceId)
                            .put("reason", "capacity_exceeded"));
                } else {
                    finalError = "相同 task_id + plan_id + 动作序列的计划已提交过，防重放保护拒绝执行。"
                            + "若是重试请新的 plan_id；若确需重放请改任一动作参数。";
                    AuditLog.write("plan_duplicate", new JSONObject().put("task_id", taskId)
                            .put("plan_id", planId).put("task_instance_id", instanceId));
                }
                JSONObject o = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
                o.put("error", finalError);
                if (capacityExceeded) {
                    o.put("replay_guard_capacity_exceeded", true);
                }
                return o;
            }
            replayFingerprint = fingerprint;
            replayClaimed = true;

            // ---- 5) 设备/屏幕级互斥：原子占用该 display，失败返回 DEVICE_BUSY
            String owner = DISPLAY_OWNER.putIfAbsent(display, taskId);
            if (owner != null) {
                finalStatus = ST_DEVICE_BUSY;
                finalError = "display " + display + " 正在执行任务 " + owner
                        + "，同一屏幕同一时刻只允许一个任务";
                RuntimeMetrics.recordDeviceBusy();
                AuditLog.write("device_busy", new JSONObject().put("task_id", taskId)
                        .put("plan_id", planId).put("display_id", display)
                        .put("running_task_id", owner));
                JSONObject o = planResult(taskId, plan, finalStatus, results, s0, display, instanceId);
                o.put("error", finalError);
                o.put("running_task_id", owner);
                o.put("display_id", display);
                return o;
            }
            lockAcquired = true;

            // ---- 6) 注册任务状态与取消标记（状态绑定本任务实例）
            CANCEL_FLAGS.put(taskId, cancelFlag);
            taskRegistered = true;
            synchronized (taskRec) {
                putQuiet(taskRec, "task_id", taskId);
                putQuiet(taskRec, "external_task_id", taskId);
                putQuiet(taskRec, "task_instance_id", instanceId);
                putQuiet(taskRec, "plan_id", planId);
                putQuiet(taskRec, "goal", plan.goal == null ? "" : plan.goal);
                putQuiet(taskRec, "display_id", display);
                putQuiet(taskRec, "status", ST_RUNNING);
                putQuiet(taskRec, "step_index", 0);
                putQuiet(taskRec, "total_steps", plan.actions.size());
                putQuiet(taskRec, "current_action_id", "");
                putQuiet(taskRec, "current_type", "");
                putQuiet(taskRec, "started_at", startedAt);
                putQuiet(taskRec, "updated_at", startedAt);
                putQuiet(taskRec, "cancellable", true);
                putQuiet(taskRec, "based_on_state_version", plan.basedOnStateVersion);
                putQuiet(taskRec, "legacy_no_state_binding", legacyNoBinding);
                if (totalTimeoutBudgetMs > 0) {
                    putQuiet(taskRec, "total_timeout_ms", totalTimeoutBudgetMs);
                }
            }
            ACTIVE_TASKS.put(taskId, taskRec);
            // 顶部「灵动岛」任务胶囊：开始显示执行进度（设置关闭 / 无悬浮窗权限时静默忽略）
            TaskIsland.taskStart(appContext, plan.goal == null ? "" : plan.goal, plan.actions.size());
            BooleanSupplier cancelled = () ->
                    cancelFlag.get() || timedOut.getAsBoolean();
            dispatcher.setCancelHook(cancelled);

            trace.modelActionsPlanned = plan.actions.size();
            trace.steps.add(newStep("state", "snapshot", "SUCCESS",
                    s0.captureMs, 0, 0, 1, null, 1));
            finalStatus = ST_SUCCESS;

            AuditLog.write("task_start", new JSONObject()
                    .put("task_id", taskId).put("task_instance_id", instanceId)
                    .put("plan_id", planId)
                    .put("goal", plan.goal == null ? "" : plan.goal)
                    .put("actions", plan.actions.size())
                    .put("display_id", display)
                    .put("based_on_state_version", plan.basedOnStateVersion)
                    .put("based_on_state_hash", plan.basedOnStateHash == null ? "" : plan.basedOnStateHash)
                    .put("legacy_no_state_binding", legacyNoBinding)
                    .put("model_confirmed_flag", plan.confirmed)
                    .put("policy", policySummaryJson(plan, ctx, appContext)));

            // ---- 7) 动作循环
            String expectedFg = initialFg;
            for (int i = 0; i < plan.actions.size(); i++) {
                if (timedOut.getAsBoolean() && !cancelFlag.get()) {
                    finalStatus = ST_TOTAL_TIMEOUT;
                    finalError = "超过技能总超时上限 " + totalTimeoutBudgetMs + "ms（第 " + (i + 1) + " 步前）";
                    break;
                }
                if (cancelled.getAsBoolean()) {
                    finalStatus = ST_CANCELLED;
                    finalError = "第 " + (i + 1) + " 步前任务被取消";
                    break;
                }
                AgentModels.Action a = plan.actions.get(i);
                touchTask(taskRec, ST_RUNNING, i + 1, a.id, a.type);
                TaskIsland.taskStep(appContext, i + 1, plan.actions.size(), a.type, RiskPolicy.summary(a));
                TraceRecorder.Step step = new TraceRecorder.Step(a.id, a.type);

                // 每步按最新前台状态重新求风险策略（目标应用变化会影响判定）
                String fgNow = s0.foregroundPackage == null ? "" : s0.foregroundPackage;
                try {
                    String f = perception.snapshotLight().foregroundPackage;
                    if (f != null && !f.isEmpty()) {
                        fgNow = f;
                    }
                } catch (Throwable ignored) {
                }
                // ---- Stage 4：动作级轻量状态校验（前台应用变化 → 停止剩余动作，要求重新观察规划）
                if (expectedFg.isEmpty() && !fgNow.isEmpty()) {
                    expectedFg = fgNow;
                }
                if (!"launch_app".equals(a.type) && !expectedFg.isEmpty()
                        && !fgNow.isEmpty() && !expectedFg.equals(fgNow)) {
                    String msg = "执行前前台应用已变化（计划预期 " + expectedFg + "，实际 " + fgNow
                            + "）：剩余动作已停止，请重新观察当前状态并重新规划";
                    step.status = ST_REPLAN_REQUIRED;
                    step.error = msg;
                    trace.steps.add(step);
                    results.put(AgentModels.result(taskId, a, ST_REPLAN_REQUIRED,
                            System.currentTimeMillis(), 0, null, msg));
                    finalStatus = ST_REPLAN_REQUIRED;
                    finalError = a.id + "：" + msg;
                    JSONObject rr = new JSONObject();
                    putQuiet(rr, "task_id", taskId);
                    putQuiet(rr, "plan_id", planId);
                    putQuiet(rr, "action_id", a.id);
                    putQuiet(rr, "expected_foreground_package", expectedFg);
                    putQuiet(rr, "actual_foreground_package", fgNow);
                    putQuiet(rr, "replan_required", true);
                    AuditLog.write("replan_required", rr);
                    break;
                }
                JSONObject actx = new JSONObject();
                putQuiet(actx, "foreground_package", fgNow);
                putQuiet(actx, "trusted_package", AgentPolicy.isTrusted(appContext, fgNow));
                putQuiet(actx, "app_rule", AppGuard.ruleFor(appContext, fgNow));
                putCaller(actx);
                RiskPolicy.Decision decision = RiskPolicy.evaluate(a, actx);
                String digest = RiskPolicy.actionDigest(a);

                // 应用级护栏 user_only：运行中前台落入需用户本人操作的应用（如用户刚切到系统设置/支付页），
                // 不派发该动作，直接停止并把控制权交还用户。
                if (decision.handoffToUser) {
                    String msg = "应用级护栏：前台应用「" + fgNow + "」需用户本人操作（user_only），"
                            + "设备端不自动执行 " + a.type + "，已停止并交还用户";
                    JSONObject h = new JSONObject();
                    putQuiet(h, "task_id", taskId);
                    putQuiet(h, "plan_id", planId);
                    putQuiet(h, "action_id", a.id);
                    putQuiet(h, "type", a.type);
                    putQuiet(h, "foreground_package", fgNow);
                    putQuiet(h, "app_rule", decision.appRule);
                    putQuiet(h, "reason", msg);
                    putQuiet(h, "action_summary", RiskPolicy.summary(a));
                    handoff.put(h);
                    step.status = "NEEDS_USER";
                    step.error = msg;
                    trace.steps.add(step);
                    JSONObject nr = AgentModels.result(taskId, a, "NEEDS_USER",
                            System.currentTimeMillis(), 0, null, msg);
                    putQuiet(nr, "policy_risk", decision.level);
                    putQuiet(nr, "handoff_to_user", true);
                    results.put(nr);
                    finalStatus = ST_NEEDS_USER;
                    finalError = a.id + "：" + msg;
                    AuditLog.write("needs_user", new JSONObject()
                            .put("task_id", taskId).put("plan_id", planId)
                            .put("action_id", a.id).put("type", a.type)
                            .put("foreground_package", fgNow).put("phase", "run"));
                    break;
                }

                // request_confirmation：设备侧确认流（通知按钮 / agent_confirm_task）
                if ("request_confirmation".equals(a.type)) {
                    String reason = a.reason == null || a.reason.isEmpty()
                            ? a.argString("reason", "") : a.reason;
                    String summary = a.summary == null || a.summary.isEmpty()
                            ? a.argString("summary", "") : a.summary;
                    long timeout = Math.min(Math.max(a.timeoutMs, 10_000L), 120_000L);
                    setTaskStatus(taskRec, ST_WAITING_CONFIRMATION);
                    String verdict = AgentConfirmation.await(appContext, taskId, a.id,
                            reason, summary, timeout, cancelled);
                    setTaskStatus(taskRec, ST_RUNNING);
                    if ("granted".equals(verdict)) {
                        RuntimeMetrics.recordConfirmation(true);
                        dr2Success(step);
                        JSONObject ok = AgentModels.result(taskId, a, "SUCCESS",
                                System.currentTimeMillis(), 0, null, null);
                        results.put(ok);
                        AuditLog.write("confirmation_granted",
                                confirmationPayload(taskId, planId, a, decision, digest, reason));
                        continue;
                    }
                    if (timedOut.getAsBoolean() && !cancelFlag.get()) {
                        step.status = ST_TOTAL_TIMEOUT;
                        step.error = "超过技能总超时上限 " + totalTimeoutBudgetMs + "ms（等待确认期间）";
                        trace.steps.add(step);
                        JSONObject to = AgentModels.result(taskId, a, ST_TOTAL_TIMEOUT,
                                System.currentTimeMillis(), timeout, null, step.error);
                        putQuiet(to, "timeout_kind", "total_timeout");
                        results.put(to);
                        RuntimeMetrics.recordConfirmation(false);
                        AuditLog.write("total_timeout", new JSONObject()
                                .put("task_id", taskId).put("plan_id", planId)
                                .put("action_id", a.id).put("phase", "confirmation")
                                .put("total_timeout_ms", totalTimeoutBudgetMs));
                        finalStatus = ST_TOTAL_TIMEOUT;
                        finalError = a.id + "：" + step.error;
                        break;
                    }
                    String st = "timeout".equals(verdict) ? "NEED_CONFIRMATION" : "CANCELLED";
                    step.status = st;
                    step.error = "timeout".equals(verdict)
                            ? "用户未在 " + timeout + "ms 内确认，计划停止" : "用户取消了确认";
                    trace.steps.add(step);
                    results.put(AgentModels.result(taskId, a, st,
                            System.currentTimeMillis(), timeout, null, step.error));
                    RuntimeMetrics.recordConfirmation(false);
                    AuditLog.write("confirmation_" + ("timeout".equals(verdict) ? "timeout" : "denied"),
                            confirmationPayload(taskId, planId, a, decision, digest, reason));
                    finalStatus = st;
                    finalError = a.id + "：" + step.error;
                    break;
                }

                // 动作级授权校验与消费（单次消费；必须匹配任务实例/计划指纹/动作位置/摘要/有效期）
                boolean grantConsumed = false;
                if (decision.requiresConfirmation) {
                    ActionGrants.Binding gb = new ActionGrants.Binding(instanceId, planFp, taskId, planId,
                            a.id, i, digest);
                    boolean granted = ActionGrants.isGranted(gb) && ActionGrants.consume(gb);
                    if (!granted) {
                        JSONObject p = new JSONObject();
                        putQuiet(p, "task_id", taskId);
                        putQuiet(p, "plan_id", planId);
                        putQuiet(p, "action_id", a.id);
                        putQuiet(p, "type", a.type);
                        putQuiet(p, "policy_risk", decision.level);
                        putQuiet(p, "side_effect", decision.sideEffect);
                        putQuiet(p, "reasons", new JSONArray(decision.reasons));
                        putQuiet(p, "action_digest", digest);
                        putQuiet(p, "action_summary", RiskPolicy.summary(a));
                        pendingExpired.put(p);
                        step.status = "NEED_CONFIRMATION";
                        step.error = "动作级确认授权缺失或已过期，已停止计划";
                        trace.steps.add(step);
                        results.put(AgentModels.result(taskId, a, "NEED_CONFIRMATION",
                                System.currentTimeMillis(), 0, null, step.error));
                        finalStatus = "NEED_CONFIRMATION";
                        finalError = a.id + "：" + step.error;
                        AuditLog.write("grant_invalid", new JSONObject()
                                .put("task_id", taskId).put("task_instance_id", instanceId)
                                .put("plan_id", planId).put("plan_fingerprint", planFp)
                                .put("action_id", a.id).put("action_index", i)
                                .put("action_digest", digest));
                        break;
                    }
                    grantConsumed = true;
                    AuditLog.write("action_grant_consumed", new JSONObject()
                            .put("task_id", taskId).put("task_instance_id", instanceId)
                            .put("plan_id", planId).put("plan_fingerprint", planFp)
                            .put("action_id", a.id).put("action_index", i)
                            .put("action_digest", digest)
                            .put("policy_risk", decision.level));
                }

                // 前置条件：立即求值，不等待
                if (a.precondition != null && !a.precondition.isEmpty()) {
                    Verifier.VerifyResult pre = verifier.verifyNow(a.precondition);
                    if (!pre.success) {
                        step.status = "PRECONDITION_FAILED";
                        step.error = pre.detail;
                        trace.steps.add(step);
                        results.put(AgentModels.result(taskId, a, "PRECONDITION_FAILED",
                                System.currentTimeMillis(), pre.waitedMs, null, pre.detail));
                        finalStatus = "PRECONDITION_FAILED";
                        finalError = a.id + "：" + pre.detail;
                        break;
                    }
                }

                // 执行（含重试；有副作用的动作强制不自动重试，避免重复发送/支付；
                // 动作效果未核实（uncertain）时同样不自动重试，避免重复产生副作用）
                ActionDispatcher.DispatchResult dr = null;
                int attempt = 0;
                int maxAttempts = Math.max(1, a.retry.maxAttempts);
                boolean retryCapped = false;
                boolean retryBlockedUncertain = false;
                boolean claimLost = false;
                if (decision.sideEffect && maxAttempts > 1) {
                    maxAttempts = 1;
                    retryCapped = true;
                }
                while (attempt < maxAttempts) {
                    attempt++;
                    if (cancelled.getAsBoolean()) {
                        break;
                    }
                    // 派发前先校验并登记占位仍归属本实例（CLAIMED→DISPATCHED；已 DISPATCHED 幂等）：
                    // 占位一旦过期/被其他实例占据，拒绝继续派发（尚未产生本次动作的副作用）。
                    if (!PlanReplayGuard.markDispatched(replayFingerprint, instanceId)) {
                        claimLost = true;
                        break;
                    }
                    actionDispatched = true;
                    try {
                        dr = dispatcher.dispatch(a, cancelled);
                    } catch (Exception e) {
                        // 动作派发调用抛出异常：按「可能已产生副作用」处理，不释放占位（finally 标 UNCERTAIN）
                        dispatchThrew = true;
                        throw e;
                    } catch (Error e) {
                        dispatchThrew = true;
                        throw e;
                    }
                    boolean uncertain = ActionDispatcher.EFFECT_UNCERTAIN.equals(dr.effectStatus);
                    boolean retryable = ("FAILED".equals(dr.status) || "TIMEOUT".equals(dr.status))
                            && !uncertain;
                    if (!retryable || attempt >= maxAttempts) {
                        if (uncertain && attempt < maxAttempts) {
                            retryBlockedUncertain = true;
                        }
                        break;
                    }
                    if (a.retry.backoffMs > 0) {
                        Thread.sleep(a.retry.backoffMs);
                    }
                }
                if (claimLost) {
                    finalStatus = "DUPLICATE_PLAN";
                    finalError = a.id + "：计划执行占位已失效（过期或被其他实例占用），拒绝继续派发动作";
                    step.status = "DUPLICATE_PLAN";
                    step.error = finalError;
                    trace.steps.add(step);
                    results.put(AgentModels.result(taskId, a, "DUPLICATE_PLAN",
                            System.currentTimeMillis(), 0, null, finalError));
                    AuditLog.write("plan_claim_lost", new JSONObject()
                            .put("task_id", taskId).put("plan_id", planId)
                            .put("action_id", a.id).put("type", a.type)
                            .put("task_instance_id", instanceId));
                    break;
                }
                // 可选步骤（optional）：目标不存在或候选无法消歧时记为 SKIPPED，不使整份计划失败
                boolean optionalSkipped = false;
                if (dr != null && a.optional
                        && (ActionDispatcher.S_TARGET_NOT_FOUND.equals(dr.status)
                        || ActionDispatcher.S_AMBIGUOUS_MATCH.equals(dr.status))) {
                    optionalSkipped = true;
                    dr.status = "SKIPPED";
                    dr.effectStatus = ActionDispatcher.EFFECT_NOT_CHECKED;
                    dr.error = null;
                    dr.note = (dr.note == null || dr.note.isEmpty() ? "" : dr.note + "；")
                            + "可选步骤已跳过（" + (a.type == null ? "?" : a.type) + "：目标不存在或无法唯一确定）";
                }
                step.actionMs = dr == null ? 0 : dr.durationMs;
                step.status = dr == null ? "CANCELLED" : dr.status;
                step.error = dr == null ? "cancelled" : dr.error;
                step.attempts = attempt;
                long waitMs = dr != null && "wait_until".equals(a.type) ? dr.durationMs : 0;
                step.waitMs = waitMs;
                if (waitMs > 0) {
                    RuntimeMetrics.recordWait(waitMs);
                }
                if ("capture_screen".equals(a.type) && dr != null && "SUCCESS".equals(dr.status)) {
                    RuntimeMetrics.incScreenshot();
                }
                trace.steps.add(step);
                if (dr != null) {
                    RuntimeMetrics.recordAction(dr.durationMs);
                }

                if (dr == null) {
                    if (timedOut.getAsBoolean() && !cancelFlag.get()) {
                        finalStatus = ST_TOTAL_TIMEOUT;
                        finalError = "超过技能总超时上限 " + totalTimeoutBudgetMs + "ms（第 " + (i + 1) + " 步执行中）";
                    } else {
                        finalStatus = ST_CANCELLED;
                        finalError = "第 " + (i + 1) + " 步取消";
                    }
                    break;
                }
                JSONObject actionResult = AgentModels.result(taskId, a, dr.status,
                        System.currentTimeMillis(), dr.durationMs, dr.resolvedTarget, dr.error);
                putQuiet(actionResult, "policy_risk", decision.level);
                if (decision.modelRisk != null && !decision.modelRisk.isEmpty()) {
                    putQuiet(actionResult, "model_risk", decision.modelRisk);
                }
                if (decision.sideEffect) {
                    putQuiet(actionResult, "side_effect", true);
                }
                if (decision.semanticUnknown) {
                    putQuiet(actionResult, "semantic_unknown", true);
                }
                if (decision.requiresConfirmation) {
                    putQuiet(actionResult, "grant_bound", true);
                }
                if (decision.whitelisted) {
                    putQuiet(actionResult, "whitelisted", true);
                }
                if (decision.trustedCaller) {
                    putQuiet(actionResult, "trusted_caller", true);
                }
                if (decision.callerName != null && !decision.callerName.isEmpty()) {
                    putQuiet(actionResult, "caller", decision.callerName);
                }
                if (retryCapped) {
                    putQuiet(actionResult, "retry_capped", true);
                }
                if (retryBlockedUncertain) {
                    putQuiet(actionResult, "retry_blocked_uncertain", true);
                }
                if (optionalSkipped) {
                    putQuiet(actionResult, "optional_skipped", true);
                }
                // 动作效果核实结果（v1.24）：成功 ≠ 已生效；未核实时标记 uncertain 并提示上游先核实再决定是否重规划
                boolean effectUncertain = ActionDispatcher.EFFECT_UNCERTAIN.equals(dr.effectStatus);
                if (ActionDispatcher.EFFECT_CONFIRMED.equals(dr.effectStatus)) {
                    putQuiet(actionResult, "effect_status", ActionDispatcher.EFFECT_CONFIRMED);
                    putQuiet(actionResult, "verified", true);
                    if (dr.effectDetail != null && !dr.effectDetail.isEmpty()) {
                        putQuiet(actionResult, "effect_detail", dr.effectDetail);
                    }
                } else if (effectUncertain) {
                    putQuiet(actionResult, "effect_status", ActionDispatcher.EFFECT_UNCERTAIN);
                    putQuiet(actionResult, "verified", false);
                    putQuiet(actionResult, "effect_detail", dr.effectDetail == null ? "" : dr.effectDetail);
                    JSONObject u = new JSONObject();
                    putQuiet(u, "action_id", a.id);
                    putQuiet(u, "type", a.type);
                    putQuiet(u, "status", dr.status);
                    putQuiet(u, "effect_detail", dr.effectDetail == null ? "" : dr.effectDetail);
                    putQuiet(u, "action_summary", RiskPolicy.summary(a));
                    uncertainActions.put(u);
                    RuntimeMetrics.recordUncertain();
                }
                if (dr.note != null && !dr.note.isEmpty()) {
                    putQuiet(actionResult, "note", dr.note);
                }
                if (dr.candidates != null) {
                    actionResult.put("candidates", dr.candidates);
                }
                if (dr.imageBase64 != null) {
                    actionResult.put("has_image", true);
                    images.add(dr.imageBase64);
                }
                results.put(actionResult);
                AuditLog.write("action", new JSONObject()
                        .put("task_id", taskId).put("plan_id", planId)
                        .put("action_id", a.id).put("type", a.type)
                        .put("status", dr.status).put("duration_ms", dr.durationMs)
                        .put("policy_risk", decision.level)
                        .put("model_risk", decision.modelRisk == null ? "" : decision.modelRisk)
                        .put("side_effect", decision.sideEffect)
                        .put("semantic_unknown", decision.semanticUnknown)
                        .put("requires_confirmation", decision.requiresConfirmation)
                        .put("whitelisted", decision.whitelisted)
                        .put("trusted_caller", decision.trustedCaller)
                        .put("trust_level", decision.trustLevel)
                        .put("policy_id", decision.policyId)
                        .put("matched_rule", decision.matchedRule)
                        .put("action_class", decision.actionClass)
                        .put("exempted", decision.exempted)
                        .put("caller", decision.callerName == null ? "" : decision.callerName)
                        .put("grant_consumed", grantConsumed)
                        .put("action_digest", RiskPolicy.shortDigest(digest))
                        .put("policy_reasons", new JSONArray(decision.reasons))
                        .put("args", AuditLog.sanitizeArgs(a.args))
                        .put("retry_capped", retryCapped)
                        .put("effect_status", dr.effectStatus == null ? "" : dr.effectStatus)
                        .put("optional_skipped", optionalSkipped)
                        .put("error", dr.error == null ? "" : dr.error));

                // 可选步骤命中缺失目标：已记 SKIPPED，继续后续动作（不触发失败策略）
                if (optionalSkipped) {
                    continue;
                }
                // launch_app 成功后更新计划预期前台（后续步骤的状态变化基线）
                if ("launch_app".equals(a.type) && "SUCCESS".equals(dr.status)) {
                    String lp = a.argString("package", "").trim();
                    expectedFg = lp;
                }
                if (!"SUCCESS".equals(dr.status)) {
                    // 技能总超时：取消谓词到期导致动作返回 CANCELLED，也统一标记 TOTAL_TIMEOUT
                    if (timedOut.getAsBoolean() && !cancelFlag.get()) {
                        finalStatus = ST_TOTAL_TIMEOUT;
                        finalError = a.id + " (" + a.type + ")：超过技能总超时上限 "
                                + totalTimeoutBudgetMs + "ms（动作执行/等待期间）";
                        putQuiet(actionResult, "timeout_kind", "total_timeout");
                        break;
                    }
                    // 失败策略：停止并给出重规划依据
                    finalStatus = dr.status;
                    finalError = a.id + " (" + a.type + ")：" + (dr.error == null ? dr.status : dr.error);
                    if ("continue".equals(a.onFailure)) {
                        continue;
                    }
                    break;
                }

                // 后置条件验证（本地轮询 L1/L2）
                if (a.postcondition != null && !a.postcondition.isEmpty()) {
                    long v0 = android.os.SystemClock.uptimeMillis();
                    Verifier.VerifyResult post = verifier.verifyWait(
                            a.postcondition, a.timeoutMs, 250, cancelled);
                    step.verifyMs = android.os.SystemClock.uptimeMillis() - v0;
                    step.verifyLevel = post.level;
                    RuntimeMetrics.recordVerify(step.verifyMs);
                    if (!post.success) {
                        if (timedOut.getAsBoolean() && !cancelFlag.get()) {
                            step.status = ST_TOTAL_TIMEOUT;
                            step.error = "超过技能总超时上限 " + totalTimeoutBudgetMs + "ms（后置条件验证期间）";
                            JSONObject to = AgentModels.result(taskId, a, ST_TOTAL_TIMEOUT,
                                    System.currentTimeMillis(), post.waitedMs, dr.resolvedTarget, step.error);
                            putQuiet(to, "timeout_kind", "total_timeout");
                            results.put(to);
                            finalStatus = ST_TOTAL_TIMEOUT;
                            finalError = a.id + "：" + step.error;
                        } else {
                            step.status = "POSTCONDITION_FAILED";
                            step.error = post.detail;
                            results.put(AgentModels.result(taskId, a, "POSTCONDITION_FAILED",
                                    System.currentTimeMillis(), post.waitedMs, dr.resolvedTarget,
                                    "后置条件未满足：" + post.detail));
                            finalStatus = "POSTCONDITION_FAILED";
                            finalError = a.id + " 后置条件未满足：" + post.detail;
                        }
                        break;
                    }
                }
            }

            // 若因中途授权失效停止，标记为需要确认（已在循环内设置 finalStatus）
            // ---- 8) completion 验证
            if (ST_SUCCESS.equals(finalStatus) && plan.completion != null
                    && !plan.completion.isEmpty()) {
                Verifier.VerifyResult comp = verifier.verifyWait(plan.completion, 5000, 300, cancelled);
                if (!comp.success) {
                    if (timedOut.getAsBoolean() && !cancelFlag.get()) {
                        finalStatus = ST_TOTAL_TIMEOUT;
                        finalError = "动作已执行，但超过技能总超时上限 " + totalTimeoutBudgetMs
                                + "ms（终态条件校验期间）";
                    } else {
                        finalStatus = "COMPLETION_UNVERIFIED";
                        finalError = "动作全部执行成功，但计划完成条件未满足：" + comp.detail;
                    }
                }
            }
        } finally {
            // ---- 9) 统一清理：锁、任务状态、取消标记、未消费授权、轨迹与审计（覆盖异常/取消/提前返回）
            if (lockAcquired) {
                DISPLAY_OWNER.remove(display, taskId);
            }
            if (taskRegistered) {
                CANCEL_FLAGS.remove(taskId);
                try {
                    synchronized (taskRec) {
                        putQuiet(taskRec, "status", finalStatus);
                        putQuiet(taskRec, "final_status", finalStatus);
                        putQuiet(taskRec, "cancellable", false);
                        putQuiet(taskRec, "updated_at", System.currentTimeMillis());
                        putQuiet(taskRec, "total_ms", System.currentTimeMillis() - startedAt);
                        if (finalError != null) {
                            putQuiet(taskRec, "error", finalError);
                        }
                    }
                    RECENT_TASKS.put(taskId, copyJson(taskRec));
                } catch (Throwable ignored) {
                }
                ACTIVE_TASKS.remove(taskId);
                AgentConfirmation.cancelAllForTask(taskId);
                PlanApproval.revokeTask(taskId);
                ActionGrants.revokeTask(taskId);
                RuntimeMetrics.recordTask(finalStatus, System.currentTimeMillis() - startedAt);
                TaskIsland.taskEnd(appContext, finalStatus, System.currentTimeMillis() - startedAt, finalError);
                if (!("SUCCESS".equals(finalStatus) || "CANCELLED".equals(finalStatus)
                        || "TASK_CANCELLED".equals(finalStatus))) {
                    RuntimeMetrics.recordReplan();
                }
            }
            if (instanceRegistered) {
                // 仅释放本实例占位（外部 task_id 全局唯一，实例结束即释放，避免误删其他实例）
                ACTIVE_IDS.remove(taskId, instanceId);
            }
            // ---- 9.1) 防重放占位终态（P0 生命周期修复）：
            // - 成功（无不确定效果）→ COMPLETED（保留记录阻止重放）
            // - 派发抛异常 / 成功但效果未核实 → UNCERTAIN（保留记录并优先防重复）
            // - 尚未派发任何动作 → releaseIfOwned 释放（设备忙、前置校验失败、未派发即取消/超时/异常等，可安全重提）
            // - 已派发动作后的失败/取消/超时 → 保持 DISPATCHED 不释放（禁止靠释放重跑已产生副作用的动作）
            if (replayClaimed && replayFingerprint != null) {
                try {
                    boolean success = ST_SUCCESS.equals(finalStatus);
                    String outcome;
                    boolean changed;
                    if (dispatchThrew) {
                        changed = PlanReplayGuard.markUncertain(replayFingerprint, instanceId);
                        outcome = "uncertain_dispatch_exception";
                    } else if (success && uncertainActions.length() > 0) {
                        changed = PlanReplayGuard.markUncertain(replayFingerprint, instanceId);
                        outcome = "uncertain_success";
                    } else if (success) {
                        changed = PlanReplayGuard.markCompleted(replayFingerprint, instanceId);
                        outcome = "completed";
                    } else if (!actionDispatched) {
                        changed = PlanReplayGuard.releaseIfOwned(replayFingerprint, instanceId);
                        outcome = changed ? "released" : "release_failed";
                    } else if (uncertainActions.length() > 0) {
                        changed = PlanReplayGuard.markUncertain(replayFingerprint, instanceId);
                        outcome = "uncertain_failed";
                    } else {
                        changed = true;
                        outcome = "kept_dispatched";
                    }
                    AuditLog.write("replay_finalize", new JSONObject()
                            .put("task_id", taskId).put("plan_id", planId)
                            .put("task_instance_id", instanceId)
                            .put("final_status", finalStatus)
                            .put("action_dispatched", actionDispatched)
                            .put("dispatch_threw", dispatchThrew)
                            .put("outcome", outcome)
                            .put("changed", changed)
                            .put("state", PlanReplayGuard.stateOf(replayFingerprint)));
                } catch (Throwable ignored) {
                }
            }
            trace.finalStatus = finalStatus;
            trace.summary = finalError == null ? "" : finalError;
            TraceRecorder.finish(trace);
            JSONObject auditEnd = new JSONObject();
            try {
                auditEnd.put("task_id", taskId).put("task_instance_id", instanceId)
                        .put("plan_id", planId)
                        .put("final_status", finalStatus)
                        .put("display_id", display)
                        .put("total_ms", System.currentTimeMillis() - startedAt)
                        .put("legacy_no_state_binding", legacyNoBinding);
                if (finalError != null) {
                    auditEnd.put("error", finalError);
                }
                AuditLog.write("task_end", auditEnd);
            } catch (Exception ignored) {
            }
        }

        JSONObject out = planResult(taskId, plan, finalStatus, results, null, display, instanceId);
        if (finalError != null) {
            out.put("error", finalError);
        }
        out.put("final_status", finalStatus);
        if (totalTimeoutBudgetMs > 0) {
            out.put("total_timeout_ms", totalTimeoutBudgetMs);
            if (ST_TOTAL_TIMEOUT.equals(finalStatus)) {
                out.put("timeout_kind", "total_timeout");
            }
        }
        if (legacyNoBinding) {
            out.put("legacy_no_state_binding", true);
        }
        if (pendingExpired.length() > 0) {
            out.put("pending_confirmations", pendingExpired);
            out.put("device_approval_required", true);
            out.put("confirm_hint", "执行过程中动作级确认授权缺失、过期或已被使用："
                    + "授权只能由设备端用户在确认卡片/通知上点『允许一次』签发（device_approval_required=true）。"
                    + "请让用户在手机上重新确认后原样重发本计划；agent_confirm_action 不能签发授权。");
        }
        if (handoffActions.length() > 0) {
            out.put("needs_user", handoffActions);
            out.put("handoff_hint", handoffHint());
        }
        if (uncertainActions.length() > 0) {
            out.put("uncertain_actions", uncertainActions);
            out.put("verification_hint", "以下动作返回成功但未核实到界面变化或输入回读不一致（effect_status=uncertain）："
                    + "请先调用 agent_get_state 核实该步是否真的生效，确认未生效再重新规划；"
                    + "不要直接原样重发（可能重复发送/支付/提交）。");
        }
        if (!images.isEmpty()) {
            JSONArray imgArr = new JSONArray();
            for (String img : images) {
                imgArr.put(img);
            }
            out.put("images", imgArr);
        }
        if (!ST_SUCCESS.equals(finalStatus)) {
            // 给 Planner 的重规划依据：最新状态摘要
            try {
                PerceptionProvider.Snapshot s = perception.snapshotLight();
                out.put("current_state", s.toJson());
                String hint = "以上 current_state 为停止时刻的真实设备状态"
                        + "（state_version=" + s.stateVersion + "，state_hash=" + s.stateHash + "），"
                        + "请基于它重新规划，不要沿用旧计划里假设的页面。";
                if (s.a11yEmpty) {
                    hint += "当前页面无障碍控件树为空（应用屏蔽无障碍，如微信），不是页面空白或元素不存在："
                            + "请改用 current_state.visible_items 的 center_x/center_y 执行 tap 动作，"
                            + "并用 visible_text 条件验证；不要因控件树为空或找不到控件而停止任务。";
                }
                if (uncertainActions.length() > 0) {
                    hint += "另有 " + uncertainActions.length() + " 个动作已派发但效果未核实（uncertain_actions）："
                            + "先依据 current_state / 可见文本确认它们是否已生效，不要直接重放（可能重复发送/支付）。";
                }
                out.put("replan_hint", hint);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    /** 应用级护栏 NEEDS_USER 的统一提示（交还用户，不绕过自动操作） */
    private static String handoffHint() {
        return "应用级护栏判定该计划涉及需用户本人操作的应用（user_only：系统设置/权限管理/支付金融等），"
                + "设备端已停止并交还用户：请把 needs_user 中的动作/原因展示给用户，由用户在手机上自行完成这几步；"
                + "不要继续自动操作，也不要绕过（如改用坐标 tap/swipe 点按同一应用）。"
                + "若用户明确要求 AI 操作该应用，可在手机端调用 agent_app_guard(action=set, packages=[...], rule=confirm 或 allow) "
                + "调整护栏后重新规划（仅主令牌或受信任调用方令牌可改）。";
    }

    private static JSONArray policySummaryJson(AgentModels.ActionPlan plan, JSONObject ctx,
                                                android.content.Context appContext) {
        JSONArray arr = new JSONArray();
        try {
            if (plan != null) {
                String fg = ctx == null ? "" : ctx.optString("foreground_package", "");
                for (AgentModels.Action a : plan.actions) {
                    if ("launch_app".equals(a.type)) {
                        String lp = a.argString("package", "").trim();
                        if (!lp.isEmpty()) {
                            fg = lp;
                        }
                    }
                    JSONObject ac = new JSONObject();
                    putQuiet(ac, "foreground_package", fg);
                    putQuiet(ac, "trusted_package", AgentPolicy.isTrusted(appContext, fg));
                    putQuiet(ac, "app_rule", AppGuard.ruleFor(appContext, fg));
                    putCaller(ac);
                    RiskPolicy.Decision d = RiskPolicy.evaluate(a, ac);
                    JSONObject o = new JSONObject();
                    o.put("action_id", a.id).put("type", a.type)
                            .put("policy_risk", d.level)
                            .put("side_effect", d.sideEffect)
                            .put("requires_confirmation", d.requiresConfirmation)
                            .put("trust_level", d.trustLevel)
                            .put("policy_id", d.policyId)
                            .put("matched_rule", d.matchedRule)
                            .put("action_class", d.actionClass)
                            .put("exempted", d.exempted);
                    if (d.appRule != null && !AppGuard.RULE_ALLOW.equals(d.appRule)) {
                        o.put("app_rule", d.appRule);
                    }
                    if (d.handoffToUser) {
                        o.put("handoff_to_user", true);
                    }
                    if (d.modelRisk != null && !d.modelRisk.isEmpty()) {
                        o.put("model_risk", d.modelRisk);
                    }
                    if (d.whitelisted) {
                        o.put("whitelisted", true);
                    }
                    if (d.trustedCaller) {
                        o.put("trusted_caller", true);
                    }
                    arr.put(o);
                }
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private static TraceRecorder.Step newStep(String id, String type, String status,
                                              long actionMs, long waitMs, long verifyMs,
                                              int level, String error, int attempts) {
        TraceRecorder.Step s = new TraceRecorder.Step(id, type);
        s.actionMs = actionMs;
        s.waitMs = waitMs;
        s.verifyMs = verifyMs;
        s.verifyLevel = level;
        s.status = status;
        s.error = error;
        s.attempts = attempts;
        return s;
    }

    private static void dr2Success(TraceRecorder.Step step) {
        step.status = "SUCCESS";
    }

    private static JSONObject confirmationPayload(String taskId, String planId, AgentModels.Action a,
                                                  RiskPolicy.Decision d, String digest, String reason) {
        JSONObject p = new JSONObject();
        try {
            p.put("task_id", taskId).put("plan_id", planId)
                    .put("action_id", a.id).put("reason", reason)
                    .put("policy_risk", d.level)
                    .put("action_digest", RiskPolicy.shortDigest(digest));
        } catch (Exception ignored) {
        }
        return p;
    }

    private static JSONObject planResult(String taskId, AgentModels.ActionPlan plan,
                                         String status, JSONArray results,
                                         PerceptionProvider.Snapshot snapshot, int display,
                                         String instanceId) {
        JSONObject o = new JSONObject();
        try {
            o.put("task_id", taskId);
            o.put("task_instance_id", instanceId == null ? "" : instanceId);
            o.put("plan_id", plan.planId == null ? "" : plan.planId);
            o.put("status", status);
            o.put("final_status", status);
            o.put("display_id", display);
            if (display > 0) {
                o.put("display", display);
            }
            if (plan.basedOnStateVersion >= 0) {
                o.put("based_on_state_version", plan.basedOnStateVersion);
            }
            o.put("results", results);
            if (snapshot != null) {
                o.put("state", snapshot.toJson());
            }
            CallerContext.Caller caller = CallerContext.get();
            if (caller != null) {
                o.put("caller", caller.name);
                o.put("caller_trusted", CallerContext.isTrusted(caller));
                if (!caller.trusted && CallerContext.hasSessionTrust(caller)) {
                    o.put("session_trusted", true);
                    o.put("session_trust_remaining_ms", CallerContext.remainingSessionTrust(caller));
                }
            }
        } catch (Exception ignored) {
        }
        return o;
    }
}
