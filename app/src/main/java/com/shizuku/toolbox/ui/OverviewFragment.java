package com.shizuku.toolbox.ui;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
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
    private View dotStatus;
    private MaterialButton btnRequestPermission;
    private MaterialButton btnOpenShizuku;
    private MaterialButton btnBindService;
    private MaterialButton btnReadProps;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private boolean propsLoading;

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
        tvPropsResult = view.findViewById(R.id.tv_props_result);
        tvLog = view.findViewById(R.id.tv_log);
        btnRequestPermission = view.findViewById(R.id.btn_request_permission);
        btnOpenShizuku = view.findViewById(R.id.btn_open_shizuku);
        btnBindService = view.findViewById(R.id.btn_bind_service);
        btnReadProps = view.findViewById(R.id.btn_read_props);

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
        refreshUi();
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

        // UserService / 远程进程状态
        if (shell.isConnected()) {
            String identity = shell.getIdentityText();
            tvServiceStatus.setText("UserService：已连接"
                    + (identity == null ? "\n正在读取服务身份…" : "\n" + identity));
            btnBindService.setText("UserService 已连接");
            btnBindService.setEnabled(false);
        } else if (shell.isRemoteMode()) {
            String identity = shell.getRemoteIdentityText();
            tvServiceStatus.setText("UserService：不可用，已切换「远程进程」模式"
                    + (identity == null ? "" : "\n" + identity)
                    + "\n命令、截屏与输入注入均通过 Shizuku 主服务正常执行");
            btnBindService.setText("重试 UserService");
            btnBindService.setEnabled(alive && granted && !preV11);
        } else if (shell.isBinding()) {
            tvServiceStatus.setText("UserService：正在连接…");
            btnBindService.setText("正在连接…");
            btnBindService.setEnabled(false);
        } else {
            tvServiceStatus.setText("UserService：未连接");
            btnBindService.setText("连接并读取服务身份");
            btnBindService.setEnabled(alive && granted && !preV11);
        }

        tvLog.setText(ShizukuState.getLog());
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
        if (!ShizukuState.isReady()) {
            toast("请先授予 Shizuku 权限");
            return;
        }
        ShellManager shell = ShellManager.get(requireContext());
        if (shell.isConnected()) {
            toast("UserService 已连接");
            return;
        }
        if (shell.isRemoteMode()) {
            shell.retryUserService();
            toast("正在重试 UserService…");
            refreshUi();
            return;
        }
        shell.bind();
        refreshUi();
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
