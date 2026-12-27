package com.shizuku.toolbox.ui;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Typeface;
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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.agent.AgentPolicy;
import com.shizuku.toolbox.agent.AuditLog;
import com.shizuku.toolbox.mcp.CallerTokens;
import com.shizuku.toolbox.mcp.McpConfig;
import com.shizuku.toolbox.service.McpServerService;
import com.shizuku.toolbox.service.UiTreeService;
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
 * 「设置」页面：启动 / 停止内置 MCP 服务器，查看连接地址、令牌与客户端配置，
 * 管理服务设置、云端中继、信任应用白名单与调用方令牌。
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
    private MaterialSwitch switchTrustMainToken;
    private MaterialSwitch switchTaskIsland;
    private MaterialSwitch switchLegacyPlans;
    private MaterialSwitch switchRawInputConsent;
    private com.google.android.material.button.MaterialButton btnRevokeAllTrust;
    private LinearLayout llWhitelist;
    private TextView tvWhitelistEmpty;
    private MaterialButton btnWhitelistAdd;
    private MaterialButton btnWhitelistClear;
    private LinearLayout llCallerTokens;
    private TextView tvCallerTokensEmpty;
    private MaterialButton btnCallerTokenAdd;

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
        switchTrustMainToken = view.findViewById(R.id.switch_trust_main_token);
        switchTaskIsland = view.findViewById(R.id.switch_task_island);
        switchLegacyPlans = view.findViewById(R.id.switch_legacy_plans);
        switchRawInputConsent = view.findViewById(R.id.switch_raw_input_consent);
        btnRevokeAllTrust = view.findViewById(R.id.btn_revoke_all_trust);
        llWhitelist = view.findViewById(R.id.ll_whitelist_apps);
        tvWhitelistEmpty = view.findViewById(R.id.tv_whitelist_empty);
        btnWhitelistAdd = view.findViewById(R.id.btn_whitelist_add);
        btnWhitelistClear = view.findViewById(R.id.btn_whitelist_clear);
        btnWhitelistAdd.setOnClickListener(v -> showWhitelistAppPicker());
        btnWhitelistClear.setOnClickListener(v -> confirmClearWhitelist());
        llCallerTokens = view.findViewById(R.id.ll_caller_tokens);
        tvCallerTokensEmpty = view.findViewById(R.id.tv_caller_tokens_empty);
        btnCallerTokenAdd = view.findViewById(R.id.btn_caller_token_add);
        btnCallerTokenAdd.setOnClickListener(v -> showCreateCallerTokenDialog());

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
        switchTrustMainToken.setChecked(McpConfig.isTrustMainToken(requireContext()));
        switchTrustMainToken.setOnCheckedChangeListener((buttonView, checked) -> {
            McpConfig.setTrustMainToken(requireContext(), checked);
            if (!checked) {
                // 关闭主令牌信任时一并清掉已记住的会话信任，立即生效
                com.shizuku.toolbox.agent.CallerContext.clearSessionTrust(
                        com.shizuku.toolbox.agent.CallerContext.Caller.main(false));
            }
            toast(checked
                    ? "默认令牌已信任：计划动作与直接动作工具免逐动作确认（立即生效）"
                    : "默认令牌已改回未信任：计划动作与直接动作工具需逐动作确认（立即生效）");
        });

        switchTaskIsland.setChecked(McpConfig.isTaskIslandEnabled(requireContext()));
        switchTaskIsland.setOnCheckedChangeListener((buttonView, checked) -> {
            McpConfig.setTaskIslandEnabled(requireContext(), checked);
            if (!checked) {
                com.shizuku.toolbox.service.TaskIsland.dismiss();
            }
            boolean overlayOk = Settings.canDrawOverlays(requireContext());
            if (checked && !overlayOk) {
                toast("已开启灵动岛任务胶囊，但尚未授予悬浮窗权限，授权后生效");
            } else {
                toast(checked
                        ? "灵动岛任务胶囊已开启：任务执行时顶部显示进度/确认/结果"
                        : "灵动岛任务胶囊已关闭");
            }
        });

        switchLegacyPlans.setChecked(McpConfig.isLegacyPlanAllowed(requireContext()));
        switchLegacyPlans.setOnCheckedChangeListener((buttonView, checked) -> {
            McpConfig.setLegacyPlanAllowed(requireContext(), checked);
            toast(checked
                    ? "已允许旧协议计划（仅低风险动作；中高风险仍拒绝或需手机确认）"
                    : "已关闭旧协议计划：缺少 based_on_state_version 的计划一律拒绝");
        });

        switchRawInputConsent.setChecked(
                com.shizuku.toolbox.agent.PrivacyConsent.isRawInputAllowed(requireContext(),
                        com.shizuku.toolbox.agent.PrivacyConsent.SCOPE_TRAJECTORY_INPUT_RAW));
        switchRawInputConsent.setOnCheckedChangeListener((buttonView, checked) -> {
            boolean written = com.shizuku.toolbox.agent.PrivacyConsent.setRawInputConsent(
                    requireContext(), checked,
                    com.shizuku.toolbox.agent.PrivacyConsent.SCOPE_TRAJECTORY_INPUT_RAW,
                    24L * 3600 * 1000);
            if (checked && !written) {
                toast("授权范围无效，已拒绝（未写入任何授权）");
                return;
            }
            toast(checked
                    ? "已授权 24 小时内轨迹可保存输入原文（仅 trajectory.input_text.raw 范围，到期自动恢复脱敏）"
                    : "已关闭：轨迹/审计/Trace 一律脱敏");
        });

        btnRevokeAllTrust.setOnClickListener(v -> {
            com.shizuku.toolbox.agent.CallerContext.clearAllSessionTrust();
            com.shizuku.toolbox.agent.PlanApproval.revokeAll();
            com.shizuku.toolbox.agent.ActionGrants.revokeAll();
            com.shizuku.toolbox.agent.AgentConfirmation.cancelAll();
            com.shizuku.toolbox.agent.AgentPolicy.clear(requireContext());
            refreshWhitelist();
            toast("已撤销全部会话信任、动作授权、待确认项与信任应用白名单");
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
        refreshWhitelist();
        refreshCallerTokens();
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
        switchTrustMainToken.setChecked(McpConfig.isTrustMainToken(ctx));
        switchTaskIsland.setChecked(McpConfig.isTaskIslandEnabled(ctx));
        switchLegacyPlans.setChecked(McpConfig.isLegacyPlanAllowed(ctx));
        switchRawInputConsent.setChecked(
                com.shizuku.toolbox.agent.PrivacyConsent.isRawInputAllowed(ctx,
                        com.shizuku.toolbox.agent.PrivacyConsent.SCOPE_TRAJECTORY_INPUT_RAW));
        refreshWhitelist();
        refreshCallerTokens();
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

    // ------------------------------------------------------------ 信任应用白名单

    /** 刷新白名单列表：逐条显示应用名 + 包名 + 移除按钮 */
    private void refreshWhitelist() {
        if (getView() == null || !isAdded() || llWhitelist == null) {
            return;
        }
        Context ctx = requireContext();
        llWhitelist.removeAllViews();
        List<String> list = AgentPolicy.list(ctx);
        tvWhitelistEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        PackageManager pm = ctx.getPackageManager();
        LayoutInflater inf = LayoutInflater.from(ctx);
        for (String pkg : list) {
            View row = inf.inflate(R.layout.item_whitelist_app, llWhitelist, false);
            TextView tvLabel = row.findViewById(R.id.tv_wl_label);
            TextView tvPkg = row.findViewById(R.id.tv_wl_pkg);
            MaterialButton btnRemove = row.findViewById(R.id.btn_wl_remove);
            String label = "";
            try {
                ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                CharSequence cs = ai.loadLabel(pm);
                label = cs == null ? "" : cs.toString();
            } catch (Throwable ignored) {
            }
            tvLabel.setText(label.isEmpty() ? "未安装 / 未知应用" : label);
            tvPkg.setText(pkg);
            btnRemove.setOnClickListener(v -> removeWhitelistPackage(pkg));
            llWhitelist.addView(row);
        }
    }

    /** 选择要加入白名单的应用（已安装可启动应用，多选） */
    private void showWhitelistAppPicker() {
        if (!isAdded()) {
            return;
        }
        final List<WlAppEntry> apps = loadWhitelistApps();
        if (apps.isEmpty()) {
            toast("没有找到可启动的应用，可改用手动输入包名");
            showManualPackageDialog();
            return;
        }
        final boolean[] checked = new boolean[apps.size()];
        final Context ctx = requireContext();
        final LayoutInflater inf = LayoutInflater.from(ctx);
        android.widget.BaseAdapter adapter = new android.widget.BaseAdapter() {
            @Override
            public int getCount() {
                return apps.size();
            }

            @Override
            public Object getItem(int position) {
                return apps.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                View row = convertView != null ? convertView
                        : inf.inflate(R.layout.item_whitelist_pick, parent, false);
                WlAppEntry e = apps.get(position);
                TextView tvLabel = row.findViewById(R.id.tv_wl_pick_label);
                TextView tvPkg = row.findViewById(R.id.tv_wl_pick_pkg);
                android.widget.CheckBox cb = row.findViewById(R.id.cb_wl_pick);
                tvLabel.setText(e.label);
                tvPkg.setText(e.pkg);
                cb.setChecked(checked[position]);
                row.setOnClickListener(v -> {
                    checked[position] = !checked[position];
                    notifyDataSetChanged();
                });
                return row;
            }
        };
        new MaterialAlertDialogBuilder(ctx)
                .setTitle("选择信任应用（可多选）")
                .setAdapter(adapter, null)
                .setPositiveButton("添加所选", (d, w) -> {
                    List<String> sel = new ArrayList<>();
                    for (int i = 0; i < apps.size(); i++) {
                        if (checked[i]) {
                            sel.add(apps.get(i).pkg);
                        }
                    }
                    if (sel.isEmpty()) {
                        toast("未选择应用");
                        return;
                    }
                    addWhitelistPackages(sel);
                })
                .setNeutralButton("手动输入包名", (d, w) -> showManualPackageDialog())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 手动输入包名（系统应用或没有启动图标的应用） */
    private void showManualPackageDialog() {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        final EditText et = new EditText(ctx);
        et.setHint("应用包名，如 com.android.settings");
        et.setSingleLine(true);
        et.setTextColor(ContextCompat.getColor(ctx, R.color.onSurface));
        et.setHintTextColor(ContextCompat.getColor(ctx, R.color.onSurfaceVariant));
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout box = new FrameLayout(ctx);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(et);
        new MaterialAlertDialogBuilder(ctx)
                .setTitle("手动输入包名")
                .setView(box)
                .setPositiveButton("添加", (d, w) -> {
                    String pkg = et.getText().toString().trim();
                    if (pkg.isEmpty()) {
                        toast("请输入应用包名");
                        return;
                    }
                    addWhitelistPackages(Collections.singletonList(pkg));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void addWhitelistPackages(List<String> pkgs) {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        List<String> invalid = new ArrayList<>();
        for (String p : pkgs) {
            if (!AgentPolicy.isValidPackage(p)) {
                invalid.add(p);
            }
        }
        List<String> added = AgentPolicy.add(ctx, pkgs);
        if (!added.isEmpty()) {
            writeWhitelistAudit(ctx, "add", added, invalid);
            toast("已加入信任白名单：" + added.size() + " 个应用");
        } else if (!invalid.isEmpty()) {
            toast("包名格式不正确：" + invalid);
        } else {
            toast("所选应用已在白名单中");
        }
        refreshWhitelist();
    }

    private void removeWhitelistPackage(String pkg) {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        List<String> removed = AgentPolicy.remove(ctx, Collections.singletonList(pkg));
        if (!removed.isEmpty()) {
            writeWhitelistAudit(ctx, "remove", removed, Collections.emptyList());
            toast("已移出信任白名单：" + pkg);
        }
        refreshWhitelist();
    }

    private void confirmClearWhitelist() {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        List<String> current = AgentPolicy.list(ctx);
        if (current.isEmpty()) {
            toast("白名单为空");
            return;
        }
        new MaterialAlertDialogBuilder(ctx)
                .setTitle("清空信任白名单")
                .setMessage("将移除全部 " + current.size() + " 个信任应用，之后所有应用的高风险动作都需要逐动作确认。")
                .setPositiveButton("清空", (d, w) -> {
                    List<String> removed = AgentPolicy.list(requireContext());
                    AgentPolicy.clear(requireContext());
                    writeWhitelistAudit(requireContext(), "clear", removed, Collections.emptyList());
                    toast("已清空信任白名单");
                    refreshWhitelist();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private static void writeWhitelistAudit(Context ctx, String action, List<String> changed,
                                            List<String> invalid) {
        try {
            JSONObject o = new JSONObject()
                    .put("action", action)
                    .put("source", "app_ui")
                    .put("trusted_packages", new JSONArray(AgentPolicy.list(ctx)));
            if ("add".equals(action)) {
                o.put("added", new JSONArray(changed));
                o.put("invalid", new JSONArray(invalid));
            } else {
                o.put("removed", new JSONArray(changed));
            }
            AuditLog.write("policy_whitelist_change", o);
        } catch (Throwable ignored) {
        }
    }

    private static final class WlAppEntry {
        String label;
        String pkg;
    }

    /** 已安装的可启动应用（按包名去重、按名称排序） */
    private List<WlAppEntry> loadWhitelistApps() {
        List<WlAppEntry> result = new ArrayList<>();
        try {
            Context ctx = requireContext();
            PackageManager pm = ctx.getPackageManager();
            Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> ris = pm.queryIntentActivities(launcher, 0);
            Set<String> seen = new HashSet<>();
            for (ResolveInfo ri : ris) {
                if (ri.activityInfo == null) {
                    continue;
                }
                String pkg = ri.activityInfo.packageName;
                if (!seen.add(pkg)) {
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
                WlAppEntry e = new WlAppEntry();
                e.label = ai.loadLabel(pm).toString();
                e.pkg = pkg;
                result.add(e);
            }
            final Collator collator = Collator.getInstance(Locale.CHINA);
            Collections.sort(result, (a, b) -> collator.compare(a.label, b.label));
        } catch (Throwable ignored) {
        }
        return result;
    }

    // ------------------------------------------------------------ 调用方令牌（按模型区分权限）

    /** 刷新调用方令牌列表：名称 + 信任开关 + 令牌 + 复制/删除 */
    private void refreshCallerTokens() {
        if (getView() == null || !isAdded() || llCallerTokens == null) {
            return;
        }
        Context ctx = requireContext();
        llCallerTokens.removeAllViews();
        List<CallerTokens.Entry> list = CallerTokens.list(ctx);
        tvCallerTokensEmpty.setVisibility(list.isEmpty() ? View.VISIBLE : View.GONE);
        LayoutInflater inf = LayoutInflater.from(ctx);
        for (CallerTokens.Entry e : list) {
            View row = inf.inflate(R.layout.item_caller_token, llCallerTokens, false);
            TextView tvName = row.findViewById(R.id.tv_ct_name);
            TextView tvState = row.findViewById(R.id.tv_ct_state);
            TextView tvToken = row.findViewById(R.id.tv_ct_token);
            MaterialSwitch sw = row.findViewById(R.id.sw_ct_trust);
            MaterialButton btnCopy = row.findViewById(R.id.btn_ct_copy);
            MaterialButton btnDelete = row.findViewById(R.id.btn_ct_delete);
            tvName.setText(e.name);
            tvToken.setText(e.token);
            sw.setChecked(e.trusted);
            applyCallerState(tvState, e.trusted);
            sw.setOnCheckedChangeListener((buttonView, checked) -> {
                if (e.trusted == checked) {
                    return;
                }
                if (CallerTokens.setTrusted(ctx, e.id, checked)) {
                    e.trusted = checked;
                    applyCallerState(tvState, checked);
                    writeCallerTokenAudit(ctx, checked ? "trust_on" : "trust_off", e, null);
                    toast(checked
                            ? "「" + e.name + "」已设为信任：高风险动作免逐动作确认，直接动作工具直接执行"
                            : "「" + e.name + "」已设为不信任：计划内非只读动作与直接动作工具都需逐动作确认");
                }
            });
            btnCopy.setOnClickListener(v -> copyToClipboard("调用方令牌「" + e.name + "」", e.token));
            btnDelete.setOnClickListener(v -> confirmDeleteCallerToken(e));
            llCallerTokens.addView(row);
        }
    }

    private static void applyCallerState(TextView tv, boolean trusted) {
        tv.setText(trusted
                ? "已信任：高风险动作与直接动作工具免逐动作确认（原风险等级仍记录审计）"
                : "未信任：计划内非只读动作及直接动作工具均需逐动作确认");
        tv.setTextColor(ContextCompat.getColor(tv.getContext(),
                trusted ? R.color.success : R.color.onSurfaceVariant));
    }

    /** 新建调用方令牌：名称 + 「信任（免逐动作确认）」开关 */
    private void showCreateCallerTokenDialog() {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        LinearLayout box = new LinearLayout(ctx);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        final EditText et = new EditText(ctx);
        et.setHint("调用方名称，如 模型A");
        et.setSingleLine(true);
        et.setTextColor(ContextCompat.getColor(ctx, R.color.onSurface));
        et.setHintTextColor(ContextCompat.getColor(ctx, R.color.onSurfaceVariant));
        box.addView(et);
        final MaterialSwitch sw = new MaterialSwitch(ctx);
        sw.setText("信任：计划内动作与直接动作工具免逐动作确认");
        sw.setTextColor(ContextCompat.getColor(ctx, R.color.onSurface));
        sw.setTextSize(13);
        sw.setChecked(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Math.round(8 * getResources().getDisplayMetrics().density);
        box.addView(sw, lp);
        new MaterialAlertDialogBuilder(ctx)
                .setTitle("新建调用方令牌")
                .setView(box)
                .setPositiveButton("创建", (d, w) -> {
                    CallerTokens.Entry e = CallerTokens.create(ctx,
                            et.getText().toString().trim(), sw.isChecked());
                    writeCallerTokenAudit(ctx, "create", e, null);
                    refreshCallerTokens();
                    showCallerTokenCreated(e);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 创建成功后展示完整令牌，方便直接复制到对应客户端的 MCP 配置 */
    private void showCallerTokenCreated(CallerTokens.Entry e) {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        TextView tv = new TextView(ctx);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(13);
        tv.setTextIsSelectable(true);
        tv.setTextColor(ContextCompat.getColor(ctx, R.color.onSurface));
        tv.setText("名称：" + e.name + "\n"
                + (e.trusted ? "权限：已信任（动作免逐动作确认）\n" : "权限：未信任（计划内非只读动作与直接动作工具均需逐动作确认）\n")
                + "\n令牌：\n" + e.token
                + "\n\n把该令牌填到「" + e.name + "」对应客户端的 MCP 配置里：\n"
                + "Authorization: Bearer " + e.token);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout box = new FrameLayout(ctx);
        box.setPadding(pad, pad / 2, pad, 0);
        box.addView(tv);
        new MaterialAlertDialogBuilder(ctx)
                .setTitle("已创建调用方令牌")
                .setView(box)
                .setPositiveButton("复制令牌", (d, w) -> copyToClipboard("调用方令牌「" + e.name + "」", e.token))
                .setNegativeButton("关闭", null)
                .show();
    }

    private void confirmDeleteCallerToken(CallerTokens.Entry e) {
        if (!isAdded()) {
            return;
        }
        Context ctx = requireContext();
        new MaterialAlertDialogBuilder(ctx)
                .setTitle("删除调用方令牌")
                .setMessage("删除「" + e.name + "」后，使用该令牌的客户端会立即被拒绝（401），且无法恢复。")
                .setPositiveButton("删除", (d, w) -> {
                    if (CallerTokens.delete(requireContext(), e.id)) {
                        writeCallerTokenAudit(requireContext(), "delete", e, null);
                        toast("已删除调用方令牌「" + e.name + "」");
                    }
                    refreshCallerTokens();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 审计只记录名称/ID/信任状态，不记录令牌明文 */
    private static void writeCallerTokenAudit(Context ctx, String action, CallerTokens.Entry e,
                                              String detail) {
        try {
            JSONObject o = new JSONObject()
                    .put("action", action)
                    .put("source", "app_ui");
            if (e != null) {
                o.put("id", e.id);
                o.put("name", e.name);
                o.put("trusted", e.trusted);
            }
            if (detail != null) {
                o.put("detail", detail);
            }
            AuditLog.write("caller_token_change", o);
        } catch (Throwable ignored) {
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
