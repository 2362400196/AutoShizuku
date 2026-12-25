package com.shizuku.toolbox.util;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;

import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.ShellManager;

import java.util.ArrayList;
import java.util.List;

/**
 * 主屏输入法临时屏蔽器：通过 MCP / 操控页向虚拟屏注入触摸或文本时，
 * 系统会把输入法（键盘）弹到主屏，妨碍用户继续使用手机。
 * 这里在虚拟屏输入前临时禁用本机已启用的输入法，最后一次虚拟屏输入后
 * {@link #HOLD_MS} 毫秒自动恢复；若进程异常退出遗留了禁用状态，下次启动时
 * {@link #recoverIfNeeded(Context)} 会自动恢复，避免主屏键盘长期失效。
 */
public final class ImeGuard {

    private static final String TAG = "ImeGuard";
    private static final String PREFS = "ime_guard_prefs";
    private static final String K_PENDING = "pending_imes";
    private static final String K_DEFAULT = "pending_default";

    /** 最后一次虚拟屏输入后，主屏输入法保持屏蔽的时长（毫秒）；期间再次输入会顺延 */
    public static final long HOLD_MS = 6000;

    private static final Object LOCK = new Object();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static final Runnable RESTORE_TICK = new Runnable() {
        @Override
        public void run() {
            Thread t = new Thread(() -> {
                synchronized (LOCK) {
                    Context ctx = appContext;
                    if (ctx == null || !active) {
                        return;
                    }
                    if (SystemClock.uptimeMillis() - lastHoldAt < HOLD_MS) {
                        scheduleRestoreLocked();
                        return;
                    }
                    restoreLocked(ctx);
                }
            }, "ime-guard-restore");
            t.setDaemon(true);
            t.start();
        }
    };

    private static Context appContext;
    private static boolean active;
    private static long lastHoldAt;

    private ImeGuard() {
    }

    /**
     * 虚拟屏（display>0）输入前调用：确保主屏输入法已被临时屏蔽。
     * 内部会执行 shell 命令，禁止在主线程调用。
     */
    public static void hold(Context context) {
        if (context == null) {
            return;
        }
        Context app = context.getApplicationContext();
        synchronized (LOCK) {
            appContext = app;
            long now = SystemClock.uptimeMillis();
            if (active && now - lastHoldAt < HOLD_MS) {
                lastHoldAt = now;
                scheduleRestoreLocked();
                return;
            }
            // 已有屏蔽状态（超时未恢复）或上次异常退出遗留的禁用记录：先恢复干净再重新屏蔽
            if (active || hasPending(app)) {
                restoreLocked(app);
            }
            List<String> ids = enabledImes(app);
            if (ids.isEmpty()) {
                return;
            }
            String def = defaultIme(app);
            savePending(app, ids, def);
            ShellManager.ExecResult r = execRaw(app, buildDisableCmd(ids), 10);
            if (r == null || !r.ok) {
                Log.w(TAG, "disable IME failed: " + (r == null ? "no result" : r.output));
                clearPending(app);
                return;
            }
            active = true;
            lastHoldAt = SystemClock.uptimeMillis();
            scheduleRestoreLocked();
        }
    }

    /** 立即恢复主屏输入法（销毁虚拟屏等场景）；会执行 shell 命令，禁止在主线程调用。 */
    public static void release(Context context) {
        if (context != null) {
            appContext = context.getApplicationContext();
        }
        synchronized (LOCK) {
            MAIN.removeCallbacks(RESTORE_TICK);
            Context ctx = appContext;
            if (ctx != null && (active || hasPending(ctx))) {
                restoreLocked(ctx);
            }
        }
    }

    /**
     * 应用进程启动时调用：如果上次进程被终止时还处于「屏蔽主屏输入法」状态，
     * 后台把输入法重新启用，避免主屏键盘一直失效。等 Shizuku 就绪后重试。
     */
    public static void recoverIfNeeded(Context context) {
        if (context == null) {
            return;
        }
        final Context app = context.getApplicationContext();
        appContext = app;
        if (!hasPending(app)) {
            return;
        }
        Thread t = new Thread(() -> {
            for (int i = 0; i < 20; i++) {
                synchronized (LOCK) {
                    if (!hasPending(app)) {
                        return;
                    }
                    if (ShizukuState.isReady() || i >= 5) {
                        if (restoreLocked(app)) {
                            return;
                        }
                    }
                }
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "ime-guard-recover");
        t.setDaemon(true);
        t.start();
    }

    // ---------------------------------------------------------------- 内部实现

    private static void scheduleRestoreLocked() {
        MAIN.removeCallbacks(RESTORE_TICK);
        MAIN.postDelayed(RESTORE_TICK, HOLD_MS);
    }

    /** 恢复主屏输入法：重新启用之前禁用的输入法并切回原默认输入法。返回是否成功。 */
    private static boolean restoreLocked(Context app) {
        MAIN.removeCallbacks(RESTORE_TICK);
        active = false;
        lastHoldAt = 0;
        SharedPreferences sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(K_PENDING, "");
        String def = sp.getString(K_DEFAULT, "");
        List<String> ids = parseIds(raw);
        if (ids.isEmpty()) {
            sp.edit().remove(K_PENDING).remove(K_DEFAULT).apply();
            return true;
        }
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append("ime enable ").append(id);
        }
        String defId = validId(def);
        if (defId != null) {
            sb.append("; sleep 0.25; ime set ").append(defId);
        }
        ShellManager.ExecResult r = execRaw(app, sb.toString(), 12);
        if (r != null && r.ok) {
            sp.edit().remove(K_PENDING).remove(K_DEFAULT).apply();
            return true;
        }
        Log.w(TAG, "restore IME failed: " + (r == null ? "no result" : r.output));
        return false;
    }

    private static List<String> enabledImes(Context app) {
        List<String> out = new ArrayList<>();
        ShellManager.ExecResult r = execRaw(app, "ime list -s", 8);
        if (r == null || r.output == null) {
            return out;
        }
        for (String line : r.output.split("\\r?\\n")) {
            String id = validId(line);
            if (id != null) {
                out.add(id);
            }
        }
        return out;
    }

    private static String defaultIme(Context app) {
        ShellManager.ExecResult r = execRaw(app, "settings get secure default_input_method", 6);
        if (r == null || r.output == null) {
            return "";
        }
        String id = validId(r.output);
        return id == null ? "" : id;
    }

    private static String buildDisableCmd(List<String> ids) {
        StringBuilder sb = new StringBuilder();
        for (String id : ids) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append("ime disable ").append(id);
        }
        return sb.toString();
    }

    private static void savePending(Context app, List<String> ids, String def) {
        SharedPreferences.Editor e = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putString(K_PENDING, TextUtils.join("\n", ids));
        e.putString(K_DEFAULT, def == null ? "" : def);
        e.apply();
    }

    private static void clearPending(Context app) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .remove(K_PENDING).remove(K_DEFAULT).apply();
    }

    private static boolean hasPending(Context app) {
        String raw = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(K_PENDING, "");
        return !TextUtils.isEmpty(raw);
    }

    private static List<String> parseIds(String raw) {
        List<String> ids = new ArrayList<>();
        if (raw == null) {
            return ids;
        }
        for (String line : raw.split("\\r?\\n")) {
            String id = validId(line);
            if (id != null) {
                ids.add(id);
            }
        }
        return ids;
    }

    /** 只允许 IME id 常见字符，避免把异常输出拼进 shell 命令 */
    private static String validId(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty() || s.length() > 160 || "null".equals(s)) {
            return null;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '/' || c == '-' || c == '$';
            if (!ok) {
                return null;
            }
        }
        return s;
    }

    private static ShellManager.ExecResult execRaw(Context app, String cmd, int timeoutSec) {
        try {
            return ShellManager.get(app).execSync(cmd, timeoutSec);
        } catch (Throwable t) {
            Log.w(TAG, "exec failed: " + t);
            return null;
        }
    }
}
