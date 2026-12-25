package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.shizuku.toolbox.service.McpServerService;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * 云端中继客户端：手机主动通过 WebSocket 出站连接到中继服务器，
 * 把服务器转发来的 MCP HTTP 请求在本地回环执行，再把响应推回服务器。
 *
 * 协议（信封，JSON 文本帧）：
 *   服务器 → 手机：{"reqId":"..","method":"POST","path":"/mcp","headers":{...},"body":"..."}
 *   手机 → 服务器：{"reqId":"..","status":200,"headers":{...},"body":"..."}
 *
 * 因为连接是手机主动发起的出站连接，手机不需要公网 IP、不需要端口映射，
 * 换任何网络（Wi-Fi / 流量）都能自动重连。
 *
 * 稳定性设计（v1.19.5）：
 *   - 每次 connect 递增 generation，旧 socket 的迟到回调一律忽略，避免新旧连接互相干扰；
 *   - 重连统一由单线程调度器执行，同一时刻只有一个待执行的重连任务，不会叠加多条重连线程；
 *   - 网络可用/切换时立即重连，不等退避计时；
 *   - 看门狗每 12 秒巡检：未连接且没有在途连接/重连（如被系统冻结后恢复）时立即重连。
 */
public class CloudRelayClient {

    private static final String TAG = "CloudRelayClient";
    private static final long RECONNECT_BASE_MS = 1000;
    private static final long RECONNECT_MAX_MS = 30_000;
    private static final long WATCHDOG_MS = 12_000;
    /** 一次连接尝试超过该时长仍未回调，视为卡死，允许看门狗强制重连 */
    private static final long CONNECT_STUCK_MS = 25_000;

    public interface StateListener {
        /** state: 0=连接中, 1=已连接, 2=断开（reconnectScheduled 时会自动重试） */
        void onStateChange(int state, @Nullable String detail);
    }

    private final Context appContext;
    private final OkHttpClient wsClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)      // WebSocket 长连接不读超时
            .pingInterval(15, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(190, TimeUnit.SECONDS)         // 工具调用可能耗时较长
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "relay-scheduler");
        t.setDaemon(true);
        return t;
    });

    private volatile WebSocket socket;
    private volatile boolean shouldRun;
    private volatile boolean connected;
    /** 正在等待连接建立/失败回调 */
    private volatile boolean connecting;
    private volatile long connectStartedAt;
    /** 连接代次：每次新建/重连递增，用于丢弃旧 socket 的迟到回调 */
    private volatile int generation;

    private long reconnectAttempt;
    @Nullable
    private ScheduledFuture<?> pendingReconnect;
    @Nullable
    private ScheduledFuture<?> watchdog;
    @Nullable
    private volatile StateListener listener;

    private final ConnectivityManager.NetworkCallback netCallback;
    private boolean netCallbackRegistered;

    public CloudRelayClient(Context context) {
        this.appContext = context.getApplicationContext();
        this.netCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(@NonNull Network network) {
                synchronized (CloudRelayClient.this) {
                    if (!shouldRun) {
                        return;
                    }
                    long now = android.os.SystemClock.uptimeMillis();
                    if (connecting && now - connectStartedAt < 8_000) {
                        return;     // 刚发起的连接还在进行中，不重复建连
                    }
                    Log.i(TAG, "network available -> reconnect");
                    reconnectNowLocked("网络可用");
                }
            }

            @Override
            public void onLost(@NonNull Network network) {
                synchronized (CloudRelayClient.this) {
                    if (!shouldRun) {
                        return;
                    }
                    Log.i(TAG, "network lost");
                    connected = false;
                    notifyState(2, "网络已断开，等待恢复…");
                }
            }
        };
    }

    public void setListener(@Nullable StateListener l) {
        listener = l;
    }

    public boolean isConnected() {
        return connected;
    }

    public synchronized void start() {
        if (shouldRun) {
            if (connected || connecting || (pendingReconnect != null && !pendingReconnect.isDone())) {
                return;
            }
            // 已在运行但当前没有任何在途连接：立即重连
            reconnectAttempt = 0;
            connectLocked();
            return;
        }
        shouldRun = true;
        reconnectAttempt = 0;
        registerNetworkCallbackLocked();
        startWatchdogLocked();
        connectLocked();
    }

    public synchronized void stop() {
        shouldRun = false;
        cancelPendingReconnectLocked();
        stopWatchdogLocked();
        unregisterNetworkCallbackLocked();
        generation++;
        connected = false;
        connecting = false;
        closeSocketLocked("client stop");
        notifyState(2, "已停止");
    }

    private void registerNetworkCallbackLocked() {
        if (netCallbackRegistered) {
            return;
        }
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.registerDefaultNetworkCallback(netCallback);
                netCallbackRegistered = true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "register network callback failed", t);
        }
    }

    private void unregisterNetworkCallbackLocked() {
        if (!netCallbackRegistered) {
            return;
        }
        netCallbackRegistered = false;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm != null) {
                cm.unregisterNetworkCallback(netCallback);
            }
        } catch (Throwable ignored) {
        }
    }

    private void startWatchdogLocked() {
        stopWatchdogLocked();
        try {
            watchdog = scheduler.scheduleWithFixedDelay(() -> {
                synchronized (CloudRelayClient.this) {
                    if (!shouldRun) {
                        return;
                    }
                    long now = android.os.SystemClock.uptimeMillis();
                    if (connected) {
                        return;
                    }
                    boolean inFlight = connecting && now - connectStartedAt < CONNECT_STUCK_MS;
                    boolean waiting = pendingReconnect != null && !pendingReconnect.isDone();
                    if (!inFlight && !waiting) {
                        // 连接卡死或重连任务丢失（常见于熄屏被冻结后恢复）：强制重连
                        Log.i(TAG, "watchdog: not connected, reconnect now");
                        reconnectNowLocked("看门狗巡检");
                    }
                }
            }, WATCHDOG_MS, WATCHDOG_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "start watchdog failed", t);
        }
    }

    private void stopWatchdogLocked() {
        if (watchdog != null) {
            watchdog.cancel(false);
            watchdog = null;
        }
    }

    private void cancelPendingReconnectLocked() {
        if (pendingReconnect != null) {
            pendingReconnect.cancel(false);
            pendingReconnect = null;
        }
    }

    private void closeSocketLocked(String reason) {
        WebSocket s = socket;
        socket = null;
        if (s != null) {
            try {
                s.close(1000, reason);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 立即放弃当前连接并重新建连（调用方需持有锁） */
    private void reconnectNowLocked(String reason) {
        if (!shouldRun) {
            return;
        }
        reconnectAttempt = 0;
        cancelPendingReconnectLocked();
        generation++;
        connected = false;
        connecting = false;
        closeSocketLocked(reason);
        Log.i(TAG, "reconnect now (" + reason + ")");
        connectLocked();
    }

    private void connectLocked() {
        if (!shouldRun) {
            return;
        }
        cancelPendingReconnectLocked();
        String base = McpConfig.getRelayUrl(appContext).trim();
        String token = McpConfig.getRelayToken(appContext);
        if (base.isEmpty()) {
            notifyState(2, "未配置服务器地址");
            scheduleReconnectLocked();
            return;
        }
        String wsUrl = base.replaceFirst("^http://", "ws://")
                .replaceFirst("^https://", "wss://");
        if (!wsUrl.endsWith("/ws")) {
            wsUrl = wsUrl.replaceAll("/+$", "") + "/ws";
        }

        final int gen = ++generation;
        connecting = true;
        connectStartedAt = android.os.SystemClock.uptimeMillis();
        notifyState(0, "正在连接 " + base);
        Log.i(TAG, "connecting to " + wsUrl + " (gen=" + gen + ")");
        Request.Builder rb = new Request.Builder().url(wsUrl)
                .header("X-Device-Id", McpConfig.getDeviceId(appContext));
        if (!token.isEmpty()) {
            rb.header("X-Relay-Token", token);
        }

        try {
            socket = wsClient.newWebSocket(rb.build(), new WebSocketListener() {
                @Override
                public void onOpen(@NonNull WebSocket webSocket, @NonNull Response response) {
                    synchronized (CloudRelayClient.this) {
                        if (gen != generation || !shouldRun) {
                            try {
                                webSocket.close(1000, "stale");
                            } catch (Throwable ignored) {
                            }
                            return;
                        }
                        reconnectAttempt = 0;
                        connecting = false;
                        connected = true;
                        notifyState(1, "已连接中继服务器");
                    }
                }

                @Override
                public void onMessage(@NonNull WebSocket webSocket, @NonNull String text) {
                    if (gen != generation) {
                        return;
                    }
                    handleEnvelope(text);
                }

                @Override
                public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t,
                                      @Nullable Response response) {
                    synchronized (CloudRelayClient.this) {
                        if (gen != generation) {
                            return;     // 旧连接的回调，忽略
                        }
                        connecting = false;
                        connected = false;
                        Log.w(TAG, "connection failed: " + brief(t));
                        notifyState(2, "连接失败：" + brief(t));
                        scheduleReconnectLocked();
                    }
                }

                @Override
                public void onClosed(@NonNull WebSocket webSocket, int code,
                                     @NonNull String reason) {
                    synchronized (CloudRelayClient.this) {
                        if (gen != generation) {
                            return;
                        }
                        connecting = false;
                        connected = false;
                        if (shouldRun) {
                            Log.w(TAG, "closed by peer: " + code + " " + reason);
                            notifyState(2, "连接被关闭（" + code + " " + reason + "）");
                            scheduleReconnectLocked();
                        }
                    }
                }
            });
        } catch (Throwable t) {
            connecting = false;
            connected = false;
            socket = null;
            Log.w(TAG, "newWebSocket failed", t);
            notifyState(2, "连接失败：" + brief(t));
            scheduleReconnectLocked();
        }
    }

    /** 安排一次重连（调用方需持有锁）；已有待执行任务时直接复用，避免叠加 */
    private void scheduleReconnectLocked() {
        if (!shouldRun) {
            return;
        }
        if (pendingReconnect != null && !pendingReconnect.isDone()) {
            return;
        }
        socket = null;
        long delay = Math.min(RECONNECT_BASE_MS * (1L << Math.min(reconnectAttempt, 5)),
                RECONNECT_MAX_MS);
        reconnectAttempt++;
        Log.i(TAG, "reconnect scheduled in " + delay + "ms");
        try {
            pendingReconnect = scheduler.schedule(() -> {
                synchronized (CloudRelayClient.this) {
                    pendingReconnect = null;
                    if (shouldRun && !connected && !connecting) {
                        connectLocked();
                    }
                }
            }, delay, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "schedule reconnect failed", t);
        }
    }

    /** 处理服务器转发来的 HTTP 请求信封：本地回环执行后推回响应。 */
    private void handleEnvelope(String text) {
        new Thread(() -> {
            try {
                JSONObject env = new JSONObject(text);
                String reqId = env.optString("reqId", "");
                String method = env.optString("method", "POST");
                String path = env.optString("path", "/mcp");
                JSONObject headers = env.optJSONObject("headers");
                String body = env.optString("body", "");

                int port = McpConfig.getPort(appContext);
                if (!McpServerService.isRunning()) {
                    sendEnvelope(reqId, 503, null,
                            "{\"error\":\"AutoShizuku MCP 服务未运行\"}");
                    return;
                }

                Request.Builder rb = new Request.Builder()
                        .url("http://127.0.0.1:" + port + path)
                        .method(method, method.equals("GET") || method.equals("HEAD")
                                ? null : RequestBody.create(
                                body, MediaType.parse("application/json")));
                if (headers != null) {
                    Iterator<String> keys = headers.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        rb.header(key, headers.optString(key, ""));
                    }
                }

                try (Response resp = http.newCall(rb.build()).execute()) {
                    String respBody = resp.body() == null ? "" : resp.body().string();
                    String session = resp.header("Mcp-Session-Id");
                    org.json.JSONObject outHeaders = new JSONObject();
                    if (session != null) {
                        outHeaders.put("Mcp-Session-Id", session);
                    }
                    sendEnvelope(reqId, resp.code(), outHeaders, respBody);
                }
            } catch (JSONException e) {
                Log.w(TAG, "bad envelope", e);
            } catch (Exception e) {
                Log.w(TAG, "relay request failed", e);
                try {
                    JSONObject env = new JSONObject(text);
                    sendEnvelope(env.optString("reqId", ""), 502, null,
                            "{\"error\":\"local request failed: "
                                    + (e.getMessage() == null ? e.toString() : e.getMessage())
                                            .replace("\"", "'") + "\"}");
                } catch (JSONException ignored) {
                }
            }
        }, "relay-request").start();
    }

    private void sendEnvelope(String reqId, int status,
                              @Nullable JSONObject headers, @Nullable String body) {
        WebSocket s = socket;
        if (s == null) {
            return;
        }
        try {
            JSONObject out = new JSONObject()
                    .put("reqId", reqId)
                    .put("status", status);
            if (headers != null && headers.length() > 0) {
                out.put("headers", headers);
            }
            out.put("body", body == null ? "" : body);
            s.send(out.toString());
        } catch (JSONException | IllegalStateException e) {
            Log.w(TAG, "send envelope failed", e);
        }
    }

    /**
     * 主动推送实时视频帧到中继（手机 → 服务器方向的主动消息）。
     * 帧信封：{"type":"frame","ts":ms,"w":w,"h":h,"data":base64jpeg}
     * 返回 false 表示连接不可用或发送队列已满（应降低帧率或停止推流）。
     */
    public boolean pushFrame(@Nullable String json) {
        WebSocket s = socket;
        if (s == null || !connected || json == null) {
            return false;
        }
        try {
            return s.send(json);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 二进制推流帧（省 33% 带宽，替代 base64 JSON）：
     * [0x01][ts 8B 大端][w 2B][h 2B][JPEG 数据]
     * 返回 false 表示连接不可用或发送队列积压超限（应丢帧/降档）。
     */
    public boolean pushFrameBytes(@Nullable byte[] jpeg, int w, int h, long ts) {
        WebSocket s = socket;
        if (s == null || !connected || jpeg == null || jpeg.length == 0) {
            return false;
        }
        // 拥塞保护：发送队列积压 > 256KB 直接拒绝入队（帧由调用方丢弃）
        if (s instanceof okhttp3.internal.ws.RealWebSocket
                && ((okhttp3.internal.ws.RealWebSocket) s).queueSize() > 262144) {
            return false;
        }
        byte[] out = new byte[13 + jpeg.length];
        out[0] = 0x01;
        for (int i = 0; i < 8; i++) {
            out[1 + i] = (byte) (ts >>> (56 - 8 * i));
        }
        out[9] = (byte) (w >> 8);
        out[10] = (byte) w;
        out[11] = (byte) (h >> 8);
        out[12] = (byte) h;
        System.arraycopy(jpeg, 0, out, 13, jpeg.length);
        try {
            return s.send(okio.ByteString.of(out));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 二进制推流 H.264 NAL 包（scrcpy 方案）：
     * [0x02][kind 1B: 1=config(SPS+PPS) 2=关键帧 3=增量][pts 8B 大端][len 4B 大端][AnnexB 数据]
     * 返回 false 表示连接不可用或发送队列积压超限（拥塞丢帧，调用方据此自适应降码率）。
     */
    public boolean pushH264(@Nullable byte[] payload, int kind, long pts) {
        WebSocket s = socket;
        if (s == null || !connected || payload == null || payload.length == 0) {
            return false;
        }
        // 拥塞保护：发送队列积压 > 1MB 直接拒绝入队
        if (s instanceof okhttp3.internal.ws.RealWebSocket
                && ((okhttp3.internal.ws.RealWebSocket) s).queueSize() > 1_048_576) {
            return false;
        }
        int len = payload.length;
        byte[] out = new byte[14 + len];
        out[0] = 0x02;
        out[1] = (byte) kind;
        for (int i = 0; i < 8; i++) {
            out[2 + i] = (byte) (pts >>> (56 - 8 * i));
        }
        out[10] = (byte) (len >>> 24);
        out[11] = (byte) (len >>> 16);
        out[12] = (byte) (len >>> 8);
        out[13] = (byte) len;
        System.arraycopy(payload, 0, out, 14, len);
        try {
            return s.send(okio.ByteString.of(out));
        } catch (Exception e) {
            return false;
        }
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isEmpty()) {
            return t.toString();
        }
        return m.length() > 120 ? m.substring(0, 120) : m;
    }

    private void notifyState(int state, @Nullable String detail) {
        if (state == 1) {
            Log.i(TAG, "relay connected");
        } else if (state == 2) {
            Log.i(TAG, "relay state: " + detail);
        }
        StateListener l = listener;
        if (l != null) {
            l.onStateChange(state, detail);
        }
    }
}
