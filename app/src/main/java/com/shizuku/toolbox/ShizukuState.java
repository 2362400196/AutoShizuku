package com.shizuku.toolbox;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

import rikka.shizuku.Shizuku;

/**
 * 对 Shizuku API 的轻量封装：
 * - 监听 Binder 的获取 / 死亡与权限申请结果
 * - 提供线程安全的状态查询（不会因为 Binder 不存在而抛异常）
 * - 在条件满足时后台预连接备用 UserService（远程进程为首选执行通道）
 */
public final class ShizukuState {

    private static final String TAG = "ShizukuState";
    public static final int REQUEST_CODE = 10001;
    private static final String SHIZUKU_PACKAGE = "moe.shizuku.privileged.api";

    public interface Listener {
        void onShizukuStateChanged();
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final StringBuilder LOG = new StringBuilder();

    private static Context appContext;
    private static boolean initialized;

    private static final Shizuku.OnBinderReceivedListener BINDER_RECEIVED = () -> {
        log("收到 Shizuku Binder");
        ensureService();
        dispatch();
    };

    private static final Shizuku.OnBinderDeadListener BINDER_DEAD = () -> {
        log("Shizuku Binder 已断开");
        if (appContext != null) {
            ShellManager.get(appContext).reset();
        }
        dispatch();
    };

    private static final Shizuku.OnRequestPermissionResultListener PERMISSION_RESULT = (requestCode, grantResult) -> {
        boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
        log("授权结果：" + (granted ? "已允许" : "已拒绝") + "（requestCode=" + requestCode + "）");
        ensureService();
        dispatch();
    };

    private ShizukuState() {
    }

    public static void init(Context context) {
        if (initialized) {
            return;
        }
        initialized = true;
        appContext = context.getApplicationContext();

        // ShizukuProvider 会在 Application.onCreate 之前尝试获取 Binder，
        // 使用 Sticky 监听可以立即拿到已经到达的 Binder。
        Shizuku.addBinderReceivedListenerSticky(BINDER_RECEIVED);
        Shizuku.addBinderDeadListener(BINDER_DEAD);
        Shizuku.addRequestPermissionResultListener(PERMISSION_RESULT);

        if (isBinderAlive()) {
            ensureService();
        }
    }

    /** 已连接且已授权时，按需绑定 UserService（幂等） */
    private static void ensureService() {
        if (appContext != null && isReady()) {
            ShellManager.get(appContext).bind();
        }
    }

    public static void addListener(Listener listener) {
        LISTENERS.addIfAbsent(listener);
    }

    public static void removeListener(Listener listener) {
        LISTENERS.remove(listener);
    }

    /** 由界面主动触发的一次状态检查与重新绑定尝试 */
    public static void refresh() {
        ensureService();
        dispatch();
    }

    private static void dispatch() {
        MAIN.post(() -> {
            for (Listener listener : LISTENERS) {
                listener.onShizukuStateChanged();
            }
        });
    }

    public static boolean isBinderAlive() {
        try {
            return Shizuku.pingBinder();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isPreV11() {
        try {
            return Shizuku.isPreV11();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isPermissionGranted() {
        try {
            return !Shizuku.isPreV11()
                    && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isReady() {
        return isBinderAlive() && !isPreV11() && isPermissionGranted();
    }

    public static void requestPermission() {
        try {
            Shizuku.requestPermission(REQUEST_CODE);
        } catch (Throwable t) {
            log("请求授权失败：" + t);
        }
    }

    public static int getVersion() {
        try {
            return Shizuku.getVersion();
        } catch (Throwable t) {
            return -1;
        }
    }

    public static int getUid() {
        try {
            return Shizuku.getUid();
        } catch (Throwable t) {
            return -1;
        }
    }

    public static String getSELinuxContext() {
        try {
            return Shizuku.getSELinuxContext();
        } catch (Throwable t) {
            return null;
        }
    }

    public static boolean shouldShowRationale() {
        try {
            return Shizuku.shouldShowRequestPermissionRationale();
        } catch (Throwable t) {
            return false;
        }
    }

    public static boolean isShizukuAppInstalled() {
        if (appContext == null) {
            return false;
        }
        try {
            appContext.getPackageManager().getPackageInfo(SHIZUKU_PACKAGE, 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static String getLog() {
        synchronized (LOG) {
            return LOG.length() == 0 ? "—" : LOG.toString().trim();
        }
    }

    public static void log(String message) {
        Log.d(TAG, message);
        String time = new SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(new Date());
        synchronized (LOG) {
            LOG.append(time).append("  ").append(message).append('\n');
            if (LOG.length() > 4000) {
                LOG.delete(0, LOG.length() - 3000);
            }
        }
    }
}
