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
import android.util.Log;

import com.shizuku.toolbox.service.ShellUserService;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import rikka.shizuku.Shizuku;

/**
 * 以 Shizuku 提供的 shell / root 身份执行命令与截屏，支持两种执行通道：
 * 1. UserService（首选）：Shizuku 在独立进程中托管 {@link ShellUserService}；
 * 2. 远程进程（回退）：当 UserService 启动失败时（如 Android 17 + Shizuku 13.6 的兼容问题），
 *    改用 Shizuku 主服务的 newProcess 直接启动子进程（见 {@link RemoteShell}）。
 * 首次使用会尝试 UserService，超时未连上则自动切换到远程进程并保持该模式。
 * 所有回调都会在主线程触发。
 */
public final class ShellManager {

    private static final String TAG = "ShellManager";

    /** 首次尝试 UserService 的等待时间；超过后判定不可用并切换远程进程模式 */
    private static final long USER_SERVICE_WAIT_MS = 3500;
    private static final int DEFAULT_TIMEOUT_SEC = 20;
    private static final int MAX_OUTPUT_CHARS = 120_000;
    private static final int MAX_REMOTE_EXEC_BYTES = 1024 * 1024;
    private static final int MAX_SCREENSHOT_BYTES = 32 * 1024 * 1024;

    private static final int MODE_UNKNOWN = 0;
    private static final int MODE_USER_SERVICE = 1;
    private static final int MODE_REMOTE = 2;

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
    private final Object modeLock = new Object();
    private final Shizuku.UserServiceArgs serviceArgs;

    private volatile IShellService service;
    private volatile boolean bindRequested;
    private volatile String identity;
    private volatile int mode = MODE_UNKNOWN;
    private volatile String remoteIdentity;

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
    }

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            if (binder != null && binder.pingBinder()) {
                service = IShellService.Stub.asInterface(binder);
                identity = null;
                mode = MODE_USER_SERVICE;
                Log.i(TAG, "UserService connected: " + name);
                ShizukuState.log("UserService 已连接");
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
            ShizukuState.log("UserService 已断开");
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
                String id = s.getIdentity();
                identity = id;
                notifyState();
            } catch (Throwable t) {
                Log.w(TAG, "getIdentity failed", t);
            }
        });
    }

    /** 请求绑定 UserService（幂等，失败不会抛出异常）。已切换到远程进程模式时不再重复请求。 */
    public void bind() {
        if (mode == MODE_REMOTE) {
            return;
        }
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
            ShizukuState.log("请求绑定 UserService");
            notifyState();
        } catch (Throwable t) {
            bindRequested = false;
            Log.w(TAG, "bindUserService failed", t);
            ShizukuState.log("绑定 UserService 失败：" + t.getMessage());
            notifyState();
        }
    }

    /** 在兼容模式下手动重试 UserService */
    public void retryUserService() {
        synchronized (modeLock) {
            if (mode != MODE_REMOTE) {
                return;
            }
            mode = MODE_UNKNOWN;
            remoteIdentity = null;
        }
        service = null;
        identity = null;
        bindRequested = false;
        ShizukuState.log("重试 UserService");
        notifyState();
        bind();
    }

    /** Binder 断开时重置状态，以便下次重新连接 */
    public void reset() {
        service = null;
        identity = null;
        bindRequested = false;
        synchronized (modeLock) {
            mode = MODE_UNKNOWN;
            remoteIdentity = null;
        }
        synchronized (serviceLock) {
            serviceLock.notifyAll();
        }
        notifyState();
    }

    /** UserService 是否已连接 */
    public boolean isConnected() {
        return service != null;
    }

    public boolean isBinding() {
        return bindRequested && service == null && mode != MODE_REMOTE;
    }

    /** 是否处于远程进程兼容模式（UserService 不可用） */
    public boolean isRemoteMode() {
        return mode == MODE_REMOTE;
    }

    /** UserService 连接后的身份描述；远程模式下为远程进程身份描述 */
    public String getIdentityText() {
        return identity != null ? identity : remoteIdentity;
    }

    public String getRemoteIdentityText() {
        return remoteIdentity;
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
     * 决定本次调用走哪个通道：UserService 可用则返回 true；
     * 若首次连接超时或调用失败，则切换到远程进程模式并返回 false。
     * 仅在后台线程调用。
     */
    private boolean useUserService() {
        if (service != null) {
            return true;
        }
        if (mode == MODE_REMOTE) {
            return false;
        }
        bind();
        IShellService s = awaitService(USER_SERVICE_WAIT_MS);
        if (s != null) {
            return true;
        }
        switchToRemote("UserService 未能在 " + USER_SERVICE_WAIT_MS + "ms 内启动");
        return false;
    }

    private void switchToRemote(String reason) {
        synchronized (modeLock) {
            if (mode == MODE_REMOTE) {
                return;
            }
            mode = MODE_REMOTE;
            bindRequested = false;
            int uid = ShizukuState.getUid();
            String who = uid == 0 ? "root" : (uid == 2000 ? "shell" : "uid=" + uid);
            String se = ShizukuState.getSELinuxContext();
            remoteIdentity = "远程进程 · uid=" + uid + "（" + who + "）"
                    + (se == null ? "" : " · " + se);
        }
        Log.w(TAG, "fallback to remote process: " + reason);
        ShizukuState.log("UserService 不可用（" + reason + "），已切换为远程进程模式");
        synchronized (serviceLock) {
            serviceLock.notifyAll();
        }
        notifyState();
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

    /** 实际执行逻辑：选择通道、执行、收集输出。必须在后台线程调用。 */
    private ExecResult execCore(String command, int timeout) {
        if (!ShizukuState.isReady()) {
            return new ExecResult(-1,
                    "Shizuku 未连接或未授权。请确认 Shizuku 正在运行，并在「概览」页完成授权。",
                    false, false);
        }
        if (useUserService()) {
            IShellService s = service;
            try {
                return ExecResult.parse(s.exec(command, timeout));
            } catch (Throwable t) {
                Log.w(TAG, "UserService exec failed", t);
                service = null;
                identity = null;
                synchronized (serviceLock) {
                    serviceLock.notifyAll();
                }
                switchToRemote("UserService 调用失败：" + t.getMessage());
            }
        }
        // 远程进程模式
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
     * 启动长驻流式命令（走 Shizuku 远程进程，不经 UserService），在专用线程逐行回调 stdout。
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
     * 执行 screencap -p 并解码为 Bitmap。
     * 截屏数据经管道传回，不落盘，也不需要存储权限。
     */
    public void screenshot(ScreenshotCallback callback) {
        executor.execute(() -> {
            if (!ShizukuState.isReady()) {
                postScreenshot(callback, null,
                        "Shizuku 未连接或未授权。请确认 Shizuku 正在运行，并在「概览」页完成授权。");
                return;
            }
            if (useUserService()) {
                IShellService s = service;
                ParcelFileDescriptor pfd = null;
                try {
                    pfd = s.screenshot();
                    if (pfd == null) {
                        postScreenshot(callback, null, "截屏服务未返回数据");
                        return;
                    }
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
                } catch (Throwable t) {
                    if (pfd != null) {
                        try {
                            pfd.close();
                        } catch (Throwable ignored) {
                        }
                    }
                    Log.w(TAG, "UserService screenshot failed", t);
                    service = null;
                    identity = null;
                    synchronized (serviceLock) {
                        serviceLock.notifyAll();
                    }
                    switchToRemote("UserService 截屏失败：" + t.getMessage());
                }
            }
            // 远程进程模式：优先 raw 截屏（screencap 不做 PNG 编码，实测约 0.18s，而 screencap -p 约 1.66s），
            // raw 数据在应用端转换为 Bitmap；格式不符时回退 PNG。
            try {
                RemoteShell.Run r = RemoteShell.run("screencap", 15, MAX_SCREENSHOT_BYTES);
                Bitmap rawBitmap = decodeRawScreenshot(r.stdout);
                if (rawBitmap != null) {
                    postScreenshot(callback, rawBitmap, null);
                    return;
                }
                if (r.stderr != null && !r.stderr.trim().isEmpty()) {
                    Log.w(TAG, "raw screenshot failed, fallback to png: " + r.stderr.trim());
                }
            } catch (Throwable t) {
                Log.w(TAG, "remote raw screenshot failed, fallback to png", t);
            }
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

    private IShellService awaitService(long timeoutMs) {
        IShellService s = service;
        if (s != null) {
            return s;
        }
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (serviceLock) {
            while (service == null && mode != MODE_REMOTE) {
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
