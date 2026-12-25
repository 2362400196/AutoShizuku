package com.shizuku.toolbox.ui;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.shizuku.toolbox.Automation;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.record.RecordingStore;
import com.shizuku.toolbox.service.AutomationOverlayService;
import com.shizuku.toolbox.service.McpServerService;
import com.shizuku.toolbox.service.VirtualDisplayWindowService;
import com.shizuku.toolbox.stream.StreamService;
import com.shizuku.toolbox.util.ImeGuard;
import com.shizuku.toolbox.util.Ui;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 「操控」页面：截屏预览 + 点按/滑动/按键，演示 UI 自动化。
 * 跨应用操控由悬浮球（AutomationOverlayService）完成。
 */
public class AutomationFragment extends Fragment {

    private ScreenPreviewView preview;
    private View emptyState;
    private ProgressBar progress;
    private View dotStatus;
    private TextView tvStatus;
    private TextView tvActionLog;
    private TextView tvPreviewSize;
    private MaterialButton btnCapture;
    private MaterialButton btnBack;
    private MaterialButton btnHome;
    private MaterialButton btnRecents;
    private MaterialButton btnTapCoord;
    private MaterialButton btnOverlay;
    private MaterialButton btnStream;
    private TextView tvStreamStatus;
    private MaterialButton btnVdToggle;
    private MaterialButton btnVdOpenApp;
    private MaterialButton btnVdWindow;
    private TextView tvVdStatus;
    private TextView tvGestureHint;
    private TextView tvEmptyTitle;
    private TextView tvEmptyHint;
    private boolean vdBusy;
    /** 当前预览/操控是否指向虚拟屏（由 vdStatusSync 结果驱动） */
    private boolean vdActive;
    private int vdDisplayId;
    private boolean vdFrameInFlight;
    private MaterialSwitch switchAuto;
    private EditText etX;
    private EditText etY;
    private EditText etRecordingLoop;
    /** 录制回放循环状态：recordingPlaying=正在回放，recordingCancel=请求停止 */
    private volatile boolean recordingPlaying;
    private volatile boolean recordingCancel;
    private volatile String playingRecording;
    private LinearLayout recordingsContainer;
    private TextView tvRecordingsEmpty;

    /** 虚拟屏开启期间定时抓帧刷新预览（类似镜像）；用户正在预览上拖动时不覆盖画面 */
    private final Runnable vdPollRunnable = new Runnable() {
        @Override
        public void run() {
            if (getView() == null || !vdActive || shell == null) {
                return;
            }
            boolean resumed = isResumed();
            if (resumed && !capturing && !vdFrameInFlight && preview != null
                    && !preview.isInteracting()) {
                vdFrameInFlight = true;
                Thread t = new Thread(() -> {
                    Bitmap bmp = null;
                    try {
                        bmp = shell.vdScreenshotSync();
                    } catch (Throwable ignored) {
                    }
                    final Bitmap fb = bmp;
                    mainHandler.post(() -> {
                        vdFrameInFlight = false;
                        if (getView() == null || !vdActive || !isResumed() || fb == null
                                || capturing || preview == null || preview.isInteracting()) {
                            return;
                        }
                        showPreview(fb, true);
                    });
                }, "vd-poll");
                t.setDaemon(true);
                t.start();
            }
            if (resumed) {
                mainHandler.postDelayed(this, 900);
            }
        }
    };

    /** 悬浮球保存录制后收到广播 → 刷新录制列表（录制时页面可能一直在前台，onResume 不触发） */
    private final BroadcastReceiver recordingSavedReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (recordingsContainer != null && isAdded()) {
                refreshRecordings();
            }
        }
    };

    private final BroadcastReceiver vdWindowStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (getView() != null && isAdded()) {
                updateVdButtons();
            }
        }
    };

    private ShellManager shell;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 虚拟屏输入串行队列：先屏蔽主屏输入法再注入，保证多次点按顺序执行 */
    private java.util.concurrent.ExecutorService vdInputExecutor;

    private boolean capturing;
    private boolean overlayPending;
    private boolean vdWindowPending;

    /** 用于识别自己注入的事件再次落到预览视图上，避免无限循环触发 */
    private long lastTapAt;
    private int lastTapX;
    private int lastTapY;
    private long lastSwipeAt;
    private int lastSwipeX1, lastSwipeY1, lastSwipeX2, lastSwipeY2;

    private final ShizukuState.Listener shizukuListener = this::updateStatus;
    private final ShellManager.StateListener shellListener = this::updateStatus;

    private final Runnable refreshRunnable = new Runnable() {
        @Override
        public void run() {
            if (getView() == null) {
                return;
            }
            if (capturing) {
                mainHandler.postDelayed(this, 200);
                return;
            }
            capture();
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_automation, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        preview = view.findViewById(R.id.preview_screen);
        emptyState = view.findViewById(R.id.empty_state);
        progress = view.findViewById(R.id.progress_shot);
        dotStatus = view.findViewById(R.id.dot_automation);
        tvStatus = view.findViewById(R.id.tv_automation_status);
        tvActionLog = view.findViewById(R.id.tv_action_log);
        tvPreviewSize = view.findViewById(R.id.tv_preview_size);
        btnCapture = view.findViewById(R.id.btn_capture);
        btnBack = view.findViewById(R.id.btn_back);
        btnHome = view.findViewById(R.id.btn_home);
        btnRecents = view.findViewById(R.id.btn_recents);
        btnTapCoord = view.findViewById(R.id.btn_tap_coord);
        btnOverlay = view.findViewById(R.id.btn_overlay);
        btnStream = view.findViewById(R.id.btn_stream);
        tvStreamStatus = view.findViewById(R.id.tv_stream_status);
        btnVdToggle = view.findViewById(R.id.btn_vd_toggle);
        btnVdOpenApp = view.findViewById(R.id.btn_vd_open_app);
        btnVdWindow = view.findViewById(R.id.btn_vd_window);
        tvVdStatus = view.findViewById(R.id.tv_vd_status);
        tvGestureHint = view.findViewById(R.id.tv_gesture_hint);
        tvEmptyTitle = view.findViewById(R.id.tv_empty_title);
        tvEmptyHint = view.findViewById(R.id.tv_empty_hint);
        switchAuto = view.findViewById(R.id.switch_auto);
        etX = view.findViewById(R.id.et_x);
        etY = view.findViewById(R.id.et_y);
        etRecordingLoop = view.findViewById(R.id.et_recording_loop);
        if (etRecordingLoop != null) {
            int savedLoop = requireContext().getSharedPreferences("recording_prefs", Context.MODE_PRIVATE)
                    .getInt("recording_loop", 1);
            etRecordingLoop.setText(String.valueOf(Math.max(1, Math.min(savedLoop, 999))));
            etRecordingLoop.addTextChangedListener(new android.text.TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                }

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {
                }

                @Override
                public void afterTextChanged(android.text.Editable s) {
                    int n = parseLoopCount(s == null ? "" : s.toString());
                    requireContext().getSharedPreferences("recording_prefs", Context.MODE_PRIVATE)
                            .edit().putInt("recording_loop", n).apply();
                }
            });
        }
        recordingsContainer = view.findViewById(R.id.recordings_container);
        tvRecordingsEmpty = view.findViewById(R.id.tv_recordings_empty);

        shell = ShellManager.get(requireContext());

        preview.setListener(new ScreenPreviewView.Listener() {
            @Override
            public void onTap(int x, int y) {
                if (isRecentTap(x, y)) {
                    setLog("已点按 (" + x + ", " + y + ")");
                    return;
                }
                hideKeyboard();
                injectTap(x, y);
            }

            @Override
            public void onSwipe(int x1, int y1, int x2, int y2) {
                if (isRecentSwipe(x1, y1, x2, y2)) {
                    setLog("已滑动 (" + x1 + ", " + y1 + ") → (" + x2 + ", " + y2 + ")");
                    return;
                }
                hideKeyboard();
                injectSwipe(x1, y1, x2, y2, Automation.DEFAULT_SWIPE_MS);
            }
        });

        btnCapture.setOnClickListener(v -> capture());
        btnBack.setOnClickListener(v -> injectKey(Automation.KEY_BACK, "返回键"));
        btnHome.setOnClickListener(v -> injectKey(Automation.KEY_HOME, "主页键"));
        btnRecents.setOnClickListener(v -> injectKey(Automation.KEY_APP_SWITCH, "最近任务"));
        btnTapCoord.setOnClickListener(v -> tapFromInputs());
        btnOverlay.setOnClickListener(v -> onOverlayClick());
        btnStream.setOnClickListener(v -> onStreamClick());
        btnVdToggle.setOnClickListener(v -> onVdToggle());
        btnVdOpenApp.setOnClickListener(v -> onVdOpenAppClick());
        btnVdWindow.setOnClickListener(v -> onVdWindowClick());

        ShizukuState.addListener(shizukuListener);
        shell.addListener(shellListener);
        ContextCompat.registerReceiver(requireContext(), recordingSavedReceiver,
                new IntentFilter(AutomationOverlayService.ACTION_RECORDING_SAVED),
                ContextCompat.RECEIVER_NOT_EXPORTED);
        ContextCompat.registerReceiver(requireContext(), vdWindowStateReceiver,
                new IntentFilter(VirtualDisplayWindowService.ACTION_WINDOW_STATE),
                ContextCompat.RECEIVER_NOT_EXPORTED);

        updateStatus();
    }

    @Override
    public void onResume() {
        super.onResume();
        ShizukuState.refresh();
        updateStatus();
        refreshRecordings();
        updateStreamButton();
        refreshVdStatus();
        if (overlayPending) {
            overlayPending = false;
            if (Settings.canDrawOverlays(requireContext())) {
                startOverlay();
            } else {
                updateOverlayButton();
                toast("未授予悬浮窗权限，悬浮操控未开启");
            }
        }
        if (vdWindowPending) {
            vdWindowPending = false;
            if (Settings.canDrawOverlays(requireContext())) {
                VirtualDisplayWindowService.start(requireContext());
                mainHandler.postDelayed(this::updateVdButtons, 350);
                toast("虚拟屏小窗已开启，可切到桌面或其他应用查看");
            } else {
                updateVdButtons();
                toast("未授予悬浮窗权限，虚拟屏小窗未开启");
            }
        }
    }

    @Override
    public void onPause() {
        stopVdPolling();
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        ShizukuState.removeListener(shizukuListener);
        if (shell != null) {
            shell.removeListener(shellListener);
        }
        try {
            requireContext().unregisterReceiver(recordingSavedReceiver);
        } catch (Throwable ignored) {
        }
        try {
            requireContext().unregisterReceiver(vdWindowStateReceiver);
        } catch (Throwable ignored) {
        }
        capturing = false;
        vdFrameInFlight = false;
        recordingCancel = true;
        vdActive = false;
        vdDisplayId = 0;
        if (vdInputExecutor != null) {
            vdInputExecutor.shutdownNow();
            vdInputExecutor = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroyView();
    }

    private void updateStatus() {
        if (getView() == null || shell == null) {
            return;
        }
        if (ShizukuState.isReady()) {
            String identity = shell.getIdentityText();
            String base = "远程进程模式（首选通道）";
            if (shell.isConnected()) {
                tvStatus.setText(base + " · 备用 UserService 已连接"
                        + (identity == null ? "" : " · " + identity));
            } else if (shell.isBinding()) {
                tvStatus.setText(base + " · 备用 UserService 连接中…");
            } else {
                tvStatus.setText(base);
            }
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.success));
        } else {
            boolean alive = ShizukuState.isBinderAlive();
            tvStatus.setText(alive
                    ? "尚未授予 Shizuku 权限，请到「概览」页授权"
                    : "Shizuku 服务未运行，请先启动 Shizuku");
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.outline));
        }

        boolean ready = ShizukuState.isReady();
        btnCapture.setEnabled(ready && !capturing);
        btnBack.setEnabled(ready);
        btnHome.setEnabled(ready);
        btnRecents.setEnabled(ready);
        btnTapCoord.setEnabled(ready);
        updateVdButtons();
        updateOverlayButton();
    }

    // ------------------------------------------------------------ 虚拟屏（离屏）

    private void refreshVdStatus() {
        if (getView() == null || shell == null) {
            return;
        }
        Thread t = new Thread(() -> {
            String status;
            try {
                status = shell.vdStatusSync();
            } catch (Throwable e) {
                status = null;
            }
            final String st = status;
            mainHandler.post(() -> applyVdStatus(st));
        }, "vd-status");
        t.setDaemon(true);
        t.start();
    }

    private void applyVdStatus(String statusJson) {
        if (getView() == null || tvVdStatus == null || btnVdToggle == null) {
            return;
        }
        boolean parsed = false;
        boolean active = false;
        int displayId = 0;
        int width = 0;
        int height = 0;
        if (statusJson != null) {
            try {
                JSONObject j = new JSONObject(statusJson);
                parsed = true;
                active = j.optBoolean("active", false);
                if (active) {
                    displayId = j.optInt("displayId", 0);
                    width = j.optInt("width", 0);
                    height = j.optInt("height", 0);
                }
            } catch (Throwable ignored) {
            }
        }
        String text;
        if (!parsed) {
            text = "状态未知（Shizuku 未就绪或虚拟屏宿主未连接）";
        } else if (active) {
            text = "运行中 · displayId=" + displayId + " · " + width + "×" + height
                    + " · 预览与操控已切到虚拟屏，主屏不受影响";
        } else {
            text = "未开启 · 开启后可把应用放到虚拟屏里运行，不占用主屏";
        }
        tvVdStatus.setText(text);
        btnVdToggle.setText(active ? "关闭" : "开启");

        boolean changed = active != vdActive || (active && displayId != vdDisplayId);
        vdActive = active;
        vdDisplayId = active ? displayId : 0;
        if (!active && VirtualDisplayWindowService.isRunning()) {
            VirtualDisplayWindowService.stop(requireContext());
            mainHandler.postDelayed(this::updateVdButtons, 300);
        }
        updateVdButtons();
        applyPreviewModeUi();
        if (changed) {
            onVdModeChanged();
        } else if (active && isResumed()) {
            startVdPolling();
        }
    }

    /** 虚拟屏/主屏状态变化或忙碌状态变化时刷新虚拟屏相关按钮 */
    private void updateVdButtons() {
        boolean ready = ShizukuState.isReady();
        if (btnVdToggle != null) {
            btnVdToggle.setEnabled(ready && !vdBusy);
        }
        if (btnVdOpenApp != null) {
            btnVdOpenApp.setEnabled(ready && vdActive && vdDisplayId > 0 && !vdBusy);
        }
        if (btnVdWindow != null) {
            boolean winRunning = VirtualDisplayWindowService.isRunning();
            btnVdWindow.setEnabled(ready && (vdActive || winRunning) && !vdBusy);
            btnVdWindow.setText(winRunning ? "关闭小窗" : "悬浮小窗");
        }
    }

    /** 虚拟屏悬浮小窗：桌面 / 其他应用上方显示虚拟屏实时画面 */
    private void onVdWindowClick() {
        Context context = requireContext();
        if (VirtualDisplayWindowService.isRunning()) {
            VirtualDisplayWindowService.stop(context);
            mainHandler.postDelayed(this::updateVdButtons, 300);
            return;
        }
        if (!vdActive || vdDisplayId <= 0) {
            toast("请先开启虚拟屏");
            return;
        }
        if (!ensureReady()) {
            return;
        }
        if (!Settings.canDrawOverlays(context)) {
            vdWindowPending = true;
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.getPackageName()));
                startActivity(intent);
                toast("请允许「显示在其他应用上层」，返回后自动打开虚拟屏小窗");
            } catch (Throwable t) {
                vdWindowPending = false;
                toast("无法打开悬浮窗权限设置：" + t.getMessage());
            }
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2002);
        }
        VirtualDisplayWindowService.start(context);
        mainHandler.postDelayed(this::updateVdButtons, 350);
        toast("虚拟屏小窗已开启，可切到桌面或其他应用查看");
    }

    /** 预览/操控切到虚拟屏后更新界面提示文案（空态、手势说明） */
    private void applyPreviewModeUi() {
        if (getView() == null) {
            return;
        }
        if (vdActive) {
            if (tvGestureHint != null) {
                tvGestureHint.setText("当前预览：虚拟屏（displayId=" + vdDisplayId
                        + "）· 点按 / 拖动只作用于虚拟屏，主屏不受影响");
            }
            if (tvEmptyTitle != null) {
                tvEmptyTitle.setText("虚拟屏暂无画面");
            }
            if (tvEmptyHint != null) {
                tvEmptyHint.setText("点下方「在虚拟屏打开应用」选择 App\n虚拟屏画面会自动刷新到这里");
            }
        } else {
            if (tvGestureHint != null) {
                tvGestureHint.setText("在画面上点按 / 拖动会作用于当前屏幕，跨应用请用悬浮球");
            }
            if (tvEmptyTitle != null) {
                tvEmptyTitle.setText("尚未截屏");
            }
            if (tvEmptyHint != null) {
                tvEmptyHint.setText("点击下方「截屏」获取当前画面\n在画面上点按或拖动即可操控屏幕");
            }
        }
    }

    private void startVdPolling() {
        mainHandler.removeCallbacks(vdPollRunnable);
        mainHandler.postDelayed(vdPollRunnable, 250);
    }

    private void stopVdPolling() {
        mainHandler.removeCallbacks(vdPollRunnable);
    }

    /** 主屏 ↔ 虚拟屏切换：丢弃旧画面并立即刷新预览；虚拟屏开启期间定时轮询画面 */
    private void onVdModeChanged() {
        if (getView() == null || preview == null) {
            return;
        }
        preview.clearBitmap();
        emptyState.setVisibility(View.VISIBLE);
        tvPreviewSize.setText("");
        applyPreviewModeUi();
        if (vdActive) {
            startVdPolling();
        } else {
            stopVdPolling();
            if (ShizukuState.isReady() && isResumed()) {
                capture();
            }
        }
    }

    private void showPreview(Bitmap bitmap, boolean virtual) {
        if (preview == null || getView() == null) {
            return;
        }
        preview.showBitmap(bitmap);
        emptyState.setVisibility(View.GONE);
        tvPreviewSize.setText(bitmap.getWidth() + " × " + bitmap.getHeight()
                + (virtual ? " · 虚拟屏" : ""));
    }

    private void onVdToggle() {
        if (vdBusy || shell == null) {
            return;
        }
        if (!ensureReady()) {
            return;
        }
        final int[] metrics = mainScreenMetrics();
        vdBusy = true;
        updateVdButtons();
        tvVdStatus.setText("处理中…");
        Thread t = new Thread(() -> {
            String resultText;
            try {
                String st = shell.vdStatusSync();
                boolean active = st != null && st.contains("\"active\":true");
                if (active) {
                    shell.vdDestroySync();
                    try {
                        ImeGuard.release(requireContext().getApplicationContext());
                    } catch (Throwable ignored) {
                    }
                    resultText = "虚拟屏已关闭";
                } else {
                    String resp = shell.vdCreateSync(metrics[0], metrics[1], metrics[2]);
                    org.json.JSONObject j = new org.json.JSONObject(resp);
                    if (j.optBoolean("ok", false)) {
                        resultText = "虚拟屏已开启（displayId=" + j.optInt("displayId") + "）";
                    } else {
                        resultText = "开启失败：" + j.optString("error", resp);
                    }
                }
            } catch (Throwable e) {
                resultText = "操作失败：" + (e.getMessage() == null ? e.toString() : e.getMessage());
            }
            final String msg = resultText;
            mainHandler.post(() -> {
                vdBusy = false;
                if (getView() != null) {
                    setLog(msg);
                    refreshVdStatus();
                }
            });
        }, "vd-toggle");
        t.setDaemon(true);
        t.start();
    }

    // ------------------------------------------------------------ 在虚拟屏打开应用

    private static final class AppEntry {
        String label;
        String component;
        Drawable icon;
    }

    private void onVdOpenAppClick() {
        if (!vdActive || vdDisplayId <= 0) {
            toast("请先开启虚拟屏");
            return;
        }
        if (!ensureReady()) {
            return;
        }
        final List<AppEntry> apps = loadLauncherApps();
        if (apps.isEmpty()) {
            toast("没有找到可启动的应用");
            return;
        }
        final float density = getResources().getDisplayMetrics().density;
        ArrayAdapter<AppEntry> adapter = new ArrayAdapter<AppEntry>(requireContext(), 0, apps) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                LinearLayout row;
                if (convertView instanceof LinearLayout) {
                    row = (LinearLayout) convertView;
                } else {
                    row = new LinearLayout(requireContext());
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    int pad = Math.round(12 * density);
                    row.setPadding(pad, pad, pad, pad);
                    ImageView iv = new ImageView(requireContext());
                    int iconSize = Math.round(36 * density);
                    row.addView(iv, new LinearLayout.LayoutParams(iconSize, iconSize));
                    TextView tv = new TextView(requireContext());
                    tv.setTextColor(ContextCompat.getColor(requireContext(), R.color.onSurface));
                    tv.setTextSize(15);
                    tv.setSingleLine(true);
                    tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                    lp.setMarginStart(Math.round(14 * density));
                    row.addView(tv, lp);
                }
                AppEntry e = getItem(position);
                ImageView iv = (ImageView) row.getChildAt(0);
                TextView tv = (TextView) row.getChildAt(1);
                if (e != null) {
                    iv.setImageDrawable(e.icon);
                    tv.setText(e.label);
                }
                return row;
            }
        };
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("在虚拟屏打开应用")
                .setAdapter(adapter, (dialog, which) -> {
                    AppEntry e = apps.get(which);
                    launchAppInVirtualDisplay(e);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 已安装的可启动应用（按包名去重、按名称排序，排除本应用自身） */
    private List<AppEntry> loadLauncherApps() {
        List<AppEntry> result = new ArrayList<>();
        try {
            PackageManager pm = requireContext().getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(launcher, 0);
            Set<String> seen = new HashSet<>();
            String self = requireContext().getPackageName();
            for (ResolveInfo ri : ris) {
                if (ri.activityInfo == null) {
                    continue;
                }
                String pkg = ri.activityInfo.packageName;
                if (pkg.equals(self) || !seen.add(pkg)) {
                    continue;
                }
                ActivityInfo ai = ri.activityInfo;
                try {
                    ResolveInfo pref = pm.resolveActivity(new Intent(launcher).setPackage(pkg), 0);
                    if (pref != null && pref.activityInfo != null
                            && pkg.equals(pref.activityInfo.packageName)) {
                        ai = pref.activityInfo;
                    }
                } catch (Throwable ignored) {
                }
                AppEntry e = new AppEntry();
                e.label = ai.loadLabel(pm).toString();
                e.icon = ai.loadIcon(pm);
                e.component = new ComponentName(ai.packageName, ai.name).flattenToShortString();
                result.add(e);
            }
            final Collator collator = Collator.getInstance(Locale.CHINA);
            Collections.sort(result, (a, b) -> collator.compare(a.label, b.label));
        } catch (Throwable ignored) {
        }
        return result;
    }

    private void launchAppInVirtualDisplay(AppEntry app) {
        final int display = vdDisplayId;
        if (!vdActive || display <= 0) {
            toast("请先开启虚拟屏");
            return;
        }
        if (!ensureReady()) {
            return;
        }
        final String label = app.label;
        setLog("正在虚拟屏打开「" + label + "」…");
        Thread t = new Thread(() -> {
            String err = null;
            try {
                ShellManager.ExecResult r = shell.execSync(
                        "am start --display " + display + " -n " + app.component + " -f 0x10200000", 15);
                String out = r.output == null ? "" : r.output.trim();
                if (out.contains("Error") || out.contains("Exception")) {
                    err = out.replace('\n', ' ');
                }
            } catch (Throwable e) {
                err = e.getMessage() == null ? e.toString() : e.getMessage();
            }
            final String fe = err;
            if (fe == null) {
                try {
                    Thread.sleep(1800);
                } catch (InterruptedException ignored) {
                }
            }
            mainHandler.post(() -> {
                if (getView() == null) {
                    return;
                }
                if (fe != null) {
                    setLog("打开失败：" + fe);
                    toast("打开失败：" + fe);
                    return;
                }
                setLog("已在虚拟屏打开「" + label + "」");
                if (vdActive) {
                    capture();
                }
            });
        }, "vd-launch");
        t.setDaemon(true);
        t.start();
    }

    /** 主屏物理分辨率与密度（与 MCP 虚拟屏默认参数口径一致） */
    private int[] mainScreenMetrics() {
        int w = 1080, h = 2400, dpi = 440;
        try {
            android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager)
                    requireContext().getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            android.util.DisplayMetrics m = new android.util.DisplayMetrics();
            d.getRealMetrics(m);
            if (m.widthPixels > 0 && m.heightPixels > 0) {
                w = m.widthPixels;
                h = m.heightPixels;
                dpi = m.densityDpi;
            }
        } catch (Throwable ignored) {
        }
        return new int[]{w, h, dpi};
    }

    private void capture() {
        if (getView() == null || capturing) {
            return;
        }
        if (!ensureReady()) {
            return;
        }
        // 虚拟屏开启时预览切到虚拟屏：截图走宿主 ImageReader，主屏仍可自由使用
        final int display = vdActive ? vdDisplayId : 0;
        capturing = true;
        progress.setVisibility(View.VISIBLE);
        btnCapture.setEnabled(false);

        if (display > 0) {
            Thread t = new Thread(() -> {
                Bitmap bmp = null;
                String err = null;
                try {
                    bmp = shell.vdScreenshotSync();
                } catch (Throwable e) {
                    err = e.getMessage() == null ? e.toString() : e.getMessage();
                }
                final Bitmap fb = bmp;
                final String fe = err;
                mainHandler.post(() -> finishCapture(fb, fe, display));
            }, "vd-capture");
            t.setDaemon(true);
            t.start();
        } else {
            shell.screenshot((bitmap, error) -> finishCapture(bitmap, error, 0));
        }
    }

    private void finishCapture(Bitmap bitmap, String error, int display) {
        capturing = false;
        if (getView() == null) {
            return;
        }
        progress.setVisibility(View.GONE);
        if (bitmap == null) {
            updateStatus();
            if (display > 0) {
                setLog(error != null ? "虚拟屏截屏失败：" + error
                        : "虚拟屏暂无画面，先用「在虚拟屏打开应用」选一个 App");
            } else {
                toast("截屏失败：" + error);
            }
            return;
        }
        showPreview(bitmap, display > 0);
        updateStatus();
    }

    /** 按当前预览目标屏拼 input 命令（虚拟屏带 -d displayId） */
    private static String inputForDisplay(int display, String rest) {
        return display > 0 ? "input -d " + display + " " + rest : "input " + rest;
    }

    /** 虚拟屏输入：先临时屏蔽主屏输入法（避免键盘弹到主屏），再注入事件；串行执行 */
    private void runVirtualInput(String rest, int timeoutSec, ShellManager.Callback callback) {
        if (shell == null || !isAdded()) {
            return;
        }
        final int display = vdDisplayId;
        final Context app = requireContext().getApplicationContext();
        if (vdInputExecutor == null) {
            vdInputExecutor = java.util.concurrent.Executors.newSingleThreadExecutor();
        }
        vdInputExecutor.execute(() -> {
            try {
                ImeGuard.hold(app);
            } catch (Throwable ignored) {
            }
            shell.exec(inputForDisplay(display, rest), timeoutSec, callback);
        });
    }

    private void injectTap(int x, int y) {
        if (!ensureReady()) {
            return;
        }
        lastTapAt = SystemClock.uptimeMillis();
        lastTapX = x;
        lastTapY = y;
        etX.setText(String.valueOf(x));
        etY.setText(String.valueOf(y));
        boolean virtual = vdActive && vdDisplayId > 0;
        setLog((virtual ? "虚拟屏点击 (" : "点击 (") + x + ", " + y + ")");
        if (virtual) {
            runVirtualInput("tap " + x + " " + y, 10, result -> finishAction("点击", result));
        } else {
            Automation.tap(shell, x, y, result -> finishAction("点击", result));
        }
    }

    private void injectSwipe(int x1, int y1, int x2, int y2, int durationMs) {
        if (!ensureReady()) {
            return;
        }
        lastSwipeAt = SystemClock.uptimeMillis();
        lastSwipeX1 = x1;
        lastSwipeY1 = y1;
        lastSwipeX2 = x2;
        lastSwipeY2 = y2;
        boolean virtual = vdActive && vdDisplayId > 0;
        setLog((virtual ? "虚拟屏滑动 (" : "滑动 (") + x1 + ", " + y1 + ") → (" + x2 + ", " + y2 + ")");
        if (virtual) {
            int duration = Math.max(50, Math.min(durationMs, 5000));
            runVirtualInput("swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration, 12,
                    result -> finishAction("滑动", result));
        } else {
            Automation.swipe(shell, x1, y1, x2, y2, durationMs,
                    result -> finishAction("滑动", result));
        }
    }

    private void injectKey(int keyCode, String label) {
        if (!ensureReady()) {
            return;
        }
        hideKeyboard();
        boolean virtual = vdActive && vdDisplayId > 0;
        setLog(virtual ? label + "（虚拟屏）" : label);
        if (virtual) {
            runVirtualInput("keyevent " + keyCode, 10, result -> finishAction(label, result));
        } else {
            Automation.key(shell, keyCode, result -> finishAction(label, result));
        }
    }

    private void finishAction(String action, ShellManager.ExecResult result) {
        if (getView() == null) {
            return;
        }
        if (!result.ok) {
            setLog(action + "失败");
            toast(action + "失败：" + brief(result));
            return;
        }
        setLog(action + " ✓");
        if (switchAuto.isChecked()) {
            requestRefresh();
        }
    }

    private void requestRefresh() {
        mainHandler.removeCallbacks(refreshRunnable);
        mainHandler.postDelayed(refreshRunnable, 280);
    }

    private void tapFromInputs() {
        String xs = etX.getText().toString().trim();
        String ys = etY.getText().toString().trim();
        if (xs.isEmpty() || ys.isEmpty()) {
            toast("请先输入 X、Y 坐标（可在画面上点按拾取）");
            return;
        }
        int x;
        int y;
        try {
            x = Integer.parseInt(xs);
            y = Integer.parseInt(ys);
        } catch (NumberFormatException e) {
            toast("坐标格式不正确");
            return;
        }
        hideKeyboard();
        injectTap(x, y);
    }

    private boolean isRecentTap(int x, int y) {
        return SystemClock.uptimeMillis() - lastTapAt < 900
                && Math.abs(x - lastTapX) <= 48
                && Math.abs(y - lastTapY) <= 48;
    }

    private boolean isRecentSwipe(int x1, int y1, int x2, int y2) {
        return SystemClock.uptimeMillis() - lastSwipeAt < 1200
                && Math.abs(x1 - lastSwipeX1) <= 64
                && Math.abs(y1 - lastSwipeY1) <= 64
                && Math.abs(x2 - lastSwipeX2) <= 64
                && Math.abs(y2 - lastSwipeY2) <= 64;
    }

    private void onOverlayClick() {
        Context context = requireContext();
        if (AutomationOverlayService.isRunning()) {
            AutomationOverlayService.setUserEnabled(false);
            AutomationOverlayService.stop(context);
            mainHandler.postDelayed(this::updateOverlayButton, 250);
            return;
        }
        if (!Settings.canDrawOverlays(context)) {
            overlayPending = true;
            try {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + context.getPackageName()));
                startActivity(intent);
                toast("请允许「显示在其他应用上层」，返回后自动开启悬浮球");
            } catch (Throwable t) {
                overlayPending = false;
                toast("无法打开悬浮窗权限设置：" + t.getMessage());
            }
            return;
        }
        startOverlay();
    }

    private void startOverlay() {
        if (!isAdded()) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2002);
        }
        boolean ready = ShizukuState.isReady();
        AutomationOverlayService.start(requireContext());
        mainHandler.postDelayed(this::updateOverlayButton, 350);
        toast(ready
                ? "悬浮球已开启，点击悬浮球打开操控面板"
                : "悬浮球已开启，但尚未授权 Shizuku，操作会失败");
    }

    private void updateOverlayButton() {
        if (btnOverlay == null || !isAdded()) {
            return;
        }
        if (AutomationOverlayService.isRunning()) {
            btnOverlay.setText("关闭");
        } else if (Settings.canDrawOverlays(requireContext())) {
            btnOverlay.setText("开启");
        } else {
            btnOverlay.setText("授权");
        }
    }

    // ---------------------------------------------------------------- 实时视频流

    private static final int REQ_SCREEN_CAPTURE = 3001;

    private void onStreamClick() {
        Context context = requireContext();
        if (StreamService.isRunning()) {
            StreamService.stop(context);
            mainHandler.postDelayed(this::updateStreamButton, 300);
            toast("实时流已停止");
            return;
        }
        if (!McpServerService.isRelayConnected()) {
            toast("云端中继未连接，实时流需要中继通道（在「设置」页开启云端中继）");
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2002);
        }
        try {
            MediaProjectionManager pm = (MediaProjectionManager)
                    context.getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            startActivityForResult(pm.createScreenCaptureIntent(), REQ_SCREEN_CAPTURE);
        } catch (Throwable t) {
            toast("无法发起投屏授权：" + t.getMessage());
        }
    }

    @Override
    public void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_SCREEN_CAPTURE || !isAdded()) {
            return;
        }
        if (resultCode != android.app.Activity.RESULT_OK || data == null) {
            toast("未授权屏幕捕捉，实时流未开启");
            return;
        }
        StreamService.start(requireContext(), resultCode, data);
        mainHandler.postDelayed(this::updateStreamButton, 400);
        toast("实时流已开启，可在平台工作台看实时画面");
    }

    private void updateStreamButton() {
        if (btnStream == null || !isAdded() || tvStreamStatus == null) {
            return;
        }
        if (StreamService.isRunning()) {
            btnStream.setText("停止");
            tvStreamStatus.setText("推流中（已推 " + StreamService.getFrameCount() + " 帧）");
        } else {
            btnStream.setText("开启");
            tvStreamStatus.setText(McpServerService.isRelayConnected()
                    ? "平台实时监控专用：抓屏推流到云端，未开启"
                    : "云端中继未连接，请先在「设置」页开启云端中继");
        }
    }

    private boolean ensureReady() {
        if (ShizukuState.isReady()) {
            return true;
        }
        if (ShizukuState.isBinderAlive()) {
            toast("请先在「概览」页授予 Shizuku 权限");
        } else {
            toast("Shizuku 服务未运行，请先启动 Shizuku");
        }
        return false;
    }

    // ---------------------------------------------------------------- 录制回放

    private void refreshRecordings() {
        if (recordingsContainer == null || !isAdded()) {
            return;
        }
        recordingsContainer.removeAllViews();
        JSONArray list = RecordingStore.list(requireContext());
        int n = list.length();
        tvRecordingsEmpty.setVisibility(n == 0 ? View.VISIBLE : View.GONE);
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.US);
        for (int i = 0; i < n; i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) {
                continue;
            }
            final String name = item.optString("name", "?");
            int steps = item.optInt("stepCount", 0);
            String created = fmt.format(new java.util.Date(item.optLong("createdAt", 0)));

            LinearLayout row = new LinearLayout(requireContext());
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp6(), 0, 0);

            LinearLayout textCol = new LinearLayout(requireContext());
            textCol.setOrientation(LinearLayout.VERTICAL);
            textCol.setLayoutParams(new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView tvName = new TextView(requireContext());
            tvName.setText(name + "（" + steps + " 步）");
            tvName.setTextColor(ContextCompat.getColor(requireContext(), R.color.onSurface));
            tvName.setTextSize(13);
            textCol.addView(tvName);
            TextView tvMeta = new TextView(requireContext());
            tvMeta.setText(created);
            tvMeta.setTextColor(ContextCompat.getColor(requireContext(), R.color.onSurfaceVariant));
            tvMeta.setTextSize(11);
            textCol.addView(tvMeta);
            row.addView(textCol);

            MaterialButton play = new MaterialButton(requireContext());
            boolean playingThis = recordingPlaying && name.equals(playingRecording);
            play.setText(playingThis ? "停止" : "回放");
            play.setTextSize(12);
            play.setMinWidth(0);
            play.setPadding(dp10(), 0, dp10(), 0);
            play.setOnClickListener(v -> {
                if (recordingPlaying) {
                    recordingCancel = true;
                    setLog("正在停止回放…");
                    return;
                }
                playRecording(name);
            });
            row.addView(play, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            MaterialButton del = new MaterialButton(requireContext(), null,
                    com.google.android.material.R.attr.borderlessButtonStyle);
            del.setText("删除");
            del.setTextSize(12);
            del.setTextColor(ContextCompat.getColor(requireContext(), R.color.onSurfaceVariant));
            del.setOnClickListener(v -> {
                RecordingStore.delete(requireContext(), name);
                refreshRecordings();
            });
            row.addView(del, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT));

            recordingsContainer.addView(row);
        }
    }

    /** 解析循环次数输入框：非法或小于 1 视为 1，最大 999 */
    private int parseLoopCount(String raw) {
        int n = 1;
        try {
            n = Integer.parseInt(raw == null ? "" : raw.trim());
        } catch (Throwable ignored) {
        }
        return Math.max(1, Math.min(n, 999));
    }

    private int currentLoopCount() {
        String raw = etRecordingLoop == null ? "1" : etRecordingLoop.getText().toString();
        int n = parseLoopCount(raw);
        try {
            requireContext().getSharedPreferences("recording_prefs", Context.MODE_PRIVATE)
                    .edit().putInt("recording_loop", n).apply();
        } catch (Throwable ignored) {
        }
        return n;
    }

    /** 等待指定毫秒，期间响应「停止回放」 */
    private void sleepCancelable(long ms) throws InterruptedException {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (recordingCancel) {
                return;
            }
            Thread.sleep(Math.min(100, Math.max(1, end - System.currentTimeMillis())));
        }
    }

    /** 在后台线程按顺序回放录制的手势步骤，按设置的循环次数重复 */
    private void playRecording(String name) {
        if (!ensureReady()) {
            return;
        }
        JSONObject doc = RecordingStore.load(requireContext(), name);
        if (doc == null) {
            toast("录制不存在");
            return;
        }
        JSONArray steps = doc.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            toast("录制没有步骤");
            return;
        }
        final int loops = currentLoopCount();
        hideKeyboard();
        recordingPlaying = true;
        recordingCancel = false;
        playingRecording = name;
        refreshRecordings();
        setLog("回放「" + name + "」中…" + (loops > 1 ? "（循环 " + loops + " 次）" : ""));
        new Thread(() -> {
            boolean cancelled = false;
            String err = null;
            try {
                for (int round = 0; round < loops && !recordingCancel; round++) {
                    final int r = round;
                    mainHandler.post(() -> setLog("回放「" + name + "」第 " + (r + 1) + "/" + loops + " 次"));
                    for (int i = 0; i < steps.length(); i++) {
                        if (recordingCancel) {
                            cancelled = true;
                            break;
                        }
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
                                sleepCancelable(Math.max(0, Math.min(s.optInt("ms", 500), 10000)));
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
                    if (recordingCancel) {
                        cancelled = true;
                        break;
                    }
                }
            } catch (Throwable t) {
                err = t.getMessage() == null ? t.toString() : t.getMessage();
            }
            if (recordingCancel) {
                cancelled = true;
            }
            final boolean wasCancelled = cancelled;
            final String error = err;
            mainHandler.post(() -> {
                recordingPlaying = false;
                playingRecording = null;
                recordingCancel = false;
                if (getView() != null) {
                    refreshRecordings();
                }
                if (error != null) {
                    setLog("回放失败：" + error);
                    toast("回放失败：" + error);
                } else if (wasCancelled) {
                    setLog("回放已停止");
                    toast("回放已停止");
                } else {
                    setLog("回放「" + name + "」完成 ✓" + (loops > 1 ? "（共 " + loops + " 次）" : ""));
                    toast(loops > 1 ? "回放完成（共 " + loops + " 次）" : "回放完成");
                }
                if (switchAuto.isChecked() && getView() != null) {
                    requestRefresh();
                }
            });
        }, "recording-play").start();
    }

    private int dp6() {
        return Math.round(6 * getResources().getDisplayMetrics().density);
    }

    private int dp10() {
        return Math.round(10 * getResources().getDisplayMetrics().density);
    }

    private void hideKeyboard() {
        View root = getView();
        if (root == null) {
            return;
        }
        InputMethodManager imm = (InputMethodManager)
                requireContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(root.getWindowToken(), 0);
        }
        root.clearFocus();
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

    private void setLog(String text) {
        if (tvActionLog != null) {
            tvActionLog.setText(text);
        }
    }

    private void toast(String message) {
        if (isAdded()) {
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
        }
    }
}
