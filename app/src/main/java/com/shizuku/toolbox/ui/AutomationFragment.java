package com.shizuku.toolbox.ui;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.shizuku.toolbox.Automation;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.service.AutomationOverlayService;
import com.shizuku.toolbox.util.Ui;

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
    private MaterialSwitch switchAuto;
    private EditText etX;
    private EditText etY;

    private ShellManager shell;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private boolean capturing;
    private boolean overlayPending;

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
        switchAuto = view.findViewById(R.id.switch_auto);
        etX = view.findViewById(R.id.et_x);
        etY = view.findViewById(R.id.et_y);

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

        ShizukuState.addListener(shizukuListener);
        shell.addListener(shellListener);

        updateStatus();
    }

    @Override
    public void onResume() {
        super.onResume();
        ShizukuState.refresh();
        updateStatus();
        if (overlayPending) {
            overlayPending = false;
            if (Settings.canDrawOverlays(requireContext())) {
                startOverlay();
            } else {
                updateOverlayButton();
                toast("未授予悬浮窗权限，悬浮操控未开启");
            }
        }
    }

    @Override
    public void onDestroyView() {
        ShizukuState.removeListener(shizukuListener);
        if (shell != null) {
            shell.removeListener(shellListener);
        }
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroyView();
    }

    private void updateStatus() {
        if (getView() == null || shell == null) {
            return;
        }
        if (shell.isConnected()) {
            String identity = shell.getIdentityText();
            tvStatus.setText("UserService 已连接" + (identity == null ? "" : " · " + identity));
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.success));
        } else if (shell.isRemoteMode() && ShizukuState.isReady()) {
            String identity = shell.getRemoteIdentityText();
            tvStatus.setText("远程进程模式（UserService 不可用）" + (identity == null ? "" : " · " + identity));
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.success));
        } else if (ShizukuState.isReady()) {
            tvStatus.setText(shell.isBinding()
                    ? "正在连接 UserService…"
                    : "执行操作时自动选择执行通道");
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.warning));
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
        updateOverlayButton();
    }

    private void capture() {
        if (getView() == null || capturing) {
            return;
        }
        if (!ensureReady()) {
            return;
        }
        capturing = true;
        progress.setVisibility(View.VISIBLE);
        btnCapture.setEnabled(false);

        shell.screenshot((bitmap, error) -> {
            capturing = false;
            if (getView() == null) {
                return;
            }
            progress.setVisibility(View.GONE);
            if (bitmap == null) {
                updateStatus();
                toast("截屏失败：" + error);
                return;
            }
            preview.showBitmap(bitmap);
            emptyState.setVisibility(View.GONE);
            tvPreviewSize.setText(bitmap.getWidth() + " × " + bitmap.getHeight());
            updateStatus();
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
        setLog("点击 (" + x + ", " + y + ")");
        Automation.tap(shell, x, y, result -> finishAction("点击", result));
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
        setLog("滑动 (" + x1 + ", " + y1 + ") → (" + x2 + ", " + y2 + ")");
        Automation.swipe(shell, x1, y1, x2, y2, durationMs,
                result -> finishAction("滑动", result));
    }

    private void injectKey(int keyCode, String label) {
        if (!ensureReady()) {
            return;
        }
        hideKeyboard();
        setLog(label);
        Automation.key(shell, keyCode, result -> finishAction(label, result));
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
