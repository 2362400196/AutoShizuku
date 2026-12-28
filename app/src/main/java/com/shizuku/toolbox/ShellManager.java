package com.shizuku.toolbox;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.util.Base64;
import android.util.Log;

import com.shizuku.toolbox.agent.VirtualDisplayEventSource;
import com.shizuku.toolbox.service.ShellUserService;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * 以 Shizuku 提供的 shell / root 身份执行命令与截屏，支持两种执行通道：
 * 1. 远程进程（首选）：通过 Shizuku 主服务的 newProcess 直接启动子进程（见 {@link RemoteShell}），
 *    无需托管 UserService，冷启动即用、无进程托管兼容性问题；
 * 2. UserService（备用）：Shizuku 在独立进程中托管 {@link ShellUserService}，
 *    Shizuku 授权后即在后台预连接（进程常驻、模型/身份就绪），当远程进程通道
 *    异常时（如 newProcess 不可用）自动接管本次调用。
 * 所有回调都会在主线程触发。
 */
public final class ShellManager {

    private static final String TAG = "ShellManager";

    /** 远程进程通道失败后，等待备用 UserService 连接的最长时间 */
    private static final long BACKUP_WAIT_MS = 2000;
    private static final int DEFAULT_TIMEOUT_SEC = 20;
    private static final int MAX_OUTPUT_CHARS = 120_000;
    private static final int MAX_REMOTE_EXEC_BYTES = 1024 * 1024;
    private static final int MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024;

    public interface Callback {
        void onResult(ExecResult result);
    }

    public interface StateListener {
        void onShellStateChanged();
    }

    public interface ScreenshotCallback {
        /** 成功时 bitmap 非空；失败时 bitmap 为 null 且 error 为失败原因 */
        void onScreenshot(Bitmap bitmap, String error);
    }

    public static final class ExecResult {
        public final int exitCode;
        public final String output;
        public final boolean timedOut;
        public final boolean ok;

        public ExecResult(int exitCode, String output, boolean timedOut, boolean ok) {
            this.exitCode = exitCode;
            this.output = output == null ? "" : output;
            this.timedOut = timedOut;
            this.ok = ok;
        }

        static ExecResult parse(String raw) {
            if (raw == null) {
                return new ExecResult(-1, "", false, false);
            }
            if (!raw.startsWith("__EXIT__:")) {
                return new ExecResult(0, raw, false, true);
            }
            int newline = raw.indexOf('\n');
            String head = newline < 0 ? raw.substring(9) : raw.substring(9, newline);
            String output = newline < 0 ? "" : raw.substring(newline + 1);
            int code = -1;
            boolean timedOut = false;
            try {
                String[] parts = head.split(":");
                code = Integer.parseInt(parts[0]);
                timedOut = parts.length > 1 && "1".equals(parts[1]);
            } catch (Throwable ignored) {
            }
            return new ExecResult(code, output, timedOut, !timedOut && code == 0);
        }
    }

    private static volatile ShellManager instance;

    private final Context appContext;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<>();
    private final Object serviceLock = new Object();
    private final Shizuku.UserServiceArgs serviceArgs;

    private volatile IShellService service;
    private volatile boolean bindRequested;
    private volatile String identity;

    public static ShellManager get(Context context) {
        if (instance == null) {
            synchronized (ShellManager.class) {
                if (instance == null) {
                    instance = new ShellManager(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private ShellManager(Context appContext) {
        this.appContext = appContext;
        this.serviceArgs = new Shizuku.UserServiceArgs(
                new ComponentName(appContext.getPackageName(), ShellUserService.class.getName()))
                .daemon(false)
                .tag("shell")
                .version(BuildConfig.VERSION_CODE)
                .processNameSuffix("shell")
                .debuggable(BuildConfig.DEBUG);
        // 虚拟屏事件源订阅钩子：EventWaiter 有等待者时通知 VdHost 开启/关闭帧事件推送
        VirtualDisplayEventSource.setWatchHook(this::vdSetWatch);
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder != null && binder.pingBinder()) {
                service = IShellService.Stub.asInterface(binder);
                Log.i(TAG, "UserService connected: " + name);
                ShizukuState.log("备用通道 UserService 已连接");
                synchronized (serviceLock) {
                    serviceLock.notifyAll();
                }
                notifyState();
                fetchIdentity();
            } else {
                service = null;
                notifyState();
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            identity = null;
            bindRequested = false;
            Log.i(TAG, "UserService disconnected: " + name);
            ShizukuState.log("备用通道 UserService 已断开");
            synchronized (serviceLock) {
                serviceLock.notifyAll();
            }
            notifyState();
        }
    };

    private void fetchIdentity() {
        final IShellService s = service;
        if (s == null) {
            return;
        }
        executor.execute(() -> {
            try {
                identity = s.getIdentity();
                notifyState();
            } catch (Throwable t) {
                Log.w(TAG, "getIdentity failed", t);
            }
        });
    }

    /** 后台预连接备用 UserService（幂等，失败不会抛出异常）。 */
    public void bind() {
        if (service != null || bindRequested) {
            return;
        }
        if (!ShizukuState.isReady()) {
            return;
        }
        try {
            bindRequested = true;
            Shizuku.bindUserService(serviceArgs, connection);
            Log.i(TAG, "bindUserService requested");
            ShizukuState.log("后台预连接备用 UserService");
            notifyState();
        } catch (Throwable t) {
            bindRequested = false;
            Log.w(TAG, "bindUserService failed", t);
            ShizukuState.log("预连接 UserService 失败：" + t.getMessage());
            notifyState();
        }
    }

    /** Binder 断开时重置状态，以便下次重新连接 */
    public void reset() {
        service = null;
        identity = null;
        bindRequested = false;
        synchronized (serviceLock) {
            serviceLock.notifyAll();
        }
        notifyState();
    }

    /** 备用 UserService 是否已连接 */
    public boolean isConnected() {
        return service != null;
    }

    public boolean isBinding() {
        return bindRequested && service == null;
    }

    /** 备用 UserService 连接后的身份描述 */
    public String getIdentityText() {
        return identity;
    }

    public void addListener(StateListener listener) {
        listeners.addIfAbsent(listener);
    }

    public void removeListener(StateListener listener) {
        listeners.remove(listener);
    }

    private void notifyState() {
        mainHandler.post(() -> {
            for (StateListener listener : listeners) {
                listener.onShellStateChanged();
            }
        });
    }

    /**
     * 远程进程备用通道：远程进程执行抛异常（通道级失败）时，等备用 UserService 接管。
     * 仅在后台线程调用；返回 null 表示备用通道也不可用。
     */
    private ExecResult tryUserServiceExec(String command, int timeout, Throwable cause) {
        if (!ShizukuState.isReady()) {
            return null;
        }
        ShizukuState.log("远程进程执行异常（" + cause.getMessage() + "），尝试备用 UserService");
        bind();
        IShellService s = awaitService(BACKUP_WAIT_MS);
        if (s == null) {
            return null;
        }
        try {
            return ExecResult.parse(s.exec(command, timeout));
        } catch (Throwable t2) {
            Log.w(TAG, "UserService backup exec failed", t2);
            return null;
        }
    }

    /**
     * 在后台线程执行命令。
     */
    public void exec(String command, int timeoutSec, Callback callback) {
        final int timeout = timeoutSec > 0 ? timeoutSec : DEFAULT_TIMEOUT_SEC;
        executor.execute(() -> postResult(callback, execCore(command, timeout)));
    }

    /**
     * 同步执行命令（禁止在主线程调用）。复用内部单线程执行器，等待结果返回。
     * 供录制器等需要在自有工作线程上按顺序执行多条命令的场景使用。
     */
    public ExecResult execSync(String command, int timeoutSec) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw new IllegalStateException("execSync 不能在主线程调用");
        }
        final int timeout = timeoutSec > 0 ? timeoutSec : DEFAULT_TIMEOUT_SEC;
        java.util.concurrent.Future<ExecResult> f = executor.submit(() -> execCore(command, timeout));
        return f.get(timeout + 30L, TimeUnit.SECONDS);
    }

    /**
     * 实际执行逻辑：首选远程进程通道；命令本身的非零退出码属于正常结果，不做通道切换；
     * 仅当远程通道本身异常时才尝试备用 UserService。必须在后台线程调用。
     */
    private ExecResult execCore(String command, int timeout) {
        if (!ShizukuState.isReady()) {
            return new ExecResult(-1,
                    "Shizuku 未连接或未授权。请确认 Shizuku 正在运行，并在「概览」页完成授权。",
                    false, false);
        }
        try {
            RemoteShell.Run r = RemoteShell.run(command, timeout, MAX_REMOTE_EXEC_BYTES);
            String out = new String(r.stdout, StandardCharsets.UTF_8);
            if (!r.stderr.isEmpty()) {
                if (!out.isEmpty() && !out.endsWith("\n")) {
                    out += "\n";
                }
                out += r.stderr;
            }
            if (out.length() > MAX_OUTPUT_CHARS) {
                out = out.substring(0, MAX_OUTPUT_CHARS) + "\n…（输出过长已截断）";
            }
            return new ExecResult(r.exitCode, out, r.timedOut,
                    !r.timedOut && r.exitCode == 0);
        } catch (Throwable t) {
            Log.w(TAG, "remote exec failed", t);
            ExecResult backup = tryUserServiceExec(command, timeout, t);
            if (backup != null) {
                return backup;
            }
            return new ExecResult(-1, "远程执行失败：" + t, false, false);
        }
    }

    private void postResult(Callback callback, ExecResult result) {
        mainHandler.post(() -> callback.onResult(result));
    }

    /** 流式命令的逐行回调（getevent 等长驻命令） */
    public interface StreamLineListener {
        void onLine(String line);
    }

    /** 流式命令结束回调；error 非空表示异常退出 */
    public interface StreamEndCallback {
        void onEnd(String error);
    }

    /**
     * 启动长驻流式命令（走 Shizuku 远程进程），在专用线程逐行回调 stdout。
     * 用返回的句柄调用 stop() 结束进程。句柄线程安全。
     */
    public StreamHandle execStream(String command, StreamLineListener lineListener,
                                   StreamEndCallback endCallback) {
        StreamHandle handle = new StreamHandle(command, lineListener, endCallback);
        handle.start();
        return handle;
    }

    /** 一次 execStream 的会话句柄 */
    public final class StreamHandle {
        private final String command;
        private final StreamLineListener lineListener;
        private final StreamEndCallback endCallback;
        private volatile Process process;
        private volatile boolean stoppedByUser;

        private StreamHandle(String command, StreamLineListener lineListener,
                             StreamEndCallback endCallback) {
            this.command = command;
            this.lineListener = lineListener;
            this.endCallback = endCallback;
        }

        private void start() {
            Thread worker = new Thread(() -> {
                String error = null;
                try {
                    if (!ShizukuState.isReady()) {
                        error = "Shizuku 未连接或未授权";
                    } else {
                        Process p = RemoteShell.spawn(command);
                        process = p;
                        try (java.io.BufferedReader reader = new java.io.BufferedReader(
                                new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8), 8192)) {
                            String line;
                            while ((line = reader.readLine()) != null) {
                                lineListener.onLine(line);
                            }
                        }
                        p.waitFor();
                    }
                } catch (Throwable t) {
                    if (!stoppedByUser) {
                        error = "流式命令执行失败：" + t.getMessage();
                    }
                }
                String finalError = error;
                mainHandler.post(() -> endCallback.onEnd(finalError));
            }, "shell-stream");
            worker.setDaemon(true);
            worker.start();
        }

        /** 结束进程（用户主动停止） */
        public void stop() {
            stoppedByUser = true;
            Process p = process;
            if (p != null) {
                try {
                    p.destroy();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 执行 screencap 并解码为 Bitmap。
     * 首选远程进程 raw 模式（screencap 不做 PNG 编码，实测约 0.18s，而 screencap -p 约 1.66s），
     * raw 数据在应用端转换为 Bitmap；远程通道异常时备用 UserService 截屏接管；
     * 格式不符时最后回退 PNG。
     */
    public void screenshot(ScreenshotCallback callback) {
        executor.execute(() -> {
            if (!ShizukuState.isReady()) {
                postScreenshot(callback, null,
                        "Shizuku 未连接或未授权。请确认 Shizuku 正在运行，并在「概览」页完成授权。");
                return;
            }
            // ① 首选：远程进程 raw 截屏
            try {
                RemoteShell.Run r = RemoteShell.run("screencap", 15, MAX_SCREENSHOT_BYTES);
                Bitmap rawBitmap = decodeRawScreenshot(r.stdout);
                if (rawBitmap != null) {
                    postScreenshot(callback, rawBitmap, null);
                    return;
                }
                if (r.stderr != null && !r.stderr.trim().isEmpty()) {
                    Log.w(TAG, "raw screenshot failed, fallback: " + r.stderr.trim());
                }
            } catch (Throwable t) {
                Log.w(TAG, "remote raw screenshot failed", t);
                // ② 备用：UserService 截屏（进程返回 PFD，不落盘）
                if (ShizukuState.isReady()) {
                    ShizukuState.log("远程进程截屏异常（" + t.getMessage() + "），尝试备用 UserService");
                    bind();
                    IShellService s = awaitService(BACKUP_WAIT_MS);
                    if (s != null) {
                        ParcelFileDescriptor pfd = null;
                        try {
                            pfd = s.screenshot();
                            if (pfd != null) {
                                byte[] data;
                                try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(pfd)) {
                                    pfd = null; // 由 AutoCloseInputStream 负责关闭
                                    ByteArrayOutputStream bos = new ByteArrayOutputStream(2 * 1024 * 1024);
                                    byte[] buf = new byte[32 * 1024];
                                    int n;
                                    while ((n = in.read(buf)) != -1) {
                                        bos.write(buf, 0, n);
                                    }
                                    data = bos.toByteArray();
                                }
                                postDecodedScreenshot(callback, data, "");
                                return;
                            }
                        } catch (Throwable t2) {
                            if (pfd != null) {
                                try {
                                    pfd.close();
                                } catch (Throwable ignored) {
                                }
                            }
                            Log.w(TAG, "UserService backup screenshot failed", t2);
                        }
                    }
                }
            }
            // ③ 最后回退：远程进程 PNG
            try {
                RemoteShell.Run r = RemoteShell.run("screencap -p", 15, MAX_SCREENSHOT_BYTES);
                postDecodedScreenshot(callback, r.stdout, r.stderr);
            } catch (Throwable t) {
                Log.w(TAG, "remote screenshot failed", t);
                postScreenshot(callback, null, "截屏失败：" + t);
            }
        });
    }

    /**
     * 解析 screencap 无参数（raw）输出：16 字节头部（小端 int：width, height, format, colorspace）
     * 之后是 width*height 个 RGBA_8888 像素。为兼容头部长度差异，用总长度反推像素起点。
     */
    private static Bitmap decodeRawScreenshot(byte[] data) {
        if (data == null || data.length < 16 + 4) {
            return null;
        }
        try {
            java.nio.ByteBuffer header = java.nio.ByteBuffer.wrap(data, 0, 12)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int w = header.getInt(0);
            int h = header.getInt(4);
            int format = header.getInt(8);
            if (w <= 0 || h <= 0 || w > 20000 || h > 20000) {
                return null;
            }
            if (format != 1 && format != 2) {
                return null; // 仅处理 RGBA_8888 / RGBX_8888
            }
            long pixelBytes = (long) w * h * 4L;
            long headerBytes = data.length - pixelBytes;
            if (headerBytes < 12 || headerBytes > 64) {
                return null;
            }
            int offset = (int) headerBytes;
            int n = w * h;
            int[] pixels = new int[n];
            for (int i = 0, o = offset; i < n; i++, o += 4) {
                int r = data[o] & 0xFF;
                int g = data[o + 1] & 0xFF;
                int b = data[o + 2] & 0xFF;
                pixels[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
            }
            return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            Log.w(TAG, "decode raw screenshot failed", t);
            return null;
        }
    }

    private void postDecodedScreenshot(ScreenshotCallback callback, byte[] data, String stderr) {
        if (data == null || data.length == 0) {
            String msg = "截屏无输出（当前界面可能禁止截屏）";
            if (stderr != null && !stderr.trim().isEmpty()) {
                msg += "：" + stderr.trim();
            }
            postScreenshot(callback, null, msg);
            return;
        }
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inPreferredConfig = Bitmap.Config.RGB_565;
        Bitmap bitmap = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (bitmap == null) {
            postScreenshot(callback, null, "截屏数据无法解码");
            return;
        }
        postScreenshot(callback, bitmap, null);
    }

    private void postScreenshot(ScreenshotCallback callback, Bitmap bitmap, String error) {
        mainHandler.post(() -> callback.onScreenshot(bitmap, error));
    }

    // ------------------------------------------------------------ 虚拟屏（独立宿主进程）

    // 虚拟屏宿主以 shell 身份由 app_process 启动，不依赖 Shizuku UserService
    // （部分 Android 16/17 机型上 UserService 会因 LoadedApk.makeApplicationInner 空指针崩溃）。
    // 应用与宿主通过 127.0.0.1 固定端口上的本地 socket 通信，宿主在客户端断开后自动退出。
    private static final String VD_HOST_PORT = "28471";
    private static final int VD_HOST_PORT_NUM = 28471;
    private static final String VD_HOST_DEX = "/data/local/tmp/autoshizuku_vd.dex";
    private static final String VD_HOST_PID_FILE = "/data/local/tmp/autoshizuku_vd.pid";
    private static final String VD_HOST_NAME = "autoshizuku_vd";
    private static final String VD_HOST_CLASS = "com.shizuku.toolbox.vd.VdHost";
    private static final String VD_HOST_HELLO_PREFIX = "OK VDHOST/";
    /** VDHOST/2 起支持 WATCH 订阅 + EVENT FRAME 帧到达推送 */
    private static final int VD_HOST_VERSION_PUSH = 2;

    private final Object vdLock = new Object();
    private Process vdProcess;
    private Socket vdSocket;
    private BufferedInputStream vdIn;
    private OutputStream vdOut;
    private int vdHostVersion;
    private boolean vdPushCapable;
    private int vdActiveDisplayId;

    /** 创建离屏虚拟屏，返回 JSON：{ok, displayId, width, height, dpi} 或 {ok:false, error}。禁止在UI线程调用 */
    public String vdCreateSync(int width, int height, int dpi) throws Exception {
        synchronized (vdLock) {
            ensureVdHostLocked();
            final String resp;
            try {
                resp = vdRequestLocked("CREATE " + width + " " + height + " " + dpi);
            } catch (IOException e) {
                closeVdLocked();
                throw e;
            }
            if (resp.startsWith("OK ")) {
                String id = resp.substring(3).trim();
                int displayId = -1;
                try {
                    displayId = Integer.parseInt(id.trim());
                } catch (Throwable ignored) {
                }
                if (displayId > 0) {
                    vdActiveDisplayId = displayId;
                    VirtualDisplayEventSource.onDisplayState(displayId, true, vdPushCapable);
                }
                return "{\"ok\":true,\"displayId\":" + id + ",\"width\":" + width
                        + ",\"height\":" + height + ",\"dpi\":" + dpi + "}";
            }
            String err = resp.startsWith("ERR ") ? resp.substring(4) : resp;
            return "{\"ok\":false,\"error\":\"" + jsonEscape(err) + "\"}";
        }
    }

    /** 查询虚拟屏状态 JSON：{active, displayId, width, height, dpi}；不主动拉起宿主。禁止在UI线程调用 */
    public String vdStatusSync() throws Exception {
        synchronized (vdLock) {
            if (vdSocket == null && !tryConnectVdLocked(true)) {
                return "{\"active\":false}";
            }
            try {
                String resp = vdRequestLocked("STATUS");
                if (resp.startsWith("OK 1 ")) {
                    String[] p = resp.split(" ");
                    if (p.length >= 6) {
                        int displayId = -1;
                        try {
                            displayId = Integer.parseInt(p[2]);
                        } catch (Throwable ignored) {
                        }
                        if (displayId > 0) {
                            vdActiveDisplayId = displayId;
                            VirtualDisplayEventSource.onDisplayState(displayId, true, vdPushCapable);
                        }
                        return "{\"active\":true,\"displayId\":" + p[2] + ",\"width\":" + p[3]
                                + ",\"height\":" + p[4] + ",\"dpi\":" + p[5] + "}";
                    }
                }
                markVirtualDisplayInactiveLocked();
                return "{\"active\":false}";
            } catch (Exception e) {
                closeVdLocked();
                return "{\"active\":false}";
            }
        }
    }

    /** 销毁虚拟屏（宿主保留，下次创建可复用）。禁止在UI线程调用 */
    public void vdDestroySync() throws Exception {
        synchronized (vdLock) {
            if (vdSocket == null) {
                return;
            }
            try {
                vdRequestLocked("DESTROY");
                markVirtualDisplayInactiveLocked();
            } catch (IOException e) {
                closeVdLocked();
            }
        }
    }

    private void markVirtualDisplayInactiveLocked() {
        int id = vdActiveDisplayId;
        vdActiveDisplayId = 0;
        if (id > 0) {
            VirtualDisplayEventSource.onDisplayState(id, false, false);
        } else {
            VirtualDisplayEventSource.onHostUnavailable();
        }
    }

    /**
     * 订阅/退订虚拟屏帧到达事件（由 VirtualDisplayEventSource 监听者增减触发）。
     * 旧宿主（VDHOST/1）不支持 WATCH，直接忽略（事件源 pushCapable=false 走降级兜底）。
     */
    private void vdSetWatch(boolean on) {
        synchronized (vdLock) {
            if (vdSocket == null || vdHostVersion < VD_HOST_VERSION_PUSH) {
                return;
            }
            try {
                vdOut.write(("WATCH " + (on ? 1 : 0) + "\n").getBytes(StandardCharsets.US_ASCII));
                vdOut.flush();
                readVdResponseLine();
            } catch (Throwable t) {
                // 宿主连接异常：标记虚拟屏不可用并关闭连接，等待者会收到 SOURCE_UNAVAILABLE
                closeVdLocked();
            }
        }
    }

    /** 截取虚拟屏当前画面；虚拟屏未创建或尚未出帧时返回 null。禁止在UI线程调用 */
    public Bitmap vdScreenshotSync() throws Exception {
        synchronized (vdLock) {
            if (vdSocket == null) {
                return null;
            }
            try {
                return vdShotLocked();
            } catch (IOException e) {
                closeVdLocked();
                throw e;
            }
        }
    }

    /** 确保宿主已启动并连接；先探测残留宿主，再写入 dex 并拉起进程 */
    private void ensureVdHostLocked() throws Exception {
        if (vdSocket != null) {
            try {
                if ("PONG".equals(vdRequestLocked("PING"))) {
                    return;
                }
            } catch (IOException ignored) {
            }
            closeVdLocked();
        }
        if (!ShizukuState.isReady()) {
            throw new IllegalStateException("Shizuku 未连接或未授权。请确认 Shizuku 正在运行，并在「概览」页完成授权。");
        }
        // 可能上次残留的宿主仍在监听（同一应用进程重启前）：先尝试直接接上
        if (tryConnectVdLocked(true)) {
            return;
        }
        pushVdHostDex();
        killStaleVdHost();
        Process p = RemoteShell.spawn("cd /data/local/tmp && CLASSPATH=" + VD_HOST_DEX
                + " app_process /system/bin --nice-name=" + VD_HOST_NAME + " "
                + VD_HOST_CLASS + " --port " + VD_HOST_PORT);
        vdProcess = p;
        long deadline = System.currentTimeMillis() + 8000;
        while (System.currentTimeMillis() < deadline) {
            if (tryConnectVdLocked(true)) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        closeVdLocked();
        try {
            p.destroy();
        } catch (Throwable ignored) {
        }
        vdProcess = null;
        throw new IllegalStateException("虚拟屏宿主启动失败（端口被占用或启动超时）");
    }

    /** 连接本地宿主并校验握手；失败返回 false */
    private boolean tryConnectVdLocked(boolean verifyHello) {
        Socket s = null;
        try {
            s = new Socket();
            s.connect(new InetSocketAddress("127.0.0.1", VD_HOST_PORT_NUM), 400);
            s.setSoTimeout(8000);
            s.setTcpNoDelay(true);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();
            int version = 1;
            if (verifyHello) {
                out.write("HELLO\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                String line = readLine(in);
                if (line == null || !line.startsWith(VD_HOST_HELLO_PREFIX)) {
                    try {
                        s.close();
                    } catch (Throwable ignored) {
                    }
                    return false;
                }
                try {
                    version = Integer.parseInt(line.substring(VD_HOST_HELLO_PREFIX.length()).trim());
                } catch (Throwable ignored) {
                    version = 1;
                }
            }
            vdSocket = s;
            vdIn = in;
            vdOut = out;
            vdHostVersion = version;
            vdPushCapable = version >= VD_HOST_VERSION_PUSH;
            // 应用重启后若已有等待者订阅虚拟屏事件，连接恢复时立即补发 WATCH 1
            if (vdPushCapable && VirtualDisplayEventSource.hasActiveListeners()) {
                try {
                    vdOut.write("WATCH 1\n".getBytes(StandardCharsets.US_ASCII));
                    vdOut.flush();
                    readVdResponseLine();
                } catch (Throwable t) {
                    closeVdLocked();
                    return false;
                }
            }
            return true;
        } catch (Throwable t) {
            if (s != null) {
                try {
                    s.close();
                } catch (Throwable ignored) {
                }
            }
            return false;
        }
    }

    private String vdRequestLocked(String line) throws IOException {
        vdOut.write((line + "\n").getBytes(StandardCharsets.US_ASCII));
        vdOut.flush();
        return readVdResponseLine();
    }

    /**
     * 读取宿主响应行：跳过并处理服务端主动推送的 EVENT 行（帧到达/状态变化），
     * 保证命令响应与推送事件共用一个 socket 时不串包。
     */
    private String readVdResponseLine() throws IOException {
        while (true) {
            String line = readLine(vdIn);
            if (line.startsWith("EVENT ")) {
                handleVdEventLine(line);
                continue;
            }
            return line;
        }
    }

    private void handleVdEventLine(String line) {
        try {
            // EVENT FRAME <displayId> <seq>
            String[] p = line.split("\\s+");
            if (p.length >= 4 && "FRAME".equalsIgnoreCase(p[1])) {
                int displayId = Integer.parseInt(p[2]);
                long seq = Long.parseLong(p[3]);
                VirtualDisplayEventSource.onFrame(displayId, seq);
            }
        } catch (Throwable ignored) {
        }
    }

    private Bitmap vdShotLocked() throws IOException {
        vdOut.write("SHOT\n".getBytes(StandardCharsets.US_ASCII));
        vdOut.flush();
        String head = readVdResponseLine();
        if (head.startsWith("FRAME ")) {
            int len;
            try {
                len = Integer.parseInt(head.substring(6).trim());
            } catch (NumberFormatException e) {
                throw new IOException("虚拟屏截图长度异常：" + head);
            }
            if (len <= 0 || len > MAX_SCREENSHOT_BYTES) {
                throw new IOException("虚拟屏截图大小异常：" + len);
            }
            byte[] data = new byte[len];
            int off = 0;
            while (off < len) {
                int n = vdIn.read(data, off, len - off);
                if (n < 0) {
                    throw new EOFException("虚拟屏截图数据中断");
                }
                off += n;
            }
            return BitmapFactory.decodeByteArray(data, 0, len);
        }
        if ("NONE".equals(head)) {
            return null;
        }
        throw new IOException("虚拟屏截图失败：" + head);
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                return new String(bos.toByteArray(), StandardCharsets.US_ASCII).trim();
            }
            if (c != '\r' && bos.size() < 4096) {
                bos.write(c);
            }
        }
        if (bos.size() == 0) {
            throw new EOFException("连接已断开");
        }
        return new String(bos.toByteArray(), StandardCharsets.US_ASCII).trim();
    }

    private void closeVdLocked() {
        try {
            if (vdOut != null) {
                vdOut.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (vdIn != null) {
                vdIn.close();
            }
        } catch (Throwable ignored) {
        }
        try {
            if (vdSocket != null) {
                vdSocket.close();
            }
        } catch (Throwable ignored) {
        }
        vdOut = null;
        vdIn = null;
        vdSocket = null;
        vdHostVersion = 0;
        vdPushCapable = false;
        vdActiveDisplayId = 0;
        // 宿主断连/进程退出：虚拟屏事件源立即置为不可用并唤醒等待者（避免等待者静默到超时）
        VirtualDisplayEventSource.onHostUnavailable();
    }

    /** 把 assets 中的宿主 dex 分块写入 /data/local/tmp（shell 身份可执行/加载） */
    private void pushVdHostDex() throws Exception {
        byte[] dex;
        try (InputStream in = appContext.getAssets().open("vdhost.dex")) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16 * 1024);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            dex = bos.toByteArray();
        }
        String b64 = Base64.encodeToString(dex, Base64.NO_WRAP);
        String b64Path = VD_HOST_DEX + ".b64";
        StringBuilder cmd = new StringBuilder();
        cmd.append("rm -f ").append(b64Path).append("; ");
        final int chunk = 24000;
        for (int i = 0; i < b64.length(); i += chunk) {
            String part = b64.substring(i, Math.min(b64.length(), i + chunk));
            cmd.append("printf '%s' '").append(part).append("' >> ").append(b64Path).append(" && ");
        }
        cmd.append("base64 -d ").append(b64Path).append(" > ").append(VD_HOST_DEX)
                .append(" && chmod 644 ").append(VD_HOST_DEX)
                .append(" && rm -f ").append(b64Path);
        RemoteShell.Run r = RemoteShell.run(cmd.toString(), 10, 4096);
        if (r.exitCode != 0) {
            String err = r.stderr != null && !r.stderr.trim().isEmpty()
                    ? r.stderr.trim() : new String(r.stdout, StandardCharsets.UTF_8).trim();
            throw new IllegalStateException("写入虚拟屏宿主文件失败（exit " + r.exitCode + "）：" + err);
        }
    }

    /** 按 pid 文件清理残留宿主（nice-name 精确匹配进程名，避免误杀） */
    private void killStaleVdHost() {
        String script = "P=" + VD_HOST_PID_FILE + "; "
                + "if [ -f $P ]; then pid=$(cat $P 2>/dev/null); "
                + "comm=$(cat /proc/$pid/comm 2>/dev/null); "
                + "if [ \"$comm\" = \"" + VD_HOST_NAME + "\" ]; then kill $pid 2>/dev/null; sleep 0.3; fi; "
                + "rm -f $P; fi; true";
        try {
            RemoteShell.run(script, 5, 1024);
        } catch (Throwable ignored) {
        }
    }

    private static String jsonEscape(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", " ");
    }

    private IShellService awaitService(long timeoutMs) {
        IShellService s = service;
        if (s != null) {
            return s;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (serviceLock) {
            while (service == null) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    break;
                }
                try {
                    serviceLock.wait(Math.min(remaining, 200));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            return service;
        }
    }
}
