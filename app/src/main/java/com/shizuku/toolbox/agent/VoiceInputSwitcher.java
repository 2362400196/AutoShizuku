package com.shizuku.toolbox.agent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.accessibility.AccessibilityNodeInfo;

import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.mcp.OcrHelper;
import com.shizuku.toolbox.service.UiTreeService;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * 文本输入前预检（VoiceInputSwitcher）。
 *
 * 背景：部分应用（如微信）的聊天输入栏会停留在「语音输入（按住 说话）」模式：
 * 该模式下点输入区域不会弹出键盘、{@code input text} / 剪贴板粘贴也不会生效（文字被静默丢弃），
 * 只看「输入」这一步结果的模型会直接判失败，而不会先点输入框左侧的「切换为键盘」图标。
 *
 * 这里在真正输入前检测这种状态并自动切回键盘输入：
 * 1) 主屏优先读无障碍控件树：已有聚焦的 EditText 直接放行；底部存在「按住 说话」这类节点则按语音模式处理，
 *    在同一水平带里找文案含「键盘/切换/keyboard」的（可点击）节点点击，再点原语音按钮位置聚焦输入框；
 *    非语音模式但页面有可编辑输入框却无焦点时，自动点一下让它获得焦点。
 * 2) 控件树不可用（微信屏蔽无障碍，得到空树）或虚拟屏：先看软键盘是否已弹出（已弹出直接放行），
 *    否则截屏 + OCR 屏幕底部（距底 6% 以内）找「按住/接住…说话/转文字」提示词；
 *    找到后用像素连通域聚类在文字左侧区域定位切换图标（键盘图标）中心并点击，
 *    若键盘未自动弹出再点原语音按钮中心聚焦输入框，最后以软键盘状态 / OCR 提示消失确认切换成功。
 *
 * 检测/切换失败时不会静默：{@link Result#detected} 为 true 而 {@link Result#switched} 为 false，
 * 调用方应把 {@link Result#message} 作为明确的错误返回给模型（提示先点左边的键盘图标）。
 */
public final class VoiceInputSwitcher {

    /** 检测与自动切换结果（供 text_input / input_text 拼装返回说明与错误） */
    public static final class Result {
        /** 是否检测到输入框处于语音输入模式（底部为「按住 说话」） */
        public boolean detected;
        /** 是否已切回键盘文本输入 / 已聚焦输入框 */
        public boolean switched;
        /** 面向模型 / 用户的中文说明（有动作或检测到语音模式时非空） */
        public String message = "";
    }

    /**
     * 语音输入按钮提示词（OCR 容错：微信「按住 说话」常被识别成「接住说话」「可接住 转文字」等）。
     */
    private static final Pattern VOICE_HINT = Pattern.compile(
            "(按住|接住|按 住|长按)[^。！？!?]{0,6}(说话|说 话|转文字|转 文字|录音|语音)");
    /** 无障碍节点里键盘切换按钮的文案特征（如「切换为键盘」「切换到键盘输入」） */
    private static final Pattern KEYBOARD_HINT = Pattern.compile(
            "键盘|切换输入|切换.*输入方式|keyboard", Pattern.CASE_INSENSITIVE);
    /** 语音输入按钮文字距屏幕底边不超过屏高的 6%（聊天消息气泡不会落在输入栏内） */
    private static final double BOTTOM_MARGIN_RATIO = 0.06;

    private VoiceInputSwitcher() {
    }

    /**
     * 文本输入前预检：输入框若处于语音输入模式，自动切回键盘输入并聚焦输入框。
     * 不抛异常（内部异常忽略，按原流程继续输入）。
     *
     * @param display 0=主屏；&gt;0 虚拟屏 displayId（无控件树/无系统输入法，走截图 OCR 路径）
     */
    public static Result ensureKeyboardMode(Context ctx, ShellManager shell, int display) {
        Result res = new Result();
        try {
            if (display == 0) {
                Result a11y = tryA11y(shell);
                if (a11y != null) {
                    return a11y;
                }
            }
            // 控件树不可用（微信等屏蔽无障碍）或虚拟屏：键盘已弹出时无需任何处理
            if (display == 0 && isImeShown(shell)) {
                return res;
            }
            return tryOcr(ctx, shell, display);
        } catch (Throwable t) {
            // 预检失败不影响后续原有的输入流程，也不产生误导性的错误
            res.detected = false;
            res.switched = false;
            res.message = "";
            return res;
        }
    }

    // ------------------------------------------------------------ 无障碍控件树路径（主屏）

    private static final class TreeScan {
        int nodeCount;
        boolean focusedEditable;
        Rect voiceBounds;
        Rect bottomEditable;
        final List<Rect> keyboardCandidates = new ArrayList<>();
    }

    /** 无障碍树可用时按控件树判断并切换；树为空/不可用返回 null（回退 OCR 路径） */
    private static Result tryA11y(ShellManager shell) {
        AccessibilityNodeInfo root = UiTreeService.rootOrNull(900);
        if (root == null) {
            return null;
        }
        TreeScan scan = new TreeScan();
        try {
            walkTree(root, 0, scan, new int[]{400});
        } finally {
            try {
                root.recycle();
            } catch (Throwable ignored) {
            }
        }
        if (scan.nodeCount < 3) {
            return null; // 空树（微信等屏蔽无障碍导出）：交给截图 + OCR 兜底
        }
        Result res = new Result();
        if (scan.focusedEditable) {
            return res; // 已有焦点输入框：直接可输入
        }
        if (scan.voiceBounds != null) {
            res.detected = true;
            Rect toggle = pickToggle(scan);
            if (toggle == null) {
                res.message = "检测到输入框处于语音输入模式（屏幕底部为「按住 说话」），"
                        + "但未在当前界面找到可点击的键盘切换按钮；请手动点击输入框左侧的键盘图标切回键盘输入后重试";
                return res;
            }
            tap(shell, 0, toggle.centerX(), toggle.centerY());
            sleep(450);
            tap(shell, 0, scan.voiceBounds.centerX(), scan.voiceBounds.centerY());
            sleep(600);
            boolean ok = isImeShown(shell) || focusedEditableNow() || !voicePresentInTree();
            res.switched = ok;
            res.message = ok
                    ? "检测到输入框处于语音输入模式（按住 说话），已自动点击键盘切换按钮并聚焦输入框"
                    : "检测到输入框处于语音输入模式，已尝试自动切回键盘输入但未确认成功；请截屏确认输入栏是否已变为键盘输入";
            return res;
        }
        // 非语音模式：页面有可编辑输入框但都没有焦点（如模型漏了点输入框），自动点一下让它获得焦点
        if (scan.bottomEditable != null) {
            tap(shell, 0, scan.bottomEditable.centerX(), scan.bottomEditable.centerY());
            sleep(350);
            boolean ok = isImeShown(shell) || focusedEditableNow();
            res.switched = ok;
            res.message = ok
                    ? "未检测到焦点输入框，已自动点击页面上的输入框使其获得焦点"
                    : "当前没有获得焦点的输入框，已尝试点击输入框但未确认聚焦成功";
            return res;
        }
        return res;
    }

    private static void walkTree(AccessibilityNodeInfo n, int depth, TreeScan s, int[] budget) {
        if (n == null || depth > 50 || budget[0] <= 0) {
            return;
        }
        budget[0]--;
        s.nodeCount++;
        Rect b = new Rect();
        try {
            n.getBoundsInScreen(b);
        } catch (Throwable ignored) {
        }
        if (b.width() > 0 && b.height() > 0) {
            CharSequence csText = n.getText();
            CharSequence csDesc = n.getContentDescription();
            String text = csText == null ? "" : csText.toString().trim();
            String desc = csDesc == null ? "" : csDesc.toString().trim();
            CharSequence csCls = n.getClassName();
            String cls = csCls == null ? "" : csCls.toString();
            boolean edit = n.isEditable() || cls.endsWith("EditText");
            if (edit) {
                if (n.isFocused()) {
                    s.focusedEditable = true;
                }
                if (s.bottomEditable == null || b.centerY() > s.bottomEditable.centerY()) {
                    s.bottomEditable = new Rect(b);
                }
            }
            if (s.voiceBounds == null && (looksLikeVoiceHint(text) || looksLikeVoiceHint(desc))) {
                s.voiceBounds = new Rect(b);
            }
            if (KEYBOARD_HINT.matcher(text).find() || KEYBOARD_HINT.matcher(desc).find()) {
                Rect click = clickableBounds(n, b);
                if (click != null) {
                    s.keyboardCandidates.add(click);
                }
            }
        }
        int count = 0;
        try {
            count = n.getChildCount();
        } catch (Throwable ignored) {
        }
        for (int i = 0; i < count && budget[0] > 0; i++) {
            AccessibilityNodeInfo c = null;
            try {
                c = n.getChild(i);
            } catch (Throwable ignored) {
            }
            if (c != null) {
                walkTree(c, depth + 1, s, budget);
            }
        }
    }

    /** 节点自身可点击就用自身，否则向上找可点击祖先（最多 4 层）；都没有则退回节点自身边界 */
    private static Rect clickableBounds(AccessibilityNodeInfo n, Rect own) {
        AccessibilityNodeInfo cur = n;
        int hops = 0;
        while (cur != null && hops < 5) {
            try {
                if (cur.isClickable()) {
                    Rect r = new Rect();
                    cur.getBoundsInScreen(r);
                    if (r.width() > 0 && r.height() > 0) {
                        return r;
                    }
                }
                AccessibilityNodeInfo p = cur.getParent();
                if (p == null || p == cur) {
                    break;
                }
                cur = p;
                hops++;
            } catch (Throwable t) {
                break;
            }
        }
        return own != null && own.width() > 0 && own.height() > 0 ? own : null;
    }

    /** 从候选里挑键盘切换按钮：与语音按钮同一水平带，优先在其左侧的 */
    private static Rect pickToggle(TreeScan scan) {
        Rect voice = scan.voiceBounds;
        if (scan.keyboardCandidates.isEmpty()) {
            return null;
        }
        if (voice == null) {
            return scan.keyboardCandidates.get(0);
        }
        Rect best = null;
        int bestScore = Integer.MAX_VALUE;
        for (Rect r : scan.keyboardCandidates) {
            int dy = Math.abs(r.centerY() - voice.centerY());
            if (dy > Math.max(voice.height() * 2, 120)) {
                continue; // 不同排的按钮不要
            }
            int score = dy + (r.centerX() < voice.left ? 0 : 500);
            if (score < bestScore) {
                bestScore = score;
                best = r;
            }
        }
        return best != null ? best : scan.keyboardCandidates.get(0);
    }

    private static boolean focusedEditableNow() {
        TreeScan s = scanQuick(220);
        return s != null && s.focusedEditable;
    }

    private static boolean voicePresentInTree() {
        TreeScan s = scanQuick(220);
        return s != null && s.voiceBounds != null;
    }

    private static TreeScan scanQuick(int budget) {
        AccessibilityNodeInfo root = UiTreeService.rootOrNull(600);
        if (root == null) {
            return null;
        }
        TreeScan s = new TreeScan();
        try {
            walkTree(root, 0, s, new int[]{budget});
        } finally {
            try {
                root.recycle();
            } catch (Throwable ignored) {
            }
        }
        return s;
    }

    // ------------------------------------------------------------ 截图 OCR + 像素聚类路径（微信 / 虚拟屏）

    private static Result tryOcr(Context ctx, ShellManager shell, int display) {
        Result res = new Result();
        final int maxAttempts = 2;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            Bitmap bmp = capture(shell, display);
            if (bmp == null) {
                return res;
            }
            try {
                JSONArray lines;
                try {
                    lines = OcrHelper.recognize(ctx, bmp);
                } catch (Throwable t) {
                    return res; // OCR 插件不可用等：不阻断正常输入
                }
                JSONObject voice = findVoiceLine(lines, bmp.getWidth(), bmp.getHeight());
                if (voice == null) {
                    if (res.detected) {
                        // 上一轮点击切换后，本轮截图底部已无语音提示：切换成功
                        res.switched = true;
                        res.message = "检测到输入框处于语音输入模式，已自动点击键盘切换按钮并切回键盘输入";
                    }
                    return res; // 底部没有语音输入提示：不是语音模式（或已切回键盘）
                }
                res.detected = true;
                JSONArray bounds = voice.optJSONArray("bounds");
                int left = bounds != null && bounds.length() >= 4
                        ? bounds.optInt(0) : voice.optInt("center_x") - 60;
                int top = bounds != null && bounds.length() >= 4
                        ? bounds.optInt(1) : voice.optInt("center_y") - 24;
                int bottom = bounds != null && bounds.length() >= 4
                        ? bounds.optInt(3) : voice.optInt("center_y") + 24;
                int vcx = voice.optInt("center_x");
                int vcy = voice.optInt("center_y");
                int[] toggle = findLeftIconCenter(bmp, left, top, bottom);
                if (toggle == null) {
                    res.message = "检测到输入框处于语音输入模式（屏幕底部为「按住 说话」），"
                            + "但没找到左侧的键盘切换按钮；请先点击输入框左侧的键盘图标切回键盘输入，再重新输入";
                    return res;
                }
                tap(shell, display, toggle[0], toggle[1]);
                sleep(520);
                if (display == 0 && isImeShown(shell)) {
                    // 点击切换按钮后键盘直接弹出：焦点已在输入框
                    res.switched = true;
                    res.message = "检测到输入框处于语音输入模式，已自动点击键盘切换按钮并弹出键盘";
                    return res;
                }
                // 键盘未自动弹出：再点原语音按钮中心（键盘模式下的输入框位置）聚焦输入框
                tap(shell, display, vcx, vcy);
                sleep(600);
                boolean ok;
                if (display == 0 && isImeShown(shell)) {
                    ok = true;
                } else {
                    ok = !bottomVoiceStillThere(ctx, shell, display);
                }
                if (ok) {
                    res.switched = true;
                    res.message = "检测到输入框处于语音输入模式，已自动点击键盘切换按钮并聚焦输入框";
                    return res;
                }
                if (attempt + 1 >= maxAttempts) {
                    res.switched = false;
                    res.message = "检测到输入框处于语音输入模式，已尝试自动切回键盘输入但未确认成功；请截屏确认输入栏是否已变为键盘输入";
                    return res;
                }
                // 未确认成功：重新截图、重新定位切换图标再试一次（不立刻报错）
            } finally {
                try {
                    bmp.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        res.switched = false;
        res.message = "检测到输入框处于语音输入模式，已尝试自动切回键盘输入但未确认成功；请截屏确认输入栏是否已变为键盘输入";
        return res;
    }

    /** 底部（距底边 6% 以内、水平居中附近）找语音输入提示文字块；找不到返回 null */
    private static JSONObject findVoiceLine(JSONArray lines, int w, int h) {
        if (lines == null) {
            return null;
        }
        int maxMargin = (int) Math.max(h * BOTTOM_MARGIN_RATIO, 90);
        JSONObject best = null;
        for (int i = 0; i < lines.length(); i++) {
            JSONObject o = lines.optJSONObject(i);
            if (o == null) {
                continue;
            }
            int cy = o.optInt("center_y");
            int cx = o.optInt("center_x");
            if (cy < h * 0.80 || h - cy > maxMargin) {
                continue;
            }
            if (cx < w * 0.25 || cx > w * 0.80) {
                continue;
            }
            JSONArray b = o.optJSONArray("bounds");
            int bh = b != null && b.length() >= 4 ? b.optInt(3) - b.optInt(1) : 0;
            if (bh > h * 0.07) {
                continue; // 太高的文字块不是输入栏按钮
            }
            if (!looksLikeVoiceHint(o.optString("text", ""))) {
                continue;
            }
            if (best == null || cy > best.optInt("center_y")) {
                best = o;
            }
        }
        return best;
    }

    private static boolean bottomVoiceStillThere(Context ctx, ShellManager shell, int display) {
        Bitmap bmp = capture(shell, display);
        if (bmp == null) {
            return false;
        }
        try {
            JSONArray lines = OcrHelper.recognize(ctx, bmp);
            return findVoiceLine(lines, bmp.getWidth(), bmp.getHeight()) != null;
        } catch (Throwable t) {
            return false;
        } finally {
            try {
                bmp.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 在截图上定位语音按钮左侧的切换图标（通常是键盘图标）中心：
     * 取「语音文字左侧、同一水平带」区域做亮度阈值分割 + 连通域聚类，取面积最大的图形块中心。
     *
     * @return {x, y}；未找到返回 null
     */
    private static int[] findLeftIconCenter(Bitmap bmp, int lineLeft, int lineTop, int lineBottom) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        int lineH = Math.max(12, lineBottom - lineTop);
        int centerY = (lineTop + lineBottom) / 2;
        int x1 = Math.min(w, lineLeft - Math.max(4, lineH / 6));
        if (x1 < 24) {
            return null;
        }
        int halfBand = Math.max(lineH * 2, 100);
        int y0 = Math.max(0, centerY - halfBand);
        int y1 = Math.min(h, centerY + halfBand);
        int rw = x1;
        int rh = y1 - y0;
        if (rw < 16 || rh < 16) {
            return null;
        }
        int[] px = new int[rw * rh];
        try {
            bmp.getPixels(px, 0, rw, 0, y0, rw, rh);
        } catch (Throwable t) {
            return null;
        }
        // 背景亮度 = 直方图众数（亮色模式白底、暗色模式黑底都能自适应）
        int[] hist = new int[64];
        for (int c : px) {
            hist[lum(c) >> 2]++;
        }
        int bgBin = 0;
        for (int i = 1; i < 64; i++) {
            if (hist[i] > hist[bgBin]) {
                bgBin = i;
            }
        }
        int bg = (bgBin << 2) + 2;
        boolean[] fg = new boolean[rw * rh];
        for (int i = 0; i < px.length; i++) {
            fg[i] = Math.abs(lum(px[i]) - bg) > 64;
        }
        boolean[] seen = new boolean[rw * rh];
        int[] stack = new int[rw * rh];
        int bestArea = 0;
        int[] best = null;
        for (int i = 0; i < fg.length; i++) {
            if (!fg[i] || seen[i]) {
                continue;
            }
            int sp = 0;
            stack[sp++] = i;
            seen[i] = true;
            int minX = rw, maxX = -1, minY = rh, maxY = -1, area = 0;
            while (sp > 0) {
                int idx = stack[--sp];
                int x = idx % rw;
                int y = idx / rw;
                area++;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
                if (x > 0 && fg[idx - 1] && !seen[idx - 1]) {
                    seen[idx - 1] = true;
                    stack[sp++] = idx - 1;
                }
                if (x + 1 < rw && fg[idx + 1] && !seen[idx + 1]) {
                    seen[idx + 1] = true;
                    stack[sp++] = idx + 1;
                }
                if (y > 0 && fg[idx - rw] && !seen[idx - rw]) {
                    seen[idx - rw] = true;
                    stack[sp++] = idx - rw;
                }
                if (y + 1 < rh && fg[idx + rw] && !seen[idx + rw]) {
                    seen[idx + rw] = true;
                    stack[sp++] = idx + rw;
                }
            }
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (area < 60) {
                continue; // 噪点
            }
            if (bw < lineH * 0.4 || bh < lineH * 0.4) {
                continue;
            }
            if (bw > rw * 0.7 || bh > rh * 0.9) {
                continue; // 大片背景/边框，不是图标
            }
            if (area > bestArea) {
                bestArea = area;
                best = new int[]{minX, maxX, minY, maxY};
            }
        }
        if (best == null) {
            return null;
        }
        int cx = (best[0] + best[1]) / 2;
        int cy = (best[2] + best[3]) / 2;
        return new int[]{cx, y0 + cy};
    }

    // ------------------------------------------------------------ 基础工具

    private static boolean looksLikeVoiceHint(String raw) {
        if (raw == null) {
            return false;
        }
        String t = raw.trim();
        if (t.length() < 2 || t.length() > 24) {
            return false;
        }
        return VOICE_HINT.matcher(t).find();
    }

    private static int lum(int c) {
        int r = (c >> 16) & 0xFF;
        int g = (c >> 8) & 0xFF;
        int b = c & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000;
    }

    /** 软键盘是否正在显示（dumpsys input_method 的 mInputShown） */
    private static boolean isImeShown(ShellManager shell) {
        try {
            ShellManager.ExecResult r = shell.execSync(
                    "dumpsys input_method | grep -E 'mInputShown=' | head -4", 6);
            String out = r == null || r.output == null ? "" : r.output;
            return out.contains("mInputShown=true");
        } catch (Throwable t) {
            return false;
        }
    }

    /** 截屏：display=0 走 shell screencap 回调；display&gt;0 走虚拟屏帧；失败返回 null */
    private static Bitmap capture(ShellManager shell, int display) {
        try {
            if (display > 0) {
                return shell.vdScreenshotSync();
            }
            final CountDownLatch latch = new CountDownLatch(1);
            final AtomicReference<Bitmap> bmp = new AtomicReference<>();
            shell.screenshot((bitmap, error) -> {
                bmp.set(bitmap);
                latch.countDown();
            });
            if (!latch.await(12, TimeUnit.SECONDS)) {
                return null;
            }
            return bmp.get();
        } catch (Throwable t) {
            return null;
        }
    }

    private static void tap(ShellManager shell, int display, int x, int y) {
        try {
            String in = display > 0 ? "input -d " + display + " " : "input ";
            shell.execSync(in + "tap " + x + " " + y, 8);
        } catch (Throwable ignored) {
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
