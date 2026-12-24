package com.shizuku.toolbox.record;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.shizuku.toolbox.ShellManager;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 触摸动作录制器。
 *
 * 原理：通过 Shizuku shell 身份运行 `getevent` 读取触摸屏设备的事件流（被动监听，
 * 不拦截、不注入用户触摸），把 Linux input 多点触控协议事件还原成手势序列，
 * 输出与 MCP `actions` 工具完全兼容的步骤 JSON（tap / long_press / swipe / wait）。
 *
 * 判定规则（单指手势）：
 * - 按下期间位移 >= 阈值 → swipe（起点→终点，时长 = 按压时长）
 * - 静止且时长 >= 450ms → long_press
 * - 其余 → tap
 * 手势导航的「返回」不会产生 BACK 按键事件，而是屏幕左右边缘的横滑：
 * 识别为边缘横滑（起点距左右边缘 <= 60px、横向主导、快速）→ 直接记录为 back 键步骤，
 * 回放用 keyevent BACK，比原样回放滑动更稳定。
 * 多指同时按下时无法用单指动作还原，该批手势丢弃。
 *
 * 中文文本输入不在录制范围（文本在输入法/剪贴板层面，getevent 无法还原），v1 只录手势。
 */
public final class TouchRecorder {

    private static final String TAG = "TouchRecorder";

    private static final int MOVE_TAP_PX = 24;       // 位移超过该屏幕像素数视为滑动
    private static final int LONG_PRESS_MIN_MS = 450;
    private static final int WAIT_MIN_GAP_MS = 600;  // 手势间隔超过该值插入 wait
    private static final int WAIT_MAX_MS = 8000;
    private static final int MAX_STEPS = 120;

    // 手势导航返回识别：起点距左右边缘不超过该像素、横向快速滑动
    private static final int BACK_EDGE_ZONE_PX = 60;
    private static final int BACK_MIN_DIST_PX = 100;
    private static final int BACK_MAX_MS = 800;

    /** 录制回调；所有方法都在主线程触发 */
    public interface Listener {
        /** 每识别出一个手势回调一次，count 为当前手势数 */
        void onGestureCount(int count);

        /** 录制异常终止（getevent 退出 / 设备不支持） */
        void onError(String message, int gestureCount);

        /** 正常停止后回调完整步骤序列 */
        void onFinished(List<JSONObject> steps);
    }

    /** 可录制的系统按键：EV_KEY code 名 → key 步骤的 key 值 */
    private static final Map<String, String> KEY_STEP_NAMES = new HashMap<>();
    static {
        KEY_STEP_NAMES.put("KEY_BACK", "back");
        KEY_STEP_NAMES.put("KEY_HOMEPAGE", "home");
        KEY_STEP_NAMES.put("KEY_HOME", "home");
        KEY_STEP_NAMES.put("KEY_APP_SWITCH", "recents");
        KEY_STEP_NAMES.put("KEY_VOLUMEUP", "volume_up");
        KEY_STEP_NAMES.put("KEY_VOLUMEDOWN", "volume_down");
    }

    // ---------------- 事件解析状态（仅读取线程访问） ----------------

    private static final class Finger {
        float downX = -1, downY = -1;  // 按下点（原始坐标）
        float lastX = -1, lastY = -1;  // 最近坐标
        double downTime;
        boolean hasPos;
    }

    private static final class DeviceState {
        final Map<Integer, Finger> slots = new HashMap<>();
        int currentSlot;
        int activeFingers;
        int maxX = -1;   // 触摸屏坐标上限（探测得到，用于换算屏幕坐标）
        int maxY = -1;
    }

    private static final class TouchDevice {
        final String path;
        final int maxX;
        final int maxY;

        TouchDevice(String path, int maxX, int maxY) {
            this.path = path;
            this.maxX = maxX;
            this.maxY = maxY;
        }
    }

    private final ShellManager shell;
    private final int screenW;
    private final int screenH;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    private ShellManager.StreamHandle streamHandle;
    private volatile boolean running;
    private volatile boolean stopping;

    private int gestureCount;
    private final List<JSONObject> steps = new ArrayList<>();

    private final Map<String, DeviceState> devices = new HashMap<>();
    /** 指定单个设备路径监听时，无前缀行的归属设备 */
    private volatile String defaultDevicePath;
    private double lastLiftTime = -1;

    public TouchRecorder(ShellManager shell, int screenW, int screenH, Listener listener) {
        this.shell = shell;
        this.screenW = screenW;
        this.screenH = screenH;
        this.listener = listener;
    }

    public boolean isRunning() {
        return running;
    }

    public int getGestureCount() {
        return gestureCount;
    }

    /** 启动录制（异步：探测与启动在工作线程进行，结果通过 listener 回调） */
    public void start() {
        if (running) {
            return;
        }
        Thread worker = new Thread(() -> {
            try {
            Log.i(TAG, "start: screen space " + screenW + "x" + screenH
                    + "（须与 input tap 全屏坐标一致）");
            List<TouchDevice> touchDevices = probeTouchDevices();
            // 全局监听：返回/主页/最近任务等按键来自 gpio-keys 等非触摸设备，
            // 只监听触摸屏设备会漏掉系统导航键
            for (TouchDevice d : touchDevices) {
                DeviceState st = new DeviceState();
                st.maxX = d.maxX;
                st.maxY = d.maxY;
                devices.put(d.path, st);
                Log.i(TAG, "touch device: " + d.path + " max " + d.maxX + "x" + d.maxY);
            }
            if (touchDevices.isEmpty()) {
                Log.w(TAG, "no touch device probed, coordinates may be raw");
            }
            final String cmd = "getevent -lt";
            defaultDevicePath = null;
                running = true;
                streamHandle = shell.execStream(cmd, this::onEventLine, error -> {
                    boolean normal = stopping;
                    running = false;
                    if (normal) {
                        listener.onFinished(finish());
                    } else {
                        listener.onError(error == null ? "getevent 异常退出" : error, gestureCount);
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "start failed", t);
                running = false;
                main.post(() -> listener.onError("录制启动失败：" + t.getMessage(), gestureCount));
            }
        }, "touch-recorder");
        worker.setDaemon(true);
        worker.start();
    }

    /** 停止录制；步骤列表通过 onFinished 回调返回 */
    public void stop() {
        stopping = true;
        ShellManager.StreamHandle h = streamHandle;
        if (h != null) {
            h.stop();
        }
    }

    private List<JSONObject> finish() {
        closeActiveGestures(Double.MAX_VALUE);
        return new ArrayList<>(steps);
    }

    // ------------------------------------------------------------ 设备探测

    /** `getevent -il` 找出带 ABS_MT_POSITION_X/Y 的触摸屏设备及其坐标上限 */
    private List<TouchDevice> probeTouchDevices() throws Exception {
        List<TouchDevice> out = new ArrayList<>();
        ShellManager.ExecResult r = shell.execSync("getevent -il", 10);
        if (!r.ok) {
            return out;
        }
        String currentPath = null;
        int maxX = -1;
        int maxY = -1;
        for (String line : r.output.split("\n")) {
            line = line.trim();
            if (line.startsWith("add device")) {
                if (currentPath != null && maxX > 0 && maxY > 0) {
                    out.add(new TouchDevice(currentPath, maxX, maxY));
                }
                currentPath = null;
                maxX = -1;
                maxY = -1;
                int idx = line.indexOf(":");
                if (idx > 0) {
                    currentPath = line.substring(idx + 1).trim();
                }
            } else if (currentPath != null) {
                Matcher mx = Pattern.compile("ABS_MT_POSITION_X.*max (\\d+)").matcher(line);
                if (mx.find()) {
                    maxX = Integer.parseInt(mx.group(1));
                    continue;
                }
                Matcher my = Pattern.compile("ABS_MT_POSITION_Y.*max (\\d+)").matcher(line);
                if (my.find()) {
                    maxY = Integer.parseInt(my.group(1));
                }
            }
        }
        if (currentPath != null && maxX > 0 && maxY > 0) {
            out.add(new TouchDevice(currentPath, maxX, maxY));
        }
        return out;
    }

    // ------------------------------------------------------------ 事件流解析

    // 两种输出格式：
    // 1) getevent -lt（全局监听）：  [ ts] /dev/input/event4: EV_ABS ABS_MT_POSITION_X 0001b968
    // 2) getevent -lt <path>（指定设备）：[ ts] EV_ABS ABS_MT_POSITION_X 0001b968 （无设备前缀）
    private static final Pattern LINE_DEV_P =
            Pattern.compile("^\\[\\s*([0-9.]+)\\]\\s*(\\S+):\\s*(EV_\\S+)\\s+(\\S+)(?:\\s+(\\S+))?");
    private static final Pattern LINE_PLAIN_P =
            Pattern.compile("^\\[\\s*([0-9.]+)\\]\\s*(EV_\\S+)\\s+(\\S+)(?:\\s+(\\S+))?");

    private void onEventLine(String raw) {
        try {
            String line = raw.trim();
            if (line.isEmpty()) {
                return;
            }
            double ts;
            String device;
            String type;
            String code;
            String value;
            Matcher m = LINE_DEV_P.matcher(line);
            if (m.find()) {
                ts = Double.parseDouble(m.group(1));
                device = m.group(2).trim();
                type = m.group(3);
                code = m.group(4);
                value = m.group(5) == null ? "" : m.group(5);
            } else {
                Matcher p = LINE_PLAIN_P.matcher(line);
                if (!p.find()) {
                    return;
                }
                ts = Double.parseDouble(p.group(1));
                device = defaultDevicePath;  // 指定设备路径时行内无前缀
                type = p.group(2);
                code = p.group(3);
                value = p.group(4) == null ? "" : p.group(4);
                if (device == null) {
                    return; // 多设备全局监听时未知的无前缀行
                }
            }
            if (!type.startsWith("EV_")) {
                return;
            }
            DeviceState st = devices.get(device);
            if (st == null) {
                st = new DeviceState();
                devices.put(device, st);
            }

            if ("EV_ABS".equals(type)) {
                switch (code) {
                    case "ABS_MT_SLOT":
                        st.currentSlot = (int) parseHex(value);
                        break;
                    case "ABS_MT_TRACKING_ID": {
                        long id = parseHex(value);
                        if (id == 0xFFFFFFFFL) {
                            Finger f = st.slots.remove(st.currentSlot);
                            if (f != null) {
                                st.activeFingers--;
                                finalizeGesture(st, f, ts);
                            }
                        } else if (!st.slots.containsKey(st.currentSlot)) {
                            Finger f = new Finger();
                            f.downTime = ts;
                            st.slots.put(st.currentSlot, f);
                            st.activeFingers++;
                        }
                        break;
                    }
                    case "ABS_MT_POSITION_X": {
                        Finger f = st.slots.get(st.currentSlot);
                        if (f == null) {
                            // 协议 A：无 tracking id，直接按下
                            f = new Finger();
                            f.downTime = ts;
                            st.slots.put(st.currentSlot, f);
                            st.activeFingers++;
                        }
                        float v = parseHex(value);
                        if (!f.hasPos) {
                            f.downX = v;
                            f.downY = v; // 占位，Y 事件随后到达
                        }
                        f.lastX = v;
                        f.hasPos = true;
                        break;
                    }
                    case "ABS_MT_POSITION_Y": {
                        Finger f = st.slots.get(st.currentSlot);
                        if (f != null) {
                            float v = parseHex(value);
                            if (f.downY == f.downX && f.downX >= 0) {
                                f.downY = v; // 第一个 Y 即按下点 Y
                            }
                            f.lastY = v;
                        }
                        break;
                    }
                    default:
                        break;
                }
            } else if ("EV_KEY".equals(type)) {
                if ("BTN_TOUCH".equals(code) && "UP".equals(value)) {
                    closeActiveGestures(ts);
                } else if ("DOWN".equals(value)) {
                    String keyName = KEY_STEP_NAMES.get(code);
                    if (keyName != null) {
                        addKeyStep(keyName);
                    }
                }
            }
        } catch (Throwable t) {
            Log.v(TAG, "parse line failed: " + raw, t);
        }
    }

    /** 结算当前所有活跃手指（触摸结束时）；multi-touch 手势丢弃 */
    private void closeActiveGestures(double ts) {
        for (DeviceState st : devices.values()) {
            for (Map.Entry<Integer, Finger> e : new ArrayList<>(st.slots.entrySet())) {
                st.slots.remove(e.getKey());
                st.activeFingers--;
                finalizeGesture(st, e.getValue(), ts);
            }
        }
    }

    private void finalizeGesture(DeviceState st, Finger f, double ts) {
        if (!f.hasPos || f.downX < 0) {
            return;
        }
        // 多指同时按下时无法用单指动作还原，丢弃
        if (st.activeFingers > 0) {
            return;
        }
        int durationMs = ts == Double.MAX_VALUE
                ? 300 : (int) Math.max(0, Math.round((ts - f.downTime) * 1000));
        int downX = toScreen(f.downX, st.maxX, screenW);
        int downY = toScreen(f.downY, st.maxY, screenH);
        int lastX = toScreen(f.lastX, st.maxX, screenW);
        int lastY = toScreen(f.lastY, st.maxY, screenH);
        if (downX < 0 || downY < 0) {
            return;
        }

        if (lastLiftTime >= 0 && !steps.isEmpty() && steps.size() < MAX_STEPS) {
            int gap = ts == Double.MAX_VALUE
                    ? 0 : (int) Math.round((f.downTime - lastLiftTime) * 1000);
            if (gap >= WAIT_MIN_GAP_MS) {
                addStep(waitStep(Math.min(gap, WAIT_MAX_MS)));
            }
        }
        if (ts != Double.MAX_VALUE) {
            lastLiftTime = ts;
        }
        if (steps.size() >= MAX_STEPS) {
            return;
        }

        int dist = Math.max(Math.abs(lastX - downX), Math.abs(lastY - downY));
        // 手势导航返回：边缘横滑 → back 键步骤（回放走 keyevent，最可靠）
        if (isBackGesture(downX, downY, lastX, lastY, durationMs)) {
            addKeyStep("back");
            return;
        }
        JSONObject step = new JSONObject();
        try {
            if (dist >= MOVE_TAP_PX) {
                step.put("type", "swipe");
                step.put("x1", downX);
                step.put("y1", downY);
                step.put("x2", lastX);
                step.put("y2", lastY);
                step.put("duration", Math.min(Math.max(durationMs, 50), 5000));
            } else if (durationMs >= LONG_PRESS_MIN_MS) {
                step.put("type", "long_press");
                step.put("x", downX);
                step.put("y", downY);
                step.put("duration", Math.min(Math.max(durationMs, 300), 3000));
            } else {
                step.put("type", "tap");
                step.put("x", downX);
                step.put("y", downY);
            }
        } catch (Exception e) {
            return;
        }
        steps.add(step);
        gestureCount++;
        notifyCount();
    }

    /** 是否为手势导航的返回横滑（屏幕坐标） */
    private boolean isBackGesture(int downX, int downY, int lastX, int lastY, int durationMs) {
        if (durationMs > BACK_MAX_MS) {
            return false;
        }
        int adx = Math.abs(lastX - downX);
        int ady = Math.abs(lastY - downY);
        // 横向主导且位移足够大，排除列表竖向滚动等普通滑动
        if (adx < BACK_MIN_DIST_PX || adx < 3 * ady) {
            return false;
        }
        return downX <= BACK_EDGE_ZONE_PX || downX >= screenW - 1 - BACK_EDGE_ZONE_PX;
    }

    /** 按键步骤（返回/主页/最近任务/音量等） */
    private void addKeyStep(String key) {
        if (steps.size() >= MAX_STEPS) {
            return;
        }
        try {
            steps.add(new JSONObject().put("type", "key").put("key", key));
            gestureCount++;
            notifyCount();
        } catch (Exception ignored) {
        }
    }

    private void addStep(JSONObject step) {
        if (step != null) {
            steps.add(step);
        }
    }

    private void notifyCount() {
        final int c = gestureCount;
        main.post(() -> listener.onGestureCount(c));
    }

    private static JSONObject waitStep(int ms) {
        try {
            return new JSONObject().put("type", "wait").put("ms", ms);
        } catch (Exception e) {
            return null;
        }
    }

    private static long parseHex(String v) {
        if (v == null || v.isEmpty()) {
            return 0;
        }
        try {
            return Long.parseLong(v.trim(), 16);
        } catch (NumberFormatException e) {
            try {
                return Long.parseLong(v.trim());
            } catch (NumberFormatException e2) {
                return 0;
            }
        }
    }

    /** 触摸屏原始坐标 → 屏幕坐标（按探测到的坐标上限等比换算） */
    private int toScreen(float raw, int max, int screen) {
        if (max <= 0) {
            return Math.max(0, Math.min(screen - 1, Math.round(raw)));
        }
        float v = raw * (screen - 1) / max;
        return Math.max(0, Math.min(screen - 1, Math.round(v)));
    }
}
