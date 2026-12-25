package com.shizuku.toolbox.service;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.google.android.material.card.MaterialCardView;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.ui.MainActivity;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 虚拟屏悬浮小窗：在主屏任意界面（桌面、其他应用）上方叠加一个可拖动的小窗，
 * 定时抓取虚拟屏画面并显示，方便一边用主屏一边观察虚拟屏里的自动化。
 * - 标题栏可拖动；点尺寸标签展开「小 / 中 / 大 / 球」选择行直接点选，「×」关闭；
 *   点球恢复为进入球之前的尺寸，恢复后仍可再点尺寸按钮缩回球
 * - 虚拟屏销毁后自动收起
 * 画面由 Shizuku 侧虚拟屏宿主提供（ShellManager.vdScreenshotSync）。
 */
public class VirtualDisplayWindowService extends Service {

    public static final String ACTION_STOP = "com.shizuku.toolbox.action.STOP_VD_WINDOW";
    /** 小窗开启 / 关闭时通知界面刷新按钮（含长按悬浮球关闭、虚拟屏销毁自动收起等自停场景） */
    public static final String ACTION_WINDOW_STATE = "com.shizuku.toolbox.action.VD_WINDOW_STATE";
    private static final String CHANNEL_ID = "vd_window";
    /** 避开 2001 悬浮球 / 2002 MCP 服务 / 2003 实时流 */
    private static final int NOTIFICATION_ID = 2004;
    private static final String PREFS = "vd_window_prefs";

    /** 抓帧间隔：约 1.6 帧/秒，兼顾流畅与耗电 */
    private static final long FRAME_INTERVAL_MS = 600;
    /** 每 N 次抓帧顺带查询一次虚拟屏状态（用于感知销毁） */
    private static final int STATUS_EVERY_TICKS = 4;

    private static final float DEFAULT_ASPECT = 2772f / 1280f;
    /**
     * 尺寸档位：小 → 中 → 大 → 球（球与悬浮球同大，点按恢复为进入球之前的小窗，长按关闭）。
     * 点标题栏尺寸标签展开选择行：小 / 中 / 大 / 球，直接点选目标尺寸。
     */
    private static final int[] WIDTH_DP = {120, 168, 220, 40};
    private static final String[] SIZE_LABELS = {"小", "中", "大", "球"};
    private static final int SMALL_INDEX = 0;
    private static final int DEFAULT_SIZE_INDEX = 1;
    private static final int BALL_INDEX = 3;
    private static final int TITLE_BAR_DP = 32;
    private static final int SIZE_MENU_DP = 30;
    private static final long LONG_PRESS_MS = 550;
    /** 尺寸选择菜单：小 / 中 / 大 / 球 */
    private static final int[] SIZE_MENU_IDS = {
            R.id.btn_vdw_size_small, R.id.btn_vdw_size_medium,
            R.id.btn_vdw_size_large, R.id.btn_vdw_size_ball};

    private static volatile boolean running;

    public static boolean isRunning() {
        return running;
    }

    public static void start(Context context) {
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, VirtualDisplayWindowService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(intent);
        } else {
            app.startService(intent);
        }
    }

    public static void stop(Context context) {
        Context app = context.getApplicationContext();
        app.stopService(new Intent(app, VirtualDisplayWindowService.class));
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vd-window");
        t.setDaemon(true);
        return t;
    });

    private WindowManager wm;
    private ShellManager shell;
    private Context themedContext;
    private int screenW;
    private int screenH;

    private View rootView;
    private WindowManager.LayoutParams lp;
    private ImageView imageView;
    private TextView placeholderView;
    private TextView titleView;
    private TextView sizeButton;
    private View sizeMenu;
    private View frameView;
    private boolean windowAdded;

    private int sizeIndex = DEFAULT_SIZE_INDEX;
    /** 进入「球」之前的小窗档位，点球恢复时回到该档位（便于再次点尺寸按钮缩回球） */
    private int prevSizeIndex = DEFAULT_SIZE_INDEX;
    private int windowW;
    private float aspect = DEFAULT_ASPECT;
    private boolean hasFrame;
    private Bitmap currentBitmap;

    private boolean tickInFlight;
    private int tickCount;

    private final Runnable tickRunnable = new Runnable() {
        @Override
        public void run() {
            tick();
        }
    };

    /** 「球」模式下的长按关闭任务 */
    private Runnable ballLongPress;

    /** 「球」模式：与悬浮球同大（40dp）的圆形实时缩略图；拖动移动、点按恢复小窗、长按关闭小窗 */
    private final View.OnTouchListener ballTouchListener = new View.OnTouchListener() {
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean moved;
        private long downAt;
        private int slop;

        @Override
        public boolean onTouch(View v, MotionEvent ev) {
            if (lp == null) {
                return false;
            }
            if (slop == 0) {
                slop = ViewConfiguration.get(VirtualDisplayWindowService.this).getScaledTouchSlop();
            }
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = ev.getRawX();
                    downRawY = ev.getRawY();
                    startX = lp.x;
                    startY = lp.y;
                    moved = false;
                    downAt = SystemClock.uptimeMillis();
                    if (ballLongPress != null) {
                        main.removeCallbacks(ballLongPress);
                    }
                    ballLongPress = () -> {
                        if (windowAdded && !moved && isBallMode()) {
                            toast("小窗已关闭");
                            stopSelf();
                        }
                    };
                    main.postDelayed(ballLongPress, LONG_PRESS_MS);
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    int dx = Math.round(ev.getRawX() - downRawX);
                    int dy = Math.round(ev.getRawY() - downRawY);
                    if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                        moved = true;
                        if (ballLongPress != null) {
                            main.removeCallbacks(ballLongPress);
                        }
                    }
                    if (moved) {
                        lp.x = startX + dx;
                        lp.y = startY + dy;
                        clampPosition();
                        try {
                            wm.updateViewLayout(rootView, lp);
                        } catch (Throwable ignored) {
                        }
                    }
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (ballLongPress != null) {
                        main.removeCallbacks(ballLongPress);
                        ballLongPress = null;
                    }
                    if (moved) {
                        clampPosition();
                        persistPosition();
                        try {
                            wm.updateViewLayout(rootView, lp);
                        } catch (Throwable ignored) {
                        }
                    } else if (ev.getActionMasked() == MotionEvent.ACTION_UP
                            && SystemClock.uptimeMillis() - downAt < LONG_PRESS_MS) {
                        expandFromBall();
                    }
                    return true;
                }
                default:
                    return true;
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        shell = ShellManager.get(this);
        themedContext = new ContextThemeWrapper(this, R.style.Theme_ShizukuToolbox);
        refreshScreenSize();
        sizeIndex = clamp(prefs().getInt("size_index", DEFAULT_SIZE_INDEX), 0, WIDTH_DP.length - 1);
        prevSizeIndex = clamp(prefs().getInt("prev_size_index", DEFAULT_SIZE_INDEX), 0, BALL_INDEX - 1);
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        running = true;
        notifyWindowState();
        startForegroundSafely();
        if (!Settings.canDrawOverlays(this)) {
            toast("未授予悬浮窗权限，无法显示虚拟屏小窗");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!ShizukuState.isReady()) {
            toast("Shizuku 未就绪，无法读取虚拟屏画面");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!showWindow()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!tickInFlight) {
            main.removeCallbacks(tickRunnable);
            main.post(tickRunnable);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        refreshScreenSize();
        layoutWindow();
    }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacks(tickRunnable);
        main.removeCallbacksAndMessages(null);
        ballLongPress = null;
        windowAdded = false;
        if (rootView != null) {
            try {
                wm.removeView(rootView);
            } catch (Throwable ignored) {
            }
        }
        rootView = null;
        imageView = null;
        placeholderView = null;
        titleView = null;
        sizeButton = null;
        sizeMenu = null;
        frameView = null;
        lp = null;
        if (currentBitmap != null) {
            try {
                currentBitmap.recycle();
            } catch (Throwable ignored) {
            }
            currentBitmap = null;
        }
        worker.shutdownNow();
        notifyWindowState();
        super.onDestroy();
    }

    /** 通知操控页刷新「悬浮小窗 / 关闭小窗」按钮状态 */
    private void notifyWindowState() {
        try {
            Intent state = new Intent(ACTION_WINDOW_STATE);
            state.setPackage(getPackageName());
            sendBroadcast(state);
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 小窗

    private boolean showWindow() {
        if (windowAdded) {
            return true;
        }
        try {
            rootView = LayoutInflater.from(themedContext).inflate(R.layout.overlay_vd_window, null);
            imageView = rootView.findViewById(R.id.vdw_image);
            placeholderView = rootView.findViewById(R.id.tv_vdw_placeholder);
            titleView = rootView.findViewById(R.id.tv_vdw_title);
            sizeButton = rootView.findViewById(R.id.btn_vdw_size);
            sizeMenu = rootView.findViewById(R.id.vdw_size_menu);
            frameView = rootView.findViewById(R.id.vdw_frame);

            windowW = dp(WIDTH_DP[sizeIndex]);
            sizeButton.setText(SIZE_LABELS[sizeIndex]);

            lp = new WindowManager.LayoutParams(
                    windowW,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;

            int margin = dp(8);
            int sx = prefs().getInt("x", Integer.MIN_VALUE);
            int sy = prefs().getInt("y", Integer.MIN_VALUE);
            if (sx == Integer.MIN_VALUE || sy == Integer.MIN_VALUE) {
                lp.x = screenW - windowW - margin;
                lp.y = screenH - windowHeight() - dp(72);
            } else {
                lp.x = sx;
                lp.y = sy;
            }
            applyFrameHeight();

            View titleBar = rootView.findViewById(R.id.vdw_title_bar);
            titleBar.setOnTouchListener(new View.OnTouchListener() {
                private float downRawX;
                private float downRawY;
                private int startX;
                private int startY;
                private boolean moved;

                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            downRawX = ev.getRawX();
                            downRawY = ev.getRawY();
                            startX = lp.x;
                            startY = lp.y;
                            moved = false;
                            return true;
                        case MotionEvent.ACTION_MOVE: {
                            int dx = Math.round(ev.getRawX() - downRawX);
                            int dy = Math.round(ev.getRawY() - downRawY);
                            if (Math.abs(dx) > 2 || Math.abs(dy) > 2) {
                                moved = true;
                            }
                            lp.x = startX + dx;
                            lp.y = startY + dy;
                            clampPosition();
                            try {
                                wm.updateViewLayout(rootView, lp);
                            } catch (Throwable ignored) {
                            }
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            if (moved) {
                                clampPosition();
                                persistPosition();
                                try {
                                    wm.updateViewLayout(rootView, lp);
                                } catch (Throwable ignored) {
                                }
                            }
                            return true;
                        default:
                            return true;
                    }
                }
            });

            sizeButton.setOnClickListener(v -> toggleSizeMenu());
            if (sizeMenu != null) {
                for (int i = 0; i < SIZE_MENU_IDS.length; i++) {
                    final int pick = i;
                    View item = sizeMenu.findViewById(SIZE_MENU_IDS[i]);
                    if (item != null) {
                        item.setOnClickListener(v -> pickSize(pick));
                    }
                }
            }
            rootView.findViewById(R.id.btn_vdw_close).setOnClickListener(v -> stopSelf());
            applyModeUi();

            clampPosition();
            wm.addView(rootView, lp);
            windowAdded = true;
            return true;
        } catch (Throwable t) {
            if (rootView != null) {
                try {
                    wm.removeView(rootView);
                } catch (Throwable ignored) {
                }
            }
            rootView = null;
            windowAdded = false;
            toast("无法显示虚拟屏小窗：" + (t.getMessage() == null ? t.toString() : t.getMessage()));
            return false;
        }
    }

    /** 点尺寸标签：展开 / 收起「小 / 中 / 大 / 球」选择行，直接点选目标尺寸 */
    private void toggleSizeMenu() {
        if (isBallMode() || sizeMenu == null) {
            return;
        }
        boolean show = sizeMenu.getVisibility() != View.VISIBLE;
        if (show) {
            for (int i = 0; i < SIZE_MENU_IDS.length; i++) {
                View item = sizeMenu.findViewById(SIZE_MENU_IDS[i]);
                if (item instanceof TextView) {
                    ((TextView) item).setTextColor(i == sizeIndex
                            ? ContextCompat.getColor(this, R.color.primary)
                            : ContextCompat.getColor(this, R.color.onSurface));
                }
            }
        }
        sizeMenu.setVisibility(show ? View.VISIBLE : View.GONE);
        layoutWindow();
    }

    /** 从尺寸选择行点选某档：小 / 中 / 大直接切换；「球」缩小并记住当前档位以便点球恢复 */
    private void pickSize(int index) {
        if (sizeMenu != null) {
            sizeMenu.setVisibility(View.GONE);
        }
        if (index == BALL_INDEX) {
            if (!isBallMode()) {
                prevSizeIndex = sizeIndex;
                prefs().edit().putInt("prev_size_index", prevSizeIndex).apply();
            }
            applySizeIndex(BALL_INDEX);
            toast("已缩成悬浮球大小：拖动移动，点按恢复小窗，长按关闭");
            return;
        }
        applySizeIndex(index);
    }

    /** 从「球」恢复为进入球之前的小窗尺寸（点球放大后仍可再点尺寸标签直接选球） */
    private void expandFromBall() {
        if (!isBallMode()) {
            return;
        }
        int target = (prevSizeIndex >= 0 && prevSizeIndex < BALL_INDEX) ? prevSizeIndex : SMALL_INDEX;
        applySizeIndex(target);
        toast("已恢复小窗（" + SIZE_LABELS[target] + "）：点尺寸标签可切换 小/中/大/球");
    }

    private void applySizeIndex(int index) {
        sizeIndex = clamp(index, 0, WIDTH_DP.length - 1);
        prefs().edit().putInt("size_index", sizeIndex).apply();
        if (sizeButton != null) {
            sizeButton.setText(SIZE_LABELS[sizeIndex]);
        }
        windowW = dp(WIDTH_DP[sizeIndex]);
        if (lp != null) {
            lp.width = windowW;
        }
        applyModeUi();
        layoutWindow();
        persistPosition();
    }

    private boolean isBallMode() {
        return sizeIndex == BALL_INDEX;
    }

    /** 根据当前是否为「球」模式切换标题栏、圆角、画面裁剪方式与球模式触摸手势 */
    private void applyModeUi() {
        if (rootView == null) {
            return;
        }
        boolean ball = isBallMode();
        View titleBar = rootView.findViewById(R.id.vdw_title_bar);
        if (titleBar != null) {
            titleBar.setVisibility(ball ? View.GONE : View.VISIBLE);
        }
        if (ball && sizeMenu != null) {
            sizeMenu.setVisibility(View.GONE);
        }
        if (rootView instanceof MaterialCardView) {
            ((MaterialCardView) rootView).setRadius(ball
                    ? (float) dp(WIDTH_DP[BALL_INDEX] / 2) : (float) dp(14));
        }
        if (imageView != null) {
            imageView.setScaleType(ball
                    ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        }
        if (placeholderView != null) {
            placeholderView.setText(ball ? "…" : "等待虚拟屏画面…");
        }
        if (frameView != null) {
            if (ball) {
                frameView.setOnTouchListener(ballTouchListener);
            } else {
                frameView.setOnTouchListener(null);
            }
        }
        if (!ball && ballLongPress != null) {
            main.removeCallbacks(ballLongPress);
            ballLongPress = null;
        }
    }

    /** 按当前窗口宽度与画面比例更新画面区域高度、夹紧位置并刷新窗口布局 */
    private void layoutWindow() {
        applyFrameHeight();
        clampPosition();
        if (windowAdded && rootView != null && lp != null) {
            try {
                wm.updateViewLayout(rootView, lp);
            } catch (Throwable ignored) {
            }
        }
    }

    private void applyFrameHeight() {
        if (frameView == null) {
            return;
        }
        int frameH = isBallMode() ? windowW : Math.max(1, Math.round(windowW * aspect));
        ViewGroup.LayoutParams flp = frameView.getLayoutParams();
        if (flp == null) {
            frameView.setLayoutParams(new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, frameH));
        } else if (flp.height != frameH) {
            flp.height = frameH;
            frameView.setLayoutParams(flp);
        }
    }

    /** 小窗总高度估算（画面区域 + 标题栏），用于定位夹紧 */
    private int windowHeight() {
        if (isBallMode()) {
            return windowW;
        }
        int menuH = (sizeMenu != null && sizeMenu.getVisibility() == View.VISIBLE) ? dp(SIZE_MENU_DP) : 0;
        return Math.max(1, Math.round(windowW * aspect)) + dp(TITLE_BAR_DP) + menuH;
    }

    private void clampPosition() {
        if (lp == null) {
            return;
        }
        int maxX = Math.max(0, screenW - windowW);
        int maxY = Math.max(0, screenH - windowHeight());
        lp.x = clamp(lp.x, 0, maxX);
        lp.y = clamp(lp.y, 0, maxY);
    }

    private void persistPosition() {
        if (lp == null) {
            return;
        }
        try {
            prefs().edit().putInt("x", lp.x).putInt("y", lp.y).apply();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 抓帧

    private void tick() {
        if (!running || tickInFlight) {
            return;
        }
        tickInFlight = true;
        final boolean checkStatus = (tickCount % STATUS_EVERY_TICKS == 0);
        tickCount++;
        worker.execute(() -> {
            String statusJson = null;
            Bitmap bmp = null;
            String error = null;
            try {
                boolean inactive = false;
                if (checkStatus) {
                    statusJson = shell.vdStatusSync();
                    try {
                        inactive = statusJson != null
                                && !new JSONObject(statusJson).optBoolean("active", false);
                    } catch (Throwable ignored) {
                    }
                }
                if (!inactive) {
                    bmp = shell.vdScreenshotSync();
                }
            } catch (Throwable t) {
                error = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            final String fst = statusJson;
            final Bitmap fb = bmp;
            final String ferr = error;
            main.post(() -> onTickResult(fst, fb, ferr));
        });
    }

    private void onTickResult(String statusJson, Bitmap bmp, String error) {
        tickInFlight = false;
        if (!running) {
            recycle(bmp);
            return;
        }
        boolean inactive = false;
        if (statusJson != null) {
            try {
                JSONObject j = new JSONObject(statusJson);
                inactive = !j.optBoolean("active", false);
                if (!inactive && titleView != null) {
                    int id = j.optInt("displayId", 0);
                    String title = "虚拟屏" + (id > 0 ? " · " + id : "");
                    if (!title.equals(String.valueOf(titleView.getText()))) {
                        titleView.setText(title);
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        if (inactive) {
            recycle(bmp);
            toast("虚拟屏已关闭或不可用，小窗已收起");
            stopSelf();
            return;
        }
        if (error != null) {
            if (!hasFrame && placeholderView != null) {
                placeholderView.setVisibility(View.VISIBLE);
                placeholderView.setText("读取虚拟屏失败，重试中…");
            }
            recycle(bmp);
        } else if (bmp != null) {
            showFrame(bmp);
        } else if (!hasFrame && placeholderView != null) {
            placeholderView.setVisibility(View.VISIBLE);
            placeholderView.setText("等待虚拟屏画面…");
        }
        if (running) {
            main.postDelayed(tickRunnable, FRAME_INTERVAL_MS);
        }
    }

    private void showFrame(Bitmap bmp) {
        if (imageView == null) {
            recycle(bmp);
            return;
        }
        Bitmap old = currentBitmap;
        currentBitmap = bmp;
        hasFrame = true;
        imageView.setImageBitmap(bmp);
        if (placeholderView != null) {
            placeholderView.setVisibility(View.GONE);
        }
        if (old != null && old != bmp) {
            recycle(old);
        }
        float a = bmp.getHeight() / (float) bmp.getWidth();
        if (!isBallMode() && Math.abs(a - aspect) > 0.01f) {
            aspect = a;
            layoutWindow();
        }
    }

    private static void recycle(Bitmap b) {
        if (b != null) {
            try {
                b.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    // ---------------------------------------------------------------- 通知

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "虚拟屏小窗",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("虚拟屏悬浮小窗运行提示");
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
    }

    private void startForegroundSafely() {
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, VirtualDisplayWindowService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_touch)
                .setContentTitle("虚拟屏悬浮小窗")
                .setContentText("正在主屏上显示虚拟屏画面")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(openPi)
                .addAction(0, "关闭小窗", stopPi)
                .build();
    }

    // ---------------------------------------------------------------- 工具

    private void refreshScreenSize() {
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int w = dm.widthPixels;
        int h = dm.heightPixels;
        try {
            DisplayManager dmx = (DisplayManager) getSystemService(DISPLAY_SERVICE);
            Display d = dmx == null ? null : dmx.getDisplay(Display.DEFAULT_DISPLAY);
            if (d != null) {
                Point real = new Point();
                d.getRealSize(real);
                w = Math.max(w, real.x);
                h = Math.max(h, real.y);
            }
        } catch (Throwable ignored) {
        }
        screenW = w;
        screenH = h;
    }

    private android.content.SharedPreferences prefs() {
        return getSharedPreferences(PREFS, MODE_PRIVATE);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
