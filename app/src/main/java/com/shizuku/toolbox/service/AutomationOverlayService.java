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
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.view.ContextThemeWrapper;
import androidx.core.app.NotificationCompat;

import com.shizuku.toolbox.Automation;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.record.RecordingStore;
import com.shizuku.toolbox.record.TouchRecorder;
import com.shizuku.toolbox.ui.GesturePickerView;
import com.shizuku.toolbox.ui.MainActivity;
import com.shizuku.toolbox.ui.ScreenPreviewView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.List;
import java.util.Locale;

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
    /** 保存录制成功后发出，自动化页收到后刷新录制列表 */
    public static final String ACTION_RECORDING_SAVED = "com.shizuku.toolbox.action.RECORDING_SAVED";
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
    private WindowManager.LayoutParams previewLp;
    private boolean previewAdded;
    private boolean previewCapturing;

    // 触摸录制
    private TouchRecorder recorder;
    private View recordView;
    private TextView recordTimeText;
    private boolean recordViewAdded;
    private long recordStartAt;
    private View recordDialogView;
    private boolean recordDialogAdded;
    private View playbackView;
    private boolean playbackAdded;

    private final Runnable recordTick = new Runnable() {
        @Override
        public void run() {
            if (!recordViewAdded) {
                return;
            }
            long sec = (System.currentTimeMillis() - recordStartAt) / 1000;
            String time = String.format(Locale.US, "%02d:%02d", sec / 60, sec % 60);
            int count = recorder == null ? 0 : recorder.getGestureCount();
            recordTimeText.setText("● " + time + " · " + count + " 步 · 点此停止");
            main.postDelayed(this, 500);
        }
    };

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
        instanceRef = this;  // pick_element / isRunning 依赖此引用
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
        instanceRef = null;
        main.removeCallbacksAndMessages(null);
        stopRecording();
        hidePanel();
        hidePlaybackDialog();
        hidePickOverlay();
        PickCallback pendingPick = pickCallbackRef.getAndSet(null);
        if (pendingPick != null) {
            pendingPick.onCancelled("悬浮球服务已停止");
        }
        finishPicker();
        closePreview();
        dismissRecordDialog();
        removeBall();
        super.onDestroy();
    }

    // ---------------------------------------------------------------- 触摸录制

    public static boolean isRecording() {
        AutomationOverlayService s = instanceRef;
        return s != null && s.recorder != null && s.recorder.isRunning();
    }

    private static AutomationOverlayService instanceRef;

    /** 面板「录制」按钮：未录制则开始，录制中则停止并进入保存 */
    private void toggleRecording() {
        if (recorder != null && recorder.isRunning()) {
            recorder.stop();
            return;
        }
        if (!ShizukuState.isReady()) {
            toast("录制需要 Shizuku：请先在「概览」页授权");
            restoreBall();
            return;
        }
        // 录制坐标空间必须与回放的 input tap 一致 = 全屏尺寸（含状态栏/导航栏）。
        // 不能用 getResources().getDisplayMetrics()：Service 上下文里 heightPixels 是
        // 应用窗口高度（扣掉系统栏），会导致所有 Y 坐标被等比压缩、回放点偏。
        android.graphics.Point realSize = new android.graphics.Point();
        android.hardware.display.DisplayManager dmx = (android.hardware.display.DisplayManager)
                getSystemService(android.content.Context.DISPLAY_SERVICE);
        android.view.Display disp = dmx != null
                ? dmx.getDisplay(android.view.Display.DEFAULT_DISPLAY) : null;
        if (disp != null) {
            disp.getRealSize(realSize);
        }
        int recW = realSize.x > 0 ? realSize.x : getResources().getDisplayMetrics().widthPixels;
        int recH = realSize.y > 0 ? realSize.y : getResources().getDisplayMetrics().heightPixels;
        TouchRecorder r = new TouchRecorder(shell, recW, recH,
                new TouchRecorder.Listener() {
                    @Override
                    public void onGestureCount(int count) {
                        // 指示器由 tick 刷新
                    }

                    @Override
                    public void onError(String message, int gestureCount) {
                        stopRecordIndicator();
                        recorder = null;
                        toast(message + (gestureCount > 0
                                ? "（已录到 " + gestureCount + " 步，未保存）" : ""));
                        restoreBall();
                    }

                    @Override
                    public void onFinished(List<JSONObject> steps) {
                        stopRecordIndicator();
                        recorder = null;
                        if (steps == null || steps.isEmpty()) {
                            toast("未录到任何手势");
                            restoreBall();
                            return;
                        }
                        toast("已录制 " + steps.size() + " 步");
                        showRecordSaveDialog(steps);
                    }
                });
        recorder = r;
        instanceRef = this;
        r.start();
        showRecordIndicator();
        toast("开始录制：正常操作手机，录完点顶部指示条停止");
    }

    private void showRecordIndicator() {
        if (recordViewAdded) {
            return;
        }
        android.widget.LinearLayout root = new android.widget.LinearLayout(themedContext);
        root.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        root.setGravity(android.view.Gravity.CENTER);
        root.setPadding(dp(14), dp(6), dp(14), dp(6));
        root.setBackground(new android.graphics.drawable.GradientDrawable() {{
            setColor(0xD8E53935);
            setCornerRadius(dp(18));
        }});

        TextView tv = new TextView(themedContext);
        tv.setTextColor(0xFFFFFFFF);
        tv.setTextSize(12);
        recordTimeText = tv;
        root.addView(tv);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(24);

        root.setOnClickListener(v -> {
            if (recorder != null && recorder.isRunning()) {
                recorder.stop();
            }
        });
        try {
            wm.addView(root, lp);
            recordView = root;
            recordViewAdded = true;
            recordStartAt = System.currentTimeMillis();
            main.removeCallbacks(recordTick);
            recordTick.run();
        } catch (Throwable t) {
            recordViewAdded = false;
            toast("无法显示录制指示器");
        }
    }

    private void stopRecordIndicator() {
        main.removeCallbacks(recordTick);
        if (recordViewAdded && recordView != null) {
            try {
                wm.removeView(recordView);
            } catch (Throwable ignored) {
            }
        }
        recordViewAdded = false;
        recordView = null;
        recordTimeText = null;
    }

    /** 录制结束后的命名保存浮窗（服务场景不能用 AlertDialog，自绘可聚焦窗口） */
    private void showRecordSaveDialog(List<JSONObject> steps) {
        if (!running || recordDialogAdded) {
            return;
        }
        android.widget.LinearLayout root = new android.widget.LinearLayout(themedContext);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(18), dp(20), dp(14));
        root.setBackground(new android.graphics.drawable.GradientDrawable() {{
            setColor(0xFFF2F2F2);
            setCornerRadius(dp(16));
        }});

        TextView title = new TextView(themedContext);
        title.setText("保存录制（" + steps.size() + " 步）");
        title.setTextColor(0xFF222222);
        title.setTextSize(15);
        root.addView(title);

        android.widget.EditText et = new android.widget.EditText(themedContext);
        et.setHint("输入名称，如：抖音刷视频");
        et.setSingleLine(true);
        et.setTextSize(14);
        android.widget.LinearLayout.LayoutParams etLp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        etLp.topMargin = dp(12);
        root.addView(et, etLp);

        android.widget.LinearLayout buttons = new android.widget.LinearLayout(themedContext);
        buttons.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        buttons.setGravity(android.view.Gravity.END);
        android.widget.LinearLayout.LayoutParams btnLp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);

        com.google.android.material.button.MaterialButton discard =
                new com.google.android.material.button.MaterialButton(themedContext, null,
                        com.google.android.material.R.attr.borderlessButtonStyle);
        discard.setText("放弃");
        discard.setTextColor(0xFF888888);
        buttons.addView(discard, btnLp);

        com.google.android.material.button.MaterialButton save =
                new com.google.android.material.button.MaterialButton(themedContext);
        save.setText("保存");
        save.setPadding(dp(18), 0, dp(18), 0);
        buttons.addView(save, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT) {{
            leftMargin = dp(8);
        }});

        android.widget.LinearLayout.LayoutParams btnsLp =
                new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
        btnsLp.topMargin = dp(10);
        root.addView(buttons, btnsLp);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                0, // 可聚焦：让 EditText 接收输入
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.CENTER;
        root.setElevation(dp(8));

        save.setOnClickListener(v -> {
            String name = et.getText().toString().trim();
            if (name.isEmpty()) {
                name = "录制 " + new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US)
                        .format(new java.util.Date());
            }
            boolean ok = RecordingStore.save(this, name, steps);
            dismissRecordDialog();
            toast(ok ? "已保存「" + name + "」" : "保存失败");
            if (ok) {
                android.content.Intent saved = new android.content.Intent(ACTION_RECORDING_SAVED);
                saved.setPackage(getPackageName());
                sendBroadcast(saved);
            }
            restoreBall();
        });
        discard.setOnClickListener(v -> {
            dismissRecordDialog();
            toast("已放弃本次录制");
            restoreBall();
        });

        try {
            wm.addView(root, lp);
            recordDialogView = root;
            recordDialogAdded = true;
            et.requestFocus();
        } catch (Throwable t) {
            recordDialogAdded = false;
            toast("无法打开保存窗口：" + t.getMessage());
            restoreBall();
        }
    }

    // ---------------------------------------------------------------- 回放

    /** 面板「回放」按钮：列出已保存录制，点选回放 / 删除 */
    private void showPlaybackDialog() {
        if (playbackAdded) {
            return;
        }
        JSONArray list = RecordingStore.list(this);
        if (list.length() == 0) {
            toast("还没有录制：点「录制」录一段手势");
            restoreBall();
            return;
        }
        android.widget.ScrollView scroll = new android.widget.ScrollView(themedContext);
        android.widget.LinearLayout root = new android.widget.LinearLayout(themedContext);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        int pad = dp(16);
        root.setPadding(pad, pad, pad, pad);
        root.setBackground(new android.graphics.drawable.GradientDrawable() {{
            setColor(0xF7FFFFFF);
            setCornerRadius(dp(20));
        }});

        int savedLoop = getSharedPreferences("recording_prefs", MODE_PRIVATE).getInt("recording_loop", 1);
        savedLoop = Math.max(1, Math.min(savedLoop, 999));
        TextView title = new TextView(themedContext);
        title.setText("回放录制（" + list.length() + "）"
                + (savedLoop > 1 ? " · 循环 " + savedLoop + " 次" : ""));
        title.setTextSize(15);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        title.setTextColor(0xFF1C1B1F);
        title.setPadding(0, 0, 0, dp(8));
        root.addView(title);

        for (int i = 0; i < list.length(); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) {
                continue;
            }
            final String name = item.optString("name", "?");
            int steps = item.optInt("stepCount", 0);

            android.widget.LinearLayout row = new android.widget.LinearLayout(themedContext);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(6), 0, dp(6));

            TextView tv = new TextView(themedContext);
            tv.setText(name + "（" + steps + " 步）");
            tv.setTextSize(13);
            tv.setTextColor(0xFF1C1B1F);
            row.addView(tv, new android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

            com.google.android.material.button.MaterialButton play =
                    new com.google.android.material.button.MaterialButton(themedContext, null,
                            com.google.android.material.R.attr.borderlessButtonStyle);
            play.setText("回放");
            play.setTextColor(0xFF3B82F6);
            play.setOnClickListener(v -> {
                hidePlaybackDialog();
                playRecordingFromOverlay(name);
            });
            row.addView(play);

            com.google.android.material.button.MaterialButton del =
                    new com.google.android.material.button.MaterialButton(themedContext, null,
                            com.google.android.material.R.attr.borderlessButtonStyle);
            del.setText("删除");
            del.setTextColor(0xFF888888);
            del.setOnClickListener(v -> {
                RecordingStore.delete(AutomationOverlayService.this, name);
                hidePlaybackDialog();
                showPlaybackDialog();
            });
            row.addView(del);

            root.addView(row);
        }

        com.google.android.material.button.MaterialButton close =
                new com.google.android.material.button.MaterialButton(themedContext, null,
                        com.google.android.material.R.attr.borderlessButtonStyle);
        close.setText("关闭");
        close.setOnClickListener(v -> {
            hidePlaybackDialog();
            restoreBall();
        });
        root.addView(close, new android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT));

        scroll.addView(root);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.CENTER;

        try {
            wm.addView(scroll, lp);
            playbackView = scroll;
            playbackAdded = true;
        } catch (Throwable t) {
            toast("无法打开回放列表：" + t.getMessage());
            restoreBall();
        }
    }

    private void hidePlaybackDialog() {
        if (playbackAdded && playbackView != null) {
            try {
                wm.removeView(playbackView);
            } catch (Throwable ignored) {
            }
        }
        playbackAdded = false;
        playbackView = null;
    }

    /** 在后台线程按顺序回放录制的手势步骤（悬浮球入口） */
    private void playRecordingFromOverlay(String name) {
        JSONObject doc = RecordingStore.load(this, name);
        if (doc == null) {
            toast("录制不存在");
            restoreBall();
            return;
        }
        JSONArray steps = doc.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            toast("录制没有步骤");
            restoreBall();
            return;
        }
        int loops = getSharedPreferences("recording_prefs", MODE_PRIVATE).getInt("recording_loop", 1);
        loops = Math.max(1, Math.min(loops, 999));
        final int totalLoops = loops;
        toast("回放「" + name + "」中…" + (totalLoops > 1 ? "（循环 " + totalLoops + " 次）" : ""));
        new Thread(() -> {
            String err = null;
            try {
                for (int round = 0; round < totalLoops; round++) {
                    for (int i = 0; i < steps.length(); i++) {
                        JSONObject s = steps.optJSONObject(i);
                        if (s == null) {
                            continue;
                        }
                        String type = s.optString("type", "");
                        switch (type) {
                            case "tap":
                                shell.execSync("input tap " + s.optInt("x") + " " + s.optInt("y"), 10);
                                break;
                            case "swipe": {
                                int d = Math.max(50, Math.min(s.optInt("duration", 300), 5000));
                                shell.execSync("input swipe " + s.optInt("x1") + " " + s.optInt("y1")
                                        + " " + s.optInt("x2") + " " + s.optInt("y2") + " " + d, 12);
                                break;
                            }
                            case "long_press": {
                                int d = Math.max(300, Math.min(s.optInt("duration", 800), 3000));
                                shell.execSync("input swipe " + s.optInt("x") + " " + s.optInt("y")
                                        + " " + s.optInt("x") + " " + s.optInt("y") + " " + d, 10);
                                break;
                            }
                            case "wait":
                                Thread.sleep(Math.max(0, Math.min(s.optInt("ms", 500), 10000)));
                                break;
                            case "key": {
                                int kc = Automation.keyCodeForName(s.optString("key"));
                                if (kc >= 0) {
                                    shell.execSync("input keyevent " + kc, 10);
                                }
                                break;
                            }
                            default:
                                break;
                        }
                    }
                }
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            final String e = err;
            main.post(() -> {
                toast(e == null
                        ? ("回放完成 ✓" + (totalLoops > 1 ? "（共 " + totalLoops + " 次）" : ""))
                        : "回放失败：" + e);
                restoreBall();
            });
        }, "overlay-play").start();
    }

    private void dismissRecordDialog() {
        if (recordDialogAdded && recordDialogView != null) {
            try {
                wm.removeView(recordDialogView);
            } catch (Throwable ignored) {
            }
        }
        recordDialogAdded = false;
        recordDialogView = null;
    }

    /** 服务销毁时静默终止录制（不弹保存） */
    private void stopRecording() {
        TouchRecorder r = recorder;
        recorder = null;
        if (r != null && r.isRunning()) {
            r.stop();
        }
        stopRecordIndicator();
        dismissRecordDialog();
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

    // ---------------------------------------------------------------- 元素选取 / 点击高亮

    /** pick_element 选取结果回调（主线程触发） */
    public interface PickCallback {
        void onPicked(int x, int y);

        void onCancelled(String reason);
    }

    private static final java.util.concurrent.atomic.AtomicReference<PickCallback> pickCallbackRef =
            new java.util.concurrent.atomic.AtomicReference<>();
    private View pickView;
    private boolean pickAdded;
    private static final long PICK_TIMEOUT_MS = 60_000;

    /** 进入元素选取模式：全屏透明层，用户点一下即回传坐标 */
    public static boolean startPickMode(PickCallback cb) {
        AutomationOverlayService s = instanceRef;
        if (s == null || !s.running) {
            return false;
        }
        PickCallback prev = pickCallbackRef.getAndSet(cb);
        if (prev != null) {
            MAIN_HANDLER.post(() -> prev.onCancelled("被新的选取请求取代"));
        }
        s.main.post(s::showPickOverlay);
        s.main.postDelayed(() -> {
            PickCallback c = pickCallbackRef.getAndSet(null);
            if (c != null) {
                s.hidePickOverlay();
                c.onCancelled("选取超时");
            }
        }, PICK_TIMEOUT_MS);
        return true;
    }

    private void showPickOverlay() {
        if (pickAdded || !running) {
            return;
        }
        android.widget.FrameLayout root = new android.widget.FrameLayout(themedContext);
        root.setBackgroundColor(0x14000000); // 极淡的遮罩，示意选取中

        TextView hint = new TextView(themedContext);
        hint.setText("点按要选取的元素 · 点此取消");
        hint.setTextSize(13);
        hint.setTextColor(0xFFFFFFFF);
        hint.setPadding(dp(16), dp(8), dp(16), dp(8));
        hint.setBackground(new android.graphics.drawable.GradientDrawable() {{
            setColor(0xCC323232);
            setCornerRadius(dp(18));
        }});
        android.widget.FrameLayout.LayoutParams hintLp = new android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL);
        hintLp.topMargin = dp(64);
        root.addView(hint, hintLp);
        // 提示条点击 = 取消选取
        hint.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == android.view.MotionEvent.ACTION_UP) {
                hidePickOverlay();
                PickCallback c = pickCallbackRef.getAndSet(null);
                if (c != null) {
                    c.onCancelled("用户取消");
                }
                return true;
            }
            return true;
        });
        // 其余任意位置点按 = 选取该坐标
        root.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == android.view.MotionEvent.ACTION_UP) {
                int px = Math.round(ev.getRawX());
                int py = Math.round(ev.getRawY());
                hidePickOverlay();
                PickCallback c = pickCallbackRef.getAndSet(null);
                if (c != null) {
                    c.onPicked(px, py);
                }
                return true;
            }
            return true;
        });

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT);
        try {
            wm.addView(root, lp);
            pickView = root;
            pickAdded = true;
        } catch (Throwable t) {
            PickCallback c = pickCallbackRef.getAndSet(null);
            if (c != null) {
                c.onCancelled("无法显示选取层：" + t.getMessage());
            }
        }
    }

    private void hidePickOverlay() {
        if (pickAdded && pickView != null) {
            try {
                wm.removeView(pickView);
            } catch (Throwable ignored) {
            }
        }
        pickAdded = false;
        pickView = null;
    }

    /** 在 (x, y) 处闪一个高亮圈（tap highlight 参数用），约 0.4s 自动消失 */
    public static void flashHighlight(int x, int y) {
        AutomationOverlayService s = instanceRef;
        if (s == null || !s.running) {
            return;
        }
        s.main.post(() -> s.showHighlight(x, y));
    }

    private void showHighlight(int x, int y) {
        if (!running) {
            return;
        }
        int size = dp(56);
        android.view.View ring = new View(themedContext);
        ring.setBackground(new android.graphics.drawable.GradientDrawable() {{
            setShape(android.graphics.drawable.GradientDrawable.OVAL);
            setStroke(dp(3), 0xFFE53935);
            setColor(0x33E53935);
        }});
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = Math.max(0, x - size / 2);
        lp.y = Math.max(0, y - size / 2);
        try {
            wm.addView(ring, lp);
            main.postDelayed(() -> {
                try {
                    wm.removeView(ring);
                } catch (Throwable ignored) {
                }
            }, 420);
        } catch (Throwable ignored) {
        }
    }

    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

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

        panelView.findViewById(R.id.btn_ov_screenshot).setOnClickListener(v -> openPreview());
        panelView.findViewById(R.id.btn_ov_gesture).setOnClickListener(v -> enterPicker());
        panelView.findViewById(R.id.btn_ov_back).setOnClickListener(v -> injectKey(4 /*BACK*/));
        panelView.findViewById(R.id.btn_ov_home).setOnClickListener(v -> injectKey(3 /*HOME*/));
        panelView.findViewById(R.id.btn_ov_recents).setOnClickListener(v -> injectKey(187 /*APP_SWITCH*/));
        panelView.findViewById(R.id.btn_ov_record).setOnClickListener(v -> {
            hidePanel();
            toggleRecording();
        });
        panelView.findViewById(R.id.btn_ov_play).setOnClickListener(v -> {
            hidePanel();
            showPlaybackDialog();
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

    /**
     * 预览连续操控：注入后预览不关闭，自动刷新截图供下一步操作；
     * 只有点「关闭」才退出预览模式。
     * 注入期间必须让预览窗口穿透（FLAG_NOT_TOUCHABLE）——预览覆盖全屏，
     * 否则注入的 input tap 会打到预览自身，永远落不到真实屏幕。
     */
    private void previewInjectTap(int x, int y) {
        setPreviewPassThrough(true);
        Automation.tap(shell, x, y, result -> {
            if (!result.ok) {
                toast("点击失败：" + brief(result));
            }
            setPreviewPassThrough(false);
            refreshPreview();
        });
    }

    private void previewInjectSwipe(int x1, int y1, int x2, int y2, int durationMs) {
        setPreviewPassThrough(true);
        Automation.swipe(shell, x1, y1, x2, y2, durationMs, result -> {
            if (!result.ok) {
                toast("滑动失败：" + brief(result));
            }
            setPreviewPassThrough(false);
            refreshPreview();
        });
    }

    /** 切换预览窗口的触摸穿透；refreshPreview 会重建窗口，穿透自动复位 */
    private void setPreviewPassThrough(boolean passThrough) {
        if (!previewAdded || previewView == null || previewLp == null) {
            return;
        }
        try {
            if (passThrough) {
                previewLp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            } else {
                previewLp.flags &= ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            }
            wm.updateViewLayout(previewView, previewLp);
        } catch (Throwable ignored) {
        }
    }

    /** 导航键（BACK / HOME / APP_SWITCH）：悬浮球保留，面板收起 */
    private void injectKey(int keyCode) {
        hidePanel();
        Automation.key(shell, keyCode, result -> {
            if (!result.ok) {
                toast("按键失败：" + brief(result));
            }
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
                main.postDelayed(() -> previewInjectTap(x, y), 120);
            }

            @Override
            public void onSwipe(int x1, int y1, int x2, int y2) {
                main.postDelayed(() -> previewInjectSwipe(x1, y1, x2, y2,
                        Automation.DEFAULT_SWIPE_MS), 120);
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
            WindowManager.LayoutParams lp = fullscreenParams();
            wm.addView(root, lp);
            previewView = root;
            previewLp = lp;
            previewImage = image;
            previewAdded = true;
        } catch (Throwable t) {
            previewView = null;
            previewLp = null;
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
        previewLp = null;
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
