package com.shizuku.toolbox.agent;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 审计日志（Phase 6）：把用户目标、模型计划摘要、实际执行动作、确认记录、验证结果
 * 以 JSONL 追加写入应用私有目录，供事后追溯。
 * 敏感文本（input_text 的内容）默认脱敏，只保留长度与首字符。
 */
public final class AuditLog {

    private static volatile File logDir;

    public static void init(Context appContext) {
        File base = appContext.getExternalFilesDir(null);
        if (base == null) {
            base = appContext.getFilesDir();
        }
        logDir = new File(base, "audit");
        if (!logDir.exists()) {
            logDir.mkdirs();
        }
    }

    public static File dir() {
        return logDir;
    }

    /** 追加一条审计事件（异步安全：失败静默，不影响执行链路） */
    public static void write(String event, JSONObject payload) {
        File dir = logDir;
        if (dir == null) {
            return;
        }
        try {
            JSONObject line = new JSONObject();
            line.put("ts", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date()));
            line.put("event", event);
            if (payload != null) {
                line.put("payload", payload);
            }
            File f = new File(dir, "audit-"
                    + new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date()) + ".jsonl");
            try (FileOutputStream fos = new FileOutputStream(f, true);
                 OutputStreamWriter w = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                w.write(line.toString());
                w.write('\n');
            }
        } catch (Throwable ignored) {
        }
    }

    /** input_text 内容脱敏：保留首字符与长度 */
    public static String maskText(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (text.length() <= 2) {
            return "*".repeat(text.length());
        }
        return text.charAt(0) + "…" + "(" + text.length() + "字)";
    }
}
