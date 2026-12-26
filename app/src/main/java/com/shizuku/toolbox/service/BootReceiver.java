package com.shizuku.toolbox.service;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 开机 / 应用更新后拉起 MCP 服务，并触发一次无障碍自愈检查
 * （系统升级或重装本应用常会把本应用从无障碍启用列表里清掉，这里让它自动补回）。
 */
public class BootReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            try {
                McpServerService.start(context);
            } catch (Throwable ignored) {
            }
            try {
                AccessibilityGuard.kick(context, action);
            } catch (Throwable ignored) {
            }
        }
    }
}
