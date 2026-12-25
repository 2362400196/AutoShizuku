package com.shizuku.toolbox.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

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
    private static int notifSeq = 0;

    /**
     * 弹通知并阻塞等待用户/上游应答。
     * 返回：granted / denied / timeout
     */
    public static String await(Context appContext, String taskId, String actionId,
                               String reason, String summary, long timeoutMs,
                               java.util.function.BooleanSupplier cancelled) {
        Pending p = new Pending(taskId, actionId, reason, summary, timeoutMs);
        PENDING.put(taskId + "|" + actionId, p);
        try {
            notifyConfirmation(appContext, p);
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
            dismissNotification(appContext, p);
            PENDING.remove(taskId + "|" + actionId);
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
