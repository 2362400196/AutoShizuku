package com.shizuku.toolbox.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;

import com.shizuku.toolbox.R;
import com.shizuku.toolbox.mcp.CloudRelayClient;
import com.shizuku.toolbox.mcp.McpConfig;
import com.shizuku.toolbox.mcp.McpServer;
import com.shizuku.toolbox.ui.MainActivity;

/**
 * 让内置 MCP Server 在后台常驻的前台服务。
 * 通知栏显示连接地址，并提供一键停止入口。
 */
public class McpServerService extends Service {

    private static final String TAG = "McpServerService";
    public static final String ACTION_STOP = "com.shizuku.toolbox.action.STOP_MCP";
    private static final String CHANNEL_ID = "mcp_server";
    private static final int NOTIFICATION_ID = 2002;

    private static volatile boolean running;
    private static volatile boolean keepAliveActive;
    private static volatile boolean relayWakeLockHeld;
    private static volatile String lastError;
    @Nullable
    private static McpServerService instance;

    private McpServer server;
    private String url;
    private View keepAliveView;
    private WindowManager keepAliveWm;

    @Nullable
    private CloudRelayClient relayClient;
    @Nullable
    private PowerManager.WakeLock relayWakeLock;
    private static volatile String relayDetail = "未启用";

    public static boolean isRunning() {
        return running;
    }

    /** 保活悬浮窗是否生效（部分系统如 HyperOS 的 Greezer 会冻结后台应用，有可见悬浮窗则可避免） */
    public static boolean isKeepAliveActive() {
        return keepAliveActive;
    }

    public static String getLastError() {
        return lastError;
    }

    public static boolean isRelayConnected() {
        CloudRelayClient c = instance == null ? null : instance.relayClient;
        return c != null && c.isConnected();
    }

    public static String getRelayDetail() {
        return relayDetail;
    }

    /** 中继保活唤醒锁是否生效（防止熄屏后 CPU 休眠导致 WebSocket 心跳停止、被服务器断开） */
    public static boolean isRelayWakeLockHeld() {
        return relayWakeLockHeld;
    }

    /** 实时视频流推帧入口（StreamService 调用）；MCP 服务未运行时返回 false。 */
    public static boolean pushLiveFrame(String json) {
        CloudRelayClient c = instance == null ? null : instance.relayClient;
        return c != null && c.pushFrame(json);
    }

    /** 二进制推流帧入口（v1.9.5+，省 33% 带宽）；MCP 服务未运行时返回 false。 */
    public static boolean pushLiveFrameBytes(byte[] jpeg, int w, int h, long ts) {
        CloudRelayClient c = instance == null ? null : instance.relayClient;
        return c != null && c.pushFrameBytes(jpeg, w, h, ts);
    }

    /** H.264 NAL 推流入口（v1.10.0+，scrcpy 方案）；MCP 服务未运行时返回 false。 */
    public static boolean pushH264(byte[] payload, int kind, long pts) {
        CloudRelayClient c = instance == null ? null : instance.relayClient;
        return c != null && c.pushH264(payload, kind, pts);
    }

    public static void start(Context context) {
        start(context, false);
    }

    /**
     * force=false：确保运行。服务已在跑则什么都不做——避免 McpFragment 等处
     * 周期性 start() 把服务器重启、清掉所有 MCP 会话（v1.12.0 修复）。
     * force=true：强制重启（端口/令牌/中继配置变更后调用）。
     */
    public static void start(Context context, boolean forceRestart) {
        if (!forceRestart && instance != null && running
                && instance.server != null) {
            return;
        }
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, McpServerService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(intent);
        } else {
            app.startService(intent);
        }
    }

    public static void stop(Context context) {
        Context app = context.getApplicationContext();
        app.stopService(new Intent(app, McpServerService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundSafely("正在启动 MCP 服务…", "初始化本地 MCP 服务器");
        lastError = null;
        if (!startServer()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            AccessibilityGuard.kick(this, "mcp_service_start");
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    private boolean startServer() {
        stopServer();
        int port = McpConfig.getPort(this);
        String token = McpConfig.getToken(this);
        String ip = McpConfig.primaryIp();
        String host = ip == null ? "127.0.0.1" : ip;
        url = "http://" + host + ":" + port + "/mcp";
        McpServer s = new McpServer(this, port, token);
        try {
            s.start();
            server = s;
            running = true;
            addKeepAliveOverlay();
            startForegroundSafely("MCP 服务运行中", url);
            startRelayIfEnabled();
            Log.i(TAG, "MCP server started: " + url);
            return true;
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            lastError = msg;
            running = false;
            Log.w(TAG, "MCP server start failed", t);
            Toast.makeText(this, "MCP 服务启动失败：" + msg, Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void stopServer() {
        running = false;
        stopRelay();
        removeKeepAliveOverlay();
        McpServer s = server;
        server = null;
        if (s != null) {
            try {
                s.stop();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 添加一个 2x2 像素、近乎全透明的悬浮窗作为"保活窗"。
     * HyperOS / MTK 的 Greezer 等系统冻结机制会跳过拥有可见悬浮窗（WindowOverlay）的进程，
     * 否则应用切到后台（如正在操控抖音）时 MCP 服务会被冻结而无法响应请求。
     * 需要「显示在其他应用上层」权限；未授权时不做任何事。
     */
    private void addKeepAliveOverlay() {
        if (keepAliveView != null) {
            return;
        }
        try {
            if (!Settings.canDrawOverlays(this)) {
                keepAliveActive = false;
                Log.i(TAG, "no overlay permission, keep-alive window skipped");
                return;
            }
            WindowManager wm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (wm == null) {
                return;
            }
            View v = new View(this);
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    2, 2,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 0;
            lp.y = 0;
            lp.alpha = 0.01f;
            v.setAlpha(0.01f);
            wm.addView(v, lp);
            keepAliveView = v;
            keepAliveWm = wm;
            keepAliveActive = true;
            Log.i(TAG, "keep-alive overlay added");
        } catch (Throwable t) {
            keepAliveActive = false;
            Log.w(TAG, "add keep-alive overlay failed", t);
        }
    }

    // ------------------------------------------------------------ 云端中继

    private void startRelayIfEnabled() {
        stopRelay();
        if (!McpConfig.isRelayEnabled(this)) {
            relayDetail = "未启用";
            return;
        }
        String urlCfg = McpConfig.getRelayUrl(this);
        if (urlCfg.isEmpty()) {
            relayDetail = "未配置服务器地址";
            return;
        }
        CloudRelayClient client = new CloudRelayClient(this);
        client.setListener((state, detail) -> relayDetail = detail == null ? "" : detail);
        relayClient = client;
        // 保持 CPU 唤醒：熄屏休眠时 OkHttp 心跳协程不会运行，服务器约 30 秒收不到心跳会关闭连接
        acquireRelayWakeLock();
        client.start();
        relayDetail = "连接中…";
        Log.i(TAG, "cloud relay started: " + urlCfg);
    }

    private void stopRelay() {
        CloudRelayClient c = relayClient;
        relayClient = null;
        if (c != null) {
            try {
                c.stop();
            } catch (Throwable ignored) {
            }
        }
        releaseRelayWakeLock();
    }

    /** 中继开启期间持有 PARTIAL_WAKE_LOCK，保证熄屏后心跳与重连仍能运行 */
    private void acquireRelayWakeLock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) {
                return;
            }
            if (relayWakeLock == null) {
                relayWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "shizuku:relay");
                relayWakeLock.setReferenceCounted(false);
            }
            if (!relayWakeLock.isHeld()) {
                relayWakeLock.acquire();
                relayWakeLockHeld = true;
                Log.i(TAG, "relay wakelock acquired");
            }
        } catch (Throwable t) {
            relayWakeLockHeld = false;
            Log.w(TAG, "acquire relay wakelock failed", t);
        }
    }

    private void releaseRelayWakeLock() {
        try {
            if (relayWakeLock != null && relayWakeLock.isHeld()) {
                relayWakeLock.release();
                Log.i(TAG, "relay wakelock released");
            }
        } catch (Throwable ignored) {
        }
        relayWakeLockHeld = false;
    }

    private void removeKeepAliveOverlay() {        keepAliveActive = false;
        View v = keepAliveView;
        WindowManager wm = keepAliveWm;
        keepAliveView = null;
        keepAliveWm = null;
        if (v != null && wm != null) {
            try {
                wm.removeView(v);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onDestroy() {
        instance = null;
        stopServer();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ------------------------------------------------------------ 通知

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "MCP 服务",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("内置 MCP 服务器运行提示");
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
    }

    private void startForegroundSafely(String title, String text) {
        try {
            startForeground(NOTIFICATION_ID, buildNotification(title, text));
        } catch (Throwable t) {
            Log.w(TAG, "startForeground failed", t);
        }
    }

    private Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, McpServerService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mcp)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(openPi)
                .addAction(0, "停止服务", stopPi)
                .build();
    }
}
