package com.shizuku.toolbox.agent;

import android.content.Context;
import android.graphics.Bitmap;
import android.util.Base64;
import android.view.accessibility.AccessibilityNodeInfo;

import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.service.UiTreeService;
import com.shizuku.toolbox.util.ImeGuard;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * 动作分发器（ActionDispatcher）：执行单个已校验的动作。
 * 不理解自然语言、不做自由推理；统一返回 ActionResult（方案 6.1/6.2）。
 *
 * 优先级：Accessibility 结构化路径 > 手势/坐标兜底（方案附录 B）。
 */
public final class ActionDispatcher {

    public static final String S_SUCCESS = "SUCCESS";
    public static final String S_FAILED = "FAILED";
    public static final String S_TIMEOUT = "TIMEOUT";
    public static final String S_PRECONDITION_FAILED = "PRECONDITION_FAILED";
    public static final String S_TARGET_NOT_FOUND = "TARGET_NOT_FOUND";
    public static final String S_AMBIGUOUS_MATCH = "AMBIGUOUS_MATCH";
    public static final String S_PERMISSION_DENIED = "PERMISSION_DENIED";
    public static final String S_CANCELLED = "CANCELLED";
    public static final String S_NEED_CONFIRMATION = "NEED_CONFIRMATION";

    /** 动作效果核实结果（v1.24）：动作已派发但未必生效，未核实不能当成功，结果不明不重放 */
    public static final String EFFECT_CONFIRMED = "confirmed";
    public static final String EFFECT_UNCERTAIN = "uncertain";
    public static final String EFFECT_NOT_CHECKED = "not_checked";

    /** 单步执行产物：status + 附带数据 */
    public static final class DispatchResult {
        public String status = S_SUCCESS;
        public String error;
        /** 执行说明（如输入前自动把语音输入模式切回键盘并聚焦输入框） */
        public String note;
        /** 动作效果核实：confirmed（观察到预期变化/回读一致）/ uncertain（已派发但未核实到效果）/ not_checked（只读或无法核实） */
        public String effectStatus = EFFECT_NOT_CHECKED;
        public String effectDetail;
        /** APERT Runtime P1：本次动作等待是否走了无可靠事件源的降级兜底（degraded_wait） */
        public boolean degradedWait;
        public JSONObject resolvedTarget;
        public String imageBase64;        // capture_screen 时非空
        public String imageMime = "image/jpeg";
        public JSONArray candidates;      // AMBIGUOUS_MATCH 时非空
        public long durationMs;
    }

    private final Context appContext;
    private final ShellManager shell;
    private final ConditionEvaluator finder;
    /** 目标屏：0=主屏；>0=虚拟屏 displayId（input -d N / am start --display N / vdScreenshotSync） */
    private final int display;
    /** APERT Runtime P1：按 displayId 选择独立等待源（主屏无障碍事件 / 虚拟屏帧与生命周期事件） */
    private final EventWaiter.EventSource waitSource;
    /** 统一事件等待器（事件驱动；无推送能力/源不可用时低频有上限兜底并标记 degraded_wait） */
    private final EventWaiter waiter;

    public ActionDispatcher(Context appContext, ConditionEvaluator finder) {
        this(appContext, finder, 0);
    }

    public ActionDispatcher(Context appContext, ConditionEvaluator finder, int display) {
        this.appContext = appContext.getApplicationContext();
        this.shell = ShellManager.get(this.appContext);
        this.finder = finder;
        this.display = Math.max(0, display);
        this.waitSource = EventSources.forDisplay(this.display);
        this.waiter = new EventWaiter(waitSource);
    }

    /** 按屏注入前缀：主屏 input ...；虚拟屏 input -d N ... */
    private String inputCmd(String rest) {
        return display > 0 ? "input -d " + display + " " + rest : "input " + rest;
    }

    private void runInput(String rest, int timeoutSec, DispatchResult r) throws Exception {
        if (display > 0) {
            // 虚拟屏注入前临时屏蔽主屏输入法，避免键盘弹到主屏（空闲后自动恢复）
            try {
                ImeGuard.hold(appContext);
            } catch (Throwable ignored) {
            }
        }
        runShell(inputCmd(rest), timeoutSec, r);
    }

    public DispatchResult dispatch(AgentModels.Action action, BooleanSupplier cancelled) {
        long t0 = android.os.SystemClock.uptimeMillis();
        DispatchResult r = new DispatchResult();
        // 动作后以窗口/内容变化事件核实是否真的生效：
        // 主屏要求无障碍已连接；虚拟屏要求事件源可用且宿主支持帧推送（否则不做效果核实，避免误判 uncertain）
        boolean trackEffect = isEffectTracked(action.type)
                && waitSource.isAvailable()
                && (display <= 0 || waitSource.pushCapable());
        long epochBefore = trackEffect ? waitSource.currentVersion() : -1L;
        try {
            switch (action.type) {
                case "launch_app":
                    doLaunchApp(action, r);
                    break;
                case "click_node":
                    doClickNode(action, r, false);
                    break;
                case "long_click_node":
                    doClickNode(action, r, true);
                    break;
                case "find_node":
                    doFindNode(action, r);
                    break;
                case "input_text":
                    doInputText(action, r);
                    break;
                case "scroll":
                    doScroll(action, r);
                    break;
                case "tap":
                    doTap(action, r);
                    break;
                case "swipe":
                    doSwipe(action, r);
                    break;
                case "press_back":
                    runInput("keyevent 4", 10, r);
                    break;
                case "capture_screen":
                    doCaptureScreen(action, r);
                    break;
                case "wait_until":
                    doWait(action, r);
                    break;
                case "request_confirmation":
                    // 第一阶段：除非计划级 confirmed=true，否则返回 NEED_CONFIRMATION 并停止计划
                    if (action.argBool("_confirmed_inline", false)) {
                        r.status = S_SUCCESS;
                    } else {
                        r.status = S_NEED_CONFIRMATION;
                        r.error = "该动作需要用户确认：" + action.argString("reason", "")
                                + (action.argString("summary", "").isEmpty()
                                ? "" : "（" + action.argString("summary", "") + "）");
                    }
                    break;
                default:
                    r.status = S_FAILED;
                    r.error = "不支持的动作类型：" + action.type;
            }
        } catch (CancelledException c) {
            r.status = S_CANCELLED;
        } catch (Throwable t) {
            r.status = S_FAILED;
            r.error = t.getMessage() == null ? t.toString() : t.getMessage();
        }
        if (cancelled.getAsBoolean() && !S_CANCELLED.equals(r.status)) {
            r.status = S_CANCELLED;
        }
        if (trackEffect && EFFECT_NOT_CHECKED.equals(r.effectStatus) && S_SUCCESS.equals(r.status)) {
            verifyEffect(action, r, epochBefore);
        }
        if (cancelled.getAsBoolean() && !S_CANCELLED.equals(r.status)) {
            r.status = S_CANCELLED;
        }
        r.durationMs = android.os.SystemClock.uptimeMillis() - t0;
        // APERT Runtime P3：动作派发后失效感知分层缓存——界面动作失效语义层，
        // 页面级动作（切页/点击/滑动/提交等）同时失效 OCR 层，避免改变目标页后复用旧状态
        try {
            boolean submitted = "input_text".equals(action.type) && action.argBool("submit", false);
            PerceptionProvider.invalidateAfterAction(display, action.type, submitted);
        } catch (Throwable ignored) {
        }
        return r;
    }

    // ------------------------------------------------------------ 动作效果核实（v1.24）

    /** 会改变应用状态、值得在派发后核实效果的动作类型 */
    private static boolean isEffectTracked(String type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "launch_app":
            case "click_node":
            case "long_click_node":
            case "input_text":
            case "scroll":
            case "tap":
            case "swipe":
            case "press_back":
                return true;
            default:
                return false;
        }
    }

    /**
     * 动作返回成功后的效果核实（APERT Runtime P1：事件驱动，取消统一固定 settle）：
     * - input_text 优先回读当前焦点输入框文本，与输入内容比对；
     * - 其它动作按动作类型对应超时预算等待无障碍窗口/内容变化事件（事件到达即返回，不轮询）；
     * - 观察不到变化时标记 uncertain（不判失败、不自动重放），提示上游先用 agent_get_state 核实。
     */
    private void verifyEffect(AgentModels.Action a, DispatchResult r, long epochBefore) {
        String type = a.type == null ? "" : a.type;
        // 焦点输入框回读依赖主屏无障碍服务，虚拟屏不走该分支（改用虚拟屏帧事件）
        if (display <= 0 && "input_text".equals(type) && !a.argBool("submit", false)) {
            String typed = a.argString("text", "");
            boolean changed = waitEpochChange(epochBefore, 250);
            String read = null;
            try {
                read = UiTreeService.focusedInputText(500);
            } catch (Throwable ignored) {
            }
            if (read != null && !read.isEmpty()
                    && (read.equals(typed) || read.contains(typed) || typed.contains(read))) {
                r.effectStatus = EFFECT_CONFIRMED;
                r.effectDetail = "回读输入框文本与输入内容一致";
                return;
            }
            if (read != null && !read.isEmpty()) {
                r.effectStatus = EFFECT_UNCERTAIN;
                // 不回显回读/输入文本原文（可能被写入动作结果、Trace 与审计）：只给长度与摘要
                r.effectDetail = "输入后回读输入框内容不一致（回读 " + read.length() + " 字 "
                        + PrivacySanitizer.shortHash(read) + "，输入 " + typed.length() + " 字 "
                        + PrivacySanitizer.shortHash(typed) + "）";
                return;
            }
            if (changed) {
                r.effectStatus = EFFECT_CONFIRMED;
                r.effectDetail = "输入后观察到窗口/内容变化";
                return;
            }
            r.effectStatus = EFFECT_UNCERTAIN;
            r.effectDetail = "动作返回成功，但未能回读输入框内容，也未观察到窗口/内容变化；可能已输入，也可能未生效";
            return;
        }
        int settleMs = effectWaitMs(type);
        boolean changed = waitEpochChange(epochBefore, settleMs);
        if (changed) {
            r.effectStatus = EFFECT_CONFIRMED;
            r.effectDetail = "动作后观察到窗口/内容变化";
            return;
        }
        r.effectStatus = EFFECT_UNCERTAIN;
        r.effectDetail = "动作返回成功，但 " + settleMs + "ms 内未观察到窗口/内容变化：可能已生效但无界面变化，"
                + "也可能未生效；请先用 agent_get_state 核实，不要直接重放（避免重复发送/支付）";
    }

    /** 按动作类型给出效果等待预算（事件到达即返回；超时仅表示未观察到变化） */
    private static int effectWaitMs(String type) {
        if ("launch_app".equals(type)) {
            return 1500;
        }
        if ("press_back".equals(type) || "scroll".equals(type) || "swipe".equals(type)) {
            return 600;
        }
        return 800;
    }

    /**
     * 等待状态变化事件（事件驱动，不再轮询 epoch）：
     * 主屏读无障碍事件源版本（=stateEpoch），虚拟屏读 VirtualDisplayEventSource 独立版本，
     * 两者绝不混用同一个 stateEpoch。超时返回 false；取消提前结束。
     */
    private boolean waitEpochChange(long epochBefore, int timeoutMs) {
        if (epochBefore < 0 || !waitSource.isAvailable()) {
            return false;
        }
        EventWaiter.WaitResult wr = waiter.await(
                () -> waitSource.currentVersion() != epochBefore,
                EventWaiter.EventFilter.ALL,
                Math.max(0, timeoutMs),
                currentToken());
        return wr.status == EventWaiter.Status.SATISFIED;
    }

    /** 可被取消/事件提前唤醒的短等待（替代盲睡；事件到达或超时即返回） */
    private void settleAfterChange(long maxMs) throws CancelledException {
        if (display <= 0 && !UiTreeService.isConnected()) {
            sleepCancellable(maxMs);
        } else {
            final EventWaiter.EventSource src = waitSource;
            final long ep = src.currentVersion();
            waiter.await(
                    () -> src.currentVersion() != ep || isCancelled(),
                    EventWaiter.EventFilter.ALL,
                    Math.max(0L, maxMs),
                    currentToken());
        }
        if (isCancelled()) {
            throw new CancelledException();
        }
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    // ------------------------------------------------------------ 各动作实现

    private void doLaunchApp(AgentModels.Action a, DispatchResult r) throws Exception {
        String pkg = a.argString("package", "");
        String app = a.argString("app", "");
        if (pkg.isEmpty()) {
            android.content.pm.PackageManager pm = appContext.getPackageManager();
            String lowered = app.toLowerCase(java.util.Locale.ROOT);
            android.content.pm.ApplicationInfo best = null;
            for (android.content.pm.ApplicationInfo ai : pm.getInstalledApplications(0)) {
                CharSequence cs = ai.loadLabel(pm);
                String label = cs == null ? "" : cs.toString();
                if (ai.packageName.equalsIgnoreCase(app) || label.equalsIgnoreCase(app)) {
                    best = ai;
                    break;
                }
                if (best == null && (label.toLowerCase(java.util.Locale.ROOT).contains(lowered)
                        || ai.packageName.toLowerCase(java.util.Locale.ROOT).contains(lowered))) {
                    best = ai;
                }
            }
            if (best == null) {
                r.status = S_FAILED;
                r.error = "未找到应用：" + app;
                return;
            }
            pkg = best.packageName;
            r.resolvedTarget = new JSONObject().put("package", pkg);
        }
        // force_stop：先强杀目标应用再启动，保证冷启动落到确定的初始页面。
        // 热启动会停留在上次页面（如用户主页/搜索页），后续前置等待可能误判或失败。
        if (a.argBool("force_stop", false)) {
            runShell("am force-stop " + pkg, 10, r);
            settleAfterChange(600);
        }
        if (display > 0) {
            String comp = resolveLauncherComponent(pkg, r);
            if (comp == null) return;
            String out = runShell("am start --display " + display + " -n " + comp
                    + " -f 0x10200000", 15, r);
            String lower = out.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("error") || lower.contains("exception")) {
                r.status = S_FAILED;
                r.error = "无法在虚拟屏启动 " + pkg + "：" + outputSnippet(out);
                return;
            }
            r.resolvedTarget = new JSONObject().put("package", pkg)
                    .put("component", comp).put("display", display);
            return;
        }
        String out = runShell("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1", 12, r);
        if (out.contains("No activities found") || out.contains("monkey aborted")) {
            r.status = S_FAILED;
            r.error = "无法启动 " + pkg + "：没有可用入口 Activity";
        }
    }

    /** 虚拟屏启动需要显式入口组件（am start --display N -n pkg/act） */
    private String resolveLauncherComponent(String pkg, DispatchResult r) throws Exception {
        String out = runShell("cmd package resolve-activity --brief -a android.intent.action.MAIN "
                + "-c android.intent.category.LAUNCHER " + pkg, 12, r);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([A-Za-z0-9._]+/[A-Za-z0-9._$]+)").matcher(out);
        String comp = null;
        while (m.find()) {
            comp = m.group(1);
        }
        if (comp == null) {
            r.status = S_FAILED;
            r.error = "找不到应用入口 Activity：" + pkg + "（" + outputSnippet(out) + "）";
        }
        return comp;
    }

    private static String outputSnippet(String out) {
        if (out == null) return "";
        String s = out.replace('\n', ' ').trim();
        return s.length() > 200 ? s.substring(0, 200) + "…" : s;
    }

    private void doClickNode(AgentModels.Action a, DispatchResult r, boolean longClick) throws Exception {
        ConditionEvaluator.FindResult f = finder.find(a.selector);
        try {
            if (!f.found) {
                r.status = S_TARGET_NOT_FOUND;
                r.error = f.detail;
                return;
            }
            if (!f.candidates.isEmpty() && a.selector.index < 0 && f.candidates.size() > 1) {
                r.status = S_AMBIGUOUS_MATCH;
                r.error = f.detail;
                r.candidates = new org.json.JSONArray();
                for (JSONObject c : f.candidates) r.candidates.put(c);
                return;
            }
            r.resolvedTarget = f.candidates.isEmpty() ? null : f.candidates.get(0);
            AccessibilityNodeInfo node = f.matches.get(a.selector.index >= 0
                    ? Math.min(a.selector.index, f.matches.size() - 1) : 0);
            // tap_offset_x/y：相对节点中心的坐标偏移点击。设置后强制走坐标注入，
            // 用于"锁定不可点文本节点所在行、点行内其他区域"的场景
            //（如抖音用户列表：以"抖音号：xxx"锁定行，偏移点行左侧进主页）。
            boolean hasOffset = a.args.has("tap_offset_x") || a.args.has("tap_offset_y");
            boolean clicked = false;
            if (!hasOffset && !longClick && node.isClickable()) {
                clicked = safePerform(node, AccessibilityNodeInfo.ACTION_CLICK);
            }
            if (!hasOffset && longClick && node.isLongClickable()) {
                clicked = safePerform(node, AccessibilityNodeInfo.ACTION_LONG_CLICK);
            }
            if (!clicked) {
                // 无障碍点击不被接受 / 指定偏移 → 坐标兜底
                if (r.resolvedTarget == null) {
                    r.status = S_TARGET_NOT_FOUND;
                    r.error = "节点边界不可用";
                    return;
                }
                int cx = r.resolvedTarget.optInt("center_x", -1);
                int cy = r.resolvedTarget.optInt("center_y", -1);
                if (cx < 0 || cy < 0) {
                    r.status = S_FAILED;
                    r.error = "节点中心坐标缺失，无法兜底点击";
                    return;
                }
                if (hasOffset) {
                    cx += a.argInt("tap_offset_x", 0);
                    cy += a.argInt("tap_offset_y", 0);
                }
                if (longClick) {
                    int dur = a.argInt("duration_ms", 800);
                    runInput("swipe " + cx + " " + cy + " " + cx + " " + cy + " " + dur, 10, r);
                } else {
                    runInput("tap " + cx + " " + cy, 10, r);
                }
                r.error = null;
            }
        } finally {
            f.recycleAll();
        }
    }

    private void doFindNode(AgentModels.Action a, DispatchResult r) {
        ConditionEvaluator.FindResult f = finder.find(a.selector);
        try {
            if (!f.found) {
                r.status = S_TARGET_NOT_FOUND;
                r.error = f.detail;
                return;
            }
            r.resolvedTarget = f.candidates.isEmpty() ? null : f.candidates.get(0);
            if (f.candidates.size() > 1 && a.selector.index < 0) {
                r.candidates = new org.json.JSONArray();
                for (JSONObject c : f.candidates) r.candidates.put(c);
            }
        } finally {
            f.recycleAll();
        }
    }

    private void doInputText(AgentModels.Action a, DispatchResult r) throws Exception {
        String text = a.argString("text", "");
        boolean submit = a.argBool("submit", false);
        // 可选：先点目标输入框
        if (a.selector != null) {
            ConditionEvaluator.FindResult f = finder.find(a.selector);
            try {
                if (!f.found) {
                    r.status = S_TARGET_NOT_FOUND;
                    r.error = "目标输入框未找到：" + f.detail;
                    return;
                }
                r.resolvedTarget = f.candidates.isEmpty() ? null : f.candidates.get(0);
                JSONObject t = r.resolvedTarget;
                runInput("tap " + t.optInt("center_x", 0) + " " + t.optInt("center_y", 0), 10, r);
                settleAfterChange(350);
            } finally {
                f.recycleAll();
            }
        }
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch > 0x7E || (ch < 0x20 && ch != '\t')) {
                ascii = false;
                break;
            }
        }
        // 文本输入前预检：输入框若停留在语音输入模式（如微信「按住 说话」：点输入框不弹键盘、文字静默丢失），
        // 自动点击左侧键盘切换按钮并聚焦输入框；切不回来则明确失败，而不是假装输入成功
        VoiceInputSwitcher.Result sw = VoiceInputSwitcher.ensureKeyboardMode(appContext, shell, display);
        if (sw.detected && !sw.switched) {
            r.status = S_PRECONDITION_FAILED;
            r.error = sw.message;
            return;
        }
        if (sw.message != null && !sw.message.isEmpty()) {
            r.note = sw.message;
        }
        if (ascii) {
            runInput("text '" + text.replace("'", "'\\''").replace(" ", "%s") + "'", 15, r);
        } else {
            // 非 ASCII（中文等）：写剪贴板 + 粘贴键（与 text_input 工具同通道）
            runShell("am broadcast -n com.shizuku.toolbox/.service.ClipboardSetter --es text '"
                    + text.replace("'", "'\\''") + "'", 15, r);
            runInput("keyevent 279", 15, r);
        }
        if (submit) {
            sleepCancellable(120);
            runInput("keyevent 66", 10, r);
        }
    }

    private void doScroll(AgentModels.Action a, DispatchResult r) throws Exception {
        String dir = a.argString("direction", "down").toLowerCase();
        int dist = Math.max(200, Math.min(2000, a.argInt("distance_px", 600)));
        int dur = Math.max(80, Math.min(2000, a.argInt("duration_ms", 300)));
        int cx = -1, cy = -1;
        if (a.selector != null) {
            ConditionEvaluator.FindResult f = finder.find(a.selector);
            try {
                if (f.found && !f.candidates.isEmpty()) {
                    JSONObject t = f.candidates.get(0);
                    cx = t.optInt("center_x", -1);
                    cy = t.optInt("center_y", -1);
                } else if (display > 0) {
                    r.status = S_TARGET_NOT_FOUND;
                    r.error = f.detail;
                    return;
                }
            } finally {
                f.recycleAll();
            }
        }
        if (cx < 0 || cy < 0) {
            android.graphics.Point p = screenSize();
            cx = p.x / 2;
            cy = p.y / 2;
        }
        int dx = 0, dy = 0;
        switch (dir) {
            case "up": dy = -dist; break;    // 内容上移 = 列表上滑查看上方
            case "down": dy = dist; break;
            case "left": dx = -dist; break;
            case "right": dx = dist; break;
            default:
                r.status = S_FAILED;
                r.error = "未知滚动方向：" + dir;
                return;
        }
        // down = 手指向上滑（内容向下走）；up = 手指向下滑
        int x1 = cx - dx / 2, y1 = cy - dy / 2;
        int x2 = cx + dx / 2, y2 = cy + dy / 2;
        if ("down".equals(dir)) {
            y1 = cy + dist / 2;
            y2 = cy - dist / 2;
        } else if ("up".equals(dir)) {
            y1 = cy - dist / 2;
            y2 = cy + dist / 2;
        }
        runInput("swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + dur, 12, r);
    }

    private void doTap(AgentModels.Action a, DispatchResult r) throws Exception {
        int x = a.argInt("x", -1);
        int y = a.argInt("y", -1);
        if (x < 0 || y < 0) {
            r.status = S_FAILED;
            r.error = "tap 需要有效坐标";
            return;
        }
        // 无障碍优先（v1.24）：主屏无障碍已连接时，先尝试对坐标处的可点击节点直接 performAction，
        // 不依赖 input 注入（省一次 shell 往返）；坐标处没有可点击节点或无障碍拒绝时回退 input tap。
        if (display <= 0 && UiTreeService.isConnected()) {
            boolean ok = false;
            try {
                ok = UiTreeService.clickAt(x, y, false, 800);
            } catch (Throwable ignored) {
            }
            if (ok) {
                r.note = (r.note == null || r.note.isEmpty() ? "" : r.note + "；")
                        + "已通过无障碍节点点击派发（坐标 " + x + "," + y + "）";
                return;
            }
        }
        runInput("tap " + x + " " + y, 10, r);
    }

    private void doSwipe(AgentModels.Action a, DispatchResult r) throws Exception {
        int x1 = a.argInt("x1", -1), y1 = a.argInt("y1", -1);
        int x2 = a.argInt("x2", -1), y2 = a.argInt("y2", -1);
        if (x1 < 0 || y1 < 0 || x2 < 0 || y2 < 0) {
            r.status = S_FAILED;
            r.error = "swipe 需要完整起止坐标";
            return;
        }
        int dur = Math.max(50, Math.min(5000, a.argInt("duration_ms", 300)));
        runInput("swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + dur, 12, r);
    }

    private void doCaptureScreen(AgentModels.Action a, DispatchResult r) throws Exception {
        int quality = Math.max(1, Math.min(100, a.argInt("quality", 60)));
        int maxWidth = Math.max(0, Math.min(10000, a.argInt("maxWidth", 720)));
        final Bitmap b;
        if (display > 0) {
            Bitmap vd;
            try {
                vd = shell.vdScreenshotSync();
            } catch (Exception e) {
                r.status = S_FAILED;
                r.error = "虚拟屏截屏失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
                return;
            }
            if (vd == null) {
                r.status = S_FAILED;
                r.error = "虚拟屏暂无画面（虚拟屏未创建或还没有出帧）";
                return;
            }
            b = vd;
        } else {
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Bitmap> bmp = new AtomicReference<>();
            final AtomicReference<String> err = new AtomicReference<>();
            shell.screenshot((bitmap, error) -> {
                bmp.set(bitmap);
                err.set(error);
                latch.countDown();
            });
            if (!latch.await(20, TimeUnit.SECONDS)) {
                r.status = S_FAILED;
                r.error = "截屏超时";
                return;
            }
            Bitmap bm = bmp.get();
            if (bm == null) {
                r.status = S_FAILED;
                r.error = "截屏失败：" + (err.get() == null ? "未知错误" : err.get());
                return;
            }
            b = bm;
        }
        Bitmap out = b;
        try {
            if (maxWidth > 0 && b.getWidth() > maxWidth) {
                int h = Math.max(1, Math.round(b.getHeight() * (maxWidth / (float) b.getWidth())));
                out = Bitmap.createScaledBitmap(b, maxWidth, h, true);
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(256 * 1024);
            out.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            r.imageBase64 = Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
            r.imageMime = "image/jpeg";
        } finally {
            if (out != b) out.recycle();
            b.recycle();
        }
    }

    private void doWait(AgentModels.Action a, DispatchResult r) throws Exception {
        JSONObject cond = a.args.optJSONObject("condition");
        AgentModels.Condition c;
        try {
            c = AgentModels.parseCondition(cond);
        } catch (AgentModels.ProtocolException e) {
            r.status = S_FAILED;
            r.error = e.getMessage();
            return;
        }
        int timeout = Math.max(300, Math.min(60_000, a.argInt("timeout_ms", 5000)));
        // poll_interval_ms 仅作为「事件源不可用时」的低频兜底间隔（事件可用时完全事件驱动）
        int poll = Math.max(80, Math.min(1000, a.argInt("poll_interval_ms", 250)));
        final ConditionEvaluator.MatchResult[] last = {null};
        EventWaiter.WaitResult wr = waiter.await(() -> {
            ConditionEvaluator.MatchResult m = finder.evaluate(c);
            last[0] = m;
            return m.success;
        }, EventWaiter.EventFilter.ALL, timeout, currentToken(), poll);
        if (wr.degradedWait) {
            r.degradedWait = true;
            r.note = (r.note == null || r.note.isEmpty() ? "" : r.note + "；")
                    + "degraded_wait=true（事件源不可用或无推送能力，已降级低频有上限兜底）";
        }
        if (wr.status == EventWaiter.Status.SATISFIED) {
            r.status = S_SUCCESS;
            return;
        }
        if (wr.status == EventWaiter.Status.CANCELLED) {
            throw new CancelledException();
        }
        if (wr.status == EventWaiter.Status.INTERRUPTED) {
            Thread.currentThread().interrupt();
        }
        String detail = last[0] == null ? "未知" : last[0].detail;
        if (wr.status == EventWaiter.Status.SOURCE_UNAVAILABLE) {
            // 监听源不可用（服务断开/虚拟屏宿主断连）：显式失败，不得静默当作超时或成功
            r.status = S_FAILED;
            r.error = "等待条件失败（SOURCE_UNAVAILABLE）：监听源不可用，无法确认条件；" + detail;
            return;
        }
        r.status = S_TIMEOUT;
        r.error = "等待条件超时（" + timeout + "ms）：" + detail;
    }

    /** 可取消的短等待（保留必要节拍，取消时立即结束） */
    private void sleepCancellable(long ms) throws CancelledException {
        long deadline = android.os.SystemClock.uptimeMillis() + Math.max(0L, ms);
        while (true) {
            if (isCancelled()) {
                throw new CancelledException();
            }
            long remain = deadline - android.os.SystemClock.uptimeMillis();
            if (remain <= 0) {
                return;
            }
            try {
                Thread.sleep(Math.min(20L, remain));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new CancelledException();
            }
        }
    }

    // ------------------------------------------------------------ Shell 基础

    private String runShell(String command, int timeoutSec, DispatchResult r) throws Exception {
        if (!ShizukuState.isReady()) {
            r.status = S_PERMISSION_DENIED;
            r.error = "Shizuku 服务未运行或未授权";
            throw new CancelledException();
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<ShellManager.ExecResult> ref = new AtomicReference<>();
        shell.exec(command, timeoutSec, result -> {
            ref.set(result);
            latch.countDown();
        });
        if (!latch.await(timeoutSec + 6L, TimeUnit.SECONDS)) {
            r.status = S_TIMEOUT;
            r.error = "命令执行超时：" + command;
            throw new CancelledException();
        }
        ShellManager.ExecResult res = ref.get();
        if (res == null || !res.ok) {
            r.status = S_FAILED;
            r.error = res == null ? "无返回结果"
                    : (res.output == null || res.output.trim().isEmpty()
                    ? "命令失败，退出码 " + res.exitCode
                    : res.output.trim().length() > 200
                    ? res.output.trim().substring(0, 200) : res.output.trim());
            throw new CancelledException();
        }
        return res.output == null ? "" : res.output.trim();
    }

    private android.graphics.Point screenSize() {
        if (display > 0) {
            try {
                JSONObject st = new JSONObject(shell.vdStatusSync());
                int w = st.optInt("width", 0);
                int h = st.optInt("height", 0);
                if (st.optBoolean("active", false) && w > 0 && h > 0) {
                    return new android.graphics.Point(w, h);
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager)
                    appContext.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            android.graphics.Point p = new android.graphics.Point();
            d.getRealSize(p);
            if (p.x > 0 && p.y > 0) return p;
        } catch (Throwable ignored) {
        }
        return new android.graphics.Point(1080, 2340);
    }

    private boolean safePerform(AccessibilityNodeInfo node, int action) {
        try {
            return node.performAction(action);
        } catch (Throwable t) {
            return false;
        }
    }

    private volatile BooleanSupplier cancelHook;
    /** APERT Runtime P1：可选主动唤醒取消令牌（设置后等待不再依赖 legacy 取消重检切片） */
    private volatile EventWaiter.CancellationToken cancellationToken;

    public void setCancelHook(BooleanSupplier hook) {
        this.cancelHook = hook;
    }

    /** 设置主动唤醒取消令牌（Signal）；未设置时退回 cancelHook 旧式 lambda 令牌 */
    public void setCancellation(EventWaiter.CancellationToken token) {
        this.cancellationToken = token;
    }

    private EventWaiter.CancellationToken currentToken() {
        EventWaiter.CancellationToken t = cancellationToken;
        if (t != null) {
            return t;
        }
        return () -> isCancelled();
    }

    private boolean isCancelled() {
        BooleanSupplier h = cancelHook;
        return h != null && h.getAsBoolean();
    }

    static final class CancelledException extends Exception {
        CancelledException() {
            super("cancelled");
        }
    }
}
