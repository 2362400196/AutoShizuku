package com.shizuku.toolbox.service;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.shizuku.toolbox.mcp.McpConfig;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 任务「灵动岛」顶部胶囊（本应用自绘悬浮窗，不依赖 Service 生命周期；并非小米超级岛/焦点通知）：
 * 贴在屏幕顶部正中、状态栏正下方 6dp（无障碍悬浮层用 FLAG_LAYOUT_IN_SCREEN + fitInsetsTypes(0) 从屏幕顶定位，
 * 避开状态栏时间/信号/电量图标，不与它们重叠），以 iOS 灵动岛风格的黑色圆角胶囊实时显示当前正在做的事——
 *  - 执行中：蓝色呼吸点 + 「正在执行 2/5」+ 当前动作描述；
 *  - 等待确认：琥珀色点 + 「等待确认」+ 确认摘要（计划 request_confirmation / 动作级确认 / 直接动作拦截均在此显示）；
 *  - 完成/失败/取消：绿/红/灰点显示结果，约 3.6 秒后自动收起；
 *  - 点击胶囊可展开/收起任务目标与提示。
 *
 * 设计要点：
 *  - 纯程序化 View + WindowManager.addView(TYPE_APPLICATION_OVERLAY)，需悬浮窗权限；
 *  - 带 FLAG_SECURE：系统截屏（screencap / 屏幕 OCR / 投屏）不会包含胶囊，不遮挡识别、不污染预览；
 *  - 设置页开关默认开启（McpConfig.isTaskIslandEnabled）；关闭或无悬浮窗权限时所有调用静默忽略；
 *  - 所有状态与视图操作都在主线程 Handler 串行执行，可从任意线程调用静态方法。
 */
public final class TaskIsland {

    private static final String TAG = "TaskIsland";
    private static final long RESULT_LINGER_MS = 3600L;
    private static final String BG_COLOR = "F2141418";
    private static final String STROKE_COLOR = "33FFFFFF";
    private static final int COLOR_RUNNING = 0xFF4F8CFF;
    private static final int COLOR_CONFIRM = 0xFFFFB300;
    private static final int COLOR_SUCCESS = 0xFF34C759;
    private static final int COLOR_FAIL = 0xFFFF453A;
    private static final int COLOR_CANCEL = 0xFF9AA0A8;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Pattern SUMMARY_TEXT = Pattern.compile(
            "(?:text|text_contains|content_description|desc)=\"([^\"]{1,16})\"");

    private static Context app;
    private static WindowManager wm;
    private static LinearLayout root;
    private static View dot;
    private static TextView tvTitle;
    private static TextView tvDetail;
    private static LinearLayout extraBox;
    private static TextView tvGoal;
    private static TextView tvTip;
    private static boolean attached;
    private static boolean expanded;
    private static ObjectAnimator pulse;
    private static Runnable autoHide;

    // ---- 状态机（仅主线程访问）
    private static String phase = "idle";   // idle | running | confirm | result
    private static boolean taskActive;
    private static boolean confirmHeld;
    private static String goalText = "";
    private static String stepDesc = "";
    private static String confirmTitle = "";
    private static String confirmDetail = "";
    private static String resultTitle = "";
    private static String resultDetail = "";
    private static String resultGoal = "";
    private static int stepIndex = 0;
    private static int stepTotal = 0;
    private static long startedAt = 0;

    private TaskIsland() {
    }

    // ------------------------------------------------------------ 对外 API

    /** 计划开始执行（taskRegistered 之后调用） */
    public static void taskStart(Context ctx, String goal, int totalSteps) {
        final Context c = ctx == null ? null : ctx.getApplicationContext();
        if (c == null || !enabled(c)) {
            return;
        }
        runOnMain(() -> {
            app = c;
            cancelAutoHide();
            taskActive = true;
            confirmHeld = false;
            phase = "running";
            goalText = clip(goal == null ? "" : goal.trim(), 46);
            stepIndex = 0;
            stepTotal = Math.max(1, totalSteps);
            stepDesc = "准备执行";
            startedAt = SystemClock.uptimeMillis();
            ensureAttached();
            render();
        });
    }

    /** 进入某一步（动作循环内每次 touchTask 之后调用） */
    public static void taskStep(Context ctx, int index, int total, String type, String summary) {
        final Context c = ctx == null ? null : ctx.getApplicationContext();
        if (c == null) {
            return;
        }
        runOnMain(() -> {
            if (!taskActive) {
                return;
            }
            app = c;
            stepIndex = Math.max(1, index);
            if (total > 0) {
                stepTotal = total;
            }
            stepDesc = actionDesc(type, summary);
            if (!confirmHeld) {
                phase = "running";
            }
            render();
        });
    }

    /** 等待用户确认（request_confirmation / 动作级确认 / 直接动作安全拦截），期间胶囊变为琥珀色「等待确认」 */
    public static void holdConfirm(Context ctx, String title, String detail) {
        final Context c = ctx == null ? app : ctx.getApplicationContext();
        if (c == null || !enabled(c)) {
            return;
        }
        runOnMain(() -> {
            app = c;
            cancelAutoHide();
            confirmHeld = true;
            confirmTitle = clip(title == null ? "" : title.trim(), 18);
            confirmDetail = clip(detail == null ? "" : detail.trim(), 22);
            phase = "confirm";
            ensureAttached();
            render();
        });
    }

    /** 确认已结束（已应答/超时/取消）：有任务在跑则恢复「执行中」，否则立即收起 */
    public static void releaseConfirm() {
        runOnMain(() -> {
            confirmHeld = false;
            if (phase.equals("confirm")) {
                if (taskActive) {
                    phase = "running";
                    render();
                } else {
                    hideNow();
                }
            }
        });
    }

    /** 计划结束：显示结果胶囊，片刻后自动收起 */
    public static void taskEnd(Context ctx, String status, long elapsedMs, String error) {
        final Context c = ctx == null ? app : ctx.getApplicationContext();
        if (c == null || (app == null && !attached)) {
            return;
        }
        runOnMain(() -> {
            if (app == null) {
                return;
            }
            taskActive = false;
            confirmHeld = false;
            phase = "result";
            expanded = false;
            resultGoal = goalText;
            boolean ok = "SUCCESS".equals(status);
            resultTitle = ok ? "任务完成" : statusTitle(status);
            String d = "耗时 " + fmtElapsed(elapsedMs);
            if (!ok && error != null && !error.trim().isEmpty()) {
                d = clip(error.trim().replace('\n', ' '), 18) + " · " + d;
            }
            resultDetail = d;
            render();
            cancelAutoHide();
            autoHide = () -> {
                if ("result".equals(phase)) {
                    hideNow();
                }
            };
            MAIN.postDelayed(autoHide, RESULT_LINGER_MS);
        });
    }

    /** 立即关闭胶囊（用户在设置里关闭开关等场景） */
    public static void dismiss() {
        runOnMain(() -> {
            cancelAutoHide();
            taskActive = false;
            confirmHeld = false;
            hideNow();
        });
    }

    // ------------------------------------------------------------ 内部实现

    private static boolean enabled(Context ctx) {
        try {
            // 无障碍在线时用无障碍悬浮窗（可贴状态栏/挖孔区，无需悬浮窗权限）；否则退回普通应用悬浮窗（需悬浮窗权限）
            return McpConfig.isTaskIslandEnabled(ctx)
                    && (UiTreeService.isConnected() || Settings.canDrawOverlays(ctx));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        } else {
            MAIN.post(() -> {
                try {
                    r.run();
                } catch (Throwable ignored) {
                }
            });
        }
    }

    private static void cancelAutoHide() {
        if (autoHide != null) {
            MAIN.removeCallbacks(autoHide);
            autoHide = null;
        }
    }

    private static int dp(float v) {
        if (app == null) {
            return (int) v;
        }
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                app.getResources().getDisplayMetrics()));
    }

    private static void ensureAttached() {
        try {
            if (attached && root != null && root.isAttachedToWindow()) {
                return;
            }
            if (app == null) {
                return;
            }
            // 旧窗口已失效（例如无障碍服务断连导致无障碍悬浮窗被系统移除）→ 清理后重建
            if (root != null) {
                try {
                    if (attached && wm != null) {
                        wm.removeView(root);
                    }
                } catch (Throwable ignored) {
                }
            }
            attached = false;
            root = null;
            buildViews();
            if (addOverlay(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)) {
                attached = true;
                return;
            }
            // 无障碍未连接：退回普通应用悬浮窗（会被系统排到状态栏下方，y 相对状态栏底边）
            if (!Settings.canDrawOverlays(app)) {
                root = null;
                return;
            }
            if (addOverlay(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)) {
                attached = true;
            } else {
                root = null;
            }
        } catch (Throwable t) {
            attached = false;
            root = null;
        }
    }

    /**
     * 挂载胶囊窗口。无障碍悬浮窗（TYPE_ACCESSIBILITY_OVERLAY）位于状态栏 / 通知栏之上，
     * 可以像系统灵动岛一样贴在屏幕顶部正中（覆盖挖孔区）；普通应用悬浮窗只能落在状态栏下方。
     */
    private static boolean addOverlay(int type) {
        try {
            boolean a11y = type == WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
            WindowManager useWm;
            if (a11y) {
                UiTreeService svc = UiTreeService.connectedInstance();
                if (svc == null) {
                    return false;
                }
                useWm = (WindowManager) svc.getSystemService(Context.WINDOW_SERVICE);
            } else {
                useWm = (WindowManager) app.getSystemService(Context.WINDOW_SERVICE);
            }
            if (useWm == null || root == null) {
                return false;
            }
            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    // 系统截屏/投屏不包含胶囊：不影响屏幕 OCR、capture_screen 与实时推流画面
                    | WindowManager.LayoutParams.FLAG_SECURE;
            if (a11y) {
                flags |= WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN;
            }
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    flags,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            if (a11y) {
                if (Build.VERSION.SDK_INT >= 30) {
                    // 不按状态栏/挖孔/IME 内边距挪动窗口，贴合屏幕顶部（系统 0~152px 状态栏带）
                    lp.setFitInsetsTypes(0);
                    lp.layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
                } else if (Build.VERSION.SDK_INT >= 28) {
                    lp.layoutInDisplayCutoutMode =
                            WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                }
                // 贴在状态栏正下方 6dp（时间/信号/电量等状态栏内容由系统统一排版，
                // 第三方悬浮层放进状态栏带必然与它们重叠——要么盖住图标、要么被图标压字）
                lp.y = statusBarHeight() + dp(6);
            } else {
                // 普通应用悬浮窗的父区域从状态栏底边开始，再留 6dp 即可
                lp.y = dp(6);
            }
            useWm.addView(root, lp);
            wm = useWm;
            Log.d(TAG, "attached type=" + (a11y ? "accessibility" : "application")
                    + " y=" + lp.y + " flags=0x" + Integer.toHexString(flags));
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "addOverlay failed type=" + type + ": " + t);
            return false;
        }
    }

    private static int statusBarHeight() {
        try {
            if (app != null) {
                int id = app.getResources().getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) {
                    int px = app.getResources().getDimensionPixelSize(id);
                    if (px > 0) {
                        return px;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return dp(32);
    }

    private static GradientDrawable pillBg(boolean expanded) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(Color.parseColor("#" + BG_COLOR));
        d.setCornerRadius(dp(expanded ? 20 : 24));
        d.setStroke(Math.max(1, dp(0.8f)), Color.parseColor("#" + STROKE_COLOR));
        return d;
    }

    private static void buildViews() {
        root = new LinearLayout(app);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(14), dp(8), dp(14), dp(8));
        root.setBackground(pillBg(false));
        root.setClickable(true);
        root.setOnClickListener(v -> {
            expanded = !expanded;
            render();
        });

        LinearLayout row = new LinearLayout(app);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        dot = new View(app);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(9), dp(9));
        row.addView(dot, dotLp);

        tvTitle = new TextView(app);
        tvTitle.setTextColor(Color.WHITE);
        tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        tvTitle.setTypeface(Typeface.DEFAULT_BOLD);
        tvTitle.setSingleLine(true);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        titleLp.leftMargin = dp(8);
        row.addView(tvTitle, titleLp);

        tvDetail = new TextView(app);
        tvDetail.setTextColor(0xFFC9CED6);
        tvDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvDetail.setSingleLine(true);
        LinearLayout.LayoutParams detailLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        detailLp.leftMargin = dp(6);
        row.addView(tvDetail, detailLp);
        root.addView(row);

        extraBox = new LinearLayout(app);
        extraBox.setOrientation(LinearLayout.VERTICAL);
        extraBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        boxLp.topMargin = dp(6);
        root.addView(extraBox, boxLp);

        tvGoal = new TextView(app);
        tvGoal.setTextColor(0xFFD5DAE0);
        tvGoal.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tvGoal.setMaxLines(2);
        tvGoal.setLineSpacing(dp(1), 1f);
        extraBox.addView(tvGoal);

        tvTip = new TextView(app);
        tvTip.setTextColor(0x80FFFFFF);
        tvTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = dp(3);
        extraBox.addView(tvTip, tipLp);
    }

    private static void render() {
        if (root == null || !attached) {
            return;
        }
        try {
            int color;
            String title;
            String detail;
            boolean live;
            String extraText;
            String tipText;
            if ("confirm".equals(phase)) {
                color = COLOR_CONFIRM;
                title = "等待确认";
                detail = confirmDetail.isEmpty() ? confirmTitle : confirmDetail;
                extraText = confirmTitle.isEmpty() ? "请在本机确认后继续" : "事项：" + confirmTitle;
                tipText = "等待用户确认后自动继续 · 点胶囊收起";
                live = true;
            } else if ("running".equals(phase)) {
                color = COLOR_RUNNING;
                title = stepTotal > 0
                        ? "正在执行 " + Math.max(1, stepIndex) + "/" + stepTotal
                        : "正在执行";
                detail = stepDesc;
                extraText = goalText.isEmpty() ? "（计划未填写目标）" : "目标：" + goalText;
                tipText = "已用时 " + fmtElapsed(SystemClock.uptimeMillis() - startedAt) + " · 点胶囊收起";
                live = true;
            } else if ("result".equals(phase)) {
                color = resultTitle.equals("任务完成") ? COLOR_SUCCESS
                        : (resultTitle.contains("取消") ? COLOR_CANCEL : COLOR_FAIL);
                title = resultTitle;
                detail = resultDetail;
                extraText = resultGoal.isEmpty() ? "" : "目标：" + resultGoal;
                tipText = "点胶囊收起";
                live = false;
            } else {
                hideNow();
                return;
            }
            dot.setBackground(circle(color));
            dot.setAlpha(1f);
            tvTitle.setText(title);
            tvDetail.setText(detail == null ? "" : detail);
            Log.d(TAG, "render phase=" + phase + " title=" + title + " detail=" + detail
                    + " expanded=" + expanded);
            tvDetail.setVisibility(detail == null || detail.isEmpty() ? View.GONE : View.VISIBLE);
            boolean showExtra = expanded;
            extraBox.setVisibility(showExtra ? View.VISIBLE : View.GONE);
            if (showExtra) {
                tvGoal.setText(extraText);
                tvGoal.setVisibility(extraText.isEmpty() ? View.GONE : View.VISIBLE);
                tvTip.setText(tipText);
                root.setBackground(pillBg(true));
            } else {
                root.setBackground(pillBg(false));
            }
            if (live) {
                startPulse();
            } else {
                stopPulse();
            }
        } catch (Throwable ignored) {
        }
    }

    private static GradientDrawable circle(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        return d;
    }

    private static void startPulse() {
        try {
            if (pulse != null && pulse.isStarted()) {
                return;
            }
            stopPulse();
            pulse = ObjectAnimator.ofFloat(dot, View.ALPHA, 1f, 0.3f);
            pulse.setDuration(650);
            pulse.setRepeatCount(ValueAnimator.INFINITE);
            pulse.setRepeatMode(ValueAnimator.REVERSE);
            pulse.start();
        } catch (Throwable ignored) {
        }
    }

    private static void stopPulse() {
        try {
            if (pulse != null) {
                pulse.cancel();
                pulse = null;
            }
        } catch (Throwable ignored) {
        }
    }

    private static void hideNow() {
        Log.d(TAG, "hideNow phase=" + phase);
        stopPulse();
        cancelAutoHide();
        if (root != null) {
            try {
                if (attached && wm != null) {
                    wm.removeView(root);
                }
            } catch (Throwable ignored) {
            }
        }
        attached = false;
        root = null;
        dot = null;
        tvTitle = null;
        tvDetail = null;
        extraBox = null;
        tvGoal = null;
        tvTip = null;
        phase = "idle";
        expanded = false;
    }

    // ------------------------------------------------------------ 文案

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replace('\n', ' ').trim();
        return t.length() <= max ? t : t.substring(0, Math.max(0, max - 1)) + "…";
    }

    private static String fmtElapsed(long ms) {
        if (ms < 0) {
            return "0.0s";
        }
        if (ms < 60_000) {
            return String.format(Locale.US, "%.1fs", ms / 1000.0);
        }
        long sec = ms / 1000;
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    private static String typeLabel(String type) {
        if (type == null) {
            return "";
        }
        switch (type) {
            case "launch_app":
                return "打开应用";
            case "click_node":
                return "点击控件";
            case "long_click_node":
                return "长按控件";
            case "find_node":
                return "查找控件";
            case "input_text":
                return "输入文字";
            case "scroll":
                return "滚动";
            case "tap":
                return "点击";
            case "swipe":
                return "滑动";
            case "press_back":
                return "返回";
            case "wait_until":
                return "等待页面";
            case "capture_screen":
                return "截屏";
            case "request_confirmation":
                return "等待确认";
            default:
                return type;
        }
    }

    /** 「点击控件「网吧」」/「滑动」——取动作中文名 + 摘要里的文本目标 */
    private static String actionDesc(String type, String summary) {
        String label = typeLabel(type);
        if (summary == null) {
            return label;
        }
        Matcher m = SUMMARY_TEXT.matcher(summary);
        if (m.find()) {
            String t = clip(m.group(1), 14);
            if (!t.isEmpty()) {
                return label + "「" + t + "」";
            }
        }
        if ("launch_app".equals(type)) {
            int sp = summary.lastIndexOf(' ');
            if (sp > 0 && sp < summary.length() - 1) {
                String appName = summary.substring(sp + 1).trim();
                if (!appName.isEmpty()) {
                    return label + " " + clip(appName, 14);
                }
            }
        }
        return label;
    }

    private static String statusTitle(String status) {
        if (status == null) {
            return "执行未完成";
        }
        switch (status) {
            case "SUCCESS":
                return "任务完成";
            case "CANCELLED":
                return "任务已取消";
            case "STALE_PLAN":
                return "计划已过期";
            case "NEED_CONFIRMATION":
                return "需要确认";
            case "PRECONDITION_FAILED":
                return "前置条件未满足";
            case "POSTCONDITION_FAILED":
                return "后置条件未满足";
            case "COMPLETION_UNVERIFIED":
                return "完成条件未满足";
            case "NEEDS_USER":
                return "需你手动操作";
            case "DEVICE_BUSY":
                return "设备正忙";
            case "INVALID_PLAN":
                return "计划无效";
            default:
                return "执行失败";
        }
    }
}
