package com.shizuku.toolbox.agent;

import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 条件求值器（ConditionEvaluator）：
 * 把 Condition 与当前 StateSnapshot / 控件树比对；
 * Selector 的控件查找也在这里（resource_id 优先，其次 desc/text，多匹配返回候选）。
 */
public final class ConditionEvaluator {

    private final PerceptionProvider perception;

    public ConditionEvaluator(PerceptionProvider perception) {
        this.perception = perception;
    }

    /** 供动作分发器做动作后状态对比/回读使用 */
    public PerceptionProvider perception() {
        return perception;
    }

    // ------------------------------------------------------------ 条件匹配

    public static final class MatchResult {
        public final boolean success;
        public final String detail;   // 失败时给 Planner 的差异说明

        MatchResult(boolean success, String detail) {
            this.success = success;
            this.detail = detail;
        }
    }

    /** 对一个条件求值（立即，不等待；等待请用 Verifier） */
    public MatchResult evaluate(AgentModels.Condition c) {
        if (c == null || c.isEmpty()) {
            return new MatchResult(true, "");
        }
        if (perception.display() > 0) {
            if (c.resourceId != null) {
                return new MatchResult(false, "虚拟屏（display " + perception.display()
                        + "）没有无障碍控件树，不支持 resource_id 条件；请改用 visible_text / foreground_package");
            }
            if (c.focusedEdit) {
                return new MatchResult(false, "虚拟屏（display " + perception.display()
                        + "）没有无障碍控件树，不支持 focused_edit 条件");
            }
        }
        if (c.all != null && !c.all.isEmpty()) {
            for (AgentModels.Condition sub : c.all) {
                MatchResult r = evaluate(sub);
                if (!r.success) {
                    return new MatchResult(false, "all 中不满足：" + r.detail);
                }
            }
        }
        if (c.any != null && !c.any.isEmpty()) {
            boolean anyOk = false;
            StringBuilder fails = new StringBuilder();
            for (AgentModels.Condition sub : c.any) {
                MatchResult r = evaluate(sub);
                if (r.success) {
                    anyOk = true;
                    break;
                }
                if (fails.length() > 0) fails.append("；");
                fails.append(r.detail);
            }
            if (!anyOk) {
                return new MatchResult(false, "any 全不满足：" + fails);
            }
        }
        PerceptionProvider.Snapshot snap = c.foregroundPackage != null
                || c.foregroundPackageNot != null || c.visibleText != null
                || c.visibleTextContains != null || c.textGone != null || c.textEquals != null
                ? perception.snapshotLight() : null;

        if (c.foregroundPackage != null) {
            String cur = snap.foregroundPackage == null ? "" : snap.foregroundPackage;
            if (!cur.equals(c.foregroundPackage)) {
                return new MatchResult(false, "前台应用是 " + (cur.isEmpty() ? "?" : cur)
                        + " ≠ " + c.foregroundPackage);
            }
        }
        if (c.foregroundPackageNot != null) {
            String cur = snap.foregroundPackage == null ? "" : snap.foregroundPackage;
            if (cur.equals(c.foregroundPackageNot)) {
                return new MatchResult(false, "前台仍是 " + cur + "，已离开该应用才算满足");
            }
        }
        if (c.visibleText != null && !hasText(snap, c.visibleText, true, false)) {
            return new MatchResult(false, "屏幕上没有文本「" + c.visibleText + "」");
        }
        if (c.visibleTextContains != null && !hasText(snap, c.visibleTextContains, false, false)) {
            return new MatchResult(false, "屏幕上没有包含「" + c.visibleTextContains + "」的文本");
        }
        if (c.textGone != null && hasText(snap, c.textGone, true, true)) {
            return new MatchResult(false, "文本「" + c.textGone + "」仍在屏幕上");
        }
        if (c.textEquals != null && !hasExactText(snap, c.textEquals)) {
            return new MatchResult(false, "屏幕/输入框中没有与「" + c.textEquals + "」完全一致的文本"
                    + exactTextDetail(snap));
        }
        if (c.resourceId != null) {
            FindResult f = findByResourceId(c.resourceId, null);
            if (!f.found) {
                return new MatchResult(false, "没有 resource_id 为 " + c.resourceId + " 的可见节点");
            }
        }
        if (c.focusedEdit) {
            PerceptionProvider.Snapshot s2 = perception.snapshotLight();
            if (s2.focusedNode == null) {
                return new MatchResult(false, "没有获得焦点的输入框");
            }
        }
        return new MatchResult(true, "");
    }

    /** 输入框内容 / 焦点节点文本 / 可见文本中是否存在与目标完全一致（trim 后）的一条 */
    private boolean hasExactText(PerceptionProvider.Snapshot snap, String target) {
        if (snap == null || target == null) {
            return false;
        }
        String want = target.trim();
        for (String t : snap.editableTexts) {
            if (t != null && t.trim().equals(want)) {
                return true;
            }
        }
        if (snap.focusedNode != null) {
            String ft = snap.focusedNode.optString("text", "").trim();
            if (!ft.isEmpty() && ft.equals(want)) {
                return true;
            }
        }
        for (String t : snap.visibleTexts) {
            if (t != null && t.trim().equals(want)) {
                return true;
            }
        }
        return false;
    }

    /** 失败时附上当前输入框与可见文本摘要，便于 Planner 判断差异 */
    private static String exactTextDetail(PerceptionProvider.Snapshot snap) {
        if (snap == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder("（当前输入框内容：");
        if (snap.editableTexts.isEmpty()) {
            sb.append("无");
        } else {
            for (int i = 0; i < snap.editableTexts.size() && i < 4; i++) {
                if (i > 0) sb.append(" / ");
                sb.append('「').append(snap.editableTexts.get(i)).append('」');
            }
        }
        sb.append("；可见文本前 6 条：");
        for (int i = 0; i < snap.visibleTexts.size() && i < 6; i++) {
            if (i > 0) sb.append(" / ");
            sb.append('「').append(snap.visibleTexts.get(i)).append('」');
        }
        return sb.append("）").toString();
    }

    private boolean hasText(PerceptionProvider.Snapshot snap, String target,
                            boolean exact, boolean anyLength) {
        for (String t : snap.visibleTexts) {
            // OCR 文本常与目标文案有出入（如「发送」识别成「发送消息」）：OCR 来源放宽为包含匹配
            boolean hit = exact
                    ? (t.equals(target) || (snap.ocrUsed && t.contains(target)))
                    : t.contains(target);
            if (hit) {
                return true;
            }
        }
        // 快照摘要只收 ≤120 字符文本，长文本走控件树直查兜底（虚拟屏无控件树，跳过）
        if (!anyLength && target.length() > 120) {
            return false;
        }
        if (perception.display() > 0) {
            return false;
        }
        AccessibilityNodeInfo root = com.shizuku.toolbox.service.UiTreeService.rootOrNull(1500);
        if (root == null) {
            return false;
        }
        try {
            return containsText(root, target, exact, 0, 400);
        } finally {
            root.recycle();
        }
    }

    private boolean containsText(AccessibilityNodeInfo n, String target, boolean exact, int depth, int budget) {
        if (n == null || depth > 50 || budget <= 0) {
            return false;
        }
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        String ts = t == null ? "" : t.toString();
        String ds = d == null ? "" : d.toString();
        if ((exact && ts.equals(target)) || (!exact && ts.contains(target))
                || (exact && ds.equals(target)) || (!exact && ds.contains(target))) {
            return true;
        }
        int children = n.getChildCount();
        for (int i = 0; i < children && budget > 0; i++) {
            budget--;
            try {
                if (containsText(n.getChild(i), target, exact, depth + 1, budget)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    // ------------------------------------------------------------ Selector 查找

    public static final class FindResult {
        public boolean found;
        public List<AccessibilityNodeInfo> matches = new ArrayList<>(); // 未 recycle 的原始节点
        public List<JSONObject> candidates = new ArrayList<>();         // 供 AMBIGUOUS_MATCH 摘要
        public int[] center;      // {x, y}
        public String detail = "";

        /** 调用方使用完候选摘要后调用；只 recycle matches */
        public void recycleAll() {
            for (AccessibilityNodeInfo n : matches) {
                try {
                    n.recycle();
                } catch (Throwable ignored) {
                }
            }
            matches.clear();
        }
    }

    /** 按 selector 查找控件。多匹配且未指定 index 时 found=true 但 candidates.size()>1。 */
    public FindResult find(AgentModels.Selector sel) {
        FindResult r = new FindResult();
        if (sel == null || sel.isEmpty()) {
            r.detail = "selector 为空";
            return r;
        }
        if (perception.display() > 0) {
            r.detail = "虚拟屏（display " + perception.display()
                    + "）没有无障碍控件树，不能按 selector 查找控件；"
                    + "请用 agent_get_state 返回的 OCR 可见文本 / ocr_find 取坐标，改用 tap / swipe 动作";
            return r;
        }
        AccessibilityNodeInfo root = com.shizuku.toolbox.service.UiTreeService.rootOrNull(2500);
        if (root == null) {
            r.detail = "无障碍服务未连接，控件查找不可用（可改用 tap 坐标兜底，或用 ocr_find 定位）";
            return r;
        }
        Pattern pattern = null;
        if (sel.regex && (sel.text != null || sel.textContains != null)) {
            try {
                pattern = Pattern.compile(sel.text != null ? sel.text : sel.textContains);
            } catch (Throwable t) {
                r.detail = "正则不合法：" + t.getMessage();
                root.recycle();
                return r;
            }
        }
        List<AccessibilityNodeInfo> hits = new ArrayList<>();
        int totalNodes = 0;
        try {
            totalNodes = countTree(root, 0, 600);
            walkFind(root, 0, sel, pattern, hits, 600);
        } finally {
            root.recycle();
        }
        if (hits.isEmpty()) {
            if (totalNodes <= 1) {
                // 微信等屏蔽无障碍的应用：控件树只有空节点。不能说成「没有该节点」，否则模型会直接放弃
                r.detail = "当前页面无障碍控件树为空（应用屏蔽了无障碍，如微信），不是页面上没有该元素："
                        + "请改用 ocr_find(text=..., click=true) 定位，或用 agent_get_state 的 visible_items"
                        + "（center_x/center_y）走 tap 坐标动作，不要因控件树为空而停止任务";
            } else {
                r.detail = "没有匹配 " + sel.describe() + " 的可见节点";
            }
            return r;
        }
        if (hits.size() > 1 && sel.index < 0) {
            r.found = true;
            r.matches = hits;
            for (AccessibilityNodeInfo n : hits) {
                r.candidates.add(PerceptionProvider.nodeJson(n));
            }
            r.detail = "匹配到 " + hits.size() + " 个节点，需要 index 或更精确的 selector 消歧";
            return r;
        }
        AccessibilityNodeInfo chosen = hits.get(sel.index >= 0
                ? Math.min(sel.index, hits.size() - 1) : 0);
        android.graphics.Rect b = new android.graphics.Rect();
        chosen.getBoundsInScreen(b);
        r.found = true;
        r.matches = hits;   // 全部交给调用方 recycle
        r.center = new int[]{b.centerX(), b.centerY()};
        r.candidates.add(PerceptionProvider.nodeJson(chosen));
        r.detail = "";
        return r;
    }

    /** 统计控件树节点数（区分「页面确实没有该元素」与「控件树为空被应用屏蔽」） */
    private static int countTree(AccessibilityNodeInfo node, int depth, int budget) {
        if (node == null || depth > 50 || budget <= 0) {
            return 0;
        }
        int n = 1;
        int children = node.getChildCount();
        for (int i = 0; i < children && n < budget; i++) {
            try {
                n += countTree(node.getChild(i), depth + 1, budget - n);
            } catch (Throwable ignored) {
            }
        }
        return n;
    }

    private void walkFind(AccessibilityNodeInfo node, int depth, AgentModels.Selector sel,
                          Pattern pattern, List<AccessibilityNodeInfo> hits, int budget) {
        if (node == null || depth > 50 || hits.size() >= 20 || budget <= 0) {
            return;
        }
        budget--;
        if (matches(node, sel, pattern)) {
            hits.add(node);
        }
        int children = node.getChildCount();
        for (int i = 0; i < children && hits.size() < 20 && budget > 0; i++) {
            try {
                walkFind(node.getChild(i), depth + 1, sel, pattern, hits, budget);
            } catch (Throwable ignored) {
            }
        }
    }

    private boolean matches(AccessibilityNodeInfo n, AgentModels.Selector sel, Pattern pattern) {
        CharSequence t = n.getText();
        CharSequence d = n.getContentDescription();
        String text = t == null ? "" : t.toString();
        String desc = d == null ? "" : d.toString();
        String id = n.getViewIdResourceName();
        CharSequence cls = n.getClassName();
        String className = cls == null ? "" : cls.toString();

        if (sel.resourceId != null) {
            if (id == null || !idEquals(id, sel.resourceId)) {
                return false;
            }
        }
        if (sel.contentDescription != null && !desc.equals(sel.contentDescription)) {
            return false;
        }
        if (sel.text != null) {
            boolean ok = pattern != null
                    ? (pattern.matcher(text).find() || pattern.matcher(desc).find())
                    : (text.equals(sel.text) || desc.equals(sel.text));
            if (!ok) {
                return false;
            }
        }
        if (sel.textContains != null && pattern == null) {
            if (!text.contains(sel.textContains) && !desc.contains(sel.textContains)) {
                return false;
            }
        }
        if (sel.className != null) {
            String simple = className.contains(".")
                    ? className.substring(className.lastIndexOf('.') + 1) : className;
            if (!className.equals(sel.className) && !simple.equals(sel.className)) {
                return false;
            }
        }
        if (sel.clickable != null && n.isClickable() != sel.clickable) {
            return false;
        }
        if (sel.editable != null && n.isEditable() != sel.editable) {
            return false;
        }
        if (sel.focused != null && n.isFocused() != sel.focused) {
            return false;
        }
        // 可见性：至少要有面积
        android.graphics.Rect b = new android.graphics.Rect();
        n.getBoundsInScreen(b);
        return b.width() > 0 && b.height() > 0;
    }

    /** 支持 pkg:id/name 与裸 name 两种写法 */
    private static boolean idEquals(String actual, String wanted) {
        if (actual.equals(wanted)) {
            return true;
        }
        int ia = actual.indexOf('/');
        String bareA = ia >= 0 ? actual.substring(ia + 1) : actual;
        int iw = wanted.indexOf('/');
        String bareW = iw >= 0 ? wanted.substring(iw + 1) : wanted;
        return bareA.equals(bareW);
    }

    private FindResult findByResourceId(String id, FindResult reuse) {
        AgentModels.Selector s = new AgentModels.Selector();
        s.resourceId = id;
        return find(s);
    }
}
