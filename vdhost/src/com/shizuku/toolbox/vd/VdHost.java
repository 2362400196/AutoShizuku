package com.shizuku.toolbox.vd;

import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.os.Looper;
import android.os.Process;
import android.view.Display;
import android.view.Surface;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * 虚拟屏宿主（独立进程，由 Shizuku 的 newProcess 以 shell/root 身份通过 app_process 启动）。
 *
 * 为什么需要独立进程：Shizuku UserService 在部分 Android 16/17 机型（HyperOS / MediaTek）
 * 上启动时会因 LoadedApk.makeApplicationInner 空指针而崩溃，无法作为常驻宿主。
 * 本类不依赖 UserService，也不依赖应用 APK 的 classes.dex（实测该 APK 体积的 dex
 * 在 shell 进程中加载会被系统杀掉），而是单独编译成一个很小的 dex 文件，由应用在
 * 需要时写入 /data/local/tmp 并用 app_process 启动。
 *
 * 通信：只在 127.0.0.1 的固定端口监听，应用进程通过本地 TCP 连接发送文本行指令：
 *   HELLO                -> OK VDHOST/2（/2 起支持 WATCH + EVENT 帧推送）
 *   CREATE w h dpi       -> OK <displayId> | ERR <msg>
 *   DESTROY              -> OK
 *   STATUS               -> OK 0 | OK 1 <displayId> <w> <h> <dpi>
 *   SHOT                 -> FRAME <len>\n + <len 字节 JPEG> | NONE | ERR <msg>
 *   WATCH 1|0            -> OK（订阅/退订帧到达事件，按需推送避免空闲占满 socket）
 *   EVENT FRAME <id> <seq>（服务端主动推送；仅在 WATCH 1 且距上次推送 >= 40ms 时发送）
 *   PING                 -> PONG
 *   QUIT                 -> OK（随后退出）
 * 客户端断开连接后宿主会释放虚拟屏并退出，避免残留离屏屏。
 */
public final class VdHost {

    private static final String TAG = "VdHost";
    private static final int DEFAULT_PORT = 28471;
    private static final String DISPLAY_NAME = "AutoShizukuVD";
    /** 记录宿主 pid，供应用侧清理残留宿主进程（nice-name） */
    private static final String PID_FILE = "/data/local/tmp/autoshizuku_vd.pid";

    /** 与 Context 包名一致：以 com.android.shell 身份创建，才能通过系统的 packageName 校验 */
    private static final String SHELL_PACKAGE = "com.android.shell";

    private static final Object LOCK = new Object();
    private static DisplayManager displayManager;
    private static VirtualDisplay vd;
    private static ImageReader reader;
    private static int displayId = -1;
    private static int vdWidth;
    private static int vdHeight;
    private static int vdDpi;
    private static Thread consumer;
    private static volatile boolean running;
    private static Image pending;
    private static byte[] lastJpeg;
    /** 帧到达事件推送：仅在客户端 WATCH 1 订阅期间发送，避免空闲期写满 socket */
    private static final Object WRITE_LOCK = new Object();
    private static volatile OutputStream clientOut;
    private static volatile boolean eventsEnabled;
    private static volatile long frameSeq;
    private static volatile long lastEventAtMs;
    /** 帧事件最小间隔（约 25 次/秒），高频帧由客户端 EventWaiter 去抖合并 */
    private static final long FRAME_EVENT_INTERVAL_MS = 40L;

    private VdHost() {
    }

    public static void main(String[] args) {
        int port = DEFAULT_PORT;
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                try {
                    port = Integer.parseInt(args[i + 1]);
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            run(port);
        } catch (Throwable t) {
            log("FATAL " + t);
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void run(int port) throws Exception {
        Looper.prepare();
        displayManager = createDisplayManager();
        log("display manager ready, uid=" + Process.myUid());

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2);
        writePidFile();
        log("listening on 127.0.0.1:" + port);

        // 只要单客户端连接：断开即清理并退出（应用侧会按需重新拉起）
        Socket socket = server.accept();
        socket.setTcpNoDelay(true);
        try {
            handleClient(socket);
        } finally {
            eventsEnabled = false;
            clientOut = null;
            try {
                socket.close();
            } catch (Throwable ignored) {
            }
            synchronized (LOCK) {
                destroyLocked();
            }
            try {
                server.close();
            } catch (Throwable ignored) {
            }
            deletePidFile();
            log("client gone, exit");
            System.exit(0);
        }
    }

    /** 通过 hidden API 拿到 DisplayManager：systemMain 得到一个系统 Context，再包装成 shell 包名 */
    private static DisplayManager createDisplayManager() throws Exception {
        Class<?> at = Class.forName("android.app.ActivityThread");
        Object thread = at.getMethod("systemMain").invoke(null);
        Context systemContext = (Context) at.getMethod("getSystemContext").invoke(thread);
        Context shellContext = new ShellContext(systemContext);
        Constructor<DisplayManager> ctor = DisplayManager.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        return ctor.newInstance(shellContext);
    }

    private static void handleClient(Socket socket) throws IOException {
        InputStream in = new BufferedInputStream(socket.getInputStream(), 4096);
        OutputStream out = new BufferedOutputStream(socket.getOutputStream(), 64 * 1024);
        clientOut = out;
        try {
            while (true) {
                String line = readLine(in);
                if (line == null) {
                    return;
                }
                line = line.trim();
                if (line.isEmpty()) {
                    continue;
                }
                String[] p = line.split("\\s+");
                String cmd = p[0].toUpperCase();
                switch (cmd) {
                    case "HELLO":
                        writeOut(out, "OK VDHOST/2");
                        break;
                    case "WATCH": {
                        eventsEnabled = p.length > 1 && !"0".equals(p[1]);
                        writeOut(out, "OK");
                        break;
                    }
                    case "PING":
                        writeOut(out, "PONG");
                        break;
                    case "CREATE": {
                        int w = parseInt(p, 1, 1080);
                        int h = parseInt(p, 2, 2400);
                        int dpi = parseInt(p, 3, 440);
                        String resp;
                        synchronized (LOCK) {
                            resp = createLocked(w, h, dpi);
                        }
                        writeOut(out, resp);
                        break;
                    }
                    case "DESTROY":
                        synchronized (LOCK) {
                            destroyLocked();
                        }
                        writeOut(out, "OK");
                        break;
                    case "STATUS": {
                        String resp;
                        synchronized (LOCK) {
                            if (vd == null) {
                                resp = "OK 0";
                            } else {
                                int w = vdWidth;
                                int h = vdHeight;
                                int rot = currentRotationLocked();
                                if (rot == Surface.ROTATION_90 || rot == Surface.ROTATION_270) {
                                    w = vdHeight;
                                    h = vdWidth;
                                }
                                resp = "OK 1 " + displayId + " " + w + " " + h + " " + vdDpi;
                            }
                        }
                        writeOut(out, resp);
                        break;
                    }
                    case "SHOT": {
                        byte[] jpeg = null;
                        String err = null;
                        synchronized (LOCK) {
                            if (vd == null) {
                                err = "虚拟屏未创建";
                            } else if (pending != null) {
                                try {
                                    jpeg = encodeJpeg(pending, currentRotationLocked());
                                } catch (Throwable t) {
                                    err = "编码失败：" + t;
                                } finally {
                                    try {
                                        pending.close();
                                    } catch (Throwable ignored) {
                                    }
                                    pending = null;
                                }
                                if (jpeg != null) {
                                    lastJpeg = jpeg;
                                }
                            } else {
                                jpeg = lastJpeg;
                            }
                        }
                        if (err != null) {
                            writeOut(out, "ERR " + err);
                        } else if (jpeg == null) {
                            writeOut(out, "NONE");
                        } else {
                            // 整个 FRAME 响应（头 + 二进制载荷）必须在 WRITE_LOCK 内写出，
                            // 防止帧事件行插入 JPEG 字节流中间
                            synchronized (WRITE_LOCK) {
                                writeLine(out, "FRAME " + jpeg.length);
                                out.write(jpeg);
                                out.flush();
                            }
                        }
                        break;
                    }
                    case "QUIT":
                        writeOut(out, "OK");
                        return;
                    default:
                        writeOut(out, "ERR unknown command");
                        break;
                }
            }
        } finally {
            eventsEnabled = false;
            clientOut = null;
        }
    }

    private static void writeOut(OutputStream out, String s) throws IOException {
        synchronized (WRITE_LOCK) {
            writeLine(out, s);
        }
    }

    /** 推送帧到达事件（仅在 WATCH 1 且满足最小间隔时发送；异常不打断帧消费线程） */
    private static void sendFrameEvent(int did, long seq) {
        if (!eventsEnabled || did <= 0) {
            return;
        }
        long now = System.nanoTime() / 1_000_000L;
        if (now - lastEventAtMs < FRAME_EVENT_INTERVAL_MS) {
            return;
        }
        lastEventAtMs = now;
        synchronized (WRITE_LOCK) {
            OutputStream o = clientOut;
            if (o == null || !eventsEnabled) {
                return;
            }
            try {
                writeLine(o, "EVENT FRAME " + did + " " + seq);
                o.flush();
            } catch (Throwable ignored) {
            }
        }
    }

    private static String createLocked(int w, int h, int dpi) {
        destroyLocked();
        if (w < 200 || h < 200 || w > 4096 || h > 4096) {
            return "ERR 分辨率超出范围（200-4096）";
        }
        if (dpi <= 0) {
            dpi = 320;
        }
        if (displayManager == null) {
            return "ERR DisplayManager 不可用";
        }
        try {
            // 不设置 PUBLIC：创建为私有虚拟屏，只有宿主（shell 身份）可见/可操控，
            // 其他 App 通过 DisplayManager.getDisplays() 枚举不到，降低被检测到的概率；
            // 实测私有屏同样可以用 am start --display / input -d 在屏内启动应用并注入触控。
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY;
            // 以下标志在新系统中存在：TRUSTED 让系统允许在该屏启动 Activity / 接收输入，
            // SUPPORTS_TOUCH 声明支持触摸注入。旧系统缺少对应常量时静默跳过。
            flags |= hiddenFlag("VIRTUAL_DISPLAY_FLAG_TRUSTED");
            flags |= hiddenFlag("VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH");
            // 允许横屏应用（如游戏）让虚拟屏随内容旋转为横屏，而不是被压成竖屏里的横条
            flags |= hiddenFlag("VIRTUAL_DISPLAY_FLAG_ROTATES_WITH_CONTENT");

            ImageReader r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3);
            VirtualDisplay d = displayManager.createVirtualDisplay(DISPLAY_NAME, w, h, dpi, r.getSurface(), flags);
            if (d == null || d.getDisplay() == null) {
                try {
                    r.close();
                } catch (Throwable ignored) {
                }
                return "ERR createVirtualDisplay 返回空（权限不足？）";
            }
            vd = d;
            reader = r;
            displayId = d.getDisplay().getDisplayId();
            vdWidth = w;
            vdHeight = h;
            vdDpi = dpi;
            pending = null;
            lastJpeg = null;
            frameSeq = 0;
            lastEventAtMs = 0;
            running = true;
            final ImageReader fr = r;
            consumer = new Thread(() -> consumeFrames(fr), "vd-frames");
            consumer.setDaemon(true);
            consumer.start();
            log("created id=" + displayId + " " + w + "x" + h + "@" + dpi + " flags=" + flags);
            return "OK " + displayId;
        } catch (Throwable t) {
            log("create failed: " + t);
            destroyLocked();
            return "ERR " + oneLine(t.toString());
        }
    }

    private static int hiddenFlag(String name) {
        try {
            Field f = DisplayManager.class.getField(name);
            return f.getInt(null);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 持续取走最新帧并只保留一帧，避免缓冲队列堆积旧画面导致截图过期 */
    private static void consumeFrames(ImageReader r) {
        while (running) {
            Image img;
            try {
                img = r.acquireNextImage();
            } catch (Throwable t) {
                break;
            }
            if (img == null) {
                continue;
            }
            Image old;
            long seq;
            int did;
            synchronized (LOCK) {
                old = pending;
                pending = img;
                frameSeq++;
                seq = frameSeq;
                did = displayId;
            }
            if (old != null) {
                try {
                    old.close();
                } catch (Throwable ignored) {
                }
            }
            // 新帧到达 → 通知已订阅的客户端（EventWaiter 收到后重新求值条件，不直接判定成功）
            sendFrameEvent(did, seq);
        }
    }

    private static void destroyLocked() {
        running = false;
        Image p = pending;
        pending = null;
        if (p != null) {
            try {
                p.close();
            } catch (Throwable ignored) {
            }
        }
        ImageReader r = reader;
        reader = null;
        if (r != null) {
            try {
                r.close();
            } catch (Throwable ignored) {
            }
        }
        VirtualDisplay d = vd;
        vd = null;
        if (d != null) {
            try {
                d.release();
            } catch (Throwable ignored) {
            }
        }
        displayId = -1;
        vdWidth = 0;
        vdHeight = 0;
        vdDpi = 0;
        lastJpeg = null;
        frameSeq = 0;
        lastEventAtMs = 0;
        consumer = null;
    }

    /** 当前虚拟屏的旋转（横屏应用会把虚拟屏旋转成横屏）；无法获取时按 0 处理 */
    private static int currentRotationLocked() {
        try {
            if (displayManager == null || displayId < 0) {
                return Surface.ROTATION_0;
            }
            Display d = displayManager.getDisplay(displayId);
            return d == null ? Surface.ROTATION_0 : d.getRotation();
        } catch (Throwable ignored) {
            return Surface.ROTATION_0;
        }
    }

    /** ImageReader 的 RGBA_8888 帧 → JPEG 字节；rotation 非 0 时把物理方向的帧旋转回当前逻辑方向 */
    private static byte[] encodeJpeg(Image image, int rotation) {
        Image.Plane plane = image.getPlanes()[0];
        ByteBuffer buffer = plane.getBuffer();
        int pixelStride = plane.getPixelStride();
        int rowStride = plane.getRowStride();
        int w = image.getWidth();
        int h = image.getHeight();
        if (pixelStride != 4 || w <= 0 || h <= 0) {
            return null;
        }
        int rowPadding = rowStride - pixelStride * w;
        Bitmap padded = Bitmap.createBitmap(w + rowPadding / pixelStride, h, Bitmap.Config.ARGB_8888);
        padded.copyPixelsFromBuffer(buffer);
        Bitmap frame = padded;
        if (rowPadding != 0) {
            frame = Bitmap.createBitmap(padded, 0, 0, w, h);
            padded.recycle();
        }
        Bitmap upright = frame;
        try {
            if (rotation != Surface.ROTATION_0) {
                Matrix m = new Matrix();
                if (rotation == Surface.ROTATION_90) {
                    m.postRotate(-90);
                } else if (rotation == Surface.ROTATION_180) {
                    m.postRotate(180);
                } else if (rotation == Surface.ROTATION_270) {
                    m.postRotate(90);
                }
                Bitmap rot = Bitmap.createBitmap(frame, 0, 0, frame.getWidth(), frame.getHeight(), m, true);
                if (rot != null && rot != frame) {
                    upright = rot;
                }
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(512 * 1024);
            if (!upright.compress(Bitmap.CompressFormat.JPEG, 90, bos)) {
                return null;
            }
            return bos.toByteArray();
        } finally {
            if (upright != frame) {
                try {
                    upright.recycle();
                } catch (Throwable ignored) {
                }
            }
            frame.recycle();
        }
    }

    private static void writePidFile() {
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(PID_FILE)) {
            fos.write(String.valueOf(Process.myPid()).getBytes(StandardCharsets.US_ASCII));
        } catch (Throwable ignored) {
        }
    }

    private static void deletePidFile() {
        try {
            new java.io.File(PID_FILE).delete();
        } catch (Throwable ignored) {
        }
    }

    private static int parseInt(String[] p, int idx, int def) {
        try {
            if (idx < p.length) {
                return Integer.parseInt(p[idx]);
            }
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(64);
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                return new String(bos.toByteArray(), StandardCharsets.US_ASCII);
            }
            if (c != '\r' && bos.size() < 4096) {
                bos.write(c);
            }
        }
        return bos.size() > 0 ? new String(bos.toByteArray(), StandardCharsets.US_ASCII) : null;
    }

    private static void writeLine(OutputStream out, String s) throws IOException {
        out.write((s + "\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static String oneLine(String s) {
        return s == null ? "" : s.replace('\n', ' ').replace('\r', ' ');
    }

    private static void log(String s) {
        // 主控台输出可被应用侧读取用于诊断；不乱写 logcat 以免刷屏
        System.out.println("[" + TAG + "] " + s);
        System.out.flush();
    }

    /** 包装系统 Context，把包名伪装成 shell 自身，满足系统的 packageName 校验 */
    private static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }
    }
}
