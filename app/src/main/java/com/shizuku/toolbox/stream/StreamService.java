package com.shizuku.toolbox.stream;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import androidx.annotation.Nullable;

import com.shizuku.toolbox.service.McpServerService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实时视频流服务（scrcpy 同款方案）：MediaProjection 抓屏 → MediaCodec 硬编码 H.264
 * → 经云端中继 WS 二进制上行 → 平台 WS 代理 → 浏览器 WebCodecs 硬解码。
 *
 * 关键设计：
 * - 虚拟屏固定为「正方形」（边长 = 物理长边 × 目标短边 / 物理短边，短边目标 720）。
 *   横竖屏切换时，镜像内容会在方屏内自动等比缩放居中（带黑边），整个投影会话
 *   不重建虚拟屏 —— 彻底规避 HyperOS 的 requestConsentForInvalidProjection
 *   反复弹授权窗机制。旋转后只需重发一次元信息（JSON，前端据此裁掉黑边）。
 * - 自适应只调编码码率（MediaCodec.setParameters），不触碰任何显示组件。
 * - 编码输出直接为 H.264 NAL（比 JPEG 小一个数量级），30fps 带宽无忧。
 *
 * 二进制帧协议（手机 → 中继）：
 *   [0x02][kind 1B: 1=config(SPS+PPS) 2=关键帧 3=增量帧][pts 8B 大端][len 4B 大端][AnnexB NAL 数据]
 * 元信息（JSON 文本帧）：
 *   {"type":"video-meta","frame":[w,h],"content":[vw,vh],"screen":[sw,sh]}
 *   frame = 编码帧尺寸（正方形）；content = 方屏内实际画面区域（其余为黑边）；
 *   screen = 手机当前真实分辨率（前端坐标换算用）。
 */
public class StreamService extends Service {

    private static final String TAG = "StreamService";
    private static final String CHANNEL_ID = "live_stream";
    private static final int NOTIFICATION_ID = 2003;

    public static final String ACTION_START = "com.shizuku.toolbox.action.START_STREAM";
    public static final String ACTION_STOP = "com.shizuku.toolbox.action.STOP_STREAM";
    public static final String EXTRA_RESULT_CODE = "resultCode";
    public static final String EXTRA_RESULT_DATA = "resultData";

    /** 画面内容短边目标：虚拟屏边长按长边等比换算，两个方向的画面短边都 ≈ 该值 */
    private static final int TARGET_SHORT_SIDE = 720;
    private static final long BITRATE_INIT = 6_000_000L;
    private static final long BITRATE_MIN = 1_000_000L;
    private static final long BITRATE_MAX = 15_000_000L;
    private static final long ADAPT_PERIOD_MS = 2000;
    private static final long CALM_UP_MS = 10_000L;

    private static volatile boolean running;
    private static final AtomicLong framesPushed = new AtomicLong();
    private static final AtomicLong lastPushAt = new AtomicLong();  // 最近一次成功推流（elapsedRealtime）
    private static volatile boolean drainAlive;                     // 编码输出泵线程是否存活
    private static volatile int rebuildCnt;                         // 编码器自动重建次数
    private long framesAtLastRebuild;                               // 上次重建尝试时的已推帧数（投屏链路健康检测）
    private int noProgressRebuilds;                                 // 连续重建后零帧增长次数（镜像死亡指标）

    private MediaProjection projection;
    private VirtualDisplay virtualDisplay;
    private Surface encoderSurface;
    private MediaCodec encoder;
    private final Object encoderLock = new Object();
    private int frameW;
    private int frameH;
    private static volatile long bitrate = BITRATE_INIT;

    private HandlerThread drainThread;
    private HandlerThread displayThread;
    private Handler displayHandler;

    private final AtomicInteger sentCnt = new AtomicInteger();
    private final AtomicInteger dropCnt = new AtomicInteger();
    private long calmMs;
    private volatile int curSrcW;
    private volatile int curSrcH;

    public static boolean isRunning() {
        return running;
    }

    public static int getFrameCount() {
        return (int) framesPushed.get();
    }

    public static long getBitrate() {
        return bitrate;
    }

    public static boolean isDrainAlive() {
        return drainAlive;
    }

    /** 最近一次成功推流距今毫秒数；从未推流返回 -1。 */
    public static long getLastPushAgoMs() {
        long t = lastPushAt.get();
        return t == 0 ? -1 : android.os.SystemClock.elapsedRealtime() - t;
    }

    public static int getRebuildCount() {
        return rebuildCnt;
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
        startForeground(NOTIFICATION_ID, buildNotification("H.264 实时流已开启"));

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
        startCapture();
        return START_STICKY;
    }

    /** 创建编码器 + 方形虚拟屏 + 输出泵，整个会话不重建。 */
    private void startCapture() {
        running = true;                       // 必须先于泵线程启动，否则 while(running) 竞态直接退出
        bitrate = BITRATE_INIT;               // 每次会话从初始档位开始自适应
        framesAtLastRebuild = 0;
        noProgressRebuilds = 0;
        DisplayManager dpm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display d = dpm.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics dm = new DisplayMetrics();
        d.getRealMetrics(dm);
        curSrcW = dm.widthPixels;
        curSrcH = dm.heightPixels;
        int longSide = Math.max(curSrcW, curSrcH);
        int shortSide = Math.min(curSrcW, curSrcH);
        frameW = frameH = align2(Math.round(longSide * (float) TARGET_SHORT_SIDE / shortSide));

        try {
            encoder = MediaCodec.createEncoderByType("video/avc");
            MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                    frameW, frameH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);      // realtime
            }
            encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.start();
        } catch (Exception e) {
            Log.w(TAG, "encoder init failed", e);
            releaseAll();
            stopSelf();
            return;
        }

        virtualDisplay = projection.createVirtualDisplay("autoshizuku-live",
                frameW, frameH, dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                encoderSurface, null, null);

        drainThread = new HandlerThread("h264-drain");
        drainThread.start();
        new Handler(drainThread.getLooper()).post(this::drainLoop);

        displayThread = new HandlerThread("h264-display");
        displayThread.start();
        displayHandler = new Handler(displayThread.getLooper());

        // 旋转/分辨率变化：镜像内容在方屏内自动重排，这里只重发元信息（JSON），
        // 绝不重建虚拟屏（HyperOS 会因频繁重建而循环弹授权窗）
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
                Display nd = dpm.getDisplay(Display.DEFAULT_DISPLAY);
                if (nd == null) {
                    return;
                }
                android.graphics.Point p = new android.graphics.Point();
                nd.getRealSize(p);
                if (p.x > 0 && p.y > 0 && (p.x != curSrcW || p.y != curSrcH)) {
                    curSrcW = p.x;
                    curSrcH = p.y;
                    sendMeta();
                }
            }
        }, displayHandler);

        projection.registerCallback(new MediaProjection.Callback() {
            @Override
            public void onStop() {
                // 用户从系统通知/状态栏停止投屏
                new Handler(getMainLooper()).post(() -> {
                    releaseAll();
                    stopSelf();
                });
            }
        }, displayHandler);

        sendMeta();
        displayHandler.postDelayed(this::adaptTick, ADAPT_PERIOD_MS);
        Log.i(TAG, "H264 stream started, frame " + frameW + "x" + frameH
                + " (screen " + curSrcW + "x" + curSrcH + ")");
    }

    /** 重查默认显示器实际尺寸；旋转后尺寸变化则更新并重发元信息。 */
    private void checkDisplaySize() {
        if (projection == null) {
            return;
        }
        DisplayManager dpm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        Display nd = dpm.getDisplay(Display.DEFAULT_DISPLAY);
        if (nd == null) {
            return;
        }
        android.graphics.Point p = new android.graphics.Point();
        nd.getRealSize(p);
        if (p.x > 0 && p.y > 0 && (p.x != curSrcW || p.y != curSrcH)) {
            curSrcW = p.x;
            curSrcH = p.y;
            sendMeta();
            Log.i(TAG, "display size changed -> " + p.x + "x" + p.y + " (meta resent)");
        }
    }

    /** 广播画面元信息：编码帧尺寸 / 方屏内内容区域 / 手机真实分辨率。 */
    private void sendMeta() {
        int longSide = Math.max(curSrcW, curSrcH);
        float scale = (float) frameW / longSide;
        int vw = align2(Math.round(curSrcW * scale));
        int vh = align2(Math.round(curSrcH * scale));
        try {
            JSONObject meta = new JSONObject()
                    .put("type", "video-meta")
                    .put("frame", new JSONArray().put(frameW).put(frameH))
                    .put("content", new JSONArray().put(vw).put(vh))
                    .put("screen", new JSONArray().put(curSrcW).put(curSrcH));
            McpServerService.pushLiveFrame(meta.toString());
            Log.i(TAG, "video-meta frame=" + frameW + "x" + frameH
                    + " content=" + vw + "x" + vh + " screen=" + curSrcW + "x" + curSrcH);
        } catch (Exception e) {
            Log.w(TAG, "sendMeta failed", e);
        }
    }

    /** 编码输出泵：NAL → 二进制包推中继（独立线程，循环至 running=false）。
     *  带自动恢复：编码器异常或长时间无输出时重建编码器（换面不重建虚拟屏），泵线程绝不静默死亡。 */
    private void drainLoop() {
        drainAlive = true;
        Log.i(TAG, "drain loop started");
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long stallMs = 0;                 // 连续无编码输出的时长
        int consecutiveErr = 0;
        while (running) {
            int idx;
            try {
                idx = encoder.dequeueOutputBuffer(info, 20_000);
                consecutiveErr = 0;
            } catch (Exception e) {
                if (!running) break;
                Log.w(TAG, "encoder dequeue failed, rebuilding", e);
                rebuildEncoder();
                if (++consecutiveErr > 5) {
                    Log.e(TAG, "encoder rebuild keeps failing, giving up");
                    break;
                }
                continue;
            }
            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                stallMs += 20;
                if (stallMs >= 8000) {
                    Log.w(TAG, "encoder stalled " + stallMs + "ms, rebuilding (rebuilds="
                            + rebuildCnt + ", frames=" + framesPushed.get() + ")");
                    stallMs = 0;
                    // 链路健康检测：重建后若一帧都没推出去，说明投屏镜像已断（重建编码器救不了），
                    // 连续 4 次即自动停流，避免每 15 秒空转重建数百次
                    long cur = framesPushed.get();
                    if (rebuildEncoder()) {
                        if (cur <= framesAtLastRebuild) {
                            noProgressRebuilds++;
                        } else {
                            noProgressRebuilds = 0;
                        }
                        framesAtLastRebuild = cur;
                        if (noProgressRebuilds >= 4) {
                            Log.e(TAG, "projection mirror dead (" + noProgressRebuilds
                                    + " rebuilds with zero new frames), stopping stream");
                            new Handler(getMainLooper()).post(() -> {
                                if (!running) return;
                                releaseAll();
                                stopSelf();
                            });
                            break;
                        }
                    }
                }
                continue;
            }
            stallMs = 0;
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || idx < 0) {
                continue;
            }
            ByteBuffer buf;
            try {
                buf = encoder.getOutputBuffer(idx);
            } catch (Exception e) {
                Log.w(TAG, "getOutputBuffer failed, rebuilding", e);
                rebuildEncoder();
                continue;
            }
            if (buf == null) {
                try { encoder.releaseOutputBuffer(idx, false); } catch (Exception ignored) { }
                continue;
            }
            int kind;
            if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                kind = 1;                                  // SPS+PPS
            } else if ((info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0) {
                kind = 2;
            } else {
                kind = 3;
            }
            byte[] annexb = toAnnexB(buf, info.size, info.offset);
            try {
                encoder.releaseOutputBuffer(idx, false);
            } catch (Exception ignored) { }
            if (annexb == null || annexb.length == 0) {
                continue;
            }
            if (McpServerService.pushH264(annexb, kind, info.presentationTimeUs)) {
                sentCnt.incrementAndGet();
                framesPushed.incrementAndGet();
                lastPushAt.set(android.os.SystemClock.elapsedRealtime());
            } else {
                dropCnt.incrementAndGet();
            }
        }
        drainAlive = false;
        Log.i(TAG, "drain loop exited");
    }

    /** 重建编码器：新编码器 + 新输入面；VirtualDisplay 只 setSurface 换面，绝不重建虚拟屏
     *  （重建虚拟屏会触发 HyperOS requestConsentForInvalidProjection 反复弹授权窗）。
     *  @return true = 本次实际执行了重建；false = 被节流跳过或重建失败 */
    private long lastRebuildAttemptAt;

    private boolean rebuildEncoder() {
        final long now = android.os.SystemClock.elapsedRealtime();
        synchronized (encoderLock) {
            if (!running) return false;
            if (now - lastRebuildAttemptAt < 15_000 && rebuildCnt > 0) {
                return false;   // 刚重建过仍无输出（如熄屏镜像暂停），稍后再试，避免频繁重建
            }
            lastRebuildAttemptAt = now;
            try {
                if (virtualDisplay != null) virtualDisplay.setSurface(null);
            } catch (Throwable ignored) { }
            try {
                if (encoderSurface != null) encoderSurface.release();
            } catch (Throwable ignored) { }
            encoderSurface = null;
            try {
                if (encoder != null) { encoder.stop(); encoder.release(); }
            } catch (Throwable ignored) { }
            encoder = null;
            try {
                encoder = MediaCodec.createEncoderByType("video/avc");
                MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC,
                        frameW, frameH);
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
                fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
                fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);      // realtime
                }
                encoder.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoderSurface = encoder.createInputSurface();
                encoder.start();
                if (virtualDisplay != null) {
                    virtualDisplay.setSurface(encoderSurface);
                }
                rebuildCnt++;
                Log.i(TAG, "encoder rebuilt #" + rebuildCnt + " (frame " + frameW + "x" + frameH + ")");
                return true;
            } catch (Exception e) {
                Log.w(TAG, "encoder rebuild failed", e);
                new Handler(getMainLooper()).post(() -> { releaseAll(); stopSelf(); });
                return false;
            }
        }
    }

    private static int align2(int v) {
        return (v + 1) & ~1;
    }

    private static long u32(byte[] d, int p) {
        return ((d[p] & 0xFFL) << 24) | ((d[p + 1] & 0xFFL) << 16)
                | ((d[p + 2] & 0xFFL) << 8) | (d[p + 3] & 0xFFL);
    }

    /** 返回 00 00 01 / 00 00 00 01 起始码位置，无则 -1。 */
    private static int findStartCode(byte[] d, int from) {
        for (int i = Math.max(from, 0); i < d.length - 2; i++) {
            if (d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 1) {
                return i;
            }
        }
        return -1;
    }

    /** 编码器输出统一转 AnnexB（00 00 00 01 起始码）。兼容 AnnexB / AVCC / 裸 NAL。 */
    private static byte[] toAnnexB(ByteBuffer src, int size, int offset) {
        if (size <= 0) {
            return null;
        }
        byte[] data = new byte[size];
        src.position(offset);
        src.get(data);

        int sc = findStartCode(data, 0);
        if (sc == 0) {
            return data;                       // 已是 AnnexB
        }
        if (sc > 0) {
            byte[] out = new byte[size - sc];  // 前缀垃圾，裁掉
            System.arraycopy(data, sc, out, 0, out.length);
            return out;
        }
        // 无起始码：尝试 AVCC（4 字节大端长度前缀链）
        if (size > 4) {
            int pos = 0;
            boolean chain = true;
            int nals = 0;
            while (pos < size) {
                if (pos + 4 > size) {
                    chain = false;
                    break;
                }
                int n = (int) u32(data, pos);
                if (n <= 0 || pos + 4 + n > size) {
                    chain = false;
                    break;
                }
                pos += 4 + n;
                nals++;
            }
            if (chain && pos == size && nals > 0) {
                byte[] out = new byte[size + 4 * nals];
                int o = 0;
                pos = 0;
                while (pos < size) {
                    int n = (int) u32(data, pos);
                    out[o] = 0;
                    out[o + 1] = 0;
                    out[o + 2] = 0;
                    out[o + 3] = 1;
                    System.arraycopy(data, pos + 4, out, o + 4, n);
                    o += 4 + n;
                    pos += 4 + n;
                }
                return out;
            }
        }
        // 裸 NAL（无任何边界信息，多为单 NAL 配置包）：前置起始码
        byte[] out = new byte[size + 4];
        out[3] = 1;
        System.arraycopy(data, 0, out, 4, size);
        return out;
    }

    /** 自适应码率（每 2s）：拥塞降码率、畅通 10s 回升 —— 只动编码参数，不碰显示组件。 */
    private void adaptTick() {
        if (!running) {
            return;
        }
        // 兜底重查屏幕尺寸：部分系统（HyperOS）旋转时不回调 onDisplayChanged，
        // 若只靠监听器，video-meta 里的 screen/content 会一直是旧方向
        checkDisplaySize();
        int sent = sentCnt.getAndSet(0);
        int drop = dropCnt.getAndSet(0);
        boolean congested = drop > 2 || sent == 0;
        if (congested && bitrate > BITRATE_MIN) {
            bitrate = Math.max(BITRATE_MIN, bitrate * 6 / 10);
            applyBitrate();
            calmMs = 0;
        } else if (!congested) {
            calmMs += ADAPT_PERIOD_MS;
            if (calmMs >= CALM_UP_MS && bitrate < BITRATE_MAX) {
                bitrate = Math.min(BITRATE_MAX, bitrate * 5 / 4);
                applyBitrate();
                calmMs = 0;
            }
        }
        if (displayHandler != null) {
            displayHandler.postDelayed(this::adaptTick, ADAPT_PERIOD_MS);
        }
    }

    private void applyBitrate() {
        try {
            Bundle p = new Bundle();
            p.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, (int) bitrate);
            synchronized (encoderLock) {
                if (encoder != null) {
                    encoder.setParameters(p);
                }
            }
            Log.i(TAG, "adaptive bitrate " + bitrate);
        } catch (Exception e) {
            Log.v(TAG, "set bitrate failed", e);
        }
    }

    private void releaseAll() {
        running = false;
        try {
            if (virtualDisplay != null) {
                virtualDisplay.release();
                virtualDisplay = null;
            }
        } catch (Throwable ignored) { }
        synchronized (encoderLock) {
            try {
                if (encoderSurface != null) {
                    encoderSurface.release();
                    encoderSurface = null;
                }
            } catch (Throwable ignored) { }
            try {
                if (encoder != null) {
                    encoder.stop();
                    encoder.release();
                    encoder = null;
                }
            } catch (Throwable ignored) { }
        }
        try {
            if (projection != null) {
                projection.stop();
                projection = null;
            }
        } catch (Throwable ignored) { }
        if (drainThread != null) {
            drainThread.quitSafely();
            drainThread = null;
        }
        if (displayThread != null) {
            displayThread.quitSafely();
            displayThread = null;
            displayHandler = null;
        }
        Log.i(TAG, "H264 live stream stopped, packets pushed: " + framesPushed.get());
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
