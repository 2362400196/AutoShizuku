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

    /** 键名是否属于敏感字段（密码/验证码/令牌/支付/身份信息等） */
    public static boolean isSensitiveKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        String k = key.toLowerCase(Locale.US);
        String[] hints = {"password", "passwd", "pwd", "passcode", "otp", "verify_code",
                "verifycode", "sms_code", "smscode", "token", "secret", "apikey", "api_key",
                "credit", "cvv", "card_no", "cardno", "idcard", "id_card", "bank", "account",
                "密码", "验证码", "令牌", "银行卡", "卡号", "身份证", "支付", "手机号", "邮箱"};
        for (String h : hints) {
            if (k.contains(h)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 深拷贝参数并脱敏敏感字段（密码/验证码/令牌/支付/身份信息等），
     * 无法判断的键保留原值；供审计与轨迹录制使用。
     */
    public static JSONObject sanitizeArgs(JSONObject args) {
        if (args == null) {
            return new JSONObject();
        }
        JSONObject out = new JSONObject();
        try {
            java.util.Iterator<String> it = args.keys();
            while (it.hasNext()) {
                String k = it.next();
                Object v = args.opt(k);
                if (isSensitiveKey(k)) {
                    out.put(k, "***");
                } else if (v instanceof JSONObject) {
                    out.put(k, sanitizeArgs((JSONObject) v));
                } else if (v instanceof org.json.JSONArray) {
                    org.json.JSONArray arr = (org.json.JSONArray) v;
                    org.json.JSONArray na = new org.json.JSONArray();
                    for (int i = 0; i < arr.length(); i++) {
                        Object item = arr.opt(i);
                        na.put(item instanceof JSONObject ? sanitizeArgs((JSONObject) item)
                                : item instanceof String ? maskText((String) item) : item);
                    }
                    out.put(k, na);
                } else if (v instanceof String) {
                    String sv = (String) v;
                    out.put(k, sv.length() > 120 ? maskText(sv) : sv);
                } else {
                    out.put(k, v);
                }
            }
        } catch (Exception ignored) {
        }
        return out;
    }
}
