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
import java.util.concurrent.atomic.AtomicReference;

/**
 * 设备端「动作级确认」待确认项（第三轮改造 P0 / Stage 1 授权闭环）。
 *
 * agent_execute_plan 预检发现需确认动作（NEED_CONFIRMATION）时，由设备端创建 PendingConfirmation：
 * - 生成不可预测的 confirmation_nonce（只出现在通知 PendingIntent 与悬浮卡片按钮回调里，不返回给模型）；
 * - 在手机上弹确认卡片 + 高优先级通知，展示动作摘要（action_summary）与风险原因；
 * - 用户点击「允许一次」→ 一次性状态迁移（PENDING → GRANTING → GRANTED）并在同一流程内签发
 *   ActionGrants.DeviceApproval（绑定 task_id / plan_id / action_id / action_digest / nonce / 有效期）；
 * - 用户拒绝、超时、任务取消 → 立即撤销（并回收该动作未消费的 Grant）。
 *
 * 远程 MCP 工具（agent_confirm_action / agent_confirm_task）无法放行任何待确认项：它们只能查询或取消。
 */
public final class PlanApproval {

    private static final String CHANNEL_ID = "agent_confirmation";
    private static final int NOTIF_BASE = 3600;
    private static final long TTL_MS = ActionGrants.DEFAULT_TTL_MS;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 一个待用户确认的计划动作 */
    public static final class Request {
        public final String nonce;
        public final String taskId;
        public final String planId;
        public final String actionId;
        public final String type;
        public final String digest;
        public final String summary;
        public final String risk;
        public final String reasonText;
        public final JSONArray reasons;
        public final long createdAt = System.currentTimeMillis();
        public final long expiresAt;
        /** 应用上下文：用于移除通知/卡片（不持有 Activity） */
        final Context appCtx;
        final AtomicReference<String> state = new AtomicReference<>("PENDING");
        final String key;

        Request(Context appCtx, String nonce, String taskId, String planId, AgentModels.Action a,
                String digest, String risk, String reasonText, JSONArray reasons) {
            this.appCtx = appCtx == null ? null : appCtx.getApplicationContext();
            this.nonce = nonce;
            this.taskId = taskId;
            this.planId = planId == null ? "" : planId;
            this.actionId = a.id == null ? "" : a.id;
            this.type = a.type == null ? "" : a.type;
            this.digest = digest == null ? "" : digest;
            this.summary = RiskPolicy.summary(a);
            this.risk = risk == null ? "" : risk;
            this.reasonText = reasonText == null ? "" : reasonText;
            this.reasons = reasons == null ? new JSONArray() : reasons;
            this.expiresAt = createdAt + TTL_MS;
            this.key = key(taskId, this.planId, this.actionId, this.digest);
        }

        public String stateName() {
            return state.get();
        }

        public boolean isPending() {
            return "PENDING".equals(state.get());
        }
    }

    private static final Map<String, Request> BY_NONCE = new ConcurrentHashMap<>();
    /** taskId|planId|actionId|digest → nonce（同一动作重复提交复用同一待确认项，不重复弹窗） */
    private static final Map<String, String> BY_KEY = new ConcurrentHashMap<>();
    private static final Map<String, View> CARDS = new ConcurrentHashMap<>();
    private static final Map<String, Integer> NOTIF_IDS = new ConcurrentHashMap<>();
    private static int notifSeq = 0;

    private PlanApproval() {
    }

    private static String key(String taskId, String planId, String actionId, String digest) {
        return (taskId == null ? "" : taskId) + '\u0001' + (planId == null ? "" : planId)
                + '\u0001' + (actionId == null ? "" : actionId) + '\u0001' + (digest == null ? "" : digest);
    }

    /**
     * 设备端登记（或复用）一个待确认项，并弹出手机确认 UI。返回给上层的描述不含 nonce。
     */
    public static JSONObject ensure(Context appContext, String taskId, String planId,
                                    AgentModels.Action a, String digest, String risk,
                                    JSONArray reasons, String reasonText) {
        purgeExpired();
        String k = key(taskId, planId, a.id, digest);
        String existingNonce = BY_KEY.get(k);
        Request r = existingNonce == null ? null : BY_NONCE.get(existingNonce);
        if (r == null || !r.isPending()) {
            r = new Request(appContext, ActionGrants.newNonce(), taskId, planId, a, digest, risk,
                    reasonText, reasons);
            BY_NONCE.put(r.nonce, r);
            BY_KEY.put(k, r.nonce);
            showCard(appContext, r);
            notifyApproval(appContext, r);
        }
        JSONObject o = new JSONObject();
        try {
            o.put("task_id", r.taskId);
            o.put("plan_id", r.planId);
            o.put("action_id", r.actionId);
            o.put("type", r.type);
            o.put("risk", r.risk);
            o.put("policy_risk", r.risk);
            o.put("side_effect", true);
            o.put("requires_confirmation", true);
            if (r.reasons.length() > 0) {
                o.put("reasons", r.reasons);
            }
            o.put("action_digest", r.digest);
            o.put("action_summary", r.summary);
            o.put("device_approval_required", true);
            o.put("approval_state", r.stateName());
            o.put("expires_in_ms", Math.max(0, r.expiresAt - System.currentTimeMillis()));
        } catch (Exception ignored) {
        }
        return o;
    }

    /**
     * 设备端 UI 回调（通知按钮 / 悬浮卡片「允许一次 / 拒绝」）。
     * 一次性迁移：只有第一次调用生效；允许时才在同一流程内签发一次性 Grant。
     * 返回：granted / denied / already_resolved / not_found / bad_state
     */
    public static String respondLocal(String nonce, boolean allow) {
        if (nonce == null) {
            return "not_found";
        }
        Request r = BY_NONCE.get(nonce);
        if (r == null) {
            return "not_found";
        }
        if (allow) {
            if (!r.state.compareAndSet("PENDING", "GRANTING")) {
                return "already_resolved";
            }
            try {
                long remain = r.expiresAt - System.currentTimeMillis();
                if (remain <= 0) {
                    r.state.set("EXPIRED");
                    dismiss(r);
                    return "already_resolved";
                }
                // 同一受控流程内签发授权（不先标记成功再异步补 Grant）
                ActionGrants.grant(new ActionGrants.DeviceApproval(r.nonce, r.taskId, r.planId,
                        r.actionId, r.digest, System.currentTimeMillis()), remain, "device_ui");
                r.state.set("GRANTED");
                AuditLog.write("plan_action_approved", approvalAudit(r));
                dismiss(r);
                return "granted";
            } catch (Throwable t) {
                // 签发失败按拒绝处理，避免留下半授权状态
                r.state.set("DENIED");
                ActionGrants.revokeAction(r.taskId, r.planId, r.actionId, r.digest);
                AuditLog.write("plan_action_approve_failed", approvalAudit(r));
                dismiss(r);
                return "denied";
            }
        }
        if (!r.state.compareAndSet("PENDING", "DENIED")) {
            return "already_resolved";
        }
        ActionGrants.revokeAction(r.taskId, r.planId, r.actionId, r.digest);
        AuditLog.write("plan_action_denied", approvalAudit(r));
        dismiss(r);
        return "denied";
    }

    private static JSONObject approvalAudit(Request r) {
        JSONObject o = new JSONObject();
        try {
            o.put("task_id", r.taskId);
            o.put("plan_id", r.planId);
            o.put("action_id", r.actionId);
            o.put("type", r.type);
            o.put("action_digest", r.digest);
            o.put("policy_risk", r.risk);
            o.put("source", "device_ui");
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 查询（不含 nonce） */
    public static JSONArray pendingList() {
        purgeExpired();
        JSONArray arr = new JSONArray();
        for (Request r : BY_NONCE.values()) {
            if (!r.isPending()) {
                continue;
            }
            JSONObject o = new JSONObject();
            try {
                o.put("task_id", r.taskId);
                o.put("plan_id", r.planId);
                o.put("action_id", r.actionId);
                o.put("type", r.type);
                o.put("action_summary", r.summary);
                o.put("policy_risk", r.risk);
                o.put("action_digest", r.digest);
                o.put("state", r.stateName());
                o.put("remaining_ms", Math.max(0, r.expiresAt - System.currentTimeMillis()));
            } catch (Exception ignored) {
            }
            arr.put(o);
        }
        return arr;
    }

    public static JSONArray pendingForTask(String taskId) {
        JSONArray all = pendingList();
        JSONArray out = new JSONArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && taskId != null && taskId.equals(o.optString("task_id"))) {
                out.put(o);
            }
        }
        return out;
    }

    public static boolean hasPending(String taskId) {
        return pendingForTask(taskId).length() > 0;
    }

    /** 取消单个待确认动作（远程只能取消，不能放行）：PENDING→EXPIRED 并回收授权；返回被取消的条数 */
    public static int revokeAction(String taskId, String actionId) {
        if (taskId == null || actionId == null) {
            return 0;
        }
        int n = 0;
        for (Request r : BY_NONCE.values()) {
            if (taskId.equals(r.taskId) && actionId.equals(r.actionId)) {
                if (r.state.compareAndSet("PENDING", "EXPIRED")) {
                    ActionGrants.revokeAction(r.taskId, r.planId, r.actionId, r.digest);
                    AuditLog.write("plan_approval_revoked_remote", approvalAudit(r));
                    n++;
                }
                if (!"GRANTING".equals(r.state.get())) {
                    dismiss(r);
                }
            }
        }
        return n;
    }

    /** 任务取消/计划替换：撤销该任务的全部待确认项并回收相应授权 */
    public static void revokeTask(String taskId) {
        if (taskId == null) {
            return;
        }
        for (Request r : BY_NONCE.values()) {
            if (taskId.equals(r.taskId)) {
                if (r.state.compareAndSet("PENDING", "EXPIRED")) {
                    ActionGrants.revokeAction(r.taskId, r.planId, r.actionId, r.digest);
                    AuditLog.write("plan_approval_revoked", approvalAudit(r));
                }
                if (!"GRANTING".equals(r.state.get())) {
                    dismiss(r);
                }
            }
        }
        ActionGrants.revokeTask(taskId);
    }

    public static int purgeExpired() {
        long now = System.currentTimeMillis();
        int n = 0;
        for (Request r : BY_NONCE.values()) {
            if (r.isPending() && r.expiresAt <= now) {
                if (r.state.compareAndSet("PENDING", "EXPIRED")) {
                    ActionGrants.revokeAction(r.taskId, r.planId, r.actionId, r.digest);
                    AuditLog.write("plan_approval_expired", approvalAudit(r));
                    n++;
                }
                dismiss(r);
            } else if (!r.isPending() && r.expiresAt + 60_000L <= now) {
                BY_NONCE.remove(r.nonce);
                BY_KEY.remove(r.key, r.nonce);
            }
        }
        return n;
    }

    public static void revokeAll() {
        for (Request r : BY_NONCE.values()) {
            r.state.compareAndSet("PENDING", "EXPIRED");
            dismiss(r);
        }
        BY_NONCE.clear();
        BY_KEY.clear();
        ActionGrants.revokeAll();
    }

    // ------------------------------------------------------------ 通知

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    private static void notifyApproval(Context appContext, Request r) {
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

    private static void showCard(Context appContext, final Request r) {
        final Context ctx = appContext.getApplicationContext();
        if (!Settings.canDrawOverlays(ctx)) {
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

    private static void dismiss(final Request r) {
        final String nonce = r.nonce;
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
                    Context ctx = r.appCtx;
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
