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
            } catch (Throwable ignored) {
            }
            MAIN.postDelayed(this, SELF_HEAL_INTERVAL_MS);
        }
    };

    public static boolean isConnected() {
        return instance != null;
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
            String me = context.getPackageName() + "/" + UiTreeService.class.getName();
            return enabled.contains(me);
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

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        // 自愈：无障碍一旦连上就确保 MCP 服务在运行，并启动周期性自愈循环
        try {
            McpServerService.start(this);
        } catch (Throwable ignored) {
        }
        MAIN.removeCallbacks(selfHealLoop);
        MAIN.postDelayed(selfHealLoop, SELF_HEAL_INTERVAL_MS);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // 不需要监听事件，只按需主动读树
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        MAIN.removeCallbacks(selfHealLoop);
        return super.onUnbind(intent);
    }
}
