package com.shizuku.toolbox.agent;

import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;

import com.shizuku.toolbox.ShellManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 感知层（PerceptionProvider）：把无障碍控件树 + 前台窗口信息统一成 StateSnapshot。
 * UI Tree 优先，截图只在前端需要时另行获取（方案第七章混合感知）。
 */
public final class PerceptionProvider {

    private final Context appContext;
    /** 目标屏：0=主屏（无障碍控件树）；>0=虚拟屏 displayId（无控件树：dumpsys 前台 + 截图 OCR 文本） */
    private final int display;
    private static final AtomicLong STATE_VERSION = new AtomicLong(0);

    // Phase 7：短 TTL 快照缓存，窗口/内容变化（纪元）时失效
    private static final long CACHE_TTL_MS = 300;
    /** 虚拟屏快照含 OCR 识别，缓存稍长避免高频轮询重复识别 */
    private static final long VIRTUAL_CACHE_TTL_MS = 800;
    private PerceptionProvider.Snapshot cache;
    private long cacheAt;
    private long cacheEpoch = -1;
    /** state_version → state_hash 历史（变更检测 since_version 用） */
    private final java.util.Map<Long, String> hashHistory =
            new java.util.concurrent.ConcurrentHashMap<>();
    /**
     * 全局版本语义（第二轮改造 P0-3）：同一 display 内容指纹未变时复用同一 state_version，
     * 内容变化时才分配新版本；跨实例（虚拟屏每次新建感知层）也保持一致。
     */
    private static final Object VERSION_LOCK = new Object();
    private static final java.util.Map<Integer, String> LAST_HASH = new java.util.HashMap<>();
    private static final java.util.Map<Integer, Long> LAST_VERSION = new java.util.HashMap<>();

    public PerceptionProvider(Context appContext) {
        this(appContext, 0);
    }

    public PerceptionProvider(Context appContext, int display) {
        this.appContext = appContext.getApplicationContext();
        this.display = Math.max(0, display);
    }

    public int display() {
        return display;
    }

    /**
     * 采集轻量快照（不截图）。a11y 直读毫秒级完成；
     * 300ms 内且窗口纪元未变时复用缓存，避免同一轮 precondition/verify 重复走树。
     */
    public synchronized Snapshot snapshotLight() {
        long now = android.os.SystemClock.uptimeMillis();
        long epoch = display <= 0 ? com.shizuku.toolbox.service.UiTreeService.stateEpoch() : 0L;
        long ttl = display > 0 ? VIRTUAL_CACHE_TTL_MS : CACHE_TTL_MS;
        if (cache != null && now - cacheAt < ttl && epoch == cacheEpoch) {
            // 缓存命中：返回保留原版本号的不可变副本，不修改缓存对象，同步登记 hash 历史
            Snapshot s = cache.copy();
            rememberHash(s.stateVersion, s.stateHash);
            return s;
        }
        Snapshot s = buildSnapshot();
        assignVersion(s);
        cache = s.copy();
        cacheAt = now;
        cacheEpoch = epoch;
        rememberHash(s.stateVersion, s.stateHash);
        return s;
    }

    /** 按内容指纹分配版本：内容未变复用原版本，变化才递增（全局按 display 维度） */
    private static void assignVersion(Snapshot s) {
        synchronized (VERSION_LOCK) {
            String last = LAST_HASH.get(s.display);
            Long lastVer = LAST_VERSION.get(s.display);
            if (last != null && lastVer != null && last.equals(s.stateHash)) {
                s.stateVersion = lastVer;
            } else {
                s.stateVersion = STATE_VERSION.incrementAndGet();
                LAST_HASH.put(s.display, s.stateHash);
                LAST_VERSION.put(s.display, s.stateVersion);
            }
        }
    }

    private void rememberHash(long version, String hash) {
        hashHistory.put(version, hash == null ? "" : hash);
        if (hashHistory.size() > 60) {
            Long oldest = null;
            for (Long k : hashHistory.keySet()) {
                if (oldest == null || k < oldest) {
                    oldest = k;
                }
            }
            if (oldest != null) {
                hashHistory.remove(oldest);
            }
        }
    }

    /**
     * 自 since_version 以来页面内容（前台包名 + 可见文本）是否变化。
     * 版本不在历史里时返回 true（保守：当作已变化）。
     */
    public boolean changedSince(long sinceVersion) {
        String old = hashHistory.get(sinceVersion);
        if (old == null) {
            return true;
        }
        PerceptionProvider.Snapshot cur = snapshotLight();
        return !old.equals(cur.stateHash);
    }

    /** 强制绕过缓存重新采集（动作执行后验证前可用） */
    public synchronized Snapshot snapshotFresh() {
        cache = null;
        return snapshotLight();
    }

    /** 每次取快照递增状态版本，供 plan.based_on_state_version / 观察结果引用 */
    public long nextVersion() {
        return STATE_VERSION.incrementAndGet();
    }

    public static final class Snapshot {
        public long stateVersion;
        public boolean a11yConnected;
        /** 0=主屏；>0=虚拟屏 displayId */
        public int display;
        /** 虚拟屏：可见文本来自 OCR 时为 true；主屏控件树为空时 OCR 兜底成功也为 true */
        public boolean ocrUsed;
        public String ocrError = "";
        /** 主屏：无障碍控件树为空/不可用（微信等屏蔽无障碍），可见文本改由屏幕 OCR 提供 */
        public boolean a11yEmpty;
        /** OCR 识别到的文字行（带中心坐标），控件树为空时供规划直接用 tap 坐标 */
        public List<ScreenOcr.Item> ocrItems = new ArrayList<>();
        /** OCR 截图高（像素），用于状态指纹过滤状态栏（时钟/电量/网速会抖动） */
        public int ocrHeight;
        public String foregroundPackage = "";
        public String foregroundWindow = "";
        public JSONObject focusedNode;       // 可空
        public List<String> visibleTexts = new ArrayList<>();      // 前 N 条可见文本/desc
        public List<String> editableTexts = new ArrayList<>();     // 输入框当前内容
        public int nodeCount;
        public long captureMs;
        /** 页面内容指纹：前台包名 + 可见文本（Phase 7 变更检测） */
        public String stateHash = "";

        /** 不可变副本：缓存命中时返回副本，避免外部修改缓存快照的内容或版本 */
        public Snapshot copy() {
            Snapshot c = new Snapshot();
            c.stateVersion = stateVersion;
            c.a11yConnected = a11yConnected;
            c.display = display;
            c.ocrUsed = ocrUsed;
            c.ocrError = ocrError;
            c.a11yEmpty = a11yEmpty;
            c.ocrItems = new ArrayList<>(ocrItems);
            c.ocrHeight = ocrHeight;
            c.foregroundPackage = foregroundPackage;
            c.foregroundWindow = foregroundWindow;
            try {
                c.focusedNode = focusedNode == null ? null : new JSONObject(focusedNode.toString());
            } catch (Exception ignored) {
                c.focusedNode = focusedNode;
            }
            c.visibleTexts = new ArrayList<>(visibleTexts);
            c.editableTexts = new ArrayList<>(editableTexts);
            c.nodeCount = nodeCount;
            c.captureMs = captureMs;
            c.stateHash = stateHash;
            return c;
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("state_version", stateVersion);
                o.put("a11y_connected", a11yConnected);
                if (display > 0) {
                    o.put("display", display);
                }
                if (display > 0 || a11yEmpty) {
                    o.put("text_source", ocrUsed ? "ocr" : "none");
                    if (!ocrError.isEmpty()) o.put("ocr_error", ocrError);
                }
                if (a11yEmpty) {
                    o.put("a11y_tree_empty", true);
                    o.put("hint", a11yEmptyHint(this));
                }
                o.put("foreground_package", foregroundPackage);
                if (!foregroundWindow.isEmpty()) {
                    o.put("foreground_window", foregroundWindow);
                }
                if (focusedNode != null) {
                    o.put("focused_node", focusedNode);
                }
                JSONArray texts = new JSONArray();
                for (String t : visibleTexts) texts.put(t);
                o.put("visible_texts", texts);
                if (!ocrItems.isEmpty()) {
                    JSONArray items = new JSONArray();
                    for (int i = 0; i < ocrItems.size() && i < 60; i++) {
                        ScreenOcr.Item it = ocrItems.get(i);
                        JSONObject io = new JSONObject();
                        try {
                            io.put("text", it.text);
                            io.put("center_x", it.centerX);
                            io.put("center_y", it.centerY);
                        } catch (Exception ignored) {
                        }
                        items.put(io);
                    }
                    o.put("visible_items", items);
                }
                if (!editableTexts.isEmpty()) {
                    JSONArray eds = new JSONArray();
                    for (String t : editableTexts) eds.put(t);
                    o.put("editable_texts", eds);
                }
                o.put("node_count", nodeCount);
                o.put("state_hash", stateHash == null ? "" : stateHash);
            } catch (Exception ignored) {
            }
            return o;
        }

        /** 控件树为空时的统一提示：明确「不是空页面、不要停」，并给出可执行的 OCR 定位方式 */
        public static String a11yEmptyHint(Snapshot s) {
            StringBuilder sb = new StringBuilder();
            sb.append("当前页面无障碍控件树为空（应用屏蔽了无障碍，如微信），页面并非空白：");
            if (s.ocrUsed) {
                sb.append("visible_texts 与 visible_items（带 center_x/center_y）来自屏幕 OCR；")
                        .append("可直接用 visible_items 坐标 tap，或用 ocr_find(text=..., click=true)、visible_text 条件定位；");
            } else {
                sb.append("屏幕 OCR 也不可用（").append(s.ocrError.isEmpty() ? "未知原因" : s.ocrError)
                        .append("），可截图查看画面后 tap 坐标，或检查 ShizukuOCR 插件；");
            }
            sb.append("不要因为控件树为空而停止任务。");
            return sb.toString();
        }

        /** 给 Planner 的一段紧凑文本摘要 */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append("state_version=").append(stateVersion);
            if (display > 0) {
                sb.append(" 虚拟屏=display ").append(display)
                        .append(ocrUsed ? "（无控件树，文本为 OCR 识别）" : "（无控件树，OCR 不可用）");
            }
            sb.append(" 前台=").append(foregroundPackage.isEmpty() ? "?" : foregroundPackage)
                    .append(display > 0 ? "" : (a11yConnected ? "" : "（无障碍未连接）")).append('\n');
            if (a11yEmpty) {
                sb.append("无障碍控件树为空（应用屏蔽了无障碍，页面并非空白）：");
                if (ocrUsed) {
                    sb.append("可见文本与 visible_items 来自屏幕 OCR，可直接按坐标 tap");
                } else {
                    sb.append("屏幕 OCR 不可用").append(ocrError.isEmpty() ? "" : "（" + ocrError + "）");
                }
                sb.append('\n');
            }
            if (focusedNode != null) {
                String t = focusedNode.optString("text", "");
                String cls = focusedNode.optString("className", "");
                if (!cls.isEmpty()) {
                    sb.append("焦点控件：").append(cls.substring(cls.lastIndexOf('.') + 1));
                    sb.append(t.isEmpty() ? "（空）" : "「" + clip(t, 40) + "」").append('\n');
                }
            }
            int n = Math.min(visibleTexts.size(), 20);
            if (n > 0) {
                sb.append("可见文本：");
                for (int i = 0; i < n; i++) {
                    if (i > 0) sb.append(" / ");
                    sb.append(clip(visibleTexts.get(i), 24));
                }
                if (visibleTexts.size() > n) sb.append(" …共").append(visibleTexts.size()).append("条");
                sb.append('\n');
            }
            return sb.toString().trim();
        }
    }

    /** 实际采集（绕过缓存层，由 snapshotLight 调用） */
    private Snapshot buildSnapshot() {
        long t0 = android.os.SystemClock.uptimeMillis();
        Snapshot s = new Snapshot();
        s.display = display;
        if (display > 0) {
            s.a11yConnected = false;
            buildVirtualSnapshot(s);
            s.captureMs = android.os.SystemClock.uptimeMillis() - t0;
            s.stateHash = stateHash(s);
            return s;
        }
        AccessibilityNodeInfo root = com.shizuku.toolbox.service.UiTreeService.rootOrNull(2500);
        if (root == null) {
            s.a11yConnected = false;
            s.a11yEmpty = true;
            s.foregroundPackage = foregroundPackageFallback();
            applyOcrFallback(s);
            s.captureMs = android.os.SystemClock.uptimeMillis() - t0;
            s.stateHash = stateHash(s);
            return s;
        }
        s.a11yConnected = true;
        try {
            CharSequence pkg = root.getPackageName();
            s.foregroundPackage = pkg == null ? "" : pkg.toString();
            collect(root, s);
        } finally {
            root.recycle();
        }
        // 控件树只有根节点/空节点（微信等屏蔽无障碍的应用）：页面并非空白，改用屏幕 OCR 兜底
        if (s.nodeCount <= 1) {
            s.a11yEmpty = true;
            applyOcrFallback(s);
        }
        s.captureMs = android.os.SystemClock.uptimeMillis() - t0;
        s.stateHash = stateHash(s);
        return s;
    }

    /** 控件树为空时的 OCR 兜底：截屏识别，填充 visibleTexts / ocrItems；失败只记录 ocrError */
    private void applyOcrFallback(Snapshot s) {
        try {
            ShellManager shell = ShellManager.get(appContext);
            ScreenOcr.Result r = ScreenOcr.read(appContext, shell, s.display);
            if (!r.ok()) {
                s.ocrError = r.error;
                return;
            }
            s.ocrUsed = true;
            s.ocrItems = r.items;
            s.ocrHeight = r.height;
            s.visibleTexts = r.texts(60);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            s.ocrError = msg.length() > 160 ? msg.substring(0, 160) : msg;
        }
    }

    private void collect(AccessibilityNodeInfo root, Snapshot s) {
        List<String> texts = new ArrayList<>();
        List<String> edits = new ArrayList<>();
        int[] count = {0};
        walk(root, 0, texts, edits, s, count, 300);
        s.nodeCount = count[0];
        s.visibleTexts = texts;
        s.editableTexts = edits;
    }

    private void walk(AccessibilityNodeInfo node, int depth, List<String> texts,
                      List<String> edits, Snapshot s, int[] count, int maxNodes) {
        if (node == null || count[0] >= maxNodes || depth > 50) {
            return;
        }
        count[0]++;
        CharSequence csText = node.getText();
        CharSequence csDesc = node.getContentDescription();
        String text = csText == null ? "" : csText.toString().trim();
        String desc = csDesc == null ? "" : csDesc.toString().trim();
        CharSequence cls = node.getClassName();
        String className = cls == null ? "" : cls.toString();

        if (node.isFocused() && className.endsWith("EditText")) {
            s.focusedNode = nodeJson(node);
        }
        boolean isEdit = className.endsWith("EditText");
        if (isEdit) {
            edits.add(text);
        }
        String label = !text.isEmpty() ? text : desc;
        if (!label.isEmpty() && texts.size() < 60 && label.length() <= 120) {
            texts.add(label);
        }
        for (int i = 0; i < node.getChildCount() && count[0] < maxNodes; i++) {
            try {
                walk(node.getChild(i), depth + 1, texts, edits, s, count, maxNodes);
            } catch (Throwable ignored) {
            }
        }
    }

    public static JSONObject nodeJson(AccessibilityNodeInfo n) {
        android.graphics.Rect b = new android.graphics.Rect();
        n.getBoundsInScreen(b);
        JSONObject o = new JSONObject();
        try {
            o.put("text", n.getText() == null ? "" : n.getText().toString());
            o.put("desc", n.getContentDescription() == null ? "" : n.getContentDescription().toString());
            CharSequence cls = n.getClassName();
            o.put("class_name", cls == null ? "" : cls.toString());
            String id = n.getViewIdResourceName();
            o.put("resource_id", id == null ? "" : id);
            o.put("bounds", new JSONArray()
                    .put(b.left).put(b.top).put(b.right).put(b.bottom));
            o.put("center_x", b.centerX());
            o.put("center_y", b.centerY());
            o.put("clickable", n.isClickable());
            o.put("editable", n.isEditable());
            o.put("focused", n.isFocused());
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 无障碍不可用时的前台包名兜底：dumpsys window（多行 mCurrentFocus，跳过 null） */
    private String foregroundPackageFallback() {
        java.io.BufferedReader r = null;
        Process p = null;
        try {
            p = Runtime.getRuntime().exec(new String[]{"dumpsys", "window", "windows"});
            r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                int idx = line.indexOf("mCurrentFocus");
                if (idx < 0) {
                    continue;
                }
                if (line.contains("null")) {
                    continue;   // 多显示屏时前面的副屏常为 null，取后面第一个有效行
                }
                // Window{cf893b5 u0 com.android.settings/com.android.settings.MainSettings}
                int brace = line.indexOf('{');
                if (brace < 0) {
                    continue;
                }
                String[] parts = line.substring(brace + 1, line.indexOf('}') < 0
                        ? line.length() : line.indexOf('}')).trim().split("\\s+");
                for (String part : parts) {
                    if (part.contains("/")) {
                        String pkg = part.substring(0, part.indexOf('/'));
                        if (pkg.matches("[A-Za-z0-9._]+")) {
                            return pkg;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try {
                if (r != null) r.close();
            } catch (Throwable ignored) {
            }
            if (p != null) p.destroy();
        }
        return "";
    }

    // ------------------------------------------------------------ 虚拟屏感知（无控件树）

    /**
     * 虚拟屏快照：无无障碍控件树。
     * 前台包名/窗口从 dumpsys 的对应 display 段落解析；可见文本从虚拟屏截图 OCR 获得。
     */
    private void buildVirtualSnapshot(Snapshot s) {
        s.foregroundPackage = foregroundPackageVirtual(display);
        s.foregroundWindow = foregroundWindowVirtual(display);
        try {
            ShellManager shell = ShellManager.get(appContext);
            ScreenOcr.Result r = ScreenOcr.read(appContext, shell, display);
            if (!r.ok()) {
                s.ocrError = r.error;
                return;
            }
            s.ocrUsed = true;
            s.ocrItems = r.items;
            s.ocrHeight = r.height;
            s.visibleTexts = r.texts(60);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            s.ocrError = msg.length() > 160 ? msg.substring(0, 160) : msg;
        }
    }

    /** 虚拟屏当前前台包名：解析 dumpsys activity activities 的 Display #N 段落中的 topResumedActivity */
    private String foregroundPackageVirtual(int displayId) {
        try {
            String out = runShellSync("dumpsys activity activities | grep -E 'Display #|ResumedActivity'", 8);
            if (out.isEmpty()) return "";
            int curDisplay = -1;
            String result = "";
            for (String line : out.split("\n")) {
                int di = line.indexOf("Display #");
                if (di >= 0) {
                    int p = di + "Display #".length();
                    int q = p;
                    while (q < line.length() && Character.isDigit(line.charAt(q))) q++;
                    if (q > p) curDisplay = Integer.parseInt(line.substring(p, q));
                    continue;
                }
                if (curDisplay == displayId && line.contains("ResumedActivity")) {
                    String pkg = extractPackageFromComponentLine(line);
                    if (!pkg.isEmpty()) {
                        result = pkg;
                        break;
                    }
                }
            }
            return result;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 虚拟屏当前焦点窗口：解析 dumpsys window displays 的 Display: mDisplayId=N → mCurrentFocus */
    private String foregroundWindowVirtual(int displayId) {
        try {
            String out = runShellSync(
                    "dumpsys window displays | grep -E 'Display: mDisplayId=|mCurrentFocus='", 8);
            if (out.isEmpty()) return "";
            int curDisplay = -1;
            for (String line : out.split("\n")) {
                int di = line.indexOf("Display: mDisplayId=");
                if (di >= 0) {
                    int p = di + "Display: mDisplayId=".length();
                    int q = p;
                    while (q < line.length() && Character.isDigit(line.charAt(q))) q++;
                    if (q > p) curDisplay = Integer.parseInt(line.substring(p, q));
                    continue;
                }
                if (curDisplay == displayId && line.contains("mCurrentFocus=")
                        && !line.contains("null")) {
                    String comp = extractComponentToken(line);
                    if (!comp.isEmpty()) return comp;
                }
            }
            return "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 从 ActivityRecord{... u0 pkg/.Activity ...} 行中提取包名 */
    private static String extractPackageFromComponentLine(String line) {
        String comp = extractComponentToken(line);
        if (comp.isEmpty()) return "";
        int slash = comp.indexOf('/');
        return slash > 0 ? comp.substring(0, slash) : "";
    }

    /** 提取形如 pkg/pkg.Activity 或 pkg/.Activity 的组件 token */
    private static String extractComponentToken(String line) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([A-Za-z][A-Za-z0-9._]*/[A-Za-z0-9._$]+)").matcher(line);
        String comp = "";
        while (m.find()) {
            comp = m.group(1);
        }
        return comp;
    }

    /** 通过 Shizuku shell 通道同步执行查询命令（禁止主线程调用；失败返回空串） */
    private String runShellSync(String command, int timeoutSec) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            return "";
        }
        try {
            ShellManager.ExecResult r = ShellManager.get(appContext).execSync(command, timeoutSec);
            return r == null || r.output == null ? "" : r.output;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 页面指纹：前台包名 + 可见文本拼接哈希 */
    private static String stateHash(Snapshot s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            md.update(s.foregroundPackage.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (s.display > 0) {
                md.update(("#d" + s.display).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            List<String> hashTexts = s.visibleTexts;
            if (s.a11yEmpty && s.display == 0) {
                // 主屏控件树为空时文本来自屏幕 OCR：同行识别结果逐帧有差异（图片小字、动态内容、动画表情等），
                // 若把 OCR 文本计入指纹，state_version 会不断跳变导致计划全部 STALE_PLAN；
                // 因此与改动前（node_count=1 时只按前台包名计算指纹）保持一致，只取前台包名。
                hashTexts = java.util.Collections.emptyList();
            } else if (s.ocrUsed && !s.ocrItems.isEmpty()) {
                // 虚拟屏：指纹取状态栏以下（截图顶部 4.5% 以外）的 OCR 文本并排序，避免时钟/网速与行序抖动
                hashTexts = new ArrayList<>();
                int topBand = s.ocrHeight > 0 ? Math.round(s.ocrHeight * 0.045f) : 0;
                for (ScreenOcr.Item it : s.ocrItems) {
                    if (it.centerY < topBand) continue;
                    if (!hashTexts.contains(it.text)) hashTexts.add(it.text);
                }
                java.util.Collections.sort(hashTexts);
            }
            for (String t : hashTexts) {
                md.update(('|' + t).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", d[i]));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }
}
