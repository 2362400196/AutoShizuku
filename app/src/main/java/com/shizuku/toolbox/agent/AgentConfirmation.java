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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 设备侧风险确认（Phase 6 完整版）：
 * request_confirmation 动作触发高优先级通知（确认 / 取消按钮），
 * 用户点按钮，或上游通过 agent_confirm_task 应答；
 * 都没有则按 timeout 拒绝并停止计划（方案第十一章：副作用动作默认确认）。
 */
public final class AgentConfirmation {

    private static final String CHANNEL_ID = "agent_confirmation";
    private static final int NOTIFICATION_ID_BASE = 3000;

    /** 一个等待中的确认请求 */
    public static final class Pending {
        public final String taskId;
        public final String actionId;
        public final String reason;
        public final String summary;
        public final long createdAt = System.currentTimeMillis();
        public final long timeoutMs;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean granted = new AtomicBoolean(false);

        Pending(String taskId, String actionId, String reason, String summary, long timeoutMs) {
            this.taskId = taskId;
            this.actionId = actionId;
            this.reason = reason;
            this.summary = summary;
            this.timeoutMs = timeoutMs;
        }

        void respond(boolean grant) {
            granted.set(grant);
            latch.countDown();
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
                    return "denied";
                }
                long remain = deadline - System.currentTimeMillis();
                if (remain <= 0) {
                    return "timeout";
                }
                if (p.latch.await(Math.min(remain, 500), TimeUnit.MILLISECONDS)) {
                    return p.granted.get() ? "granted" : "denied";
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "denied";
        } finally {
            PENDING.remove(key);
            dismissNotification(appContext, p);
            dismissOverlay(key);
            // 确认结束：任务仍在执行则胶囊恢复「执行中」，否则收起
            try {
                TaskIsland.releaseConfirm();
            } catch (Throwable ignored) {
            }
        }
    }

    /** agent_confirm_task / 通知按钮应答入口（幂等） */
    public static boolean respond(String taskId, String actionId, boolean grant) {
        Pending p = PENDING.get(taskId + "|" + actionId);
        if (p == null) {
            // 只给 taskId（上游可能不知道 actionId）：仅当该任务只有一个等待中的确认时允许，
            // 避免一个应答误放行同任务的多个不同动作
            Pending only = null;
            int count = 0;
            for (Pending q : PENDING.values()) {
                if (q.taskId.equals(taskId)) {
                    only = q;
                    count++;
                }
            }
            if (count == 1) {
                only.respond(grant);
                return true;
            }
            return false;
        }
        p.respond(grant);
        return true;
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
                item.put("timeout_ms", p.timeoutMs);
                item.put("elapsed_ms", System.currentTimeMillis() - p.createdAt);
                o.put(e.getKey(), item);
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 任务取消时清理其所有等待中的确认 */
    public static void cancelAllForTask(String taskId) {
        for (Map.Entry<String, Pending> e : PENDING.entrySet()) {
            if (e.getValue().taskId.equals(taskId)) {
                e.getValue().respond(false);
            }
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
                    .putExtra("action_id", p.actionId);
            Intent deny = new Intent(appContext, AgentConfirmReceiver.class)
                    .setAction("com.shizuku.toolbox.agent.DENY")
                    .putExtra("task_id", p.taskId)
                    .putExtra("action_id", p.actionId);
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
                            AgentConfirmation.respond(p.taskId, p.actionId, false);
                            dismissOverlay(key);
                        }
                    });
                    grant.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            AgentConfirmation.respond(p.taskId, p.actionId, true);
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
