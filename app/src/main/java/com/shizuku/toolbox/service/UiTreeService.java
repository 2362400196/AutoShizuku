package com.shizuku.toolbox.service;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import com.shizuku.toolbox.agent.EventWaiter;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 无障碍服务：让 AutoShizuku 能直接读取任意前台应用的控件树（文本、desc、id、坐标）。
 *
 * 两个作用：
 * 1. ui_dump / find_element 优先走无障碍直读——不需要等待界面“空闲”，
 *    视频类应用一直在播放动画也能毫秒级拿到控件树（uiautomator dump 会等空闲而超时失败）。
 * 2. 保活：无障碍服务由 system_server 长期绑定，进程优先级为前台级，系统不会冻结；
 *    连接成功后周期性自愈：MCP 服务、悬浮球服务掉线时自动拉起，
 *    重启手机或进程被杀后无需手动操作。
 */
public class UiTreeService extends AccessibilityService {

    private static final long SELF_HEAL_INTERVAL_MS = 30_000;

    private static volatile UiTreeService instance;
    /** 窗口/内容变化纪元：每次窗口切换或内容变化 +1，用于感知层缓存失效（Phase 7） */
    private static final java.util.concurrent.atomic.AtomicLong STATE_EPOCH =
            new java.util.concurrent.atomic.AtomicLong(0);
    /**
     * 窗口切换纪元（APERT Runtime P3）：仅 TYPE_WINDOW_STATE_CHANGED 时递增。
     * 感知层用它精确失效「截图/OCR」缓存——内容变化事件只失效语义（控件树）缓存，不重建截图+OCR。
     */
    private static final java.util.concurrent.atomic.AtomicLong WINDOW_STATE_EPOCH =
            new java.util.concurrent.atomic.AtomicLong(0);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final Runnable selfHealLoop = new Runnable() {
        @Override
        public void run() {
            try {
                if (!McpServerService.isRunning()) {
                    McpServerService.start(UiTreeService.this);
                }
                if (AutomationOverlayService.isUserEnabled()
                        && !AutomationOverlayService.isRunning()) {
                    AutomationOverlayService.start(UiTreeService.this);
                }
                // 顺便踢一次无障碍自愈检查（连接稳定时只做轻量状态判断）
                AccessibilityGuard.kick(UiTreeService.this, "self_heal");
            } catch (Throwable ignored) {
            }
            MAIN.postDelayed(this, SELF_HEAL_INTERVAL_MS);
        }
    };

    public static boolean isConnected() {
        return instance != null;
    }

    /**
     * 已连接的无障碍服务实例（未连接返回 null）。供任务灵动岛等无障碍悬浮窗借它的
     * WindowManager 创建 TYPE_ACCESSIBILITY_OVERLAY 窗口——这类窗口能盖在状态栏/挖孔区之上，
     * 普通 TYPE_APPLICATION_OVERLAY 则永远在状态栏下面。
     */
    public static UiTreeService connectedInstance() {
        return instance;
    }

    /** 当前窗口/内容变化纪元（感知层缓存失效依据） */
    public static long stateEpoch() {
        return STATE_EPOCH.get();
    }

    /** 当前窗口切换纪元（只统计 TYPE_WINDOW_STATE_CHANGED；感知层精确失效截图/OCR 缓存依据） */
    public static long windowStateEpoch() {
        return WINDOW_STATE_EPOCH.get();
    }

    /** 进程内事件订阅者（APERT Runtime P1：事件驱动等待，不再靠调用方轮询 epoch） */
    private static final CopyOnWriteArrayList<EventWaiter.Listener> EVENT_LISTENERS =
            new CopyOnWriteArrayList<>();

    /** 可用性变化订阅者（服务连接/断开时主动唤醒等待者，避免等待者靠轮询发现源不可用） */
    private static final CopyOnWriteArrayList<Runnable> AVAILABILITY_LISTENERS =
            new CopyOnWriteArrayList<>();

    /** 事件源适配：版本=STATE_EPOCH，可用性=无障碍是否已连接 */
    private static final EventWaiter.EventSource EVENT_SOURCE = new EventWaiter.EventSource() {
        @Override
        public long currentVersion() {
            return STATE_EPOCH.get();
        }

        @Override
        public boolean isAvailable() {
            return instance != null;
        }

        @Override
        public void register(EventWaiter.Listener listener) {
            if (listener != null) {
                EVENT_LISTENERS.addIfAbsent(listener);
            }
        }

        @Override
        public void unregister(EventWaiter.Listener listener) {
            if (listener != null) {
                EVENT_LISTENERS.remove(listener);
            }
        }

        @Override
        public void addAvailabilityListener(Runnable listener) {
            if (listener != null) {
                AVAILABILITY_LISTENERS.addIfAbsent(listener);
            }
        }

        @Override
        public void removeAvailabilityListener(Runnable listener) {
            if (listener != null) {
                AVAILABILITY_LISTENERS.remove(listener);
            }
        }

        @Override
        public boolean supportsAvailabilityEvents() {
            return true;
        }
    };

    private static void notifyAvailabilityListeners() {
        for (Runnable r : AVAILABILITY_LISTENERS) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    public static EventWaiter.EventSource eventSource() {
        return EVENT_SOURCE;
    }

    public static void addEventListener(EventWaiter.Listener listener) {
        if (listener != null) {
            EVENT_LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeEventListener(EventWaiter.Listener listener) {
        if (listener != null) {
            EVENT_LISTENERS.remove(listener);
        }
    }

    private static void notifyEventListeners(int eventType, long version) {
        for (EventWaiter.Listener l : EVENT_LISTENERS) {
            try {
                l.onEvent(eventType, version);
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 检查无障碍开关里是否已启用本服务（设置里已勾选，但可能尚未完成连接）。
     * 与 isConnected() 区分：isConnected() 表示服务已连上可用；
     * 这里只表示用户在系统设置中开启过。
     */
    public static boolean isAccessibilityEnabled(Context context) {
        if (instance != null) {
            return true;
        }
        try {
            String enabled = Settings.Secure.getString(
                    context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) {
                return false;
            }
            String pkg = context.getPackageName();
            String cls = UiTreeService.class.getName();
            return AccessibilityGuard.containsSelf(enabled, pkg, cls);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 获取当前活动窗口根节点（任何线程可调，内部切主线程等待）。 */
    public static AccessibilityNodeInfo rootOrNull(long timeoutMs) {
        final UiTreeService s = instance;
        if (s == null) {
            return null;
        }
        final AtomicReference<AccessibilityNodeInfo> ref = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            try {
                ref.set(s.getRootInActiveWindow());
            } catch (Throwable ignored) {
            }
            latch.countDown();
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return ref.get();
    }

    /**
     * 描述屏幕坐标 (x, y) 处的最深层控件（pick_element 用）。
     * 返回 JSON：text / desc / className / resourceId / bounds / clickable；无障碍不可用时返回 null。
     */
    public static org.json.JSONObject describeNodeAt(int x, int y, long timeoutMs) {
        AccessibilityNodeInfo root = rootOrNull(timeoutMs);
        if (root == null) {
            return null;
        }
        try {
            AccessibilityNodeInfo best = findDeepest(root, x, y);
            if (best == null) {
                return null;
            }
            android.graphics.Rect r = new android.graphics.Rect();
            best.getBoundsInScreen(r);
            org.json.JSONObject o = new org.json.JSONObject();
            o.put("text", best.getText() == null ? "" : best.getText().toString());
            o.put("desc", best.getContentDescription() == null ? "" : best.getContentDescription().toString());
            CharSequence cls = best.getClassName();
            o.put("className", cls == null ? "" : cls.toString());
            CharSequence viewId = best.getViewIdResourceName() == null ? "" : best.getViewIdResourceName();
            o.put("resourceId", viewId.toString());
            o.put("bounds", new org.json.JSONArray()
                    .put(r.left).put(r.top).put(r.right).put(r.bottom));
            o.put("centerX", r.centerX());
            o.put("centerY", r.centerY());
            o.put("clickable", best.isClickable());
            return o;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 递归找包含该点的最深层可见节点 */
    private static AccessibilityNodeInfo findDeepest(AccessibilityNodeInfo n, int x, int y) {
        AccessibilityNodeInfo best = null;
        int count = n.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo c = n.getChild(i);
            if (c == null) {
                continue;
            }
            android.graphics.Rect r = new android.graphics.Rect();
            c.getBoundsInScreen(r);
            if (r.contains(x, y) && r.width() > 0 && r.height() > 0) {
                AccessibilityNodeInfo deeper = findDeepest(c, x, y);
                best = deeper != null ? deeper : c;
            }
        }
        return best;
    }

    /**
     * 无障碍优先派发：按屏幕坐标找到包含该点的最深节点，沿父链向上找可点击（或可长按）的祖先并执行
     * ACTION_CLICK / ACTION_LONG_CLICK。返回 true 表示无障碍已接受该动作（无需再走 input 坐标注入）；
     * 无障碍未连接、坐标处没有可点击节点或系统拒绝时返回 false，由调用方回退 input tap/swipe。
     */
    public static boolean clickAt(int x, int y, boolean longClick, long timeoutMs) {
        final UiTreeService s = instance;
        if (s == null) {
            return false;
        }
        final java.util.concurrent.atomic.AtomicBoolean ok =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            AccessibilityNodeInfo root = null;
            AccessibilityNodeInfo cur = null;
            try {
                root = s.getRootInActiveWindow();
                if (root == null) {
                    return;
                }
                cur = findDeepest(root, x, y);
                for (int up = 0; cur != null && up < 5; up++) {
                    boolean target = longClick ? cur.isLongClickable() : cur.isClickable();
                    if (!target) {
                        break;
                    }
                    int action = longClick
                            ? AccessibilityNodeInfo.ACTION_LONG_CLICK
                            : AccessibilityNodeInfo.ACTION_CLICK;
                    if (cur.performAction(action)) {
                        ok.set(true);
                        break;
                    }
                    // 当前节点拒绝动作：继续向上找可响应祖先
                    AccessibilityNodeInfo parent = cur.getParent();
                    if (parent == null || parent == root) {
                        break;
                    }
                    try {
                        cur.recycle();
                    } catch (Throwable ignored) {
                    }
                    cur = parent;
                }
            } catch (Throwable ignored) {
            } finally {
                try {
                    if (cur != null && cur != root) cur.recycle();
                } catch (Throwable ignored) {
                }
                try {
                    if (root != null) root.recycle();
                } catch (Throwable ignored) {
                }
                latch.countDown();
            }
        });
        try {
            latch.await(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ok.get();
    }

    /**
     * 读取当前获得输入焦点的控件文本（动作后回读校验用，如 input_text 是否真的写进输入框）。
     * 无障碍未连接、没有焦点输入框或文本为空时返回 null 或 ""；超时返回 null。
     */
    public static String focusedInputText(long timeoutMs) {
        final UiTreeService s = instance;
        if (s == null) {
            return null;
        }
        final AtomicReference<String> out = new AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(() -> {
            AccessibilityNodeInfo root = null;
            AccessibilityNodeInfo focus = null;
            try {
                root = s.getRootInActiveWindow();
                if (root != null) {
                    focus = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
                    if (focus != null) {
                        CharSequence t = focus.getText();
                        if (t == null) {
                            t = focus.getContentDescription();
                        }
                        out.set(t == null ? "" : t.toString());
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                try {
                    if (focus != null) focus.recycle();
                } catch (Throwable ignored) {
                }
                try {
                    if (root != null) root.recycle();
                } catch (Throwable ignored) {
                }
                latch.countDown();
            }
        });
        try {
            latch.await(Math.max(100L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out.get();
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        android.util.Log.i("UiTreeService", "onServiceConnected");
        notifyAvailabilityListeners();
        // 自愈：无障碍一旦连上就确保 MCP 服务在运行，并启动周期性自愈循环
        try {
            McpServerService.start(this);
            AccessibilityGuard.kick(this, "a11y_connected");
        } catch (Throwable ignored) {
        }
        MAIN.removeCallbacks(selfHealLoop);
        MAIN.postDelayed(selfHealLoop, SELF_HEAL_INTERVAL_MS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不逐事件处理，只 bump 纪元让感知层缓存失效，并通知事件订阅者（APERT Runtime P1）
        int type = event == null ? 0 : event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                WINDOW_STATE_EPOCH.incrementAndGet();
            }
            long version = STATE_EPOCH.incrementAndGet();
            notifyEventListeners(type, version);
        }
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        android.util.Log.i("UiTreeService", "onUnbind");
        MAIN.removeCallbacks(selfHealLoop);
        notifyAvailabilityListeners();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        android.util.Log.i("UiTreeService", "onDestroy");
        if (instance == this) {
            instance = null;
            notifyAvailabilityListeners();
        }
        super.onDestroy();
    }
}
