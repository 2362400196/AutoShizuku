package com.shizuku.toolbox.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.shizuku.toolbox.service.TaskIsland;

import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 设备侧风险确认（第三轮改造 P0 授权闭环）：
 * request_confirmation 动作触发通知 / 桌面悬浮确认卡片（「确认执行 / 取消」按钮），
 * 只有设备端真实点击才会放行（一次性状态迁移 PENDING → GRANTED / DENIED / EXPIRED，CAS 只接受第一次）；
 * 远程 MCP 工具（agent_confirm_task）不再能提交允许，只能查询或取消（拒绝）；
 * 超时/取消/任务取消立即结束等待并返回安全结果。
 */
public final class AgentConfirmation {

    private static final String CHANNEL_ID = "agent_confirmation";
    private static final int NOTIFICATION_ID_BASE = 3000;

    /** 一个等待中的确认请求（一次性：只有第一次状态迁移生效，后续应答返回 ALREADY_RESOLVED） */
    public static final class Pending {
        public final String taskId;
        public final String actionId;
        public final String reason;
        public final String summary;
        public final String nonce;
        public final long createdAt = System.currentTimeMillis();
        public final long timeoutMs;
        final CountDownLatch latch = new CountDownLatch(1);
        /** PENDING / GRANTED / DENIED / EXPIRED —— CAS 一次性迁移 */
        final AtomicReference<String> state = new AtomicReference<>("PENDING");
        volatile boolean granted;

        Pending(String taskId, String actionId, String reason, String summary, long timeoutMs) {
            this.taskId = taskId;
            this.actionId = actionId;
            this.reason = reason;
            this.summary = summary;
            this.timeoutMs = timeoutMs;
            this.nonce = ActionGrants.newNonce();
        }

        /** 一次性迁移 PENDING → GRANTED/DENIED；仅第一次成功（并发应答只有一个生效） */
        boolean resolve(boolean allow) {
            if (state.compareAndSet("PENDING", allow ? "GRANTED" : "DENIED")) {
                granted = allow;
                latch.countDown();
                return true;
            }
            return false;
        }

        /** PENDING → EXPIRED（超时/取消/任务结束）；不影响已决议结果 */
        boolean expire() {
            if (state.compareAndSet("PENDING", "EXPIRED")) {
                granted = false;
                latch.countDown();
                return true;
            }
            return false;
        }

        public String stateName() {
            return state.get();
        }

        public boolean isPending() {
            return "PENDING".equals(state.get());
        }
    }

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();
    private static final Map<String, Integer> NOTIF_IDS = new ConcurrentHashMap<>();
    private static final Map<String, View> OVERLAYS = new ConcurrentHashMap<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static int notifSeq = 0;

    /**
     * 弹通知并阻塞等待用户/上游应答。
     * 返回：granted / denied / timeout
     */
    public static String await(Context appContext, String taskId, String actionId,
                               String reason, String summary, long timeoutMs,
                               java.util.function.BooleanSupplier cancelled) {
        Pending p = new Pending(taskId, actionId, reason, summary, timeoutMs);
        String key = taskId + "|" + actionId;
        PENDING.put(key, p);
        // 顶部「灵动岛」胶囊：等待确认期间显示琥珀色「等待确认 · 摘要」
        try {
            TaskIsland.holdConfirm(appContext, reason, summary);
        } catch (Throwable ignored) {
        }
        try {
            notifyConfirmation(appContext, p);
            showOverlay(appContext, p);
            long deadline = System.currentTimeMillis() + timeoutMs;
            while (true) {
                if (cancelled != null && cancelled.getAsBoolean()) {
                    p.expire();
                    return "denied";
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    p.expire();
                    return "timeout";
                }
                if (p.latch.await(Math.min(remain, 500), TimeUnit.MILLISECONDS)) {
                    String st = p.stateName();
                    if ("GRANTED".equals(st)) {
                        return "granted";
                    }
                    if ("EXPIRED".equals(st)) {
                        // 任务取消/主动撤销导致过期：按超时还是拒绝区分没有意义，统一安全拒绝
                        return "denied";
                    }
                    return "denied";
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.expire();
            return "denied";
        } finally {
            p.expire();   // 仍是 PENDING 则置 EXPIRED（已决议的不受影响）
            PENDING.remove(key, p);
            dismissNotification(appContext, p);
            dismissOverlay(key);
            // 确认结束：任务仍在执行则胶囊恢复「执行中」，否则收起
            try {
                TaskIsland.releaseConfirm();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 设备端本地确认入口（第三轮改造 P0）：通知按钮 / 悬浮确认卡片点击时调用。
     * 校验 taskId + actionId + nonce，只有匹配的等待中请求会被一次性迁移；
     * 远程 MCP 工具没有任何路径能调用到 allow=true 的分支。
     * 返回：granted / denied / already_resolved / not_found
     */
    public static String respondLocal(String taskId, String actionId, boolean allow, String nonce) {
        Pending p = find(taskId, actionId);
        if (p == null) {
            return "not_found";
        }
        if (nonce == null || !nonce.equals(p.nonce)) {
            // 非本次设备端 UI 发出的凭据：拒绝，且不影响原等待项
            return "bad_nonce";
        }
        boolean first = p.resolve(allow);
        try {
            JSONObject audit = new JSONObject();
            audit.put("task_id", p.taskId).put("action_id", p.actionId)
                    .put("decision", allow ? "allow" : "deny")
                    .put("first", first)
                    .put("state", p.stateName());
            AuditLog.write("confirmation_local_ui", audit);
        } catch (Throwable ignored) {
        }
        return first ? (allow ? "granted" : "denied") : "already_resolved";
    }

    /**
     * 远程取消（agent_cancel_confirmation / agent_confirm_task(grant=false)）：
     * 远端只能取消（变为 DENIED），永远不能放行。
     */
    public static String cancelRemote(String taskId, String actionId) {
        Pending p = find(taskId, actionId);
        if (p == null) {
            return "not_found";
        }
        boolean first = p.resolve(false);
        try {
            JSONObject audit = new JSONObject();
            audit.put("task_id", p.taskId).put("action_id", p.actionId)
                    .put("first", first).put("state", p.stateName());
            AuditLog.write("confirmation_remote_cancel", audit);
        } catch (Throwable ignored) {
        }
        return first ? "denied" : "already_resolved";
    }

    /** 兼容包内旧调用（仅用于安全拒绝/过期，不放行） */
    static void denyPending(Pending p) {
        if (p != null) {
            p.resolve(false);
        }
    }

    private static Pending find(String taskId, String actionId) {
        if (taskId == null || taskId.isEmpty()) {
            return null;
        }
        if (actionId != null && !actionId.isEmpty()) {
            return PENDING.get(taskId + "|" + actionId);
        }
        // 只给 taskId：仅当该任务只有一个等待中的确认时允许（避免误放行/误取消同任务的多个不同动作）
        Pending only = null;
        int count = 0;
        for (Pending q : PENDING.values()) {
            if (q.taskId.equals(taskId)) {
                only = q;
                count++;
            }
        }
        return count == 1 ? only : null;
    }

    /** 当前是否有等待中的确认 */
    public static boolean hasPending() {
        return !PENDING.isEmpty();
    }

    public static JSONObject pendingList() {
        JSONObject o = new JSONObject();
        try {
            for (Map.Entry<String, Pending> e : PENDING.entrySet()) {
                Pending p = e.getValue();
                JSONObject item = new JSONObject();
                item.put("task_id", p.taskId);
                item.put("action_id", p.actionId);
                item.put("reason", p.reason);
                item.put("summary", p.summary);
                item.put("state", p.stateName());
                item.put("timeout_ms", p.timeoutMs);
                item.put("elapsed_ms", System.currentTimeMillis() - p.createdAt);
                o.put(e.getKey(), item);
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 任务取消时清理其所有等待中的确认（一次性置为拒绝） */
    public static void cancelAllForTask(String taskId) {
        if (taskId == null) {
            return;
        }
        for (Pending p : PENDING.values()) {
            if (p.taskId.equals(taskId)) {
                p.resolve(false);
            }
        }
    }

    /** 一键撤销全部等待中的确认（设备端设置页「撤销信任」）：一律按拒绝处理，远程无法放行 */
    public static void cancelAll() {
        for (Pending p : PENDING.values()) {
            p.resolve(false);
        }
    }

    // ------------------------------------------------------------ 通知

    private static void notifyConfirmation(Context appContext, Pending p) {
        try {
            NotificationManager nm = (NotificationManager)
                    appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            Notification.Builder b;
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        "任务风险确认", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Agent 执行高风险动作前请确认");
                nm.createNotificationChannel(ch);
                b = new Notification.Builder(appContext, CHANNEL_ID);
            } else {
                b = new Notification.Builder(appContext).setPriority(Notification.PRIORITY_HIGH);
            }
            String text = p.reason + (p.summary == null || p.summary.isEmpty()
                    ? "" : "\n" + p.summary);
            b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("确认执行：" + p.actionId)
                    .setContentText(p.reason)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setOngoing(false);
            int id = NOTIF_IDS.computeIfAbsent(p.taskId + "|" + p.actionId,
                    k -> NOTIFICATION_ID_BASE + (notifSeq++ % 500));
            try {
                Intent open = new Intent(appContext, com.shizuku.toolbox.ui.MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                b.setContentIntent(PendingIntent.getActivity(appContext, id, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            } catch (Throwable ignored) {
            }

            Intent grant = new Intent(appContext, AgentConfirmReceiver.class)
                    .setAction("com.shizuku.toolbox.agent.CONFIRM")
                    .putExtra("task_id", p.taskId)
                    .putExtra("action_id", p.actionId)
                    .putExtra("nonce", p.nonce);
            Intent deny = new Intent(appContext, AgentConfirmReceiver.class)
                    .setAction("com.shizuku.toolbox.agent.DENY")
                    .putExtra("task_id", p.taskId)
                    .putExtra("action_id", p.actionId)
                    .putExtra("nonce", p.nonce);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            android.graphics.drawable.Icon icon = android.graphics.drawable.Icon.createWithResource(
                    appContext, android.R.drawable.ic_lock_idle_lock);
            b.addAction(new Notification.Action.Builder(icon, "确认执行",
                    PendingIntent.getBroadcast(appContext, id, grant, flags)).build());
            b.addAction(new Notification.Action.Builder(icon, "取消",
                    PendingIntent.getBroadcast(appContext, id, deny, flags)).build());
            nm.notify(id, b.build());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 桌面悬浮确认卡片（HyperOS 通知栏按钮易被折叠/不弹横幅时兜底）

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    private static TextView makeButton(Context ctx, String label, int bgColor, int textColor) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(16);
        tv.setTextColor(textColor);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(ctx, 16), dp(ctx, 12), dp(ctx, 16), dp(ctx, 12));
        GradientDrawable g = new GradientDrawable();
        g.setColor(bgColor);
        g.setCornerRadius(dp(ctx, 12));
        tv.setBackground(g);
        tv.setClickable(true);
        return tv;
    }

    private static void showOverlay(Context appContext, final Pending p) {
        final Context ctx = appContext.getApplicationContext();
        final String key = p.taskId + "|" + p.actionId;
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!PENDING.containsKey(key) || OVERLAYS.containsKey(key)) {
                        return;
                    }
                    final WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                    if (wm == null) {
                        return;
                    }
                    LinearLayout card = new LinearLayout(ctx);
                    card.setOrientation(LinearLayout.VERTICAL);
                    int pad = dp(ctx, 20);
                    card.setPadding(pad, pad, pad, pad);
                    GradientDrawable bg = new GradientDrawable();
                    bg.setColor(Color.WHITE);
                    bg.setCornerRadius(dp(ctx, 20));
                    bg.setStroke(dp(ctx, 1), 0xFFDDDDDD);
                    card.setBackground(bg);
                    card.setElevation(dp(ctx, 12));

                    TextView head = new TextView(ctx);
                    head.setText("AutoShizuku · 风险确认（" + p.actionId + "）");
                    head.setTextSize(13);
                    head.setTextColor(0xFFFF7A00);
                    card.addView(head);

                    TextView reason = new TextView(ctx);
                    reason.setText(p.reason == null || p.reason.isEmpty()
                            ? "高风险动作需要你的确认" : p.reason);
                    reason.setTextSize(18);
                    reason.setTextColor(0xFF222222);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    rlp.topMargin = dp(ctx, 8);
                    card.addView(reason, rlp);

                    if (p.summary != null && !p.summary.isEmpty()) {
                        TextView sum = new TextView(ctx);
                        sum.setText(p.summary);
                        sum.setTextSize(14);
                        sum.setTextColor(0xFF666666);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        slp.topMargin = dp(ctx, 6);
                        card.addView(sum, slp);
                    }

                    final TextView count = new TextView(ctx);
                    count.setTextSize(12);
                    count.setTextColor(0xFF999999);
                    LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    clp.topMargin = dp(ctx, 10);
                    card.addView(count, clp);

                    LinearLayout row = new LinearLayout(ctx);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams rowlp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    rowlp.topMargin = dp(ctx, 14);
                    card.addView(row, rowlp);

                    TextView deny = makeButton(ctx, "取消", 0xFFF1F1F1, 0xFF444444);
                    TextView grant = makeButton(ctx, "确认执行", 0xFFFF7A00, Color.WHITE);
                    LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    b2.leftMargin = dp(ctx, 12);
                    row.addView(deny, b1);
                    row.addView(grant, b2);
                    deny.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            respondLocal(p.taskId, p.actionId, false, p.nonce);
                            dismissOverlay(key);
                        }
                    });
                    grant.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            respondLocal(p.taskId, p.actionId, true, p.nonce);
                            dismissOverlay(key);
                        }
                    });

                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.WRAP_CONTENT,
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                                    : WindowManager.LayoutParams.TYPE_PHONE,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.CENTER;
                    int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
                    lp.width = Math.min(dp(ctx, 560), (int) (screenW * 0.9));
                    wm.addView(card, lp);
                    OVERLAYS.put(key, card);

                    final Runnable tick = new Runnable() {
                        @Override
                        public void run() {
                            if (!OVERLAYS.containsKey(key)) {
                                return;
                            }
                            long left = p.timeoutMs - (System.currentTimeMillis() - p.createdAt);
                            if (left < 0) {
                                left = 0;
                            }
                            count.setText("剩余 " + ((left + 999) / 1000)
                                    + " 秒 · 超时自动拒绝（" + p.taskId + "）");
                            if (left > 0) {
                                MAIN.postDelayed(this, 500);
                            }
                        }
                    };
                    tick.run();
                } catch (Throwable ignored) {
                    OVERLAYS.remove(key);
                }
            }
        });
    }

    private static void dismissOverlay(final String key) {
        Runnable r = new Runnable() {
            @Override
            public void run() {
                View v = OVERLAYS.remove(key);
                if (v != null) {
                    try {
                        WindowManager wm = (WindowManager) v.getContext()
                                .getSystemService(Context.WINDOW_SERVICE);
                        if (wm != null) {
                            wm.removeViewImmediate(v);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            r.run();
        } else {
            MAIN.post(r);
        }
    }

    private static void dismissNotification(Context appContext, Pending p) {
        try {
            NotificationManager nm = (NotificationManager)
                    appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            Integer id = NOTIF_IDS.remove(p.taskId + "|" + p.actionId);
            if (id != null) {
                nm.cancel(id);
            }
        } catch (Throwable ignored) {
        }
    }
}
