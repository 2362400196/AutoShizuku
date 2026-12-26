package com.shizuku.toolbox.ui;

import android.content.Context;
import android.content.Intent;
import android.app.NotificationManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.service.AccessibilityGuard;
import com.shizuku.toolbox.service.UiTreeService;
import com.shizuku.toolbox.util.Ui;

import rikka.shizuku.Shizuku;
import rikka.shizuku.ShizukuSystemProperties;

public class OverviewFragment extends Fragment {

    private TextView tvStatusTitle;
    private TextView tvStatusSub;
    private TextView tvVersion;
    private TextView tvIdentity;
    private TextView tvSelinux;
    private TextView tvPermission;
    private TextView tvServiceStatus;
    private TextView tvPropsResult;
    private TextView tvLog;
    private LinearLayout llPermCheck;
    private View dotStatus;
    private MaterialButton btnRequestPermission;
    private MaterialButton btnOpenShizuku;
    private MaterialButton btnBindService;
    private MaterialButton btnReadProps;
    private MaterialSwitch switchA11yGuard;
    private boolean syncingGuardSwitch;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean propsLoading;
    private boolean shownA11yConnected;
    private String shownGuardStatus = "";

    /** 页面在前台时轻量轮询无障碍状态，连接/被恢复后及时刷新状态文案 */
    private final Runnable a11yTicker = new Runnable() {
        @Override
        public void run() {
            if (!isAdded() || getView() == null) {
                return;
            }
            try {
                boolean connected = UiTreeService.isConnected();
                String guard = AccessibilityGuard.statusSummary(requireContext());
                if (connected != shownA11yConnected || !guard.equals(shownGuardStatus)) {
                    refreshUi();
                }
            } catch (Throwable ignored) {
            }
            mainHandler.postDelayed(this, 1500);
        }
    };

    private final ShizukuState.Listener shizukuListener = this::refreshUi;
    private final ShellManager.StateListener shellListener = this::refreshUi;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_overview, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        dotStatus = view.findViewById(R.id.dot_status);
        tvStatusTitle = view.findViewById(R.id.tv_status_title);
        tvStatusSub = view.findViewById(R.id.tv_status_sub);
        tvVersion = view.findViewById(R.id.tv_version);
        tvIdentity = view.findViewById(R.id.tv_identity);
        tvSelinux = view.findViewById(R.id.tv_selinux);
        tvPermission = view.findViewById(R.id.tv_permission);
        tvServiceStatus = view.findViewById(R.id.tv_service_status);
        llPermCheck = view.findViewById(R.id.ll_perm_check);
        tvPropsResult = view.findViewById(R.id.tv_props_result);
        tvLog = view.findViewById(R.id.tv_log);
        btnRequestPermission = view.findViewById(R.id.btn_request_permission);
        btnOpenShizuku = view.findViewById(R.id.btn_open_shizuku);
        btnBindService = view.findViewById(R.id.btn_bind_service);
        btnReadProps = view.findViewById(R.id.btn_read_props);
        switchA11yGuard = view.findViewById(R.id.switch_a11y_guard);
        if (switchA11yGuard != null) {
            switchA11yGuard.setChecked(AccessibilityGuard.isGuardEnabled(requireContext()));
            switchA11yGuard.setOnCheckedChangeListener((btn, checked) -> {
                if (syncingGuardSwitch) {
                    return;
                }
                AccessibilityGuard.setGuardEnabled(requireContext(), checked);
                if (checked) {
                    AccessibilityGuard.kick(requireContext(), "guard_switch_on");
                }
                refreshUi();
            });
        }

        view.findViewById(R.id.btn_refresh).setOnClickListener(v -> {
            ShizukuState.refresh();
            refreshUi();
        });
        btnRequestPermission.setOnClickListener(v -> onRequestPermissionClicked());
        btnOpenShizuku.setOnClickListener(v -> onOpenShizukuClicked());
        btnBindService.setOnClickListener(v -> onBindServiceClicked());
        btnReadProps.setOnClickListener(v -> readSystemProperties());

        ShizukuState.addListener(shizukuListener);
        ShellManager.get(requireContext()).addListener(shellListener);

        refreshUi();
    }

    @Override
    public void onResume() {
        super.onResume();
        ShizukuState.refresh();
        AccessibilityGuard.kick(requireContext(), "overview_resume");
        refreshUi();
        mainHandler.removeCallbacks(a11yTicker);
        mainHandler.postDelayed(a11yTicker, 1500);
    }

    @Override
    public void onPause() {
        mainHandler.removeCallbacks(a11yTicker);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        ShizukuState.removeListener(shizukuListener);
        ShellManager.get(requireContext()).removeListener(shellListener);
        super.onDestroyView();
    }

    private void refreshUi() {
        if (getView() == null) {
            return;
        }
        boolean alive = ShizukuState.isBinderAlive();
        boolean preV11 = alive && ShizukuState.isPreV11();
        boolean granted = ShizukuState.isPermissionGranted();
        boolean installed = ShizukuState.isShizukuAppInstalled();
        ShellManager shell = ShellManager.get(requireContext());

        if (!alive) {
            tvStatusTitle.setText("Shizuku 未连接");
            tvStatusSub.setText(installed
                    ? "Shizuku 已安装，但服务尚未运行"
                    : "请安装并启动 Shizuku（或使用 Sui）");
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.warning));
            tvVersion.setText("—");
            tvIdentity.setText("—");
            tvSelinux.setText("—");
            tvPermission.setText("—");
            btnRequestPermission.setText("请求授权");
            btnRequestPermission.setEnabled(false);
        } else if (preV11) {
            tvStatusTitle.setText("Shizuku 版本过低");
            tvStatusSub.setText("需要 Shizuku v11 及以上版本");
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.error));
            tvVersion.setText("v" + ShizukuState.getVersion());
            tvIdentity.setText("—");
            tvSelinux.setText("—");
            tvPermission.setText("不支持");
            btnRequestPermission.setText("请求授权");
            btnRequestPermission.setEnabled(false);
        } else {
            int version = ShizukuState.getVersion();
            int uid = ShizukuState.getUid();
            String uidText;
            if (uid == 0) {
                uidText = "root（uid=0）";
            } else if (uid == 2000) {
                uidText = "adb / shell（uid=2000）";
            } else {
                uidText = "uid=" + uid;
            }
            tvVersion.setText("v" + version + "（API 库 " + Shizuku.getLatestServiceVersion() + "）");
            tvIdentity.setText(uidText);
            String context = ShizukuState.getSELinuxContext();
            tvSelinux.setText(context == null ? "—" : context);

            if (granted) {
                tvStatusTitle.setText("已连接 Shizuku");
                tvStatusSub.setText("后端：" + (installed ? "Shizuku" : "Sui"));
                Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.success));
                tvPermission.setText("已授权");
                btnRequestPermission.setText("已授权");
                btnRequestPermission.setEnabled(false);
            } else {
                boolean rationale = ShizukuState.shouldShowRationale();
                tvStatusTitle.setText("等待授权");
                tvStatusSub.setText("授予权限后才能调用高权限 API");
                Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.warning));
                tvPermission.setText(rationale ? "已拒绝（不再询问）" : "未授权");
                btnRequestPermission.setText(rationale ? "重新申请授权" : "请求授权");
                btnRequestPermission.setEnabled(true);
            }
        }

        // 打开 / 下载 Shizuku 按钮
        if (alive && !installed) {
            btnOpenShizuku.setText("Sui 运行中");
            btnOpenShizuku.setEnabled(false);
        } else if (installed) {
            btnOpenShizuku.setText("打开 Shizuku");
            btnOpenShizuku.setEnabled(true);
        } else {
            btnOpenShizuku.setText("下载 Shizuku");
            btnOpenShizuku.setEnabled(true);
        }

        // 无障碍运行状态（find_element / ui_dump 的数据来源 + 全家桶保活）
        boolean a11yConnected = UiTreeService.isConnected();
        boolean a11yEnabled = UiTreeService.isAccessibilityEnabled(requireContext());
        shownA11yConnected = a11yConnected;
        shownGuardStatus = AccessibilityGuard.statusSummary(requireContext());
        String guardLine = "\n" + shownGuardStatus;
        if (a11yConnected) {
            tvServiceStatus.setText("无障碍：运行中 ✓\n"
                    + "find_element / ui_dump 毫秒级直读控件树；MCP 服务与悬浮球掉线时自动拉起"
                    + guardLine);
            btnBindService.setText("无障碍设置");
            btnBindService.setEnabled(true);
        } else if (a11yEnabled) {
            tvServiceStatus.setText("无障碍：已开启，服务连接中…（稍后自动就绪）" + guardLine);
            btnBindService.setText("无障碍设置");
            btnBindService.setEnabled(true);
        } else {
            tvServiceStatus.setText("无障碍：未开启\n"
                    + "find_element / ui_dump 将不可用；开启后同时为 MCP 服务提供系统级保活"
                    + guardLine);
            btnBindService.setText("去开启无障碍");
            btnBindService.setEnabled(true);
        }
        if (switchA11yGuard != null) {
            boolean guardOn = AccessibilityGuard.isGuardEnabled(requireContext());
            if (switchA11yGuard.isChecked() != guardOn) {
                syncingGuardSwitch = true;
                switchA11yGuard.setChecked(guardOn);
                syncingGuardSwitch = false;
            }
        }

        rebuildPermCheck();

        tvLog.setText(ShizukuState.getLog());
    }

    // ------------------------------------------------------------ 权限检查清单

    /** 逐项展示自动化所需权限的开关状态，未开启的提供直达入口（新安装引导用） */
    private void rebuildPermCheck() {
        if (llPermCheck == null || getView() == null) {
            return;
        }
        Context ctx = requireContext();
        boolean alive = ShizukuState.isBinderAlive();
        boolean granted = ShizukuState.isPermissionGranted();

        llPermCheck.removeAllViews();
        addPermRow(ctx, "Shizuku 授权", alive && granted && !ShizukuState.isPreV11(), () -> {
            if (!alive) {
                toast("Shizuku 服务未运行，请先启动 Shizuku");
            } else {
                ShizukuState.requestPermission();
                ShizukuState.log("已发送授权请求，请在 Shizuku 弹窗中点击「允许」");
            }
        });
        addPermRow(ctx, "无障碍服务（find_element / 保活）",
                UiTreeService.isConnected(),
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        addPermRow(ctx, "悬浮窗权限（悬浮球操控）",
                Settings.canDrawOverlays(ctx),
                () -> startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + ctx.getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        addPermRow(ctx, "通知权限（风险确认通知）",
                notificationEnabled(ctx),
                () -> startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.getPackageName())
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        addPermRow(ctx, "安装未知应用（插件页下载安装）",
                ctx.getPackageManager().canRequestPackageInstalls(),
                () -> startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)));
        addPermRow(ctx, "忽略电池优化（防后台冻结）",
                ((PowerManager) ctx.getSystemService(Context.POWER_SERVICE))
                        .isIgnoringBatteryOptimizations(ctx.getPackageName()),
                () -> {
                    try {
                        startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:" + ctx.getPackageName())));
                    } catch (Throwable t) {
                        toast("请到 系统设置 → 省电与电池 手动为本应用设置无限制");
                    }
                });
    }

    private boolean notificationEnabled(Context ctx) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.areNotificationsEnabled();
    }

    private void addPermRow(Context ctx, String label, boolean ok, Runnable jump) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(android.view.Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dpPerm(8);
        row.setLayoutParams(rowLp);

        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(13);
        tv.setTextColor(0xFF10201E);
        row.addView(tv, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView st = new TextView(ctx);
        st.setText(ok ? "已开启 ✓" : "未开启");
        st.setTextSize(12);
        st.setTextColor(ok ? 0xFF2E7D32 : 0xFFB26A00);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.rightMargin = dpPerm(8);
        row.addView(st, stLp);

        if (!ok) {
            com.google.android.material.button.MaterialButton btn =
                    new com.google.android.material.button.MaterialButton(ctx);
            btn.setText("去开启");
            btn.setTextSize(12);
            btn.setInsetTop(dpPerm(2));
            btn.setInsetBottom(dpPerm(2));
            btn.setTextColor(0xFFFFFFFF);
            btn.setBackgroundTintList(
                    android.content.res.ColorStateList.valueOf(0xFF1976D2));
            btn.setOnClickListener(v -> jump.run());
            row.addView(btn, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        llPermCheck.addView(row);
    }

    private int dpPerm(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void onRequestPermissionClicked() {
        if (!ShizukuState.isBinderAlive()) {
            toast("Shizuku 服务未运行");
            return;
        }
        ShizukuState.requestPermission();
        ShizukuState.log("已发送授权请求，请在 Shizuku 弹窗中点击「允许」");
        refreshUi();
    }

    private void onOpenShizukuClicked() {
        if (!ShizukuState.isShizukuAppInstalled()) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/download/")));
            } catch (Throwable t) {
                toast("无法打开浏览器：" + t.getMessage());
            }
            return;
        }
        Intent intent = requireContext().getPackageManager()
                .getLaunchIntentForPackage("moe.shizuku.privileged.api");
        if (intent == null) {
            toast("无法启动 Shizuku");
            return;
        }
        try {
            startActivity(intent);
        } catch (Throwable t) {
            toast("无法启动 Shizuku：" + t.getMessage());
        }
    }

    private void onBindServiceClicked() {
        // 直达系统无障碍设置（本卡片已改为无障碍状态展示与入口）
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Throwable t) {
            toast("无法打开无障碍设置：" + t.getMessage());
        }
    }

    private void readSystemProperties() {
        if (!ShizukuState.isBinderAlive()) {
            toast("Shizuku 服务未运行");
            return;
        }
        if (propsLoading) {
            return;
        }
        propsLoading = true;
        btnReadProps.setEnabled(false);
        tvPropsResult.setText("正在读取…");

        new Thread(() -> {
            StringBuilder sb = new StringBuilder();
            try {
                sb.append("ro.build.fingerprint       = ")
                        .append(ShizukuSystemProperties.get("ro.build.fingerprint", "?")).append('\n');
                sb.append("ro.product.model           = ")
                        .append(ShizukuSystemProperties.get("ro.product.model", "?")).append('\n');
                sb.append("ro.build.version.release   = ")
                        .append(ShizukuSystemProperties.get("ro.build.version.release", "?")).append('\n');
                sb.append("ro.build.version.sdk       = ")
                        .append(ShizukuSystemProperties.getInt("ro.build.version.sdk", -1)).append('\n');
                sb.append("ro.debuggable              = ")
                        .append(ShizukuSystemProperties.getInt("ro.debuggable", -1)).append('\n');
                sb.append("persist.sys.locale         = ")
                        .append(ShizukuSystemProperties.get("persist.sys.locale", "?")).append('\n');
            } catch (Throwable t) {
                sb.append("读取失败：").append(t);
            }
            final String text = sb.toString().trim();
            mainHandler.post(() -> {
                propsLoading = false;
                if (getView() == null) {
                    return;
                }
                tvPropsResult.setText(text);
                btnReadProps.setEnabled(true);
            });
        }, "read-system-properties").start();
    }

    private void toast(String message) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
    }
}
