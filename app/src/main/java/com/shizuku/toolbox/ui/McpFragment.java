package com.shizuku.toolbox.ui;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.mcp.McpConfig;
import com.shizuku.toolbox.service.McpServerService;
import com.shizuku.toolbox.service.UiTreeService;
import com.shizuku.toolbox.util.Ui;

/**
 * 「MCP」页面：启动 / 停止内置 MCP 服务器，查看连接地址、令牌与客户端配置。
 */
public class McpFragment extends Fragment {

    private static final int REQ_NOTIFICATIONS = 3003;

    private View dotStatus;
    private TextView tvStatus;
    private TextView tvWarn;
    private TextView tvUrl;
    private TextView tvSseUrl;
    private TextView tvToken;
    private TextView tvConfig;
    private EditText etPort;
    private EditText etToken;
    private View dotA11y;
    private TextView tvA11y;
    private MaterialButton btnA11y;
    private TextView tvRelayStatus;
    private View rowRelayKeepalive;
    private View dotRelayKeepalive;
    private TextView tvRelayKeepalive;
    private MaterialButton btnRelayKeepalive;
    private EditText etRelayUrl;
    private EditText etRelayToken;
    private EditText etRelayDeviceId;
    private MaterialButton btnRelaySave;
    private MaterialButton btnToggle;
    private MaterialButton btnCopyToken;
    private MaterialButton btnSave;
    private MaterialButton btnCopyConfig;
    private MaterialSwitch switchDefaultVirtual;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ShizukuState.Listener shizukuListener = this::updateUi;
    /** 页面可见时每 2 秒刷新一次中继连接状态与息屏保活状态 */
    private final Runnable relayTick = new Runnable() {
        @Override
        public void run() {
            if (getView() != null && isAdded()) {
                updateRelayUi();
                mainHandler.postDelayed(this, 2000);
            }
        }
    };

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_mcp, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        dotStatus = view.findViewById(R.id.dot_mcp);
        tvStatus = view.findViewById(R.id.tv_mcp_status);
        tvWarn = view.findViewById(R.id.tv_mcp_warn);
        tvUrl = view.findViewById(R.id.tv_mcp_url);
        tvSseUrl = view.findViewById(R.id.tv_mcp_sse_url);
        tvToken = view.findViewById(R.id.tv_mcp_token);
        tvConfig = view.findViewById(R.id.tv_mcp_config);
        etPort = view.findViewById(R.id.et_mcp_port);
        etToken = view.findViewById(R.id.et_mcp_token);
        btnToggle = view.findViewById(R.id.btn_mcp_toggle);
        btnCopyToken = view.findViewById(R.id.btn_mcp_copy_token);
        btnSave = view.findViewById(R.id.btn_mcp_save);
        btnCopyConfig = view.findViewById(R.id.btn_mcp_copy_config);
        dotA11y = view.findViewById(R.id.dot_a11y);
        tvA11y = view.findViewById(R.id.tv_a11y_status);
        btnA11y = view.findViewById(R.id.btn_a11y_open);
        tvRelayStatus = view.findViewById(R.id.tv_relay_status);
        rowRelayKeepalive = view.findViewById(R.id.row_relay_keepalive);
        dotRelayKeepalive = view.findViewById(R.id.dot_relay_keepalive);
        tvRelayKeepalive = view.findViewById(R.id.tv_relay_keepalive);
        btnRelayKeepalive = view.findViewById(R.id.btn_relay_keepalive);
        etRelayUrl = view.findViewById(R.id.et_relay_url);
        etRelayToken = view.findViewById(R.id.et_relay_token);
        etRelayDeviceId = view.findViewById(R.id.et_relay_device_id);
        btnRelaySave = view.findViewById(R.id.btn_relay_save);
        switchDefaultVirtual = view.findViewById(R.id.switch_default_virtual);

        btnA11y.setOnClickListener(v -> openAccessibilitySettings());
        btnRelaySave.setOnClickListener(v -> onRelaySaveClick());
        btnRelayKeepalive.setOnClickListener(v -> requestIgnoreBatteryOptimization());
        switchDefaultVirtual.setChecked(McpConfig.isDefaultVirtualDisplay(requireContext()));
        switchDefaultVirtual.setOnCheckedChangeListener((buttonView, checked) -> {
            McpConfig.setDefaultVirtualDisplay(requireContext(), checked);
            toast(checked
                    ? "默认目标屏已设为虚拟屏（未开启虚拟屏时自动回落主屏）"
                    : "默认目标屏已设回主屏");
        });

        btnToggle.setOnClickListener(v -> onToggleClick());
        btnSave.setOnClickListener(v -> onSaveClick());
        btnCopyToken.setOnClickListener(v -> {
            String token = McpConfig.getToken(requireContext());
            if (token.isEmpty()) {
                toast("当前未设置访问令牌（无需鉴权）");
            } else {
                copyToClipboard("令牌", token);
            }
        });
        btnCopyConfig.setOnClickListener(v -> {
            String text = tvConfig.getText().toString();
            if (text != null && !text.equals("—")) {
                copyToClipboard("客户端配置", text);
            }
        });

        ShizukuState.addListener(shizukuListener);
        updateUi();
    }

    @Override
    public void onResume() {
        super.onResume();
        ShizukuState.refresh();
        Context ctx = getContext();
        if (ctx != null && McpServerService.isRunning()
                && !McpServerService.isKeepAliveActive()
                && Settings.canDrawOverlays(ctx)) {
            // 用户刚授予悬浮窗权限：重启服务让后台保活悬浮窗生效
            McpServerService.start(ctx, true);
        }
        switchDefaultVirtual.setChecked(McpConfig.isDefaultVirtualDisplay(ctx));
        updateUi();
        // 从无障碍设置返回时，连接需要一点时间，延迟刷新一次状态
        mainHandler.postDelayed(this::updateUi, 1200);
        mainHandler.removeCallbacks(relayTick);
        mainHandler.postDelayed(relayTick, 2000);
    }

    @Override
    public void onPause() {
        mainHandler.removeCallbacks(relayTick);
        super.onPause();
    }

    @Override
    public void onDestroyView() {
        ShizukuState.removeListener(shizukuListener);
        mainHandler.removeCallbacksAndMessages(null);
        super.onDestroyView();
    }

    private void onToggleClick() {
        Context ctx = requireContext();
        if (McpServerService.isRunning()) {
            McpServerService.stop(ctx);
            toast("MCP 服务已停止");
            mainHandler.postDelayed(this::updateUi, 350);
            return;
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        }
        boolean overlayOk = Settings.canDrawOverlays(ctx);
        if (!overlayOk) {
            toast("建议授予「显示在其他应用上层」权限以保持后台响应，正在打开授权页…");
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + ctx.getPackageName()));
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
            } catch (Throwable ignored) {
            }
        }
        McpServerService.start(ctx);
        if (overlayOk && isRelayOn(ctx) && !isPowerUnrestricted(ctx)) {
            toast(isMiui()
                    ? "中继已启用：请把省电策略设为「无限制」，否则熄屏约 1 分钟后中继会断开"
                    : "中继已启用：请允许忽略电池优化，否则熄屏约 1 分钟后中继会断开");
            requestIgnoreBatteryOptimization();
        } else {
            toast(ShizukuState.isReady()
                    ? "正在启动 MCP 服务…"
                    : "正在启动 MCP 服务，但尚未授权 Shizuku，工具调用会失败");
        }
        mainHandler.postDelayed(this::updateUi, 700);
    }

    private void onSaveClick() {
        Context ctx = requireContext();
        int port;
        try {
            port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Exception e) {
            toast("端口格式不正确");
            return;
        }
        if (port < McpConfig.MIN_PORT || port > McpConfig.MAX_PORT) {
            toast("端口需在 " + McpConfig.MIN_PORT + "–" + McpConfig.MAX_PORT + " 之间");
            return;
        }
        String token = etToken.getText().toString().trim();
        McpConfig.setPort(ctx, port);
        McpConfig.setToken(ctx, token);
        boolean running = McpServerService.isRunning();
        if (running) {
            McpServerService.start(ctx, true);
            toast("设置已保存，服务正在按新配置重启");
        } else {
            toast("设置已保存");
        }
        hideKeyboard();
        etPort.clearFocus();
        etToken.clearFocus();
        updateUi();
        mainHandler.postDelayed(this::updateUi, 700);
    }

    private void updateUi() {
        if (getView() == null || !isAdded()) {
            return;
        }
        Context ctx = requireContext();
        boolean running = McpServerService.isRunning();
        String ip = McpConfig.primaryIp();
        int port = McpConfig.getPort(ctx);
        String token = McpConfig.getToken(ctx);
        String host = ip == null ? "127.0.0.1" : ip;
        String url = "http://" + host + ":" + port + "/mcp";
        String sseUrl = "http://" + host + ":" + port + "/sse";

        if (running) {
            String keep = McpServerService.isKeepAliveActive()
                    ? " · 后台保活中"
                    : " · 未授予悬浮窗权限，切到其他应用后可能被系统冻结";
            tvStatus.setText("MCP 服务运行中 · 端口 " + port + keep);
            Ui.setDot(dotStatus, ContextCompat.getColor(ctx, R.color.success));
            btnToggle.setText("停止服务");
        } else {
            String err = McpServerService.getLastError();
            tvStatus.setText(err == null || err.isEmpty() ? "MCP 服务未启动" : "启动失败：" + err);
            Ui.setDot(dotStatus, ContextCompat.getColor(ctx, err == null || err.isEmpty()
                    ? R.color.outline : R.color.error));
            btnToggle.setText("启动服务");
        }

        tvUrl.setText(ip == null
                ? url + "\n（未检测到 Wi-Fi 局域网 IP，请连接 Wi-Fi 或使用 adb forward）"
                : url);
        tvSseUrl.setText(sseUrl);
        tvToken.setText(token.isEmpty() ? "（未设置，无鉴权）" : token);

        // 云端中继开启时，客户端配置自动切换为公网中继地址（含设备 ID 路径），访问令牌不变
        String relayUrl = McpConfig.getRelayUrl(ctx).trim();
        boolean relayOn = McpConfig.isRelayEnabled(ctx) && !relayUrl.isEmpty();
        String clientUrl = url;
        if (relayOn) {
            if (relayUrl.endsWith("/")) {
                relayUrl = relayUrl.substring(0, relayUrl.length() - 1);
            }
            String deviceId = McpConfig.getDeviceId(ctx).trim();
            if (deviceId.isEmpty()) {
                deviceId = "default";
            }
            clientUrl = relayUrl + "/d/" + deviceId + "/mcp";
        }
        tvConfig.setText(buildConfigText(clientUrl, token, relayOn));

        if (!etPort.hasFocus()) {
            etPort.setText(String.valueOf(port));
        }
        if (!etToken.hasFocus()) {
            etToken.setText(token);
        }

        boolean ready = ShizukuState.isReady();
        if (ready) {
            tvWarn.setVisibility(View.GONE);
        } else {
            tvWarn.setVisibility(View.VISIBLE);
            tvWarn.setText(ShizukuState.isBinderAlive()
                    ? "尚未授予 Shizuku 权限：请先到「概览」页授权，否则工具调用会返回错误。"
                    : "Shizuku 服务未运行：请先启动 Shizuku 并授权，否则工具调用会返回错误。");
        }

        updateA11yStatus();
        updateRelayUi();
    }

    /** 云端中继：加载配置 + 显示连接状态 */
    private void updateRelayUi() {
        if (getView() == null || !isAdded()) {
            return;
        }
        Context ctx = requireContext();
        if (!etRelayUrl.hasFocus()) {
            etRelayUrl.setText(McpConfig.getRelayUrl(ctx));
        }
        if (!etRelayToken.hasFocus()) {
            etRelayToken.setText(McpConfig.getRelayToken(ctx));
        }
        if (!etRelayDeviceId.hasFocus()) {
            etRelayDeviceId.setText(McpConfig.getDeviceId(ctx));
        }
        String detail = McpServerService.getRelayDetail();
        if (McpServerService.isRunning() && McpConfig.isRelayEnabled(ctx)
                && !McpConfig.getRelayUrl(ctx).trim().isEmpty()) {
            boolean connected = McpServerService.isRelayConnected();
            tvRelayStatus.setText("状态：" + (connected ? "已连接 ✓" : detail));
            tvRelayStatus.setTextColor(ContextCompat.getColor(ctx,
                    connected ? R.color.success : R.color.warning));
        } else {
            tvRelayStatus.setText("状态：未启用（先启动 MCP 服务再开启中继）");
            tvRelayStatus.setTextColor(ContextCompat.getColor(ctx, R.color.onSurfaceVariant));
        }
        updateRelayKeepAlive(ctx, isRelayOn(ctx));
    }

    private static boolean isRelayOn(Context ctx) {
        return McpConfig.isRelayEnabled(ctx) && !McpConfig.getRelayUrl(ctx).trim().isEmpty();
    }

    private static boolean isIgnoringBattery(Context ctx) {
        PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
        return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
    }

    private static boolean isMiui() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class).invoke(null, "ro.miui.ui.version.name");
            if (v != null && !String.valueOf(v).isEmpty()) {
                return true;
            }
        } catch (Throwable ignored) {
        }
        String m = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase();
        return m.contains("xiaomi") || m.contains("redmi");
    }

    /**
     * 是否已不受省电限制：普通 Android 看「忽略电池优化」；
     * HyperOS / MIUI 的「省电策略：无限制」不会同步到 AOSP 白名单，
     * 额外读取系统设置 MILLET_NO_RESTRICT_APP（若存在）确认。
     */
    private static boolean isPowerUnrestricted(Context ctx) {
        if (isIgnoringBattery(ctx)) {
            return true;
        }
        if (isMiui()) {
            try {
                String list = Settings.System.getString(ctx.getContentResolver(),
                        "MILLET_NO_RESTRICT_APP");
                if (list != null) {
                    for (String s : list.split(",")) {
                        if (s.trim().equals(ctx.getPackageName())) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    /** 息屏保活提示：中继在线依赖「省电策略无限制」+ 中继唤醒锁，否则熄屏约 1 分钟后会被系统断开 */
    private void updateRelayKeepAlive(Context ctx, boolean relayOn) {
        if (rowRelayKeepalive == null || tvRelayKeepalive == null) {
            return;
        }
        if (!relayOn) {
            rowRelayKeepalive.setVisibility(View.GONE);
            return;
        }
        rowRelayKeepalive.setVisibility(View.VISIBLE);
        boolean unrestricted = isPowerUnrestricted(ctx);
        boolean wake = McpServerService.isRelayWakeLockHeld();
        if (unrestricted) {
            tvRelayKeepalive.setText(wake
                    ? "息屏保活：省电策略已无限制 ✓，熄屏时中继保持在线"
                    : "息屏保活：省电策略已无限制 ✓（MCP 服务启动后生效）");
            Ui.setDot(dotRelayKeepalive, ContextCompat.getColor(ctx, R.color.success));
            btnRelayKeepalive.setVisibility(View.GONE);
        } else {
            tvRelayKeepalive.setText(isMiui()
                    ? "息屏保活：请把本应用「省电策略」设为「无限制」，否则熄屏约 1 分钟后中继会断开"
                    : "息屏保活：未忽略电池优化，熄屏约 1 分钟后中继会断开（HyperOS 还需允许自启动）");
            Ui.setDot(dotRelayKeepalive, ContextCompat.getColor(ctx, R.color.warning));
            btnRelayKeepalive.setVisibility(View.VISIBLE);
            btnRelayKeepalive.setEnabled(true);
            btnRelayKeepalive.setText("去设置");
        }
    }

    private void requestIgnoreBatteryOptimization() {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + ctx.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            toast(isMiui()
                    ? "请在「省电策略」中选择「无限制」"
                    : "请在弹窗中选择「允许」，让系统不再限制后台联网");
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                toast(isMiui()
                        ? "请在「省电策略」中选择「无限制」"
                        : "请在本应用条目上选择「不优化 / 无限制」");
            } catch (Throwable t2) {
                toast("请到 系统设置 → 省电与电池 手动为本应用设置无限制");
            }
        }
    }

    private void onRelaySaveClick() {
        Context ctx = requireContext();
        String url = etRelayUrl.getText().toString().trim();
        String token = etRelayToken.getText().toString().trim();
        String deviceId = etRelayDeviceId.getText().toString().trim();
        if (!url.isEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) {
            url = "http://" + url;
        }
        McpConfig.setRelayUrl(ctx, url);
        McpConfig.setRelayToken(ctx, token);
        McpConfig.setDeviceId(ctx, deviceId);
        boolean relayEnabled = !url.isEmpty();
        McpConfig.setRelayEnabled(ctx, relayEnabled);
        if (McpServerService.isRunning()) {
            McpServerService.start(ctx, true);   // 触发服务重启，按新配置连接中继
            toast(relayEnabled ? "已保存，正在连接中继…" : "已停用中继");
            if (relayEnabled && !isPowerUnrestricted(ctx)) {
                requestIgnoreBatteryOptimization();
            }
        } else {
            toast(relayEnabled
                    ? "已保存，启动 MCP 服务后即会连接中继"
                    : "已保存（中继未启用：服务器地址为空）");
        }
        hideKeyboard();
        mainHandler.postDelayed(this::updateRelayUi, 1200);
    }

    /** 无障碍服务状态：find_element 依赖它；未开启时提供一键跳转系统设置 */
    private void updateA11yStatus() {
        if (getView() == null || !isAdded()) {
            return;
        }
        Context ctx = requireContext();
        boolean connected = UiTreeService.isConnected();
        boolean enabled = UiTreeService.isAccessibilityEnabled(ctx);
        if (connected) {
            tvA11y.setText("无障碍服务：已连接，find_element 可用");
            Ui.setDot(dotA11y, ContextCompat.getColor(ctx, R.color.success));
            btnA11y.setText("已就绪");
            btnA11y.setEnabled(false);
        } else if (enabled) {
            tvA11y.setText("无障碍服务：已在系统中开启，正在连接…（关闭/重启手机后会自动恢复）");
            Ui.setDot(dotA11y, ContextCompat.getColor(ctx, R.color.warning));
            btnA11y.setText("无障碍设置");
            btnA11y.setEnabled(true);
        } else {
            tvA11y.setText("无障碍服务：未开启，find_element 无法使用（其余工具不受影响）");
            Ui.setDot(dotA11y, ContextCompat.getColor(ctx, R.color.error));
            btnA11y.setText("去开启");
            btnA11y.setEnabled(true);
        }
    }

    private void openAccessibilitySettings() {
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable t) {
            toast("无法打开无障碍设置：" + t.getMessage());
        }
    }

    private static String buildConfigText(String url, String token, boolean viaRelay) {
        String sseUrl = url.endsWith("/mcp")
                ? url.substring(0, url.length() - 4) + "/sse" : url;
        String authPart = token.isEmpty()
                ? "" : ",\n      \"headers\": { \"Authorization\": \"Bearer " + token + "\" }";
        String bridgeTokenPart = token.isEmpty()
                ? "" : ", \"--token\", \"" + token + "\"";
        String relayNote = viaRelay
                ? "// 当前为云端中继模式：以下地址经中继服务器转发，任何网络环境均可访问\n"
                : "";
        return relayNote
                + "// 1) 支持远程 MCP（Streamable HTTP）的客户端，如 Cursor、Cherry Studio、VS Code\n"
                + "{\n"
                + "  \"mcpServers\": {\n"
                + "    \"autoshizuku\": {\n"
                + "      \"url\": \"" + url + "\"" + authPart + "\n"
                + "    }\n"
                + "  }\n"
                + "}\n\n"
                + "// 2) 只支持 stdio 的客户端（如 Claude Desktop）：用 mcp_bridge.py 桥接\n"
                + "{\n"
                + "  \"mcpServers\": {\n"
                + "    \"autoshizuku\": {\n"
                + "      \"command\": \"python\",\n"
                + "      \"args\": [\"mcp_bridge.py\", \"--url\", \"" + url + "\""
                + bridgeTokenPart + "]\n"
                + "    }\n"
                + "  }\n"
                + "}\n\n"
                + "// 3) 旧版 SSE 客户端\n"
                + "// SSE 地址：" + sseUrl
                + (token.isEmpty() ? "" : "\n// 访问令牌：" + token);
    }

    private void copyToClipboard(String label, String text) {
        if (!isAdded()) {
            return;
        }
        ClipboardManager cm = (ClipboardManager) requireContext()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) {
            toast("无法访问剪贴板");
            return;
        }
        cm.setPrimaryClip(ClipData.newPlainText("shizuku-mcp-" + label, text));
        toast(label + "已复制到剪贴板");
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
    }

    private void toast(String message) {
        if (isAdded()) {
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
        }
    }
}
