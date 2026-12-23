package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.shizuku.toolbox.service.McpServerService;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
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
 */
public class CloudRelayClient {

    private static final String TAG = "CloudRelayClient";
    private static final long RECONNECT_BASE_MS = 2000;
    private static final long RECONNECT_MAX_MS = 60_000;

    public interface StateListener {
        /** state: 0=连接中, 1=已连接, 2=断开（reconnectScheduled 时会自动重试） */
        void onStateChange(int state, @Nullable String detail);
    }

    private final Context appContext;
    private final OkHttpClient wsClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)      // WebSocket 长连接不读超时
            .pingInterval(20, TimeUnit.SECONDS)
            .build();
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(190, TimeUnit.SECONDS)         // 工具调用可能耗时较长
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();

    private volatile WebSocket socket;
    private volatile boolean shouldRun;
    private volatile boolean connected;
    private long reconnectAttempt;
    @Nullable
    private volatile StateListener listener;

    public CloudRelayClient(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public void setListener(@Nullable StateListener l) {
        listener = l;
    }

    public boolean isConnected() {
        return connected;
    }

    public synchronized void start() {
        if (shouldRun && socket != null) {
            return;
        }
        shouldRun = true;
        reconnectAttempt = 0;
        connect();
    }

    public synchronized void stop() {
        shouldRun = false;
        WebSocket s = socket;
        socket = null;
        connected = false;
        if (s != null) {
            try {
                s.close(1000, "client stop");
            } catch (Throwable ignored) {
            }
        }
        notifyState(2, "已停止");
    }

    private void connect() {
        if (!shouldRun) {
            return;
        }
        String base = McpConfig.getRelayUrl(appContext).trim();
        String token = McpConfig.getRelayToken(appContext);
        if (base.isEmpty()) {
            notifyState(2, "未配置服务器地址");
            scheduleReconnect();
            return;
        }
        String wsUrl = base.replaceFirst("^http://", "ws://")
                .replaceFirst("^https://", "wss://");
        if (!wsUrl.endsWith("/ws")) {
            wsUrl = wsUrl.replaceAll("/+$", "") + "/ws";
        }

        notifyState(0, "正在连接 " + base);
        Request.Builder rb = new Request.Builder().url(wsUrl)
                .header("X-Device-Id", McpConfig.getDeviceId(appContext));
        if (!token.isEmpty()) {
            rb.header("X-Relay-Token", token);
        }

        socket = wsClient.newWebSocket(rb.build(), new WebSocketListener() {
            @Override
            public void onOpen(@NonNull WebSocket webSocket, @NonNull Response response) {
                reconnectAttempt = 0;
                connected = true;
                notifyState(1, "已连接中继服务器");
            }

            @Override
            public void onMessage(@NonNull WebSocket webSocket, @NonNull String text) {
                handleEnvelope(text);
            }

            @Override
            public void onFailure(@NonNull WebSocket webSocket, @NonNull Throwable t,
                                  @Nullable Response response) {
                connected = false;
                notifyState(2, "连接失败：" + brief(t));
                scheduleReconnect();
            }

            @Override
            public void onClosed(@NonNull WebSocket webSocket, int code,
                                 @NonNull String reason) {
                connected = false;
                if (shouldRun) {
                    notifyState(2, "连接被关闭（" + code + " " + reason + "）");
                    scheduleReconnect();
                }
            }
        });
    }

    private void scheduleReconnect() {
        if (!shouldRun) {
            return;
        }
        long delay = Math.min(RECONNECT_BASE_MS * (1L << Math.min(reconnectAttempt, 5)),
                RECONNECT_MAX_MS);
        reconnectAttempt++;
        socket = null;
        new Thread(() -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (shouldRun) {
                connect();
            }
        }, "relay-reconnect").start();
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
        StateListener l = listener;
        if (l != null) {
            l.onStateChange(state, detail);
        }
    }
}
