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
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 设备端「动作级确认」UI 层（第三轮改造 Stage 1 授权闭环；下一轮改进方案 P1 边界收紧）。
 *
 * 状态机与授权签发在纯 Java 的 {@link ConfirmationService} / {@link GrantIssuer}：
 * - 预检发现需确认动作（NEED_CONFIRMATION）时，AgentRuntime 调用 {@link #ensure} 登记 Pending
 *   （绑定 task_instance_id / plan_fingerprint / action_index / action_digest），并在手机上弹确认卡片 +
 *   高优先级通知，展示动作摘要与风险原因；nonce 只出现在通知 PendingIntent 与卡片按钮回调里，
 *   不返回给模型；
 * - 用户点击「允许一次」→ {@link #respondLocal(String, boolean)} 委托 ConfirmationService 做一次性
 *   状态迁移并在同一流程内签发绑定完整的一次性 Grant；拒绝 / 超时 / 撤销后旧 Pending 不能再签发；
 * - 远程 MCP 工具（agent_confirm_action / agent_confirm_task）无法放行任何待确认项：只能查询或取消。
 */
public final class PlanApproval {

    private static final String CHANNEL_ID = "agent_confirmation";
    private static final int NOTIF_BASE = 3600;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final Map<String, View> CARDS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> NOTIF_IDS = new ConcurrentHashMap<>();
    private static final Map<String, Context> NOTIF_CTX = new ConcurrentHashMap<>();
    private static int notifSeq = 0;

    static {
        // 状态机终结/撤销/过期时由 UI 侧移除卡片与通知
        ConfirmationService.setListener(new ConfirmationService.Listener() {
            @Override
            public void onDismiss(String nonce) {
                dismissByNonce(nonce);
            }
        });
    }

    private PlanApproval() {
    }

    /**
     * 设备端登记（或复用）一个待确认项，并弹出手机确认 UI。返回给上层的描述不含 nonce。
     */
    public static JSONObject ensure(Context appContext, String taskInstanceId, String planFingerprint,
                                    String taskId, String planId, int actionIndex, AgentModels.Action a,
                                    String digest, String risk, JSONArray reasons, String reasonText) {
        ConfirmationService.RegisterResult rr = ConfirmationService.register(taskInstanceId, planFingerprint,
                taskId, planId, actionIndex, a, digest, risk, reasons, reasonText);
        if (rr.created && appContext != null) {
            Context ctx = appContext.getApplicationContext();
            if (ctx != null) {
                showCard(ctx, rr.pending);
                notifyApproval(ctx, rr.pending);
            }
        }
        return rr.pending.describe();
    }

    /**
     * 设备端 UI 回调（通知按钮 / 悬浮卡片「允许一次 / 拒绝」），委托 ConfirmationService 做一次性迁移与签发。
     * 返回：granted / denied / already_resolved / expired / not_found
     */
    public static String respondLocal(String nonce, boolean allow) {
        return ConfirmationService.respondLocal(nonce, allow).status;
    }

    /** 查询（不含 nonce） */
    public static JSONArray pendingList() {
        return ConfirmationService.pendingList();
    }

    public static JSONArray pendingForTask(String taskId) {
        return ConfirmationService.pendingForTask(taskId);
    }

    public static boolean hasPending(String taskId) {
        return ConfirmationService.hasPending(taskId);
    }

    /** 取消单个待确认动作（远程只能取消，不能放行）：PENDING→EXPIRED 并回收授权；返回被取消的条数 */
    public static int revokeAction(String taskId, String actionId) {
        return ConfirmationService.revokeAction(taskId, actionId);
    }

    /** 任务取消/计划替换：撤销该任务的全部待确认项并回收相应授权 */
    public static void revokeTask(String taskId) {
        ConfirmationService.revokeTask(taskId);
    }

    public static int purgeExpired() {
        return ConfirmationService.purgeExpired();
    }

    public static void revokeAll() {
        ConfirmationService.revokeAll();
    }

    // ------------------------------------------------------------ 通知

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    private static void notifyApproval(Context appContext, ConfirmationService.Pending r) {
        try {
            NotificationManager nm = (NotificationManager)
                    appContext.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        "任务风险确认", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("Agent 执行高风险动作前请确认");
                nm.createNotificationChannel(ch);
                b = new Notification.Builder(appContext, CHANNEL_ID);
            } else {
                b = new Notification.Builder(appContext).setPriority(Notification.PRIORITY_HIGH);
            }
            String text = r.summary + (r.reasonText.isEmpty() ? "" : "\n" + r.reasonText);
            b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("确认执行：" + r.type)
                    .setContentText(r.summary)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setAutoCancel(true)
                    .setOngoing(false);
            int id = NOTIF_IDS.computeIfAbsent(r.nonce, k -> NOTIF_BASE + (notifSeq++ % 300));
            NOTIF_CTX.put(r.nonce, appContext);
            try {
                Intent open = new Intent(appContext, com.shizuku.toolbox.ui.MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                b.setContentIntent(PendingIntent.getActivity(appContext, id, open,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            } catch (Throwable ignored) {
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
            Intent allow = new Intent(appContext, AgentConfirmReceiver.class)
                    .setAction("com.shizuku.toolbox.agent.APPROVAL_ALLOW")
                    .putExtra("nonce", r.nonce);
            Intent deny = new Intent(appContext, AgentConfirmReceiver.class)
                    .setAction("com.shizuku.toolbox.agent.APPROVAL_DENY")
                    .putExtra("nonce", r.nonce);
            android.graphics.drawable.Icon icon = android.graphics.drawable.Icon.createWithResource(
                    appContext, android.R.drawable.ic_lock_idle_lock);
            b.addAction(new Notification.Action.Builder(icon, "允许一次",
                    PendingIntent.getBroadcast(appContext, id, allow, flags)).build());
            b.addAction(new Notification.Action.Builder(icon, "拒绝",
                    PendingIntent.getBroadcast(appContext, id + 1, deny, flags)).build());
            nm.notify(id, b.build());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 悬浮确认卡片

    private static TextView button(Context ctx, String label, int bgColor, int textColor) {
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

    private static void showCard(final Context appContext, final ConfirmationService.Pending r) {
        final Context ctx = appContext.getApplicationContext();
        if (ctx == null || !Settings.canDrawOverlays(ctx)) {
            return;
        }
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    if (!r.isPending() || CARDS.containsKey(r.nonce)) {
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
                    head.setText("AutoShizuku · 风险动作确认（" + r.type + "）");
                    head.setTextSize(13);
                    head.setTextColor(0xFFFF7A00);
                    card.addView(head);

                    TextView reason = new TextView(ctx);
                    reason.setText(r.reasonText.isEmpty() ? "该动作需要你在手机上确认后才会执行" : r.reasonText);
                    reason.setTextSize(17);
                    reason.setTextColor(0xFF222222);
                    LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    rlp.topMargin = dp(ctx, 8);
                    card.addView(reason, rlp);

                    if (!r.summary.isEmpty()) {
                        TextView sum = new TextView(ctx);
                        sum.setText(r.summary);
                        sum.setTextSize(14);
                        sum.setTextColor(0xFF444444);
                        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        slp.topMargin = dp(ctx, 8);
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

                    TextView deny = button(ctx, "拒绝", 0xFFF1F1F1, 0xFF444444);
                    TextView allow = button(ctx, "允许一次", 0xFFFF7A00, Color.WHITE);
                    LinearLayout.LayoutParams b1 = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    LinearLayout.LayoutParams b2 = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    b2.leftMargin = dp(ctx, 12);
                    row.addView(deny, b1);
                    row.addView(allow, b2);
                    deny.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            PlanApproval.respondLocal(r.nonce, false);
                        }
                    });
                    allow.setOnClickListener(new View.OnClickListener() {
                        @Override
                        public void onClick(View v) {
                            PlanApproval.respondLocal(r.nonce, true);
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
                    CARDS.put(r.nonce, card);

                    final Runnable tick = new Runnable() {
                        @Override
                        public void run() {
                            if (!CARDS.containsKey(r.nonce)) {
                                return;
                            }
                            long left = r.expiresAt - System.currentTimeMillis();
                            if (left < 0) {
                                left = 0;
                            }
                            count.setText("剩余 " + ((left + 999) / 1000)
                                    + " 秒 · 超时自动拒绝（动作 " + r.actionId + "）");
                            if (left > 0 && r.isPending()) {
                                MAIN.postDelayed(this, 500);
                            }
                        }
                    };
                    tick.run();
                } catch (Throwable ignored) {
                    CARDS.remove(r.nonce);
                }
            }
        });
    }

    private static void dismissByNonce(final String nonce) {
        if (nonce == null) {
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                View v = CARDS.remove(nonce);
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
                try {
                    Context ctx = NOTIF_CTX.remove(nonce);
                    Integer id = NOTIF_IDS.remove(nonce);
                    if (ctx != null && id != null) {
                        NotificationManager nm = (NotificationManager)
                                ctx.getSystemService(Context.NOTIFICATION_SERVICE);
                        if (nm != null) {
                            nm.cancel(id);
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            MAIN.post(task);
        }
    }
}
