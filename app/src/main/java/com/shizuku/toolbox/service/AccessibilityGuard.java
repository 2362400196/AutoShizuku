package com.shizuku.toolbox.service;

import android.Manifest;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import androidx.core.content.ContextCompat;

import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;

import java.util.ArrayList;
import java.util.List;

/**
 * 无障碍自愈守护（v1.25）。
 *
 * 背景：MIUI / HyperOS 等系统会周期性关闭第三方无障碍服务（也会因 force-stop、清理、升级而把
 * 本应用从「已启用无障碍服务」列表里移除），导致 find_element / ui_dump 依赖的 UiTreeService
 * 掉线且不会自己回来。
 *
 * 做法：用一个独立的低频守护线程定期检查「系统无障碍启用列表」与本服务连接状态：
 * - 本服务从未被启用过 → 不自动写入（尊重用户开关，不擅自开启）；
 * - 曾被启用过（已进入过启用列表或已连接过）→ 记住「已武装」，此后列表里消失就重新登记；
 * - 列表里在但长时间未绑定 → 做一次「摘除 → 间隔 → 重新登记」触发系统重新绑定；
 * - 连接稳定一段时间后重置退避计数；连续写入采用指数退避，避免与系统反复拉锯。
 *
 * 写入通道优先用本进程直写（若已授予 WRITE_SECURE_SETTINGS），否则走 Shizuku shell 的
 * settings 命令；写入时始终合并当前列表，只增删自己的条目，不触碰其它应用的无障碍服务。
 */
public final class AccessibilityGuard {

    private static final String TAG = "A11yGuard";
    private static final String PREFS = "a11y_guard";
    private static final String KEY_ARMED = "armed";
    private static final String KEY_ENABLED = "enabled";

    /** 守护轮询周期 */
    private static final long TICK_MS = 15_000L;
    /** 连接稳定多久视为「已恢复稳定」，重置退避计数 */
    private static final long STABLE_RESET_MS = 60_000L;
    /** 已登记但未绑定持续多久才触发重绑（避开系统正在绑定的瞬间） */
    private static final long UNBOUND_WAIT_MS = 10_000L;
    /** 两次重绑之间的最小间隔 */
    private static final long REBIND_COOLDOWN_MS = 60_000L;
    /** 重绑时「摘除 → 重新登记」之间的间隔 */
    private static final long REBIND_GAP_MS = 1_200L;
    /** 连续写入的退避基数与上限 */
    private static final long BASE_BACKOFF_MS = 5_000L;
    private static final long MAX_BACKOFF_MS = 10 * 60_000L;
    private static final int MAX_CONSECUTIVE_WRITES = 8;
    /** 尝试通过 shell 授予 WRITE_SECURE_SETTINGS 的最小间隔 */
    private static final long GRANT_RETRY_MS = 5 * 60_000L;
    /** 连续触发去抖 */
    private static final long KICK_DEBOUNCE_MS = 800L;

    private static final Object LOCK = new Object();
    private static HandlerThread workerThread;
    private static Handler worker;
    private static volatile Context appContext;

    // 以下状态由 LOCK 保护
    private static long lastCheckAt;
    private static long stableSinceAt;
    private static long unboundSinceAt;
    private static long lastRebindAt;
    private static long nextWriteAt;
    private static long lastGrantAttemptAt;
    private static int consecutiveWrites;
    private static String lastAction = "";
    private static long lastActionAt;
    private static String lastResult = "尚未检查";

    private AccessibilityGuard() {
    }

    // ------------------------------------------------------------ 生命周期

    /** 启动守护线程（幂等）；App 启动、开机、服务启动时调用。 */
    public static void ensureRunning(Context context) {
        if (context == null) {
            return;
        }
        if (appContext == null) {
            appContext = context.getApplicationContext();
        }
        synchronized (LOCK) {
            if (worker == null) {
                HandlerThread t = new HandlerThread("a11y-guard");
                t.start();
                workerThread = t;
                worker = new Handler(t.getLooper());
                worker.postDelayed(tickRunnable, 0);
            }
        }
    }

    /** 立即检查一次（异步、去抖），用于服务连接/掉线、任务开始、页面回到前台等时机。 */
    public static void kick(Context context, String reason) {
        if (context == null) {
            return;
        }
        ensureRunning(context);
        final Context app = context.getApplicationContext();
        synchronized (LOCK) {
            Handler h = worker;
            if (h == null) {
                return;
            }
            h.post(() -> {
                try {
                    runCheck(app, reason);
                } catch (Throwable t) {
                    Log.w(TAG, "kick check failed: " + reason, t);
                }
            });
        }
    }

    private static final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            Context ctx = appContext;
            try {
                if (ctx != null) {
                    runCheck(ctx, "tick");
                }
            } catch (Throwable t) {
                Log.w(TAG, "guard tick failed", t);
            }
            Handler h = worker;
            if (h != null) {
                h.postDelayed(this, TICK_MS);
            }
        }
    };

    // ------------------------------------------------------------ 开关 / 武装状态

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 用户是否启用自动恢复（默认开启） */
    public static boolean isGuardEnabled(Context context) {
        try {
            return prefs(context).getBoolean(KEY_ENABLED, true);
        } catch (Throwable t) {
            return true;
        }
    }

    public static void setGuardEnabled(Context context, boolean enabled) {
        try {
            prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply();
        } catch (Throwable ignored) {
        }
    }

    /** 是否已经观察到本服务被开启过（武装后才允许自动补写，避免擅自替用户开启无障碍） */
    public static boolean isArmed(Context context) {
        try {
            return prefs(context).getBoolean(KEY_ARMED, false);
        } catch (Throwable t) {
            return false;
        }
    }

    private static void setArmed(Context ctx, boolean armed) {
        try {
            SharedPreferences p = prefs(ctx);
            if (p.getBoolean(KEY_ARMED, false) != armed) {
                p.edit().putBoolean(KEY_ARMED, armed).apply();
            }
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 组件名与列表解析

    /** 本服务的完整组件名 pkg/cls */
    public static String selfComponent(Context context) {
        return context.getPackageName() + "/" + UiTreeService.class.getName();
    }

    /** 把系统设置里的冒号分隔列表拆成条目（去空去重） */
    public static List<String> parseEntries(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(":")) {
            String s = part.trim();
            if (!s.isEmpty() && !out.contains(s)) {
                out.add(s);
            }
        }
        return out;
    }

    /**
     * 判断条目是否指向本应用的无障碍服务，兼容：
     * pkg/full.Class、pkg/.ShortClass、pkg/ShortClass。
     */
    public static boolean isSelfEntry(String entry, String pkg, String cls) {
        if (entry == null) {
            return false;
        }
        int slash = entry.indexOf('/');
        if (slash <= 0 || slash >= entry.length() - 1) {
            return false;
        }
        if (!entry.substring(0, slash).equals(pkg)) {
            return false;
        }
        String c = entry.substring(slash + 1);
        if (c.equals(cls)) {
            return true;
        }
        String rel = cls.startsWith(pkg + ".") ? cls.substring(pkg.length()) : null;
        if (rel != null) {
            if (c.equals(rel)) {
                return true; // .service.UiTreeService
            }
            if (c.equals(rel.substring(1))) {
                return true; // service.UiTreeService
            }
        }
        return false;
    }

    public static boolean containsSelf(String raw, String pkg, String cls) {
        for (String e : parseEntries(raw)) {
            if (isSelfEntry(e, pkg, cls)) {
                return true;
            }
        }
        return false;
    }

    private static int indexOfSelf(List<String> entries, String pkg, String cls) {
        for (int i = 0; i < entries.size(); i++) {
            if (isSelfEntry(entries.get(i), pkg, cls)) {
                return i;
            }
        }
        return -1;
    }

    // ------------------------------------------------------------ 设置读写

    private static String readEnabledRaw(Context ctx) {
        try {
            String v = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (v != null) {
                return v;
            }
        } catch (Throwable ignored) {
        }
        // 部分系统上直读被限制时回退 shell
        if (ShizukuState.isReady()) {
            try {
                ShellManager.ExecResult r = ShellManager.get(ctx)
                        .execSync("settings get secure enabled_accessibility_services", 6);
                if (r != null && r.exitCode == 0) {
                    String o = r.output.trim();
                    if (!o.isEmpty() && !"null".equals(o)) {
                        return o;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }

    private static boolean hasDirectWrite(Context ctx) {
        try {
            return ContextCompat.checkSelfPermission(ctx, Manifest.permission.WRITE_SECURE_SETTINGS)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 确保具备写入通道：优先让本进程直写（一次性 pm grant WRITE_SECURE_SETTINGS），
     * 否则依赖 Shizuku 的 shell 执行 settings 命令。
     */
    private static boolean ensureWriteChannel(Context ctx, long now) {
        if (hasDirectWrite(ctx)) {
            return true;
        }
        if (ShizukuState.isReady()) {
            if (lastGrantAttemptAt == 0 || now - lastGrantAttemptAt >= GRANT_RETRY_MS) {
                lastGrantAttemptAt = now;
                try {
                    ShellManager.ExecResult r = ShellManager.get(ctx).execSync(
                            "pm grant " + ctx.getPackageName()
                                    + " android.permission.WRITE_SECURE_SETTINGS", 8);
                    if (r != null && r.exitCode == 0 && hasDirectWrite(ctx)) {
                        Log.i(TAG, "WRITE_SECURE_SETTINGS granted via shell");
                    }
                } catch (Throwable ignored) {
                }
            }
            return ShizukuState.isReady();
        }
        return hasDirectWrite(ctx);
    }

    private static boolean writeSecure(Context ctx, String key, String value) {
        if (hasDirectWrite(ctx)) {
            try {
                if (Settings.Secure.putString(ctx.getContentResolver(), key, value)) {
                    return true;
                }
            } catch (Throwable t) {
                Log.w(TAG, "direct write failed: " + key, t);
            }
        }
        if (ShizukuState.isReady()) {
            try {
                String cmd = "settings put secure " + key + " " + shellQuote(value);
                ShellManager.ExecResult r = ShellManager.get(ctx).execSync(cmd, 8);
                if (r != null && r.exitCode == 0) {
                    return true;
                }
                Log.w(TAG, "shell write failed: " + key + " -> " + (r == null ? "null" : r.output));
            } catch (Throwable t) {
                Log.w(TAG, "shell write error: " + key, t);
            }
        }
        return false;
    }

    private static String shellQuote(String s) {
        if (s == null) {
            return "''";
        }
        return "'" + s.replace("'", "'\\''") + "'";
    }

    // ------------------------------------------------------------ 核心判定

    private static void noteWrite(long now, String action, boolean ok) {
        consecutiveWrites++;
        int shift = Math.min(consecutiveWrites - 1, 10);
        long delay = BASE_BACKOFF_MS * (1L << shift);
        if (delay > MAX_BACKOFF_MS) {
            delay = MAX_BACKOFF_MS;
        }
        if (consecutiveWrites >= MAX_CONSECUTIVE_WRITES) {
            delay = MAX_BACKOFF_MS;
        }
        nextWriteAt = now + delay;
        lastAction = action + (ok ? "成功" : "失败");
        lastActionAt = System.currentTimeMillis();
        lastResult = lastAction + "，下次最早 " + (delay / 1000) + " 秒后重试";
        Log.i(TAG, "guard write: " + action + " ok=" + ok
                + " consecutive=" + consecutiveWrites + " nextDelayMs=" + delay);
    }

    private static void runCheck(Context ctx, String reason) {
        if (ctx == null) {
            return;
        }
        synchronized (LOCK) {
            long now = SystemClock.elapsedRealtime();
            if (!"tick".equals(reason) && now - lastCheckAt < KICK_DEBOUNCE_MS) {
                return;
            }
            lastCheckAt = now;

            if (!isGuardEnabled(ctx)) {
                lastResult = "自愈守护已关闭";
                return;
            }

            String pkg = ctx.getPackageName();
            String cls = UiTreeService.class.getName();
            boolean connected = UiTreeService.isConnected();
            String raw = readEnabledRaw(ctx);
            List<String> entries = parseEntries(raw);
            boolean listed = indexOfSelf(entries, pkg, cls) >= 0;

            // 曾经开启过（在列表里或已连上）→ 武装，此后才允许自动补写
            boolean armed = isArmed(ctx);
            if ((connected || listed) && !armed) {
                setArmed(ctx, true);
                armed = true;
            }

            if (connected) {
                unboundSinceAt = 0;
                if (!listed) {
                    // 极少数情况：服务连着但系统列表里没有，补登记一次（只在可写时做，不影响连接）
                    if (canWriteNow(ctx, now)) {
                        List<String> merged = new ArrayList<>(entries);
                        merged.add(pkg + "/" + cls);
                        boolean ok = writeSecure(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                                TextUtils.join(":", merged));
                        lastAction = "补登记" + (ok ? "成功" : "失败");
                        lastActionAt = System.currentTimeMillis();
                    }
                    return;
                }
                if (stableSinceAt == 0) {
                    stableSinceAt = now;
                }
                if (now - stableSinceAt >= STABLE_RESET_MS && (consecutiveWrites > 0 || nextWriteAt != 0)) {
                    consecutiveWrites = 0;
                    nextWriteAt = 0;
                    lastResult = "连接稳定，退避计数已重置";
                }
                return;
            }

            // 未连接
            stableSinceAt = 0;
            if (!armed) {
                lastResult = "尚未开启过无障碍，保持原样不自动写入";
                return;
            }

            if (!canWriteNow(ctx, now)) {
                lastResult = "缺少写入通道（Shizuku 未就绪且无 WRITE_SECURE_SETTINGS）";
                return;
            }
            if (now < nextWriteAt) {
                lastResult = "退避中，等待下次重试";
                return;
            }

            if (!listed) {
                // 被系统从启用列表移除 → 合并当前列表后把自己的条目加回去
                List<String> merged = new ArrayList<>(entries);
                merged.add(pkg + "/" + cls);
                boolean a = writeSecure(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        TextUtils.join(":", merged));
                boolean b = a && writeSecure(ctx, Settings.Secure.ACCESSIBILITY_ENABLED, "1");
                unboundSinceAt = 0;
                noteWrite(now, "重新登记无障碍服务", b);
                return;
            }

            // 列表里在但未连接：先观察，超过阈值做一次重绑
            if (unboundSinceAt == 0) {
                unboundSinceAt = now;
                lastResult = "已登记但尚未绑定，观察中";
                return;
            }
            if (now - unboundSinceAt < UNBOUND_WAIT_MS) {
                return;
            }
            if (lastRebindAt != 0 && now - lastRebindAt < REBIND_COOLDOWN_MS) {
                lastResult = "等待下次重绑窗口";
                return;
            }

            lastRebindAt = now;
            List<String> without = new ArrayList<>(entries);
            int idx = indexOfSelf(without, pkg, cls);
            while (idx >= 0) {
                without.remove(idx);
                idx = indexOfSelf(without, pkg, cls);
            }
            boolean removed = writeSecure(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    TextUtils.join(":", without));
            if (removed) {
                SystemClock.sleep(REBIND_GAP_MS);
            }
            // 重新读一次列表合并（避免覆盖这期间用户/系统的新增条目），确保保住其它应用的服务
            List<String> latest = parseEntries(readEnabledRaw(ctx));
            if (indexOfSelf(latest, pkg, cls) < 0) {
                latest.add(pkg + "/" + cls);
            }
            boolean added = writeSecure(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                    TextUtils.join(":", latest));
            boolean on = added && writeSecure(ctx, Settings.Secure.ACCESSIBILITY_ENABLED, "1");
            long after = SystemClock.elapsedRealtime();
            unboundSinceAt = after;
            noteWrite(after, "重绑无障碍服务", on);
        }
    }

    private static boolean canWriteNow(Context ctx, long now) {
        return ensureWriteChannel(ctx, now);
    }

    // ------------------------------------------------------------ 状态展示

    /** 给概览页/日志用的一行状态说明（不读系统设置，纯内存状态） */
    public static String statusSummary(Context context) {
        synchronized (LOCK) {
            if (!isGuardEnabled(context)) {
                return "自愈守护：已关闭";
            }
            boolean armed = isArmed(context);
            boolean connected = UiTreeService.isConnected();
            if (connected) {
                return armed
                        ? "自愈守护：已守护（被系统关闭 / 掉线后自动恢复）"
                        : "自愈守护：待命（开启一次无障碍后自动守护）";
            }
            if (!armed) {
                return "自愈守护：待命（开启一次无障碍后自动守护）";
            }
            if (lastActionAt > 0) {
                return "自愈守护：已守护（上次" + lastAction + "，" + timeAgo(lastActionAt) + "）";
            }
            String r = TextUtils.isEmpty(lastResult) ? "监测中" : lastResult;
            return "自愈守护：已守护（" + r + "）";
        }
    }

    private static String timeAgo(long wallMs) {
        long d = System.currentTimeMillis() - wallMs;
        if (d < 0) {
            d = 0;
        }
        long sec = d / 1000;
        if (sec < 60) {
            return sec + " 秒前";
        }
        long min = sec / 60;
        if (min < 60) {
            return min + " 分钟前";
        }
        long hour = min / 60;
        if (hour < 24) {
            return hour + " 小时前";
        }
        return (hour / 24) + " 天前";
    }
}
