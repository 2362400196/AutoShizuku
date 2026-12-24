package com.shizuku.toolbox.agent;

import android.content.Context;
import android.view.accessibility.AccessibilityNodeInfo;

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
    private static final AtomicLong STATE_VERSION = new AtomicLong(0);

    // Phase 7：短 TTL 快照缓存，窗口/内容变化（纪元）时失效
    private static final long CACHE_TTL_MS = 300;
    private PerceptionProvider.Snapshot cache;
    private long cacheAt;
    private long cacheEpoch = -1;
    /** state_version → state_hash 历史（变更检测 since_version 用） */
    private final java.util.Map<Long, String> hashHistory =
            new java.util.concurrent.ConcurrentHashMap<>();

    public PerceptionProvider(Context appContext) {
        this.appContext = appContext.getApplicationContext();
    }

    /**
     * 采集轻量快照（不截图）。a11y 直读毫秒级完成；
     * 300ms 内且窗口纪元未变时复用缓存，避免同一轮 precondition/verify 重复走树。
     */
    public synchronized Snapshot snapshotLight() {
        long now = android.os.SystemClock.uptimeMillis();
        long epoch = com.shizuku.toolbox.service.UiTreeService.stateEpoch();
        if (cache != null && now - cacheAt < CACHE_TTL_MS && epoch == cacheEpoch) {
            // 缓存命中：版本号仍递增，供观察引用，但内容复用
            Snapshot s = cache;
            s.stateVersion = nextVersion();
            return s;
        }
        Snapshot s = buildSnapshot();
        cache = s;
        cacheAt = now;
        cacheEpoch = epoch;
        hashHistory.put(s.stateVersion, s.stateHash);
        if (hashHistory.size() > 30) {
            for (Long k : hashHistory.keySet()) {
                hashHistory.remove(k);
                break;
            }
        }
        return s;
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
        public String foregroundPackage = "";
        public String foregroundWindow = "";
        public JSONObject focusedNode;       // 可空
        public List<String> visibleTexts = new ArrayList<>();      // 前 N 条可见文本/desc
        public List<String> editableTexts = new ArrayList<>();     // 输入框当前内容
        public int nodeCount;
        public long captureMs;
        /** 页面内容指纹：前台包名 + 可见文本（Phase 7 变更检测） */
        public String stateHash = "";

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("state_version", stateVersion);
                o.put("a11y_connected", a11yConnected);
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
                if (!editableTexts.isEmpty()) {
                    JSONArray eds = new JSONArray();
                    for (String t : editableTexts) eds.put(t);
                    o.put("editable_texts", eds);
                }
                o.put("node_count", nodeCount);
                if (!stateHash.isEmpty()) {
                    o.put("state_hash", stateHash);
                }
            } catch (Exception ignored) {
            }
            return o;
        }

        /** 给 Planner 的一段紧凑文本摘要 */
        public String describe() {
            StringBuilder sb = new StringBuilder();
            sb.append("state_version=").append(stateVersion)
                    .append(" 前台=").append(foregroundPackage.isEmpty() ? "?" : foregroundPackage)
                    .append(a11yConnected ? "" : "（无障碍未连接）").append('\n');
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
        s.stateVersion = nextVersion();
        AccessibilityNodeInfo root = com.shizuku.toolbox.service.UiTreeService.rootOrNull(2500);
        if (root == null) {
            s.a11yConnected = false;
            s.foregroundPackage = foregroundPackageFallback();
            s.captureMs = android.os.SystemClock.uptimeMillis() - t0;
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
        s.captureMs = android.os.SystemClock.uptimeMillis() - t0;
        s.stateHash = stateHash(s);
        return s;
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

    private static String clip(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }

    /** 页面指纹：前台包名 + 可见文本拼接哈希 */
    private static String stateHash(Snapshot s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("MD5");
            md.update(s.foregroundPackage.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            for (String t : s.visibleTexts) {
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
