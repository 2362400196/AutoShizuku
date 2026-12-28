package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 自适应执行策略选择层（APERT Runtime P4，纯 Java，可 JVM 单测）。
 *
 * 只是「策略选择与预算守卫」，不是四套并行执行引擎：
 * 真正的执行仍由现有 ActionDispatcher / PerceptionProvider / AgentRuntime 完成。
 *
 * 策略：
 * - native   ：系统 Intent / 已授权 API（launch_app 校验包名、press_back、key、capture_screen、wait_until 等），优先；
 * - semantic ：无障碍稳定语义（UI 首选），要求控件树可用；
 * - vision   ：控件树不可用/为空（Canvas、屏蔽无障碍等）时升级截图/OCR 坐标模式，按需触发而不是每步调用视觉模型；
 * - recovery ：页面偏离/控件丢失/后置失败/结果不确定 → 重新感知定位规划；每次恢复消耗任务级预算，
 *              预算耗尽或总 deadline 到期即拒绝并返回原因（禁止一次失败就无限切模式/无限重规划）。
 */
public final class ExecutionStrategySelector {

    public static final String NATIVE = "native";
    public static final String SEMANTIC = "semantic";
    public static final String VISION = "vision";
    public static final String RECOVERY = "recovery";

    /** 每个 task 允许的最大自动恢复次数（同一 task_id 跨重规划累计，成功/人工新 task 清零） */
    public static final int DEFAULT_MAX_RECOVERIES = 3;

    private static final int MAX_TRACKED_TASKS = 256;
    /** 合法 Android 包名：至少两段，每段字母开头、仅含字母数字下划线，禁止连续/首尾点 */
    private static final Pattern PACKAGE =
            Pattern.compile("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");

    private static final LinkedHashMap<String, Integer> RECOVERY_COUNTS =
            new LinkedHashMap<String, Integer>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
                    return size() > MAX_TRACKED_TASKS;
                }
            };

    private ExecutionStrategySelector() {
    }

    /** 策略选择上下文（由调用方从动作、感知快照与任务预算填充） */
    public static final class Context {
        public String actionType = "";
        public JSONObject args;
        /** 无障碍服务是否连接（主屏语义源可用性） */
        public boolean a11yConnected = true;
        /** 控件树是否为空/语义不可用（a11yEmpty） */
        public boolean treeEmpty = false;
        /** OCR/截图是否可用（虚拟屏或语义不足兜底成功时为 true） */
        public boolean ocrAvailable = false;
        /** 距离总 deadline 的剩余毫秒（<=0 表示已到期；Long.MAX_VALUE 表示无 deadline） */
        public long remainingMs = Long.MAX_VALUE;
        /** 动作是否有副作用（恢复/切换策略时的保护输入，不得因恢复降级确认要求） */
        public boolean sideEffect = false;
        /** 非空表示当前处于失败恢复场景：REPLAN_REQUIRED / POSTCONDITION_FAILED / PRECONDITION_FAILED / UNCERTAIN 等 */
        public String failureKind = "";
        /** 上一轮实际执行的策略（native / semantic / vision / recovery）；用于语义定位失败 → Vision 切换判定 */
        public String previousStrategy = "";
        public int recoveryCount = 0;
        public int maxRecoveries = DEFAULT_MAX_RECOVERIES;
    }

    /** 语义定位失败类 failureKind（控件未找到 / 多候选无法消歧） */
    public static boolean isLocateFailure(String failureKind) {
        return "TARGET_NOT_FOUND".equals(failureKind) || "AMBIGUOUS_MATCH".equals(failureKind);
    }

    public static final class Decision {
        public final String strategy;
        public final String reason;
        public final boolean allowed;

        public Decision(String strategy, String reason, boolean allowed) {
            this.strategy = strategy;
            this.reason = reason;
            this.allowed = allowed;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("strategy", strategy);
                o.put("reason", reason);
                o.put("allowed", allowed);
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    /** 纯函数：按动作类型 + 页面状态 + 控件可访问性选策略（不自动切模式） */
    public static Decision select(Context c) {
        if (c == null) {
            return new Decision(SEMANTIC, "上下文缺失，按语义模式默认处理", true);
        }
        String type = c.actionType == null ? "" : c.actionType;

        // 1) Recovery：明确的失败类型才进入恢复模式；受最大恢复次数与总 deadline 约束
        if (c.failureKind != null && !c.failureKind.isEmpty()) {
            int max = Math.max(0, c.maxRecoveries);
            // 1a) 语义定位失败（控件未找到/多候选）且上一策略为 semantic：按规则切换 Vision（只切一次，不无限重试语义）
            if (SEMANTIC.equals(c.previousStrategy) && isLocateFailure(c.failureKind)
                    && isUiAction(type)) {
                if (c.remainingMs <= 0) {
                    return new Decision(RECOVERY,
                            "总 deadline 已到期，停止恢复（失败类型：" + c.failureKind + "）", false);
                }
                return new Decision(VISION,
                        "语义定位失败（" + c.failureKind + "）→ 按规则切换 Vision 截图/OCR 坐标模式（不无限重试语义）",
                        true);
            }
            if (c.remainingMs <= 0) {
                return new Decision(RECOVERY,
                        "总 deadline 已到期，停止恢复（失败类型：" + c.failureKind + "）", false);
            }
            if (c.recoveryCount >= max) {
                return new Decision(RECOVERY,
                        "任务恢复次数已达上限（" + c.recoveryCount + "/" + max
                                + "），停止自动恢复并返回失败原因：" + c.failureKind, false);
            }
            return new Decision(RECOVERY,
                    "失败类型「" + c.failureKind + "」→ 重新感知定位并重新规划（第 "
                            + (c.recoveryCount + 1) + "/" + max + " 次恢复"
                            + (c.sideEffect ? "，副作用保护保持" : "") + "）", true);
        }

        // 2) Native：系统 Intent / 已授权 API 优先
        if (isNativeAction(type)) {
            if ("launch_app".equals(type)) {
                String pkg = c.args == null ? "" : c.args.optString("package", "").trim();
                if (!isValidPackage(pkg)) {
                    return new Decision(SEMANTIC,
                            "launch_app 缺少合法包名（" + pkg + "），不走系统 Intent，按语义/坐标兜底处理", true);
                }
                return new Decision(NATIVE, "系统 Intent 启动（包名校验通过：" + pkg + "）", true);
            }
            return new Decision(NATIVE, "系统 API/Intent 动作（" + type + "）", true);
        }

        // 3) Semantic：无障碍语义可用（UI 首选）
        if (isUiAction(type)) {
            if (c.a11yConnected && !c.treeEmpty) {
                return new Decision(SEMANTIC, "无障碍控件树可用，语义模式为首选", true);
            }
            // 4) Vision：控件树不可用/为空时升级截图/OCR 坐标模式
            if (c.ocrAvailable) {
                return new Decision(VISION,
                        "无障碍语义不可用（a11yConnected=" + c.a11yConnected
                                + "，treeEmpty=" + c.treeEmpty
                                + "），升级为截图/OCR 坐标模式", true);
            }
            if (isCoordinateAction(type)) {
                return new Decision(VISION,
                        "语义不可用且 OCR 不可用，使用坐标/视觉兜底（" + type + "）", true);
            }
            return new Decision(VISION,
                    "语义不可用且 OCR 不可用，尝试视觉兜底（" + type + "），可能因无法定位目标失败", true);
        }

        // 其它动作：默认语义
        return new Decision(SEMANTIC, "未归类动作，按语义模式默认处理", true);
    }

    public static boolean isNativeAction(String type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "launch_app":
            case "press_back":
            case "key":
            case "capture_screen":
            case "wait_until":
            case "request_confirmation":
            case "get_state":
                return true;
            default:
                return false;
        }
    }

    public static boolean isUiAction(String type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "click_node":
            case "long_click_node":
            case "find_node":
            case "tap":
            case "long_press":
            case "swipe":
            case "scroll":
            case "input_text":
                return true;
            default:
                return false;
        }
    }

    public static boolean isCoordinateAction(String type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "tap":
            case "long_press":
            case "swipe":
            case "scroll":
                return true;
            default:
                return false;
        }
    }

    public static boolean isValidPackage(String pkg) {
        return pkg != null && !pkg.isEmpty() && PACKAGE.matcher(pkg).matches();
    }

    // ------------------------------------------------------------ 任务级恢复预算

    /** 任务开始：初始化恢复计数（同一 task_id 跨重规划保留累计），返回累计已用次数 */
    public static synchronized int beginTask(String taskId) {
        if (taskId == null) {
            return 0;
        }
        Integer cur = RECOVERY_COUNTS.get(taskId);
        if (cur == null) {
            RECOVERY_COUNTS.put(taskId, 0);
            return 0;
        }
        return cur;
    }

    public static synchronized int recoveryCount(String taskId) {
        if (taskId == null) {
            return 0;
        }
        Integer v = RECOVERY_COUNTS.get(taskId);
        return v == null ? 0 : v;
    }

    public static synchronized int maxRecoveries(String taskId) {
        return DEFAULT_MAX_RECOVERIES;
    }

    /** 记一次恢复：返回累计恢复次数 */
    public static synchronized int recordRecovery(String taskId) {
        if (taskId == null) {
            return 0;
        }
        int v = recoveryCount(taskId) + 1;
        RECOVERY_COUNTS.put(taskId, v);
        return v;
    }

    /** 任务成功完成：清零该任务恢复预算（下次新任务/成功任务不携带旧失败计数） */
    public static synchronized void resetTask(String taskId) {
        if (taskId != null) {
            RECOVERY_COUNTS.remove(taskId);
        }
    }

    public static synchronized void clearAllForTest() {
        RECOVERY_COUNTS.clear();
    }
}
