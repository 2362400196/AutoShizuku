package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.util.Log;

import com.shizuku.toolbox.agent.CallerContext;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 轻量嵌入式 HTTP MCP 服务器（纯标准库实现，无第三方依赖）。
 *
 * 支持两种传输：
 * 1. Streamable HTTP（MCP 2025-03-26 / 2025-06-18）：POST /mcp，返回 application/json；
 *    GET /mcp 返回 405；DELETE /mcp 结束会话；initialize 响应带 Mcp-Session-Id。
 * 2. 旧版 HTTP+SSE（MCP 2024-11-05）：GET /sse 保持 SSE 流并给出 endpoint 事件，
 *    客户端向 /messages?sessionId=... POST 消息，响应通过 SSE 推送。
 *
 * 另提供 /health 与 / 信息页。若配置了 token，则所有接口（OPTIONS 除外）校验
 * Authorization: Bearer / X-Mcp-Token / ?token=。
 */
public final class McpServer {

    private static final String TAG = "McpServer";
    private static final int MAX_BODY = 2 * 1024 * 1024;
    private static final int MAX_LINE = 16 * 1024;
    private static final long SSE_PING_MS = 15_000L;

    private final Context appContext;
    private final int port;
    private volatile String token;
    private final McpCore core;

    private final Set<String> sessions = ConcurrentHashMap.newKeySet();
    private final Map<String, SseSession> sseSessions = new ConcurrentHashMap<>();
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private final Object startLock = new Object();

    private ServerSocket serverSocket;
    private volatile boolean running;

    public McpServer(Context context, int port, String token) {
        this.appContext = context.getApplicationContext();
        this.port = port;
        this.token = token == null ? "" : token.trim();
        this.core = new McpCore(this.appContext);
    }

    public int getPort() {
        return port;
    }

    public boolean isRunning() {
        return running;
    }

    public void setToken(String token) {
        this.token = token == null ? "" : token.trim();
    }

    /** 启动监听；端口被占用等情况抛出 IOException */
    public void start() throws IOException {
        synchronized (startLock) {
            if (running) {
                return;
            }
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", port));
            serverSocket = ss;
            running = true;
            Thread acceptThread = new Thread(() -> acceptLoop(ss), "mcp-accept-" + port);
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "MCP server listening on 0.0.0.0:" + port);
        }
    }

    public void stop() {
        synchronized (startLock) {
            running = false;
            ServerSocket ss = serverSocket;
            serverSocket = null;
            if (ss != null) {
                try {
                    ss.close();
                } catch (Throwable ignored) {
                }
            }
        }
        for (SseSession session : sseSessions.values()) {
            session.close();
        }
        sseSessions.clear();
        sessions.clear();
        pool.shutdownNow();
        Log.i(TAG, "MCP server stopped");
    }

    private void acceptLoop(ServerSocket ss) {
        while (running) {
            Socket socket = null;
            try {
                socket = ss.accept();
                final Socket s = socket;
                pool.execute(() -> handleConnection(s));
            } catch (Throwable t) {
                if (socket != null) {
                    try {
                        socket.close();
                    } catch (Throwable ignored) {
                    }
                }
                if (running) {
                    Log.w(TAG, "accept failed: " + t);
                }
            }
        }
    }

    // ------------------------------------------------------------ HTTP 入口

    private void handleConnection(Socket socket) {
        try {
            socket.setSoTimeout(30_000);
            socket.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = socket.getOutputStream();
            Request req = readRequest(in);
            if (req == null) {
                return;
            }
            if ("OPTIONS".equals(req.method)) {
                writeSimple(out, 204, null, null, null);
                return;
            }
            if (!isAuthorized(req)) {
                byte[] body = "{\"error\":\"unauthorized\",\"message\":\"缺少或错误的访问令牌（Authorization: Bearer <token>）\"}"
                        .getBytes(StandardCharsets.UTF_8);
                writeResponse(out, 401, "application/json; charset=utf-8", body, null,
                        "WWW-Authenticate: Bearer realm=\"shizuku-mcp\"");
                return;
            }
            // 按访问令牌识别调用方（模型/客户端）：信任令牌在 Agent 风险策略里免逐动作确认
            CallerContext.set(resolveCaller(req));
            switch (req.path) {
                case "/mcp":
                    handleMcpEndpoint(in, out, req);
                    return;
                case "/sse":
                    if (!"GET".equals(req.method)) {
                        writeSimple(out, 405, "text/plain; charset=utf-8",
                                "Method Not Allowed".getBytes(StandardCharsets.UTF_8), "Allow: GET");
                        return;
                    }
                    handleSseEndpoint(socket, out, req);
                    return;
                case "/messages":
                    handleLegacyMessages(in, out, req);
                    return;
                case "/health":
                    handleHealth(out);
                    return;
                case "/":
                    handleIndex(out);
                    return;
                default:
                    writeSimple(out, 404, "text/plain; charset=utf-8",
                            "Not Found".getBytes(StandardCharsets.UTF_8), null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "connection error: " + t);
        } finally {
            CallerContext.clear();
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------ Streamable HTTP /mcp

    private void handleMcpEndpoint(BufferedInputStream in, OutputStream out, Request req) throws Exception {
        if ("GET".equals(req.method)) {
            writeSimple(out, 405, "application/json; charset=utf-8",
                    "{\"error\":\"server does not offer GET SSE stream on /mcp; use POST /mcp\"}"
                            .getBytes(StandardCharsets.UTF_8),
                    "Allow: POST, DELETE, OPTIONS");
            return;
        }
        if ("DELETE".equals(req.method)) {
            String sid = req.headers.get("mcp-session-id");
            if (sid != null) {
                sessions.remove(sid);
            }
            writeSimple(out, 200, "application/json; charset=utf-8",
                    "{\"ok\":true}".getBytes(StandardCharsets.UTF_8), null);
            return;
        }
        if (!"POST".equals(req.method)) {
            writeSimple(out, 405, "text/plain; charset=utf-8",
                    "Method Not Allowed".getBytes(StandardCharsets.UTF_8),
                    "Allow: POST, DELETE, OPTIONS");
            return;
        }

        byte[] body = readBody(in, req.headers);
        String text = new String(body, StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) {
            writeJsonRpcError(out, null, -32700, "Parse error: empty body", 400, null);
            return;
        }
        Object parsed;
        try {
            parsed = new JSONTokener(text).nextValue();
        } catch (JSONException e) {
            writeJsonRpcError(out, null, -32700, "Parse error", 400, null);
            return;
        }

        List<JSONObject> messages = new ArrayList<>();
        boolean batch = parsed instanceof JSONArray;
        if (batch) {
            JSONArray arr = (JSONArray) parsed;
            if (arr.length() == 0) {
                writeJsonRpcError(out, null, -32600, "Invalid Request: empty batch", 400, null);
                return;
            }
            for (int i = 0; i < arr.length(); i++) {
                Object o = arr.opt(i);
                if (o instanceof JSONObject) {
                    messages.add((JSONObject) o);
                }
            }
        } else if (parsed instanceof JSONObject) {
            messages.add((JSONObject) parsed);
        } else {
            writeJsonRpcError(out, null, -32600, "Invalid Request", 400, null);
            return;
        }

        String sid = req.headers.get("mcp-session-id");
        if (sid != null && sid.trim().isEmpty()) {
            sid = null;
        }
        boolean hasInitialize = false;
        for (JSONObject m : messages) {
            if ("initialize".equals(m.optString("method", "")) && m.has("id") && !m.isNull("id")) {
                hasInitialize = true;
                break;
            }
        }
        if (hasInitialize) {
            sid = UUID.randomUUID().toString();
            sessions.add(sid);
        } else if (sid != null && !sessions.contains(sid)) {
            // 规范要求：未知会话返回 404，客户端会重新 initialize
            writeSimple(out, 404, "application/json; charset=utf-8",
                    "{\"error\":\"Session not found\"}".getBytes(StandardCharsets.UTF_8), null);
            return;
        }

        JSONArray responses = new JSONArray();
        for (JSONObject msg : messages) {
            if (!msg.has("id") || msg.isNull("id")) {
                // 通知（如 notifications/initialized）无需响应
                continue;
            }
            JSONObject resp = processMessage(msg);
            if (resp != null) {
                responses.put(resp);
            }
        }

        Map<String, String> extra = null;
        if (sid != null) {
            extra = new HashMap<>();
            extra.put("Mcp-Session-Id", sid);
        }
        if (responses.length() == 0) {
            writeSimple(out, 202, null, null, null, extra);
        } else {
            String payloadText = batch ? responses.toString() : responses.getJSONObject(0).toString();
            writeResponse(out, 200, "application/json",
                    payloadText.getBytes(StandardCharsets.UTF_8), extra, null);
        }
    }

    private JSONObject processMessage(JSONObject msg) {
        try {
            JSONObject resp = new JSONObject();
            resp.put("jsonrpc", "2.0");
            Object id = msg.has("id") ? msg.opt("id") : null;
            resp.put("id", id == null ? JSONObject.NULL : id);
            JSONObject result = core.route(msg);
            resp.put("result", result);
            return resp;
        } catch (McpCore.JsonRpcError e) {
            return errorResponse(msg, e.code, e.getMessage(), e.data);
        } catch (Throwable t) {
            Log.w(TAG, "process message failed", t);
            return errorResponse(msg, -32603,
                    "Internal error: " + (t.getMessage() == null ? t.toString() : t.getMessage()), null);
        }
    }

    private static JSONObject errorResponse(JSONObject msg, int code, String message, Object data) {
        try {
            JSONObject resp = new JSONObject();
            resp.put("jsonrpc", "2.0");
            Object id = msg == null ? null : (msg.has("id") ? msg.opt("id") : null);
            resp.put("id", id == null ? JSONObject.NULL : id);
            JSONObject error = new JSONObject();
            error.put("code", code);
            error.put("message", message == null ? "Error" : message);
            if (data != null) {
                error.put("data", data);
            }
            resp.put("error", error);
            return resp;
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private void writeJsonRpcError(OutputStream out, Object id, int code, String message,
                                   int status, Map<String, String> extra) throws IOException {
        try {
            JSONObject resp = new JSONObject();
            resp.put("jsonrpc", "2.0");
            resp.put("id", id == null ? JSONObject.NULL : id);
            JSONObject error = new JSONObject();
            error.put("code", code);
            error.put("message", message);
            resp.put("error", error);
            writeResponse(out, status, "application/json",
                    resp.toString().getBytes(StandardCharsets.UTF_8), extra, null);
        } catch (JSONException e) {
            writeSimple(out, 500, "text/plain; charset=utf-8",
                    "Internal error".getBytes(StandardCharsets.UTF_8), null);
        }
    }

    // ------------------------------------------------------------ 旧版 HTTP+SSE

    private void handleSseEndpoint(Socket socket, OutputStream out, Request req) throws IOException {
        String sid = UUID.randomUUID().toString();
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: keep-alive\r\n"
                + "Access-Control-Allow-Origin: *\r\n"
                + "X-Accel-Buffering: no\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.UTF_8));
        out.flush();
        SseSession session = new SseSession(socket, out);
        sseSessions.put(sid, session);
        try {
            String endpoint = "/messages?sessionId=" + sid;
            String qToken = req.query.get("token");
            if (qToken == null || qToken.isEmpty()) {
                qToken = presentedToken(req);
            }
            if (qToken != null && !qToken.isEmpty()) {
                try {
                    endpoint += "&token=" + URLEncoder.encode(qToken, "UTF-8");
                } catch (Exception ignored) {
                }
            }
            session.sendEvent("endpoint", endpoint);
            while (running && !session.isClosed()) {
                if (!session.sleep(SSE_PING_MS)) {
                    break;
                }
                try {
                    session.sendComment("ping");
                } catch (IOException e) {
                    break;
                }
            }
        } catch (IOException ignored) {
        } finally {
            sseSessions.remove(sid);
            session.close();
        }
    }

    private void handleLegacyMessages(BufferedInputStream in, OutputStream out, Request req) throws IOException {
        if (!"POST".equals(req.method)) {
            writeSimple(out, 405, "text/plain; charset=utf-8",
                    "Method Not Allowed".getBytes(StandardCharsets.UTF_8), "Allow: POST");
            return;
        }
        final String sid = req.query.get("sessionId");
        final SseSession session = sid == null ? null : sseSessions.get(sid);
        if (session == null || session.isClosed()) {
            writeJsonRpcError(out, null, -32000, "Unknown or expired SSE sessionId", 404, null);
            return;
        }
        byte[] body = readBody(in, req.headers);
        String text = new String(body, StandardCharsets.UTF_8).trim();
        final List<JSONObject> messages = new ArrayList<>();
        try {
            Object parsed = new JSONTokener(text).nextValue();
            if (parsed instanceof JSONObject) {
                messages.add((JSONObject) parsed);
            } else if (parsed instanceof JSONArray) {
                JSONArray arr = (JSONArray) parsed;
                for (int i = 0; i < arr.length(); i++) {
                    Object o = arr.opt(i);
                    if (o instanceof JSONObject) {
                        messages.add((JSONObject) o);
                    }
                }
            } else {
                throw new JSONException("not an object");
            }
        } catch (JSONException e) {
            writeJsonRpcError(out, null, -32700, "Parse error", 400, null);
            return;
        }
        // 先回复 202，再异步处理并通过 SSE 推送响应
        writeSimple(out, 202, null, null, null);
        pool.execute(() -> {
            for (JSONObject msg : messages) {
                if (!msg.has("id") || msg.isNull("id")) {
                    continue;
                }
                JSONObject resp = processMessage(msg);
                try {
                    session.sendEvent("message", resp.toString());
                } catch (IOException e) {
                    session.close();
                    break;
                }
            }
        });
    }

    private static final class SseSession {
        final Socket socket;
        final OutputStream out;
        final Object writeLock = new Object();
        volatile boolean closed;

        SseSession(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        boolean isClosed() {
            return closed || socket.isClosed();
        }

        void sendEvent(String event, String data) throws IOException {
            synchronized (writeLock) {
                String payload = "event: " + event + "\ndata: " + data + "\n\n";
                out.write(payload.getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }

        void sendComment(String comment) throws IOException {
            synchronized (writeLock) {
                out.write((": " + comment + "\n\n").getBytes(StandardCharsets.UTF_8));
                out.flush();
            }
        }

        boolean sleep(long ms) {
            long end = System.currentTimeMillis() + ms;
            while (!closed && System.currentTimeMillis() < end) {
                if (socket.isClosed()) {
                    return false;
                }
                long remain = end - System.currentTimeMillis();
                if (remain <= 0) {
                    break;
                }
                try {
                    Thread.sleep(Math.min(500, remain));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return !closed && !socket.isClosed();
        }

        void close() {
            closed = true;
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------ 信息页

    private void handleHealth(OutputStream out) throws IOException {
        try {
            JSONObject o = new JSONObject();
            o.put("status", "ok");
            o.put("name", McpCore.SERVER_NAME);
            o.put("version", McpCore.SERVER_VERSION);
            o.put("port", port);
            o.put("transports", new JSONArray().put("streamable-http").put("sse"));
            o.put("endpoints", new JSONObject()
                    .put("mcp", "/mcp")
                    .put("sse", "/sse")
                    .put("messages", "/messages"));
            o.put("auth", token.isEmpty() ? "none" : "bearer");
            writeResponse(out, 200, "application/json; charset=utf-8",
                    o.toString().getBytes(StandardCharsets.UTF_8), null, null);
        } catch (JSONException e) {
            writeSimple(out, 500, "text/plain; charset=utf-8",
                    "Internal error".getBytes(StandardCharsets.UTF_8), null);
        }
    }

    private void handleIndex(OutputStream out) throws IOException {
        String html = "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Shizuku Toolbox MCP Server</title>"
                + "<style>body{font-family:system-ui,sans-serif;margin:0;padding:24px;background:#f4f8f7;color:#10201e}"
                + "main{max-width:720px;margin:0 auto;background:#fff;border:1px solid #d5e3e0;border-radius:20px;padding:24px}"
                + "h1{font-size:20px;margin:0 0 8px}p{line-height:1.6;color:#4b635f}"
                + "code{background:#edf5f3;padding:2px 6px;border-radius:6px;font-size:13px}"
                + "li{margin:6px 0;color:#4b635f}ul{padding-left:20px}</style></head><body><main>"
                + "<h1>Shizuku Toolbox · MCP Server</h1>"
                + "<p>版本 " + McpCore.SERVER_VERSION + " · 端口 " + port + "</p>"
                + "<p>把手机截屏、点击、滑动等能力以 MCP 协议提供给 AI 客户端。</p>"
                + "<ul><li>Streamable HTTP：<code>POST /mcp</code></li>"
                + "<li>旧版 SSE：<code>GET /sse</code> + <code>POST /messages</code></li>"
                + "<li>健康检查：<code>GET /health</code></li></ul>"
                + "<p>鉴权：" + (token.isEmpty() ? "未启用" : "Bearer Token / X-Mcp-Token / ?token=")
                + "。请求头示例：<code>Authorization: Bearer &lt;token&gt;</code></p>"
                + "<p>在应用「设置」页面可查看连接地址、令牌与客户端配置。</p>"
                + "</main></body></html>";
        writeResponse(out, 200, "text/html; charset=utf-8",
                html.getBytes(StandardCharsets.UTF_8), null, null);
    }

    // ------------------------------------------------------------ 请求解析与响应

    private static final class Request {
        String method;
        String path;
        Map<String, String> headers = new HashMap<>();
        Map<String, String> query = new HashMap<>();
    }

    private Request readRequest(InputStream in) throws IOException {
        String line = readLine(in);
        if (line == null || line.trim().isEmpty()) {
            return null;
        }
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 2) {
            return null;
        }
        Request req = new Request();
        req.method = parts[0].toUpperCase(Locale.US);
        String target = parts[1];
        String header;
        while ((header = readLine(in)) != null) {
            if (header.isEmpty()) {
                break;
            }
            int idx = header.indexOf(':');
            if (idx > 0) {
                req.headers.put(header.substring(0, idx).trim().toLowerCase(Locale.US),
                        header.substring(idx + 1).trim());
            }
        }
        req.path = target;
        int q = target.indexOf('?');
        if (q >= 0) {
            req.path = target.substring(0, q);
            parseQuery(target.substring(q + 1), req.query);
        }
        return req;
    }

    private static void parseQuery(String query, Map<String, String> out) {
        if (query == null || query.isEmpty()) {
            return;
        }
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String k = eq >= 0 ? pair.substring(0, eq) : pair;
            String v = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                out.put(URLDecoder.decode(k, "UTF-8"), URLDecoder.decode(v, "UTF-8"));
            } catch (Exception ignored) {
                out.put(k, v);
            }
        }
    }

    /** 提取请求携带的令牌：Authorization: Bearer / X-Mcp-Token / ?token= */
    private static String presentedToken(Request req) {
        String auth = req.headers.get("authorization");
        if (auth != null && auth.length() > 7
                && auth.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String t = auth.substring(7).trim();
            if (!t.isEmpty()) {
                return t;
            }
        }
        String xToken = req.headers.get("x-mcp-token");
        if (xToken != null && !xToken.trim().isEmpty()) {
            return xToken.trim();
        }
        String qToken = req.query.get("token");
        return qToken == null ? "" : qToken.trim();
    }

    private boolean isAuthorized(Request req) {
        String required = token;
        // 未启用主令牌鉴权：保持旧行为，直接放行（调用方按 anonymous 处理）
        if (required == null || required.isEmpty()) {
            return true;
        }
        String presented = presentedToken(req);
        if (presented.isEmpty()) {
            return false;
        }
        if (required != null && !required.isEmpty() && constantTimeEquals(required, presented)) {
            return true;
        }
        // 调用方令牌（App「设置」页创建）同样可以通过鉴权
        return CallerTokens.findByToken(appContext, presented) != null;
    }

    /**
     * 当前请求的调用方身份：主令牌=默认令牌（是否受信任取 App「设置」页的「信任默认令牌」开关，默认信任）；
     * 调用方令牌按其自身的信任开关。
     */
    private CallerContext.Caller resolveCaller(Request req) {
        String presented = presentedToken(req);
        String required = token;
        if (presented.isEmpty()) {
            return required == null || required.isEmpty()
                    ? CallerContext.Caller.anonymous() : mainCaller();
        }
        if (required != null && !required.isEmpty() && constantTimeEquals(required, presented)) {
            return mainCaller();
        }
        CallerTokens.Entry e = CallerTokens.findByToken(appContext, presented);
        if (e != null) {
            return new CallerContext.Caller(e.id, e.name, e.trusted, "token");
        }
        if (required == null || required.isEmpty()) {
            // 未启用主令牌鉴权：未知令牌按匿名处理
            return CallerContext.Caller.anonymous();
        }
        return mainCaller();
    }

    /** 主令牌（默认令牌）：按本机「信任默认令牌」开关决定是否免逐动作确认（默认信任，v1.26） */
    private CallerContext.Caller mainCaller() {
        return CallerContext.Caller.main(McpConfig.isTrustMainToken(appContext));
    }

    private static boolean constantTimeEquals(String a, String b) {
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        if (x.length != y.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < x.length; i++) {
            diff |= x[i] ^ y[i];
        }
        return diff == 0;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(128);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            bos.write(c);
            if (bos.size() > MAX_LINE) {
                throw new IOException("line too long");
            }
        }
        if (c == -1 && bos.size() == 0) {
            return null;
        }
        String s = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (s.endsWith("\r")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static byte[] readBody(BufferedInputStream in, Map<String, String> headers) throws IOException {
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.US).contains("chunked")) {
            return readChunked(in);
        }
        String cl = headers.get("content-length");
        int len = 0;
        if (cl != null) {
            try {
                len = Integer.parseInt(cl.trim());
            } catch (NumberFormatException e) {
                throw new IOException("invalid content-length");
            }
        }
        if (len <= 0) {
            return new byte[0];
        }
        if (len > MAX_BODY) {
            throw new IOException("request body too large");
        }
        byte[] buf = new byte[len];
        int off = 0;
        while (off < len) {
            int n = in.read(buf, off, len - off);
            if (n < 0) {
                throw new IOException("unexpected EOF");
            }
            off += n;
        }
        return buf;
    }

    private static byte[] readChunked(BufferedInputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        while (true) {
            String line = readLine(in);
            if (line == null) {
                throw new IOException("bad chunk header");
            }
            int semi = line.indexOf(';');
            if (semi >= 0) {
                line = line.substring(0, semi);
            }
            int size;
            try {
                size = Integer.parseInt(line.trim(), 16);
            } catch (NumberFormatException e) {
                throw new IOException("bad chunk size");
            }
            if (size == 0) {
                String trailer;
                while ((trailer = readLine(in)) != null && !trailer.isEmpty()) {
                    // ignore trailers
                }
                break;
            }
            if (bos.size() + size > MAX_BODY) {
                throw new IOException("request body too large");
            }
            byte[] chunk = new byte[size];
            int off = 0;
            while (off < size) {
                int n = in.read(chunk, off, size - off);
                if (n < 0) {
                    throw new IOException("unexpected EOF");
                }
                off += n;
            }
            bos.write(chunk);
            readLine(in); // trailing CRLF
        }
        return bos.toByteArray();
    }

    private static void writeSimple(OutputStream out, int status, String contentType,
                                    byte[] body, String extraLine) throws IOException {
        writeResponse(out, status, contentType, body, null, extraLine);
    }

    private static void writeSimple(OutputStream out, int status, String contentType,
                                    byte[] body, String extraLine, Map<String, String> extra) throws IOException {
        writeResponse(out, status, contentType, body, extra, extraLine);
    }

    private static void writeResponse(OutputStream out, int status, String contentType,
                                      byte[] body, Map<String, String> extra, String extraLine) throws IOException {
        byte[] payload = body == null ? new byte[0] : body;
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reasonPhrase(status)).append("\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type, Authorization, X-Mcp-Token, Mcp-Session-Id, MCP-Protocol-Version, Accept\r\n");
        sb.append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n");
        sb.append("Access-Control-Expose-Headers: Mcp-Session-Id, MCP-Protocol-Version\r\n");
        if (contentType != null) {
            sb.append("Content-Type: ").append(contentType).append("\r\n");
        }
        sb.append("Content-Length: ").append(payload.length).append("\r\n");
        sb.append("Connection: close\r\n");
        if (extraLine != null && !extraLine.isEmpty()) {
            sb.append(extraLine).append("\r\n");
        }
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
            }
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        if (payload.length > 0) {
            out.write(payload);
        }
        out.flush();
    }

    private static String reasonPhrase(int status) {
        switch (status) {
            case 200:
                return "OK";
            case 202:
                return "Accepted";
            case 204:
                return "No Content";
            case 400:
                return "Bad Request";
            case 401:
                return "Unauthorized";
            case 404:
                return "Not Found";
            case 405:
                return "Method Not Allowed";
            case 500:
                return "Internal Server Error";
            default:
                return "";
        }
    }
}
