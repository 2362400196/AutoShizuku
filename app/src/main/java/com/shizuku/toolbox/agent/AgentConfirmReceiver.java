package com.shizuku.toolbox.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 确认通知按钮接收器：用户点「确认执行 / 取消」时把结果交给 AgentConfirmation。
 * exported=false，仅应用内部广播可达。
 */
public class AgentConfirmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) {
            return;
        }
        String action = intent.getAction();
        String taskId = intent.getStringExtra("task_id");
        if (taskId == null) {
            return;
        }
        String actionId = intent.getStringExtra("action_id");
        if ("com.shizuku.toolbox.agent.CONFIRM".equals(action)) {
            if (actionId != null) {
                AgentConfirmation.respond(taskId, actionId, true);
            } else {
                AgentConfirmation.respond(taskId, null, true);
            }
        } else if ("com.shizuku.toolbox.agent.DENY".equals(action)) {
            if (actionId != null) {
                AgentConfirmation.respond(taskId, actionId, false);
            } else {
                AgentConfirmation.respond(taskId, null, false);
            }
        }
    }
}
