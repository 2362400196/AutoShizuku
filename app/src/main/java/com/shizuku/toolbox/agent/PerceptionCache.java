package com.shizuku.toolbox.agent;

import org.json.JSONObject;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 感知分层缓存（APERT Runtime P3，纯 Java，可 JVM 单测）。
 *
 * 只做「哪一层数据在什么条件下还能复用」的判定与计数，不新建并行状态体系：
 * PerceptionProvider 仍唯一持有并构建 Snapshot，缓存的语义层/OCR 层直接由它读写。
 *
 * 分层与失效规则：
 * - semantic 层（轻量状态 / 无障碍控件树结果）：TTL 短；任何无障碍事件（epoch 变化）、
 *   窗口切换（windowEpoch 变化）、会改变界面的动作（generation 变化）都会失效；
 * - ocr 层（截图 + OCR 结果）：TTL 更长；只有窗口切换（windowEpoch 变化）、页面级动作
 *   （generation 变化）、TTL 到期或任务作用域变化才失效；普通内容变化事件只失效 semantic 层，
 *   不会让每次任意事件都重建截图 + OCR；
 * - 任务作用域（scope）：不同任务互不复用缓存；任务结束清空，敏感文本不长期驻留、不跨任务复用。
 */
public final class PerceptionCache {

    public static final long DEFAULT_SEMANTIC_TTL_MS = 300;
    public static final long DEFAULT_OCR_TTL_MS = 1000;

    private static final class Slot {
        Object value;
        long capturedAt;
        long epoch;
        long windowEpoch;
        long generation;
        String scope;
    }

    private final long semanticTtlMs;
    private final long ocrTtlMs;
    private String scope = "";
    private Slot semantic;
    private Slot ocr;

    // ---- 验收计数（snapshot_count / ui_tree_count / screenshot_count / ocr_count）与命中统计
    private static final AtomicLong SNAPSHOT_COUNT = new AtomicLong(0);
    private static final AtomicLong UI_TREE_COUNT = new AtomicLong(0);
    private static final AtomicLong SCREENSHOT_COUNT = new AtomicLong(0);
    private static final AtomicLong OCR_COUNT = new AtomicLong(0);
    private static final AtomicLong CACHE_HITS = new AtomicLong(0);
    private static final AtomicLong CACHE_MISSES = new AtomicLong(0);

    public PerceptionCache(long semanticTtlMs, long ocrTtlMs) {
        this.semanticTtlMs = Math.max(0L, semanticTtlMs);
        this.ocrTtlMs = Math.max(0L, ocrTtlMs);
    }

    public static PerceptionCache defaults() {
        return new PerceptionCache(DEFAULT_SEMANTIC_TTL_MS, DEFAULT_OCR_TTL_MS);
    }

    /** 切换任务作用域：作用域变化立即清空两层缓存，避免跨任务复用敏感文本 */
    public synchronized void setScope(String newScope) {
        String s = newScope == null ? "" : newScope;
        if (!s.equals(scope)) {
            scope = s;
            semantic = null;
            ocr = null;
        }
    }

    public synchronized String scope() {
        return scope;
    }

    /** 清空两层缓存（任务结束、强制刷新时调用） */
    public synchronized void clear() {
        semantic = null;
        ocr = null;
    }

    // ------------------------------------------------------------ semantic 层

    public synchronized Object getSemantic(long now, long epoch, long windowEpoch, long generation) {
        Slot s = semantic;
        if (s == null || s.value == null) {
            CACHE_MISSES.incrementAndGet();
            return null;
        }
        if (!scope.equals(s.scope)
                || now - s.capturedAt >= semanticTtlMs
                || s.epoch != epoch
                || s.windowEpoch != windowEpoch
                || s.generation != generation) {
            CACHE_MISSES.incrementAndGet();
            return null;
        }
        CACHE_HITS.incrementAndGet();
        return s.value;
    }

    public synchronized void putSemantic(Object value, long now, long epoch, long windowEpoch,
                                         long generation) {
        Slot s = new Slot();
        s.value = value;
        s.capturedAt = now;
        s.epoch = epoch;
        s.windowEpoch = windowEpoch;
        s.generation = generation;
        s.scope = scope;
        semantic = s;
    }

    // ------------------------------------------------------------ OCR 层（截图 + 识别结果）

    public synchronized Object getOcr(long now, long windowEpoch, long generation) {
        Slot s = ocr;
        if (s == null || s.value == null) {
            CACHE_MISSES.incrementAndGet();
            return null;
        }
        if (!scope.equals(s.scope)
                || now - s.capturedAt >= ocrTtlMs
                || s.windowEpoch != windowEpoch
                || s.generation != generation) {
            CACHE_MISSES.incrementAndGet();
            return null;
        }
        CACHE_HITS.incrementAndGet();
        return s.value;
    }

    public synchronized void putOcr(Object value, long now, long windowEpoch, long generation) {
        Slot s = new Slot();
        s.value = value;
        s.capturedAt = now;
        s.epoch = 0;
        s.windowEpoch = windowEpoch;
        s.generation = generation;
        s.scope = scope;
        ocr = s;
    }

    public synchronized boolean hasOcr() {
        return ocr != null && ocr.value != null;
    }

    // ------------------------------------------------------------ 动作失效判定（纯函数）

    /**
     * 该动作是否可能改变界面（需要失效 semantic 层）。
     * 只读动作（get_state / wait_until / verify_condition / capture_screen 等）不失效。
     */
    public static boolean mutatesUi(String type) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "launch_app":
            case "press_back":
            case "key":
            case "tap":
            case "long_press":
            case "click_node":
            case "long_click_node":
            case "swipe":
            case "scroll":
            case "input_text":
                return true;
            default:
                return false;
        }
    }

    /**
     * 该动作是否改变目标页（需要失效 OCR 层）。滚动/滑动会改变视口，输入提交会切换页面/弹出结果，
     * 未提交的文本输入只改输入框内容（semantic 失效即可，不重做截图 + OCR）。
     */
    public static boolean changesPage(String type, boolean inputSubmitted) {
        if (type == null) {
            return false;
        }
        switch (type) {
            case "launch_app":
            case "press_back":
            case "key":
            case "tap":
            case "long_press":
            case "click_node":
            case "long_click_node":
            case "swipe":
            case "scroll":
                return true;
            case "input_text":
                return inputSubmitted;
            default:
                return false;
        }
    }

    // ------------------------------------------------------------ 验收计数

    public static void recordSnapshot() {
        SNAPSHOT_COUNT.incrementAndGet();
    }

    public static void recordUiTree() {
        UI_TREE_COUNT.incrementAndGet();
    }

    public static void recordScreenshot() {
        SCREENSHOT_COUNT.incrementAndGet();
    }

    public static void recordOcr() {
        OCR_COUNT.incrementAndGet();
    }

    /** [snapshot_count, ui_tree_count, screenshot_count, ocr_count, cache_hits, cache_misses] */
    public static long[] counterSnapshot() {
        return new long[]{SNAPSHOT_COUNT.get(), UI_TREE_COUNT.get(), SCREENSHOT_COUNT.get(),
                OCR_COUNT.get(), CACHE_HITS.get(), CACHE_MISSES.get()};
    }

    public static long hits() {
        return CACHE_HITS.get();
    }

    public static long misses() {
        return CACHE_MISSES.get();
    }

    public static JSONObject metricsJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("snapshot_count", SNAPSHOT_COUNT.get());
            o.put("ui_tree_count", UI_TREE_COUNT.get());
            o.put("screenshot_count", SCREENSHOT_COUNT.get());
            o.put("ocr_count", OCR_COUNT.get());
            o.put("cache_hits", CACHE_HITS.get());
            o.put("cache_misses", CACHE_MISSES.get());
        } catch (Exception ignored) {
        }
        return o;
    }

    public static void resetMetricsForTest() {
        SNAPSHOT_COUNT.set(0);
        UI_TREE_COUNT.set(0);
        SCREENSHOT_COUNT.set(0);
        OCR_COUNT.set(0);
        CACHE_HITS.set(0);
        CACHE_MISSES.set(0);
    }
}
