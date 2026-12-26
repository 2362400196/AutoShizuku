package com.shizuku.toolbox.agent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 设备端确认按钮接收器（第三轮改造 P0：本地确认入口）：
 * - CONFIRM / DENY：request_confirmation 或未受信任调用方直接动作工具的确认（校验 nonce，一次性迁移）；
 * - APPROVAL_ALLOW / APPROVAL_DENY：计划高风险动作的确认卡片/通知（校验 nonce，允许时由
 *   PlanApproval 在同一流程内签发一次性 Grant）。
 * exported=false，仅应用自身发出的 PendingIntent 可达；远程 MCP 工具无法触发这里。
 */
public class AgentConfirmReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) {
            return;
        }
        String action = intent.getAction();
        String nonce = intent.getStringExtra("nonce");
        if ("com.shizuku.toolbox.agent.APPROVAL_ALLOW".equals(action)) {
            PlanApproval.respondLocal(nonce, true);
            return;
        }
        if ("com.shizuku.toolbox.agent.APPROVAL_DENY".equals(action)) {
            PlanApproval.respondLocal(nonce, false);
            return;
        }
        String taskId = intent.getStringExtra("task_id");
        if (taskId == null) {
            return;
        }
        String actionId = intent.getStringExtra("action_id");
        boolean allow = "com.shizuku.toolbox.agent.CONFIRM".equals(action);
        if (allow || "com.shizuku.toolbox.agent.DENY".equals(action)) {
            AgentConfirmation.respondLocal(taskId, actionId, allow, nonce);
        }
    }
}
