package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 统一事件等待器（APERT Runtime P1）：
 * - 事件只表示「状态可能变化，需要重新检查」，是否满足一律由调用方传入的 WaitCondition 判定；
 * - 先注册监听 + 读版本基线（版本可能变化后再求值一次），避免「检查后、注册前」丢事件；
 * - 事件合并 / 去抖：同一批高频事件在 debounce 窗口内合并，只触发一次条件求值；
 * - 超时后仅做一次兜底感知（最后再求值一次），不恢复周期性轮询；
 * - 取消（CancellationToken）与超时严格区分：支持主动唤醒的令牌（CancellationToken.Signal）
 *   通过 register/unregister 回调在 cancel() 时立即 notifyAll 唤醒等待线程，
 *   正常事件等待不再依赖固定 ~20ms cancel slice 轮询；对旧式 lambda 令牌保留有界重检间隔；
 * - deadline 使用单调时钟（System.nanoTime）+ 定时等待（Object.wait(ms, nanos)）；
 * - 事件源不可用 / 不具备推送能力时降级为低频、有上限的兜底轮询（fallback interval，
 *   最大 MAX_FALLBACK_POLLS 次），并在结果与指标中标记 degraded_wait=true；
 * - 服务断开 / 事件源不可用且条件未满足时显式返回 SOURCE_UNAVAILABLE（不得静默成功）；
 * - 所有退出路径（满足/超时/取消/中断/异常）都在 finally 注销事件监听、可用性监听与取消回调。
 *
 * 纯 Java（不依赖 Android），可直接跑 JVM 单元测试。
 */
public final class EventWaiter {

    public enum Status {
        SATISFIED, TIMEOUT, CANCELLED, INTERRUPTED, SOURCE_UNAVAILABLE
    }

    /** 事件源抽象：无障碍事件、虚拟屏帧/生命周期事件等；测试可注入假事件源 */
    public interface EventSource {
        long currentVersion();

        boolean isAvailable();

        void register(Listener listener);

        void unregister(Listener listener);

        /**
         * 是否具备推送事件能力：false 表示只有版本号/可用性，没有推送回调，
         * EventWaiter 将按有上限低频兜底等待并标记 degraded_wait=true。
         */
        default boolean pushCapable() {
            return true;
        }

        /** 是否支持可用性变化（连接/断开/虚拟屏销毁）回调；默认不支持 */
        default boolean supportsAvailabilityEvents() {
            return false;
        }

        default void addAvailabilityListener(Runnable listener) {
        }

        default void removeAvailabilityListener(Runnable listener) {
        }
    }

    public interface Listener {
        void onEvent(int eventType, long version);
    }

    public interface WaitCondition {
        boolean test();
    }

    public interface EventFilter {
        boolean accept(int eventType, long version);

        EventFilter ALL = new EventFilter() {
            @Override
            public boolean accept(int eventType, long version) {
                return true;
            }
        };
    }

    /**
     * 取消令牌。保持函数式接口以兼容既有 lambda 用法；需要主动唤醒等待者的场景
     * 请使用 {@link Signal}（支持 cancel() 主动唤醒 + register/unregister 唤醒回调）。
     */
    public interface CancellationToken {
        boolean isCancelled();

        /** 主动取消（仅 Signal 等可主动取消的实现有效；默认 no-op） */
        default boolean cancel() {
            return false;
        }

        /** 注册取消唤醒回调（Signal 在 cancel() 时立即调用；纯 lambda 令牌默认不注册） */
        default void register(Runnable onCancel) {
        }

        /** 注销取消唤醒回调（所有等待退出路径都必须调用） */
        default void unregister(Runnable onCancel) {
        }

        /** 是否支持取消时主动唤醒等待者 */
        default boolean supportsWakeup() {
            return false;
        }

        CancellationToken NONE = new CancellationToken() {
            @Override
            public boolean isCancelled() {
                return false;
            }
        };

        /**
         * 可主动取消的令牌：cancel() 设置取消标记并同步执行所有已注册唤醒回调，
         * 等待者收到 notifyAll 后立即醒来（不依赖轮询切片）。
         */
        final class Signal implements CancellationToken {
            private final Object lock = new Object();
            private final List<Runnable> callbacks = new ArrayList<>();
            private volatile boolean cancelled;

            @Override
            public boolean isCancelled() {
                return cancelled;
            }

            @Override
            public boolean cancel() {
                List<Runnable> toRun;
                synchronized (lock) {
                    if (cancelled) {
                        return false;
                    }
                    cancelled = true;
                    toRun = new ArrayList<>(callbacks);
                    callbacks.clear();
                }
                for (Runnable r : toRun) {
                    try {
                        r.run();
                    } catch (Throwable ignored) {
                    }
                }
                return true;
            }

            @Override
            public void register(Runnable onCancel) {
                if (onCancel == null) {
                    return;
                }
                boolean runNow;
                synchronized (lock) {
                    if (cancelled) {
                        runNow = true;
                    } else {
                        callbacks.add(onCancel);
                        runNow = false;
                    }
                }
                if (runNow) {
                    try {
                        onCancel.run();
                    } catch (Throwable ignored) {
                    }
                }
            }

            @Override
            public void unregister(Runnable onCancel) {
                if (onCancel == null) {
                    return;
                }
                synchronized (lock) {
                    callbacks.remove(onCancel);
                }
            }

            @Override
            public boolean supportsWakeup() {
                return true;
            }

            /** 测试辅助：当前已注册但未注销的唤醒回调数量 */
            public int callbackCountForTest() {
                synchronized (lock) {
                    return callbacks.size();
                }
            }
        }
    }

    /** 永远不可用的事件源：用于无事件源的场景（走低频、有上限兜底轮询并标记 degraded_wait） */
    public static final EventSource UNAVAILABLE_SOURCE = new EventSource() {
        @Override
        public long currentVersion() {
            return 0L;
        }

        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public void register(Listener listener) {
        }

        @Override
        public void unregister(Listener listener) {
        }
    };

    public static final long DEFAULT_DEBOUNCE_MS = 20L;
    public static final long DEFAULT_FALLBACK_INTERVAL_MS = 100L;
    /** 旧式 lambda 令牌（不支持主动唤醒）的取消重检间隔；Signal 令牌不使用该切片 */
    public static final long DEFAULT_CANCEL_SLICE_MS = 20L;
    /** 事件源不可用降级兜底的最大轮询次数（有上限） */
    public static final int MAX_FALLBACK_POLLS = 200;

    private static final AtomicLong M_TOTAL = new AtomicLong();
    private static final AtomicLong M_SATISFIED = new AtomicLong();
    private static final AtomicLong M_TIMEOUT = new AtomicLong();
    private static final AtomicLong M_CANCELLED = new AtomicLong();
    private static final AtomicLong M_INTERRUPTED = new AtomicLong();
    private static final AtomicLong M_SOURCE_UNAVAILABLE = new AtomicLong();
    private static final AtomicLong M_FALLBACK_USED = new AtomicLong();
    private static final AtomicLong M_DEGRADED = new AtomicLong();
    private static final AtomicLong M_EVENTS = new AtomicLong();
    private static final AtomicLong M_WAIT_MS = new AtomicLong();

    public static final class WaitResult {
        public final Status status;
        public final long waitedMs;
        public final int events;
        public final boolean fallbackUsed;
        /** 无可靠事件源（不可用 / 不具备推送能力），本次等待走的是低频有上限兜底 */
        public final boolean degradedWait;
        public final String detail;

        WaitResult(Status status, long waitedMs, int events, boolean fallbackUsed,
                   boolean degradedWait, String detail) {
            this.status = status;
            this.waitedMs = Math.max(0L, waitedMs);
            this.events = events;
            this.fallbackUsed = fallbackUsed;
            this.degradedWait = degradedWait;
            this.detail = detail == null ? "" : detail;
        }

        public String name() {
            return status == null ? "" : status.name();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("status", name());
                o.put("waited_ms", waitedMs);
                o.put("events", events);
                o.put("fallback_used", fallbackUsed);
                o.put("degraded_wait", degradedWait);
                if (!detail.isEmpty()) {
                    o.put("detail", detail);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private final EventSource source;
    private final long debounceMs;
    private final long fallbackIntervalMs;
    /** 仅用于不支持主动唤醒的旧式令牌；Signal 令牌完全不依赖该切片 */
    private final long legacyCancelSliceMs;

    public EventWaiter(EventSource source) {
        this(source, DEFAULT_DEBOUNCE_MS, DEFAULT_FALLBACK_INTERVAL_MS, DEFAULT_CANCEL_SLICE_MS);
    }

    public EventWaiter(EventSource source, long debounceMs, long fallbackIntervalMs, long cancelSliceMs) {
        this.source = source == null ? UNAVAILABLE_SOURCE : source;
        this.debounceMs = Math.max(0L, debounceMs);
        this.fallbackIntervalMs = Math.max(10L, fallbackIntervalMs);
        this.legacyCancelSliceMs = Math.max(5L, cancelSliceMs);
    }

    public WaitResult await(WaitCondition condition, EventFilter filter, long timeoutMs,
                            CancellationToken token) {
        return await(condition, filter, timeoutMs, token, fallbackIntervalMs);
    }

    /**
     * 等待条件满足或超时/取消/中断/事件源不可用。
     *
     * @param condition          条件谓词（仅在初始、被过滤后的事件、超时兜底、降级兜底时求值）
     * @param filter             接收哪些事件类型（null = 全部）
     * @param timeoutMs          超时预算（<=0 表示立即只做一次兜底求值）
     * @param token              取消令牌（null = 不取消）
     * @param fallbackIntervalMs 事件源不可用 / 无推送能力时的低频兜底间隔（<=0 用默认值）
     */
    public WaitResult await(WaitCondition condition, EventFilter filter, long timeoutMs,
                            CancellationToken token, long fallbackIntervalMs) {
        if (condition == null) {
            return finish(Status.TIMEOUT, 0L, 0, false, false, "condition_null");
        }
        final long startNanos = System.nanoTime();
        final long timeout = Math.max(0L, timeoutMs);
        final long deadlineNanos = startNanos + timeout * 1_000_000L;
        final EventFilter flt = filter == null ? EventFilter.ALL : filter;
        final CancellationToken ct = token == null ? CancellationToken.NONE : token;
        final long fbMs = fallbackIntervalMs <= 0 ? this.fallbackIntervalMs : fallbackIntervalMs;
        final long fallbackNanos = Math.max(10L, fbMs) * 1_000_000L;
        final long debounceNanos = debounceMs * 1_000_000L;
        final long legacySliceNanos = legacyCancelSliceMs * 1_000_000L;
        // 旧式 lambda 令牌无法主动唤醒 → 只能按有界切片重检取消；NONE 永不取消不需要重检
        final boolean legacyCancelPoll = !ct.supportsWakeup() && ct != CancellationToken.NONE;
        final boolean availEvents = source.supportsAvailabilityEvents();

        M_TOTAL.incrementAndGet();
        if (ct.isCancelled()) {
            return finish(Status.CANCELLED, elapsedMs(startNanos), 0, false, false, "cancelled_before_wait");
        }

        final Object lock = new Object();
        final boolean[] signaled = {false};
        final int[] events = {0};
        final Listener listener = new Listener() {
            @Override
            public void onEvent(int eventType, long version) {
                boolean accepted;
                try {
                    accepted = flt.accept(eventType, version);
                } catch (Throwable t) {
                    accepted = false;
                }
                if (!accepted) {
                    return;
                }
                M_EVENTS.incrementAndGet();
                synchronized (lock) {
                    signaled[0] = true;
                    events[0]++;
                    lock.notifyAll();
                }
            }
        };
        // 可用性变化回调：服务断开/虚拟屏销毁/主机断连时立即唤醒等待者重新判定状态
        final Runnable availabilityWakeup = new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    lock.notifyAll();
                }
            }
        };
        // 取消唤醒回调：只负责 notifyAll，取消状态由等待循环内的 ct.isCancelled() 判定
        final Runnable cancelWakeup = new Runnable() {
            @Override
            public void run() {
                synchronized (lock) {
                    lock.notifyAll();
                }
            }
        };

        boolean cancelRegistered = false;
        boolean availRegistered = false;
        boolean registered = false;
        boolean fallbackUsed = false;
        boolean degraded = false;
        try {
            if (ct.supportsWakeup()) {
                try {
                    ct.register(cancelWakeup);
                    cancelRegistered = true;
                } catch (Throwable ignored) {
                }
            }
            if (ct.isCancelled()) {
                return finish(Status.CANCELLED, elapsedMs(startNanos), 0, false, false, "cancelled");
            }
            if (availEvents) {
                try {
                    source.addAvailabilityListener(availabilityWakeup);
                    availRegistered = true;
                } catch (Throwable ignored) {
                }
            }

            // 先记录注册前版本，再注册监听，再读注册后基线：
            // 注册期间发生的事件通过「版本变化 / 注册后立即求值」捕获，不丢事件
            final long vBefore = source.currentVersion();
            source.register(listener);
            registered = true;
            long baseline = source.currentVersion();

            // 注册后立即求值一次：已满足直接返回（也覆盖注册窗口内发生的事件）
            if (condition.test()) {
                return finish(Status.SATISFIED, elapsedMs(startNanos), events[0], false, false,
                        baseline != vBefore ? "condition_satisfied_after_register" : "condition_satisfied");
            }
            if (ct.isCancelled()) {
                return finish(Status.CANCELLED, elapsedMs(startNanos), events[0], false, false, "cancelled");
            }

            int fallbackPolls = 0;
            while (true) {
                if (ct.isCancelled()) {
                    return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                            fallbackUsed, degraded, "cancelled");
                }
                long now = System.nanoTime();
                if (now >= deadlineNanos) {
                    break;
                }
                boolean available = source.isAvailable();
                boolean pushCapable = source.pushCapable();
                if (!available || !pushCapable) {
                    // 事件源不可用 / 无推送能力：低频、有上限的兜底感知（不是恢复高频轮询）
                    fallbackUsed = true;
                    degraded = true;
                    if (fallbackPolls >= MAX_FALLBACK_POLLS) {
                        break;
                    }
                    long sleepUntil = now + Math.min(fallbackNanos, deadlineNanos - now);
                    synchronized (lock) {
                        while (System.nanoTime() < sleepUntil) {
                            if (ct.isCancelled()) {
                                return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                                        fallbackUsed, degraded, "cancelled");
                            }
                            // 源恢复可用且具备推送能力：提前结束兜底等待回到事件驱动
                            if (source.isAvailable() && source.pushCapable()) {
                                break;
                            }
                            long n = System.nanoTime();
                            if (n >= sleepUntil) {
                                break;
                            }
                            long target = sleepUntil;
                            if (legacyCancelPoll) {
                                target = Math.min(target, n + legacySliceNanos);
                            }
                            try {
                                waitUntilNanos(lock, target);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                return finish(Status.INTERRUPTED, elapsedMs(startNanos), events[0],
                                        fallbackUsed, degraded, "interrupted");
                            }
                        }
                    }
                    if (ct.isCancelled()) {
                        return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                                fallbackUsed, degraded, "cancelled");
                    }
                    if (source.isAvailable() && source.pushCapable()) {
                        continue;
                    }
                    if (System.nanoTime() < sleepUntil) {
                        continue;
                    }
                    fallbackPolls++;
                    baseline = source.currentVersion();
                    if (condition.test()) {
                        return finish(Status.SATISFIED, elapsedMs(startNanos), events[0],
                                fallbackUsed, degraded, "fallback_poll_satisfied");
                    }
                    continue;
                }

                // 版本在未收到监听回调时变化（注册窗口/合并窗口）：重新求值
                long curVersion = source.currentVersion();
                if (curVersion != baseline) {
                    baseline = curVersion;
                    if (condition.test()) {
                        return finish(Status.SATISFIED, elapsedMs(startNanos), events[0],
                                fallbackUsed, degraded, "version_changed_satisfied");
                    }
                    continue;
                }

                // 事件驱动等待：只等到「收到被接受的事件」或到达 deadline / 取消 / 中断 / 源不可用
                boolean gotEvent;
                synchronized (lock) {
                    while (!signaled[0]) {
                        if (ct.isCancelled()) {
                            return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                                    fallbackUsed, degraded, "cancelled");
                        }
                        long n = System.nanoTime();
                        if (n >= deadlineNanos) {
                            break;
                        }
                        if (!source.isAvailable()) {
                            break;
                        }
                        long target = deadlineNanos;
                        if (legacyCancelPoll) {
                            target = Math.min(target, n + legacySliceNanos);
                        }
                        try {
                            waitUntilNanos(lock, target);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return finish(Status.INTERRUPTED, elapsedMs(startNanos), events[0],
                                    fallbackUsed, degraded, "interrupted");
                        }
                    }
                    gotEvent = signaled[0];
                    if (gotEvent) {
                        signaled[0] = false;
                        // 取消与事件同时到达时取消优先，避免已取消任务继续等待/推进
                        if (ct.isCancelled()) {
                            return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                                    fallbackUsed, degraded, "cancelled");
                        }
                        // 去抖 / 合并：同一批高频事件在静默窗口内只触发一次条件求值
                        if (debounceNanos > 0) {
                            long quietDeadline = System.nanoTime() + debounceNanos;
                            while (true) {
                                if (ct.isCancelled()) {
                                    return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                                            fallbackUsed, degraded, "cancelled");
                                }
                                long qn = System.nanoTime();
                                if (qn >= deadlineNanos || !source.isAvailable()) {
                                    break;
                                }
                                if (signaled[0]) {
                                    signaled[0] = false;
                                    quietDeadline = qn + debounceNanos;
                                    continue;
                                }
                                long qRemain = quietDeadline - qn;
                                if (qRemain <= 0) {
                                    break;
                                }
                                long target = Math.min(quietDeadline, deadlineNanos);
                                if (legacyCancelPoll) {
                                    target = Math.min(target, qn + legacySliceNanos);
                                }
                                try {
                                    waitUntilNanos(lock, target);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                    return finish(Status.INTERRUPTED, elapsedMs(startNanos), events[0],
                                            fallbackUsed, degraded, "interrupted");
                                }
                            }
                        }
                    }
                }
                baseline = source.currentVersion();
                if (gotEvent) {
                    if (ct.isCancelled()) {
                        return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                                fallbackUsed, degraded, "cancelled");
                    }
                    if (condition.test()) {
                        return finish(Status.SATISFIED, elapsedMs(startNanos), events[0],
                                fallbackUsed, degraded, "event_triggered_satisfied");
                    }
                    // 事件只代表需要重新检查；条件不满足继续等待
                } else if (!source.isAvailable()) {
                    continue;
                }
            }

            // 超时（或降级兜底达到上限）：仅做一次兜底感知
            if (ct.isCancelled()) {
                return finish(Status.CANCELLED, elapsedMs(startNanos), events[0],
                        fallbackUsed, degraded, "cancelled");
            }
            if (condition.test()) {
                return finish(Status.SATISFIED, elapsedMs(startNanos), events[0], fallbackUsed, degraded,
                        "timeout_fallback_satisfied");
            }
            if (!source.isAvailable()) {
                return finish(Status.SOURCE_UNAVAILABLE, elapsedMs(startNanos), events[0], true, true,
                        "source_unavailable");
            }
            return finish(Status.TIMEOUT, elapsedMs(startNanos), events[0], fallbackUsed, degraded, "timeout");
        } finally {
            if (cancelRegistered) {
                try {
                    ct.unregister(cancelWakeup);
                } catch (Throwable ignored) {
                }
            }
            if (availRegistered) {
                try {
                    source.removeAvailabilityListener(availabilityWakeup);
                } catch (Throwable ignored) {
                }
            }
            if (registered) {
                try {
                    source.unregister(listener);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static long elapsedMs(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /** 基于单调时钟的定时等待（毫秒 + 纳秒精度），不依赖墙上时钟 */
    private static void waitUntilNanos(Object lock, long untilNanos) throws InterruptedException {
        long remain = untilNanos - System.nanoTime();
        if (remain <= 0) {
            return;
        }
        long ms = remain / 1_000_000L;
        int ns = (int) (remain % 1_000_000L);
        lock.wait(ms, ns);
    }

    private static WaitResult finish(Status status, long waitedMs, int events, boolean fallbackUsed,
                                     boolean degradedWait, String detail) {
        switch (status) {
            case SATISFIED:
                M_SATISFIED.incrementAndGet();
                break;
            case CANCELLED:
                M_CANCELLED.incrementAndGet();
                break;
            case INTERRUPTED:
                M_INTERRUPTED.incrementAndGet();
                break;
            case SOURCE_UNAVAILABLE:
                M_SOURCE_UNAVAILABLE.incrementAndGet();
                break;
            case TIMEOUT:
            default:
                M_TIMEOUT.incrementAndGet();
                break;
        }
        if (fallbackUsed) {
            M_FALLBACK_USED.incrementAndGet();
        }
        if (degradedWait) {
            M_DEGRADED.incrementAndGet();
        }
        M_WAIT_MS.addAndGet(Math.max(0L, waitedMs));
        // APERT Runtime P5：事件/条件等待耗时关联到当前任务 trace（event_wait_latency_ms）
        RuntimeMetrics.recordEventWait(waitedMs);
        return new WaitResult(status, waitedMs, events, fallbackUsed, degradedWait, detail);
    }

    /** 等待指标（P5 汇总到 RuntimeMetrics 前供诊断/测试） */
    public static JSONObject metrics() {
        JSONObject o = new JSONObject();
        try {
            o.put("event_wait_total", M_TOTAL.get());
            o.put("event_wait_satisfied", M_SATISFIED.get());
            o.put("event_wait_timeout", M_TIMEOUT.get());
            o.put("event_wait_cancelled", M_CANCELLED.get());
            o.put("event_wait_interrupted", M_INTERRUPTED.get());
            o.put("event_wait_source_unavailable", M_SOURCE_UNAVAILABLE.get());
            o.put("event_wait_fallback_used", M_FALLBACK_USED.get());
            o.put("event_wait_degraded", M_DEGRADED.get());
            o.put("event_wait_events", M_EVENTS.get());
            o.put("event_wait_latency_ms", M_WAIT_MS.get());
        } catch (Exception ignored) {
        }
        return o;
    }

    public static void resetMetricsForTest() {
        M_TOTAL.set(0);
        M_SATISFIED.set(0);
        M_TIMEOUT.set(0);
        M_CANCELLED.set(0);
        M_INTERRUPTED.set(0);
        M_SOURCE_UNAVAILABLE.set(0);
        M_FALLBACK_USED.set(0);
        M_DEGRADED.set(0);
        M_EVENTS.set(0);
        M_WAIT_MS.set(0);
    }
}
