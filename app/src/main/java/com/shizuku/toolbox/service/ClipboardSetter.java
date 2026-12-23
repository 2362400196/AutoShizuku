package com.shizuku.toolbox.service;

import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;

/**
 * 供 MCP 通过 shell 广播调用：把指定文本写入剪贴板。
 *
 * 用途：`input text` 只支持 ASCII；中文输入的路径是
 *   1) am broadcast -n com.shizuku.toolbox/.service.ClipboardSetter --es text "真不错！"  ← 写剪贴板
 *   2) input keyevent 279（KEYCODE_PASTE）                                               ← 粘贴到焦点输入框
 * 全程不需要第三方输入法（如 ADBKeyboard）。
 */
public class ClipboardSetter extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        String text = intent == null ? null : intent.getStringExtra("text");
        if (text == null || text.isEmpty()) {
            return;
        }
        ClipboardManager cm = (ClipboardManager) context.getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("mcp", text));
        }
    }
}
