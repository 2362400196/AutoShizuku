package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.content.SharedPreferences;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;

/**
 * MCP 服务配置：端口、访问令牌与局域网地址探测。
 */
public final class McpConfig {

    private static final String PREFS = "mcp_config";
    private static final String KEY_PORT = "port";
    private static final String KEY_TOKEN = "token";

    // 默认目标屏（AI/MCP 工具未传 display 时）
    private static final String KEY_DEFAULT_DISPLAY = "default_display";

    // 主访问令牌（默认令牌）是否按受信任调用方处理（默认 true：免逐动作确认）
    private static final String KEY_TRUST_MAIN_TOKEN = "trust_main_token";

    // 任务「灵动岛」顶部胶囊（执行中/等待确认/结果实时悬浮显示）
    private static final String KEY_TASK_ISLAND = "task_island_enabled";

    // 旧协议兼容：允许缺失 based_on_state_version 的计划执行（仅低风险动作；默认关闭）
    private static final String KEY_ALLOW_LEGACY_PLANS = "allow_legacy_plans";

    // 云端中继
    private static final String KEY_RELAY_ENABLED = "relay_enabled";
    private static final String KEY_RELAY_URL = "relay_url";
    private static final String KEY_RELAY_TOKEN = "relay_token";
    private static final String KEY_DEVICE_ID = "relay_device_id";

    public static final int DEFAULT_PORT = 8765;
    public static final int MIN_PORT = 1024;
    public static final int MAX_PORT = 65535;

    private McpConfig() {
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext()
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int getPort(Context context) {
        int port = prefs(context).getInt(KEY_PORT, DEFAULT_PORT);
        if (port < MIN_PORT || port > MAX_PORT) {
            return DEFAULT_PORT;
        }
        return port;
    }

    public static void setPort(Context context, int port) {
        prefs(context).edit().putInt(KEY_PORT, port).apply();
    }

    /** 访问令牌；首次读取时自动生成并保存。返回空字符串表示不校验令牌。 */
    public static String getToken(Context context) {
        SharedPreferences p = prefs(context);
        String token = p.getString(KEY_TOKEN, null);
        if (token == null) {
            token = generateToken();
            p.edit().putString(KEY_TOKEN, token).apply();
        }
        return token;
    }

    public static void setToken(Context context, String token) {
        prefs(context).edit().putString(KEY_TOKEN, token == null ? "" : token.trim()).apply();
    }

    public static String generateToken() {
        byte[] bytes = new byte[8];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    // ------------------------------------------------------------ 默认目标屏

    /** AI/MCP 未传 display 时的默认目标屏：true=虚拟屏，false=主屏（默认）。虚拟屏未开启时自动回落主屏。 */
    public static boolean isDefaultVirtualDisplay(Context context) {
        return prefs(context).getBoolean(KEY_DEFAULT_DISPLAY, false);
    }

    public static void setDefaultVirtualDisplay(Context context, boolean virtual) {
        prefs(context).edit().putBoolean(KEY_DEFAULT_DISPLAY, virtual).apply();
    }

    // ------------------------------------------------------------ 默认令牌信任

    /**
     * 主访问令牌（默认令牌）是否视为受信任调用方：默认 true。
     * 开启时通过主令牌发起的请求免逐动作确认（与受信任调用方令牌一致），
     * 关闭后主令牌按未受信任处理：计划内除只读/启动/返回外的动作逐动作确认，直接动作工具弹手机确认。
     */
    public static boolean isTrustMainToken(Context context) {
        return prefs(context).getBoolean(KEY_TRUST_MAIN_TOKEN, true);
    }

    public static void setTrustMainToken(Context context, boolean trusted) {
        prefs(context).edit().putBoolean(KEY_TRUST_MAIN_TOKEN, trusted).apply();
    }

    // ------------------------------------------------------------ 任务灵动岛

    /**
     * 任务「灵动岛」顶部胶囊：默认开启（需悬浮窗权限）。
     * 开启后任务执行期间在屏幕顶部中央显示黑色胶囊：执行步数/当前动作、等待确认、完成/失败结果；
     * 胶囊带 FLAG_SECURE，不进入系统截屏、屏幕 OCR 与投屏画面。
     */
    public static boolean isTaskIslandEnabled(Context context) {
        return prefs(context).getBoolean(KEY_TASK_ISLAND, true);
    }

    public static void setTaskIslandEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_TASK_ISLAND, enabled).apply();
    }

    // ------------------------------------------------------------ 旧协议兼容（默认关闭）

    /**
     * 是否允许缺失 based_on_state_version 的旧版计划：默认 false。
     * 即使开启也只允许低风险动作（launch_app / 只读 / press_back 等），中高风险动作仍要求
     * 新协议显式绑定 state_version；此开关只能由设备端设置修改，模型参数不能打开。
     */
    public static boolean isLegacyPlanAllowed(Context context) {
        return prefs(context).getBoolean(KEY_ALLOW_LEGACY_PLANS, false);
    }

    public static void setLegacyPlanAllowed(Context context, boolean allowed) {
        prefs(context).edit().putBoolean(KEY_ALLOW_LEGACY_PLANS, allowed).apply();
    }

    // ------------------------------------------------------------ 云端中继

    /** 云端中继是否启用 */
    public static boolean isRelayEnabled(Context context) {
        return prefs(context).getBoolean(KEY_RELAY_ENABLED, false);
    }

    public static void setRelayEnabled(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_RELAY_ENABLED, enabled).apply();
    }

    /** 中继服务器地址，如 http://64.90.1.52:8765 */
    public static String getRelayUrl(Context context) {
        return prefs(context).getString(KEY_RELAY_URL, "");
    }

    public static void setRelayUrl(Context context, String url) {
        prefs(context).edit().putString(KEY_RELAY_URL, url == null ? "" : url.trim()).apply();
    }

    /** 中继注册密钥（与服务器 RELAY_TOKEN 一致） */
    public static String getRelayToken(Context context) {
        return prefs(context).getString(KEY_RELAY_TOKEN, "");
    }

    public static void setRelayToken(Context context, String token) {
        prefs(context).edit().putString(KEY_RELAY_TOKEN, token == null ? "" : token.trim()).apply();
    }

    /** 本机在中继上的设备 ID（默认 default；多台手机可各自配置不同 ID） */
    public static String getDeviceId(Context context) {
        return prefs(context).getString(KEY_DEVICE_ID, "default");
    }

    public static void setDeviceId(Context context, String id) {
        String v = id == null ? "" : id.trim();
        prefs(context).edit().putString(KEY_DEVICE_ID, v.isEmpty() ? "default" : v).apply();
    }

    /**
     * 本机可用的局域网 IPv4 地址，Wi-Fi / 热点 / 以太网优先，其余接口排后。
     */
    public static List<String> localIps() {
        List<String> preferred = new ArrayList<>();
        List<String> others = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            if (nis != null) {
                for (NetworkInterface ni : Collections.list(nis)) {
                    if (!ni.isUp() || ni.isLoopback()) {
                        continue;
                    }
                    String name = ni.getName() == null ? "" : ni.getName().toLowerCase(Locale.US);
                    boolean lan = name.startsWith("wlan") || name.startsWith("eth")
                            || name.startsWith("ap") || name.startsWith("swlan")
                            || name.startsWith("softap") || name.startsWith("p2p");
                    for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                        if (!(addr instanceof Inet4Address)
                                || addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                            continue;
                        }
                        String ip = addr.getHostAddress();
                        if (ip == null || ip.startsWith("127.") || ip.isEmpty()) {
                            continue;
                        }
                        if (lan) {
                            if (!preferred.contains(ip)) {
                                preferred.add(ip);
                            }
                        } else if (!others.contains(ip)) {
                            others.add(ip);
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        List<String> result = new ArrayList<>(preferred);
        for (String ip : others) {
            if (!result.contains(ip)) {
                result.add(ip);
            }
        }
        return result;
    }

    public static String primaryIp() {
        List<String> ips = localIps();
        return ips.isEmpty() ? null : ips.get(0);
    }
}
