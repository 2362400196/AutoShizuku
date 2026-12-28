package com.shizuku.toolbox.agent;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 虚拟屏独立事件源（APERT Runtime P1）：
 * 虚拟屏没有无障碍控件树，主屏的 UiTreeService.stateEpoch 与虚拟屏状态无关，
 * 两者绝不能混用同一个等待源。本类为每个虚拟屏 displayId 维护独立的状态版本：
 * - 生命周期事件：VirtualDisplay 创建 / 销毁 / 宿主断开（由 ShellManager 宿主连接状态驱动）；
 * - 帧到达事件：VdHost 帧消费线程在监听到虚拟屏有新帧时主动推送
 *   EVENT FRAME <displayId> <seq>（协议 VDHOST/2，需 WATCH 订阅；见 ShellManager/VdHost）；
 * - 推送能力：宿主协议 >= 2 时 pushCapable=true（事件驱动等待）；
 *   旧宿主（VDHOST/1）或尚未确认能力时 pushCapable=false，EventWaiter 会自动走
 *   有上限低频兜底并在结果/指标中标记 degraded_wait=true；
 * - 监听者订阅/退订通过 WatchHook 通知 ShellManager 发送 WATCH 1/0，
 *   避免无等待者时宿主持续推送帧事件占满 socket 缓冲。
 *
 * 纯 Java，可 JVM 单测。
 */
public final class VirtualDisplayEventSource implements EventWaiter.EventSource {

    public static final int EVENT_FRAME = 1;
    public static final int EVENT_STATE_CHANGED = 2;

    /** 订阅者增减钩子：ShellManager 注入，用于向宿主发送 WATCH 1/0 */
    public interface WatchHook {
        void onWatchChanged(boolean watching);
    }

    private static final ConcurrentHashMap<Integer, VirtualDisplayEventSource> SOURCES =
            new ConcurrentHashMap<>();
    private static final AtomicInteger TOTAL_LISTENERS = new AtomicInteger();
    private static volatile WatchHook watchHook;

    private final int displayId;
    private final AtomicLong version = new AtomicLong();
    private final CopyOnWriteArrayList<EventWaiter.Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<Runnable> availabilityListeners = new CopyOnWriteArrayList<>();
    private volatile boolean available;
    private volatile boolean pushCapable;
    private volatile long lastFrameSeq;

    private VirtualDisplayEventSource(int displayId) {
        this.displayId = displayId;
    }

    public static VirtualDisplayEventSource forDisplay(int displayId) {
        int id = Math.max(1, displayId);
        VirtualDisplayEventSource s = SOURCES.get(id);
        if (s == null) {
            VirtualDisplayEventSource created = new VirtualDisplayEventSource(id);
            VirtualDisplayEventSource prev = SOURCES.putIfAbsent(id, created);
            s = prev != null ? prev : created;
        }
        return s;
    }

    public int displayId() {
        return displayId;
    }

    /** 宿主/虚拟屏生命周期变化：active=虚拟屏是否存在，push=宿主是否支持事件推送 */
    public static void onDisplayState(int displayId, boolean active, boolean push) {
        if (displayId <= 0) {
            return;
        }
        forDisplay(displayId).updateState(active, active && push);
    }

    /** 宿主断连 / 进程退出：所有虚拟屏事件源立即变为不可用并唤醒等待者 */
    public static void onHostUnavailable() {
        for (VirtualDisplayEventSource s : SOURCES.values()) {
            s.updateState(false, false);
        }
    }

    /** 虚拟屏新帧到达（VdHost 推送） */
    public static void onFrame(int displayId, long seq) {
        if (displayId <= 0) {
            return;
        }
        VirtualDisplayEventSource s = forDisplay(displayId);
        if (seq > 0) {
            s.lastFrameSeq = seq;
        }
        boolean wasAvailable = s.available;
        s.available = true;
        long v = s.version.incrementAndGet();
        if (!wasAvailable) {
            s.notifyAvailability();
        }
        s.notifyListeners(EVENT_FRAME, v);
    }

    private synchronized void updateState(boolean active, boolean pushCapableNow) {
        boolean availableChanged = available != active;
        boolean pushChanged = pushCapable != pushCapableNow;
        available = active;
        pushCapable = active && pushCapableNow;
        if (availableChanged || pushChanged) {
            version.incrementAndGet();
            if (availableChanged) {
                notifyAvailability();
            }
            if (active) {
                notifyListeners(EVENT_STATE_CHANGED, version.get());
            }
        }
    }

    private void notifyAvailability() {
        for (Runnable r : availabilityListeners) {
            try {
                r.run();
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyListeners(int eventType, long version) {
        for (EventWaiter.Listener l : listeners) {
            try {
                l.onEvent(eventType, version);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public long currentVersion() {
        return version.get();
    }

    @Override
    public boolean isAvailable() {
        return available;
    }

    @Override
    public boolean pushCapable() {
        return pushCapable;
    }

    @Override
    public boolean supportsAvailabilityEvents() {
        return true;
    }

    @Override
    public void register(EventWaiter.Listener listener) {
        if (listener == null) {
            return;
        }
        if (listeners.addIfAbsent(listener)) {
            if (TOTAL_LISTENERS.incrementAndGet() == 1) {
                notifyWatch(true);
            }
        }
    }

    @Override
    public void unregister(EventWaiter.Listener listener) {
        if (listener == null) {
            return;
        }
        if (listeners.remove(listener)) {
            if (TOTAL_LISTENERS.decrementAndGet() == 0) {
                notifyWatch(false);
            }
        }
    }

    @Override
    public void addAvailabilityListener(Runnable listener) {
        if (listener != null) {
            availabilityListeners.addIfAbsent(listener);
        }
    }

    @Override
    public void removeAvailabilityListener(Runnable listener) {
        if (listener != null) {
            availabilityListeners.remove(listener);
        }
    }

    private static void notifyWatch(boolean watching) {
        WatchHook h = watchHook;
        if (h != null) {
            try {
                h.onWatchChanged(watching);
            } catch (Throwable ignored) {
            }
        }
    }

    /** ShellManager 注入宿主订阅钩子（全局唯一） */
    public static void setWatchHook(WatchHook hook) {
        watchHook = hook;
    }

    /** 连接宿主后恢复订阅（存在等待者时） */
    public static boolean hasActiveListeners() {
        return TOTAL_LISTENERS.get() > 0;
    }

    // ------------------------------------------------------------ 测试辅助

    public int listenerCount() {
        return listeners.size();
    }

    public int availabilityListenerCount() {
        return availabilityListeners.size();
    }

    public long lastFrameSeq() {
        return lastFrameSeq;
    }

    public static void resetForTest() {
        for (VirtualDisplayEventSource s : SOURCES.values()) {
            s.listeners.clear();
            s.availabilityListeners.clear();
            s.available = false;
            s.pushCapable = false;
            s.version.set(0);
            s.lastFrameSeq = 0;
        }
        SOURCES.clear();
        TOTAL_LISTENERS.set(0);
        watchHook = null;
    }

    public static void setWatchHookForTest(WatchHook hook) {
        watchHook = hook;
    }
}
