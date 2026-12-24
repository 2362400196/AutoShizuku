package com.shizuku.toolbox;

/**
 * 基于 ShellManager（远程进程首选 / UserService 备用）的输入注入封装。
 * 实际执行的是 Android 的 input 命令（shell 身份天然拥有 INJECT_EVENTS 权限）。
 */
public final class Automation {

    public static final int KEY_BACK = 4;
    public static final int KEY_HOME = 3;
    public static final int KEY_APP_SWITCH = 187;
    public static final int DEFAULT_SWIPE_MS = 300;

    private Automation() {
    }

    public static void tap(ShellManager shell, int x, int y, ShellManager.Callback callback) {
        shell.exec("input tap " + x + " " + y, 10, callback);
    }

    public static void swipe(ShellManager shell, int x1, int y1, int x2, int y2,
                             int durationMs, ShellManager.Callback callback) {
        int duration = Math.max(50, Math.min(durationMs, 5000));
        shell.exec("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration, 10, callback);
    }

    public static void key(ShellManager shell, int keyCode, ShellManager.Callback callback) {
        shell.exec("input keyevent " + keyCode, 10, callback);
    }

    /** 按键名称 → keyevent code（与 MCP key 工具同名规则）；数字原样接受，未知返回 -1 */
    public static int keyCodeForName(String name) {
        if (name == null || name.isEmpty()) {
            return -1;
        }
        String n = name.trim().toLowerCase(java.util.Locale.US);
        try {
            return Integer.parseInt(n);
        } catch (NumberFormatException ignored) {
        }
        switch (n) {
            case "back": return KEY_BACK;
            case "home": return KEY_HOME;
            case "recents":
            case "app_switch": return KEY_APP_SWITCH;
            case "enter": return 66;
            case "delete": return 67;
            case "menu": return 82;
            case "power": return 26;
            case "volume_up": return 24;
            case "volume_down": return 25;
            case "wakeup": return 224;
            case "escape": return 111;
            case "tab": return 61;
            case "search": return 84;
            case "center": return 23;
            case "dpad_up": return 19;
            case "dpad_down": return 20;
            case "dpad_left": return 21;
            case "dpad_right": return 22;
            default: return -1;
        }
    }
}
