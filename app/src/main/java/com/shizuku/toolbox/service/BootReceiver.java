package com.shizuku.toolbox.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** 开机自启：系统启动完成后拉起 MCP 服务（无障碍服务若已启用也会自动拉起它）。 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) {
            try {
                McpServerService.start(context);
            } catch (Throwable ignored) {
            }
        }
    }
}
