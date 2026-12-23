package com.shizuku.toolbox.stream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;

import androidx.annotation.Nullable;
import androidx.annotation.RequiresApi;

import com.shizuku.toolbox.service.McpServerService;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * 实时视频流服务：MediaProjection 抓屏 → 缩放 → JPEG → 经云端中继 WS 推帧。
 *
 * 帧协议：{"type":"frame","ts":ms,"w":宽,"h":高,"data":base64jpeg}
 * 中继收到后缓存该设备最新一帧，平台服务端轮询取帧（浏览器可达 ~30fps）。
 *
 * 启动流程：App「操控」页点「开启实时流」→ 系统投屏授权弹窗 →
 * onActivityResult 携带 resultCode + resultData 启动本服务。
 */
public class StreamService extends Service {

    private static final String TAG = "StreamService";
    private static final String CHANNEL_ID = "live_stream";
    private static final int NOTIFICATION_ID = 2003;

    public static final String ACTION_START = "com.shizuku.toolbox.action.START_STREAM";
    public static final String ACTION_STOP = "com.shizuku.toolbox.action.STOP_STREAM";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";

    /** 推流目标（等比缩放，短边），30fps 下的带宽/耗电折中 */
    private static final int STREAM_WIDTH = 720;
    private static final int JPEG_QUALITY = 60;
    private static final long FRAME_INTERVAL_MS = 33;   // 目标 ~30fps

    /** 自适应码流档位 [短边, JPEG 质量]：拥塞降档、畅通 10s 回升一档（借鉴 clashofclans 打鱼脚本） */
    private static final int[][] LEVELS = {{1440, 70}, {1200, 62}, {960, 55}, {800, 48}, {640, 40}};
    private static final long ADAPT_PERIOD_MS = 2000;
    private static final long CALM_UP_MS = 10000;

    private int level = 1;          // 初始中档，按链路自动升降
    private int shortSide = 1200;
    private int jpegQuality = 62;
    private int dpi;
    private int sentOk;             // 本窗口成功入队帧数
    private int dropCnt;            // 本窗口拥塞丢帧数
    private long calmMs;            // 连续畅通时长
    private long lastAdaptAt;

    private static volatile boolean running;

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private ImageReader imageReader;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private int curSrcW;
    private int curSrcH;
    private long lastPushAt;
    private static final java.util.concurrent.atomic.AtomicLong framesPushed =
            new java.util.concurrent.atomic.AtomicLong();

    public static boolean isRunning() {
        return running;
    }

    public static int getFrameCount() {
        return (int) framesPushed.get();
    }

    public static void start(Context context, int resultCode, Intent resultData) {
        Intent intent = new Intent(context, StreamService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_RESULT_DATA, resultData);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public static void stop(Context context) {
        context.startService(new Intent(context, StreamService.class).setAction(ACTION_STOP));
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            releaseAll();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            return START_NOT_STICKY;
        }
        startForeground(NOTIFICATION_ID, buildNotification("实时流已开启"));

        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Integer.MIN_VALUE);
        Intent resultData = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        if (resultCode != android.app.Activity.RESULT_OK || resultData == null) {
            Log.w(TAG, "missing projection consent result");
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            MediaProjectionManager pm = (MediaProjectionManager)
                    getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = pm.getMediaProjection(resultCode, resultData);
        } catch (Exception e) {
            Log.w(TAG, "getMediaProjection failed", e);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (projection == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startCapturing();
        running = true;
        return START_STICKY;
    }

    private void startCapturing() {
        captureThread = new HandlerThread("live-stream");
        captureThread.start();
        captureHandler = new Handler(captureThread.getLooper());

        DisplayManager dpm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        // 监听旋转/分辨率变化：重建虚拟屏，使镜像画面始终铺满真实屏幕方向
        dpm.registerDisplayListener(new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) { }

            @Override
            public void onDisplayRemoved(int displayId) { }

            @Override
            public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY || projection == null) {
                    return;
                }
                Display d = dpm.getDisplay(Display.DEFAULT_DISPLAY);
                if (d == null) {
                    return;
                }
                android.graphics.Point p = new android.graphics.Point();
                d.getRealSize(p);
                if (p.x > 0 && p.y > 0 && (p.x != curSrcW || p.y != curSrcH)) {
                    DisplayMetrics dmx = new DisplayMetrics();
                    d.getRealMetrics(dmx);
                    rebuildStream(p.x, p.y, dmx.densityDpi);
                }
            }
        }, captureHandler);

        Display d = dpm.getDisplay(Display.DEFAULT_DISPLAY);
        android.graphics.Point p = new android.graphics.Point();
        d.getRealSize(p);
        DisplayMetrics dm = new DisplayMetrics();
        d.getRealMetrics(dm);
        rebuildStream(p.x, p.y, dm.densityDpi);

        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                // 用户从系统通知/状态栏停止投屏
                mainSafe(() -> {
                    releaseAll();
                    stopSelf();
                });
            }
        }, captureHandler);

        captureHandler.postDelayed(this::adaptTick, ADAPT_PERIOD_MS);
    }

    /** 按「短边 = STREAM_WIDTH」缩放创建抓屏链路（在 captureHandler 线程执行） */
    private void rebuildStream(int srcW, int srcH, int dpi) {
        if (projection == null) {
            return;
        }
        try {
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {
        }
        curSrcW = srcW;
        curSrcH = srcH;
        this.dpi = dpi;
        int sw, sh;
        if (srcW <= srcH) {
            sw = shortSide;
            sh = Math.round((float) srcH * shortSide / srcW);
        } else {
            sh = shortSide;
            sw = Math.round((float) srcW * shortSide / srcH);
        }
        imageReader = ImageReader.newInstance(sw, sh, PixelFormat.RGBA_8888, 2);
        imageReader.setOnImageAvailableListener(reader -> {
            // 帧率节流：跳过间隔内的帧，避免 ImageReader 堆积
            long now = SystemClock.uptimeMillis();
            if (now - lastPushAt < FRAME_INTERVAL_MS) {
                Image skip = null;
                try {
                    skip = reader.acquireLatestImage();
                } catch (Exception ignored) {
                }
                if (skip != null) {
                    skip.close();
                }
                return;
            }
            lastPushAt = now;
            pushOneFrame(reader);
        }, captureHandler);

        virtualDisplay = projection.createVirtualDisplay("autoshizuku-live",
                sw, sh, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                imageReader.getSurface(), null, captureHandler);
        Log.i(TAG, "live stream surface " + sw + "x" + sh + " (screen " + srcW + "x" + srcH + ")");
    }

    /** 抓取一帧并推送到中继（在 captureHandler 线程执行） */
    private void pushOneFrame(ImageReader reader) {
        Image image = null;
        try {
            image = reader.acquireLatestImage();
            if (image == null) {
                return;
            }
            int width = image.getWidth();
            int height = image.getHeight();
            Image.Plane plane = image.getPlanes()[0];
            ByteBuffer buffer = plane.getBuffer();
            byte[] row = new byte[plane.getRowStride()];
            int[] pixels = new int[width * height];
            for (int y = 0; y < height; y++) {
                buffer.position(y * plane.getRowStride());
                buffer.get(row, 0, width * 4);
                int off = y * width;
                for (int x = 0; x < width; x++) {
                    int o = x * 4;
                    // RGBA_8888 → ARGB int
                    pixels[off + x] = 0xFF000000
                            | ((row[o] & 0xFF) << 16)     // R → 高 16
                            | ((row[o + 1] & 0xFF) << 8)  // G
                            | (row[o + 2] & 0xFF);        // B
                }
            }
            Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out);
            bitmap.recycle();

            // 二进制帧推送到中继；拥塞（发送队列超限）返回 false → 丢帧计数
            boolean ok = McpServerService.pushLiveFrameBytes(
                    out.toByteArray(), width, height, System.currentTimeMillis());
            if (ok) {
                sentOk++;
                framesPushed.incrementAndGet();
            } else {
                dropCnt++;
            }
        } catch (Throwable t) {
            Log.v(TAG, "push frame failed", t);
        } finally {
            if (image != null) {
                image.close();
            }
        }
    }

    /** 自适应码流评估（captureHandler 线程，每 2s）：拥塞降档、畅通 10s 升一档 */
    private void adaptTick() {
        if (!running || captureHandler == null) {
            return;
        }
        int sent = sentOk;
        int drop = dropCnt;
        sentOk = 0;
        dropCnt = 0;
        boolean congested = drop > 0 || sent == 0;
        if (congested && level < LEVELS.length - 1) {
            applyLevel(level + 1);
            calmMs = 0;
        } else if (!congested) {
            calmMs += ADAPT_PERIOD_MS;
            if (calmMs >= CALM_UP_MS && level > 0) {
                applyLevel(level - 1);
                calmMs = 0;
            }
        }
        captureHandler.postDelayed(this::adaptTick, ADAPT_PERIOD_MS);
    }

    /** 应用档位：短边/质量更新，分辨率变化需重建抓屏链路 */
    private void applyLevel(int idx) {
        idx = Math.max(0, Math.min(LEVELS.length - 1, idx));
        if (idx == level) {
            return;
        }
        level = idx;
        shortSide = LEVELS[level][0];
        jpegQuality = LEVELS[level][1];
        if (curSrcW > 0 && curSrcH > 0) {
            rebuildStream(curSrcW, curSrcH, dpi);
        }
        Log.i(TAG, "adaptive level " + (level + 1) + "/" + LEVELS.length
                + " shortSide=" + shortSide + " q=" + jpegQuality);
    }

    private void mainSafe(Runnable r) {
        android.os.Handler h = new Handler(getMainLooper());
        h.post(r);
    }

    private void releaseAll() {
        running = false;
        try {
            if (imageReader != null) {
                imageReader.close();
                imageReader = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
        } catch (Throwable ignored) {
        }
        try {
            if (projection != null) {
                projection.stop();
                projection = null;
            }
        } catch (Throwable ignored) {
        }
        if (captureThread != null) {
            captureThread.quitSafely();
            captureThread = null;
        }
        Log.i(TAG, "live stream stopped, frames pushed: " + framesPushed.get());
    }

    private Notification buildNotification(String text) {
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("AutoShizuku 实时流")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setOngoing(true)
                .build();
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private void createNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "实时视频流",
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("实时流推送到平台的常驻通知");
        nm.createNotificationChannel(ch);
    }

    @Override
    public void onDestroy() {
        releaseAll();
        super.onDestroy();
    }
}
