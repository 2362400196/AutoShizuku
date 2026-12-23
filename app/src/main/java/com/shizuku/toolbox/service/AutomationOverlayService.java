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
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.core.app.NotificationCompat;

import com.shizuku.toolbox.Automation;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ui.GesturePickerView;
import com.shizuku.toolbox.ui.MainActivity;
import com.shizuku.toolbox.ui.ScreenPreviewView;

/**
 * 跨应用悬浮操控服务。
 * 悬浮球显示在其他应用上层：
 * - 点击悬浮球展开面板（截屏 / 手势 / 返回 / 主页 / 最近 / 退出）
 * - 截屏：临时移除悬浮球后截屏，展示全屏预览，点按图片即点击屏幕对应位置，拖动即滑动
 * - 手势：全屏手势拾取层，点按或拖动目标位置后注入 input tap / swipe
 * 所有输入注入均由 Shizuku UserService（shell / root 身份）执行。
 */
public class AutomationOverlayService extends Service {

    public static final String ACTION_STOP = "com.shizuku.toolbox.action.STOP_OVERLAY";
    private static final String CHANNEL_ID = "automation_overlay";
    private static final int NOTIFICATION_ID = 2001;
    private static final String PREFS = "overlay_prefs";
    private static final long BALL_WATCHDOG_MS = 4000;

    private static volatile boolean running;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WindowManager wm;
    private ShellManager shell;
    /** Material / AppCompat 控件要求使用应用主题加载，Service 自身上下文主题不可靠 */
    private Context themedContext;

    private int screenW;
    private int screenH;

    /** 用户在「自动化」页开启过悬浮球（用于掉线自愈；点击通知里的关闭会清除） */
    private static volatile boolean userEnabled;

    /** 悬浮球窗口看门狗：窗口意外消失（系统移除、添加失败、恢复回调丢失）时自动补回 */
    private final Runnable ballWatchdog = new Runnable() {
        @Override
        public void run() {
            try {
                if (running && !ballAdded && !pickerAdded && !previewAdded
                        && Settings.canDrawOverlays(AutomationOverlayService.this)) {
                    showBall();
                }
            } catch (Throwable ignored) {
            }
            main.postDelayed(this, BALL_WATCHDOG_MS);
        }
    };

    public static boolean isUserEnabled() {
        return userEnabled;
    }

    public static void setUserEnabled(boolean enabled) {
        userEnabled = enabled;
    }

    // 悬浮球
    private ImageView ballView;
    private WindowManager.LayoutParams ballLp;
    private boolean ballAdded;
    private boolean savedBall;
    private int savedBallX;
    private int savedBallY;

    // 面板
    private View panelView;
    private boolean panelAdded;

    // 手势拾取
    private GesturePickerView pickerView;
    private boolean pickerAdded;

    // 截屏预览
    private View previewView;
    private ScreenPreviewView previewImage;
    private boolean previewAdded;
    private boolean previewCapturing;

    public static boolean isRunning() {
        return running;
    }

    public static void start(Context context) {
        Context app = context.getApplicationContext();
        Intent intent = new Intent(app, AutomationOverlayService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            app.startForegroundService(intent);
        } else {
            app.startService(intent);
        }
    }

    public static void stop(Context context) {
        Context app = context.getApplicationContext();
        app.stopService(new Intent(app, AutomationOverlayService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        wm = (WindowManager) getSystemService(WINDOW_SERVICE);
        shell = ShellManager.get(this);
        themedContext = new ContextThemeWrapper(this, R.style.Theme_ShizukuToolbox);
        running = true;
        userEnabled = true;
        DisplayMetrics dm = getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        loadSavedBallPosition();
        createNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            userEnabled = false;
            stopSelf();
            return START_NOT_STICKY;
        }
        startForegroundSafely();
        if (!Settings.canDrawOverlays(this)) {
            toast("未授予悬浮窗权限");
            stopSelf();
            return START_NOT_STICKY;
        }
        showBall();
        main.removeCallbacks(ballWatchdog);
        main.postDelayed(ballWatchdog, BALL_WATCHDOG_MS);
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        DisplayMetrics dm = getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;
        if (ballAdded && ballLp != null && ballView != null) {
            int size = dp(40);
            ballLp.x = clamp(ballLp.x, 0, Math.max(0, screenW - size));
            ballLp.y = clamp(ballLp.y, 0, Math.max(0, screenH - size));
            try {
                wm.updateViewLayout(ballView, ballLp);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public void onDestroy() {
        running = false;
        main.removeCallbacksAndMessages(null);
        hidePanel();
        finishPicker();
        closePreview();
        removeBall();
        super.onDestroy();
    }

    // ------------------------------------------------------------ 悬浮球位置持久化

    private void loadSavedBallPosition() {
        try {
            android.content.SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (sp.contains("ball_x") || sp.contains("ball_y")) {
                savedBall = true;
                savedBallX = sp.getInt("ball_x", 0);
                savedBallY = sp.getInt("ball_y", 0);
            }
        } catch (Throwable ignored) {
        }
    }

    private void persistBallPosition(int x, int y) {
        try {
            getSharedPreferences(PREFS, MODE_PRIVATE)
                    .edit()
                    .putInt("ball_x", x)
                    .putInt("ball_y", y)
                    .apply();
        } catch (Throwable ignored) {
        }
    }

    // ---------------------------------------------------------------- 通知

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "悬浮操控",
                    NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("悬浮操控运行提示");
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
    }

    private void startForegroundSafely() {
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
        } catch (Throwable t) {
            // 个别系统对前台服务有限制时仍继续显示悬浮球
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stop = new Intent(this, AutomationOverlayService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_touch)
                .setContentTitle("悬浮操控运行中")
                .setContentText("点击悬浮球可截屏、点按、滑动")
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setContentIntent(openPi)
                .addAction(0, "关闭悬浮球", stopPi)
                .build();
    }

    // ---------------------------------------------------------------- 悬浮球

    private void showBall() {
        if (ballAdded || !running) {
            return;
        }
        ballView = (ImageView) LayoutInflater.from(themedContext).inflate(R.layout.overlay_ball, null);
        ballLp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        ballLp.gravity = Gravity.TOP | Gravity.START;
        int size = dp(40);
        if (savedBall) {
            ballLp.x = clamp(savedBallX, 0, Math.max(0, screenW - size));
            ballLp.y = clamp(savedBallY, 0, Math.max(0, screenH - size));
        } else {
            ballLp.x = Math.max(0, screenW - size - dp(8));
            ballLp.y = Math.max(dp(80), (screenH - size) / 2);
        }

        final int touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        ballView.setOnTouchListener(new View.OnTouchListener() {
            float downRawX;
            float downRawY;
            int startX;
            int startY;
            boolean moved;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = ballLp.x;
                        startY = ballLp.y;
                        moved = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!moved && Math.hypot(dx, dy) > touchSlop) {
                            moved = true;
                        }
                        if (moved && ballAdded) {
                            int size = dp(40);
                            ballLp.x = clamp(startX + Math.round(dx), 0, Math.max(0, screenW - size));
                            ballLp.y = clamp(startY + Math.round(dy), 0, Math.max(0, screenH - size));
                            try {
                                wm.updateViewLayout(ballView, ballLp);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                        persistBallPosition(ballLp.x, ballLp.y);
                        if (!moved) {
                            togglePanel();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default:
                        return false;
                }
            }
        });

        try {
            wm.addView(ballView, ballLp);
            ballAdded = true;
        } catch (Throwable t) {
            ballView = null;
            ballAdded = false;
            toast("无法显示悬浮球：" + t.getMessage());
        }
    }

    private void removeBall() {
        if (ballLp != null) {
            savedBall = true;
            savedBallX = ballLp.x;
            savedBallY = ballLp.y;
            persistBallPosition(ballLp.x, ballLp.y);
        }
        if (panelAdded) {
            hidePanel();
        }
        if (ballAdded && ballView != null) {
            try {
                wm.removeView(ballView);
            } catch (Throwable ignored) {
            }
        }
        ballAdded = false;
        ballView = null;
    }

    private void restoreBall() {
        if (!running || pickerAdded || previewAdded) {
            return;
        }
        if (!ballAdded) {
            ballView = null;
            showBall();
        }
    }

    // ---------------------------------------------------------------- 面板

    private void togglePanel() {
        if (panelAdded) {
            hidePanel();
        } else {
            showPanel();
        }
    }

    private void showPanel() {
        if (panelAdded || !running) {
            return;
        }
        panelView = LayoutInflater.from(themedContext).inflate(R.layout.overlay_panel, null);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(96);

        panelView.findViewById(R.id.btn_ov_capture).setOnClickListener(v -> {
            hidePanel();
            openPreview();
        });
        panelView.findViewById(R.id.btn_ov_gesture).setOnClickListener(v -> {
            hidePanel();
            enterPicker();
        });
        panelView.findViewById(R.id.btn_ov_back).setOnClickListener(v -> {
            hidePanel();
            injectKey(Automation.KEY_BACK, "返回");
        });
        panelView.findViewById(R.id.btn_ov_home).setOnClickListener(v -> {
            hidePanel();
            injectKey(Automation.KEY_HOME, "主页");
        });
        panelView.findViewById(R.id.btn_ov_recents).setOnClickListener(v -> {
            hidePanel();
            injectKey(Automation.KEY_APP_SWITCH, "最近任务");
        });
        panelView.findViewById(R.id.btn_ov_exit).setOnClickListener(v -> {
            hidePanel();
            stopSelf();
        });

        try {
            wm.addView(panelView, lp);
            panelAdded = true;
        } catch (Throwable t) {
            panelView = null;
            panelAdded = false;
            toast("无法显示操控面板");
        }
    }

    private void hidePanel() {
        if (panelAdded && panelView != null) {
            try {
                wm.removeView(panelView);
            } catch (Throwable ignored) {
            }
        }
        panelAdded = false;
        panelView = null;
    }

    // ---------------------------------------------------------------- 按键

    private void injectKey(int keyCode, String label) {
        Automation.key(shell, keyCode, result -> {
            if (!result.ok) {
                toast(label + "失败：" + brief(result));
            }
        });
    }

    // ---------------------------------------------------------------- 手势拾取

    private void enterPicker() {
        hidePanel();
        removeBall();
        main.postDelayed(() -> {
            if (!running || pickerAdded) {
                return;
            }
            pickerView = new GesturePickerView(themedContext);
            pickerView.setListener(new GesturePickerView.Listener() {
                @Override
                public void onTap(float x, float y) {
                    final int ix = Math.max(0, Math.round(x));
                    final int iy = Math.max(0, Math.round(y));
                    finishPicker();
                    main.postDelayed(() -> injectTap(ix, iy), 120);
                }

                @Override
                public void onSwipe(float x1, float y1, float x2, float y2, int durationMs) {
                    final int ix1 = Math.max(0, Math.round(x1));
                    final int iy1 = Math.max(0, Math.round(y1));
                    final int ix2 = Math.max(0, Math.round(x2));
                    final int iy2 = Math.max(0, Math.round(y2));
                    finishPicker();
                    main.postDelayed(() -> injectSwipe(ix1, iy1, ix2, iy2, durationMs), 120);
                }
            });
            try {
                wm.addView(pickerView, fullscreenParams());
                pickerAdded = true;
            } catch (Throwable t) {
                pickerView = null;
                restoreBall();
                toast("无法进入手势模式");
            }
        }, 80);
    }

    private void finishPicker() {
        if (pickerAdded && pickerView != null) {
            try {
                wm.removeView(pickerView);
            } catch (Throwable ignored) {
            }
        }
        pickerAdded = false;
        pickerView = null;
    }

    private void injectTap(int x, int y) {
        Automation.tap(shell, x, y, result -> {
            if (!result.ok) {
                toast("点击失败：" + brief(result));
            }
            restoreBall();
        });
    }

    private void injectSwipe(int x1, int y1, int x2, int y2, int durationMs) {
        Automation.swipe(shell, x1, y1, x2, y2, durationMs, result -> {
            if (!result.ok) {
                toast("滑动失败：" + brief(result));
            }
            restoreBall();
        });
    }

    // ---------------------------------------------------------------- 截屏预览

    private void openPreview() {
        hidePanel();
        removeBall();
        previewCapturing = true;
        // 等悬浮球窗口移除后再截屏，避免把悬浮球截进画面
        main.postDelayed(() -> {
            if (!running) {
                previewCapturing = false;
                return;
            }
            shell.screenshot((bitmap, error) -> {
                previewCapturing = false;
                if (!running) {
                    return;
                }
                if (bitmap == null) {
                    toast("截屏失败：" + error);
                    restoreBall();
                    return;
                }
                showPreview(bitmap);
            });
        }, 120);
    }

    private void showPreview(Bitmap bitmap) {
        if (!running) {
            return;
        }
        if (previewAdded) {
            previewImage.showBitmap(bitmap);
            return;
        }
        View root = LayoutInflater.from(themedContext).inflate(R.layout.overlay_preview, null);
        ScreenPreviewView image = root.findViewById(R.id.ov_preview_image);
        View empty = root.findViewById(R.id.ov_preview_empty);
        image.setListener(new ScreenPreviewView.Listener() {
            @Override
            public void onTap(int x, int y) {
                closePreview();
                main.postDelayed(() -> injectTap(x, y), 120);
            }

            @Override
            public void onSwipe(int x1, int y1, int x2, int y2) {
                closePreview();
                main.postDelayed(() -> injectSwipe(x1, y1, x2, y2, Automation.DEFAULT_SWIPE_MS), 120);
            }
        });
        root.findViewById(R.id.ov_preview_refresh).setOnClickListener(v -> refreshPreview());
        root.findViewById(R.id.ov_preview_close).setOnClickListener(v -> {
            closePreview();
            restoreBall();
        });
        image.showBitmap(bitmap);
        empty.setVisibility(View.GONE);

        try {
            wm.addView(root, fullscreenParams());
            previewView = root;
            previewImage = image;
            previewAdded = true;
        } catch (Throwable t) {
            previewView = null;
            previewImage = null;
            previewAdded = false;
            restoreBall();
            toast("无法显示截屏预览");
        }
    }

    private void refreshPreview() {
        if (!previewAdded || previewCapturing) {
            return;
        }
        // 先移除预览窗口（否则会截到预览自身），再重新截屏
        closePreview();
        previewCapturing = true;
        main.postDelayed(() -> {
            if (!running) {
                previewCapturing = false;
                return;
            }
            shell.screenshot((bitmap, error) -> {
                previewCapturing = false;
                if (!running) {
                    return;
                }
                if (bitmap == null) {
                    toast("截屏失败：" + error);
                    restoreBall();
                    return;
                }
                showPreview(bitmap);
            });
        }, 140);
    }

    private void closePreview() {
        if (previewAdded && previewView != null) {
            try {
                wm.removeView(previewView);
            } catch (Throwable ignored) {
            }
        }
        previewAdded = false;
        previewView = null;
        previewImage = null;
    }

    // ---------------------------------------------------------------- 工具

    private WindowManager.LayoutParams fullscreenParams() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return lp;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static String brief(ShellManager.ExecResult result) {
        if (result.timedOut) {
            return "执行超时";
        }
        String out = result.output == null ? "" : result.output.trim().replace('\n', ' ');
        if (out.isEmpty()) {
            return "退出码 " + result.exitCode;
        }
        return out.length() > 80 ? out.substring(0, 80) + "…" : out;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}
