package com.shizuku.toolbox;

/**
 * 基于 UserService 的输入注入封装。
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
}
