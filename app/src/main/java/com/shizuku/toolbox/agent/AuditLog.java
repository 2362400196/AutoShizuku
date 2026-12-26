package com.shizuku.toolbox.agent;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 审计日志（Phase 6；第三轮改造 Stage 2 隐私统一）：
 * 把事件结构化后以 JSONL 追加写入应用私有目录，供事后追溯。
 *
 * - 所有落盘内容在写入前统一经过 {@link PrivacySanitizer}（字段级白名单 + 不可逆摘要），
 *   短文本（如「明天见」）、goal、动作参数、异常信息都不会以原文落盘；
 * - 保留期与容量上限：默认保留 14 天、目录总量上限 8MB，超出由 prune 自动清理（init 与写入时轮转）；
 * - 清理失败静默（不影响任务执行），只在内部计数。
 */
public final class AuditLog {

    /** 默认保留天数 */
    public static final int RETENTION_DAYS = 14;
    /** 审计目录总量上限（字节） */
    public static final long MAX_TOTAL_BYTES = 8L * 1024 * 1024;
    private static final int PRUNE_EVERY_WRITES = 40;

    private static volatile File logDir;
    private static final AtomicInteger WRITE_COUNTER = new AtomicInteger();

    public static void init(Context appContext) {
        File base = appContext.getExternalFilesDir(null);
        if (base == null) {
            base = appContext.getFilesDir();
        }
        logDir = new File(base, "audit");
        if (!logDir.exists()) {
            logDir.mkdirs();
        }
        try {
            prune(logDir);
        } catch (Throwable ignored) {
        }
    }

    public static File dir() {
        return logDir;
    }

    /** 追加一条审计事件（异步安全：失败静默，不影响执行链路；payload 统一脱敏后落盘） */
    public static void write(String event, JSONObject payload) {
        File dir = logDir;
        if (dir == null) {
            return;
        }
        try {
            if (!dir.exists()) {
                dir.mkdirs();
            }
            JSONObject line = new JSONObject();
            line.put("ts", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date()));
            line.put("event", event);
            if (payload != null) {
                line.put("payload", PrivacySanitizer.sanitize(payload));
            }
            File f = new File(dir, "audit-"
                    + new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date()) + ".jsonl");
            try (FileOutputStream fos = new FileOutputStream(f, true);
                 OutputStreamWriter w = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                w.write(line.toString());
                w.write('\n');
            }
            if (WRITE_COUNTER.incrementAndGet() % PRUNE_EVERY_WRITES == 0) {
                try {
                    prune(dir);
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 日志轮转/清理：删除超过保留期的 audit-*.jsonl；若总量仍超上限，按最旧优先删除。
     * 返回删除的文件数。任何异常由调用方忽略，不影响任务执行。
     */
    public static int prune(File dir) {
        if (dir == null || !dir.isDirectory()) {
            return 0;
        }
        File[] files = dir.listFiles((d, name) -> name != null && name.startsWith("audit-")
                && name.endsWith(".jsonl"));
        if (files == null || files.length == 0) {
            return 0;
        }
        long cutoff = System.currentTimeMillis() - RETENTION_DAYS * 24L * 3600L * 1000L;
        int removed = 0;
        long total = 0;
        java.util.List<File> alive = new java.util.ArrayList<>();
        for (File f : files) {
            if (f.lastModified() < cutoff) {
                if (f.delete()) {
                    removed++;
                }
            } else {
                alive.add(f);
                total += f.length();
            }
        }
        if (total > MAX_TOTAL_BYTES) {
            File[] arr = alive.toArray(new File[0]);
            Arrays.sort(arr, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File f : arr) {
                if (total <= MAX_TOTAL_BYTES) {
                    break;
                }
                long len = f.length();
                if (f.delete()) {
                    total -= len;
                    removed++;
                }
            }
        }
        return removed;
    }

    /** 文本摘要（仅用于设备端 UI 展示，不用于持久化）：保留首字符与长度 */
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
     * 参数脱敏（统一委托 PrivacySanitizer）：按字段语义与白名单处理，而非按字符串长度。
     * 供审计 / 轨迹 / Trace 等所有持久化调用点使用。
     */
    public static JSONObject sanitizeArgs(JSONObject args) {
        return PrivacySanitizer.sanitize(args);
    }
}
