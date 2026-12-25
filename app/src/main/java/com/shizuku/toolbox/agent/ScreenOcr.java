package com.shizuku.toolbox.agent;

import android.content.Context;
import android.graphics.Bitmap;

import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.mcp.OcrHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 屏幕 OCR 读取（控件树为空时的兜底感知）。
 *
 * 背景：微信等应用屏蔽无障碍，{@code ui_dump} / {@code find_element} / {@code agent_get_state}
 * 拿到的控件树只有空节点（node_count=1）。只看控件树的模型会把「没有控件节点」当成
 * 「页面为空 / 找不到控件 / 操作失败」而直接停止任务。
 *
 * 这里截屏后走离线 OCR（ShizukuOCR 插件，ML Kit 中文）返回带中心坐标的文字行，
 * 让控件树为空时的状态快照、控件导出与元素查找自动落到 OCR 结果上，继续用 tap 坐标操作。
 * 所有异常都收敛为 {@link Result#error}，不向调用方抛出。
 */
public final class ScreenOcr {

    /** OCR 识别到的一行文字（中心坐标为原始屏幕像素，可直接 tap） */
    public static final class Item {
        public final String text;
        public final int centerX;
        public final int centerY;

        Item(String text, int centerX, int centerY) {
            this.text = text;
            this.centerX = centerX;
            this.centerY = centerY;
        }
    }

    public static final class Result {
        public final List<Item> items = new ArrayList<>();
        /** OCR 是否实际执行成功（成功时即使没识别到文字也为 true） */
        public boolean used;
        /** 失败原因（未安装 OCR 插件 / 截屏失败 / 插件绑定失败等） */
        public String error = "";
        /** 截图宽高（像素，用于过滤状态栏等区域） */
        public int width;
        public int height;

        public boolean ok() {
            return error == null || error.isEmpty();
        }

        /** 去重后的文字列表（≤120 字符，最多 max 条），供状态快照 visible_texts 使用 */
        public List<String> texts(int max) {
            List<String> out = new ArrayList<>();
            for (Item it : items) {
                if (out.size() >= max) break;
                if (!out.contains(it.text)) out.add(it.text);
            }
            return out;
        }

        /** 带坐标的文字条目 JSON：[{text, center_x, center_y}]（最多 max 条） */
        public JSONArray itemsJson(int max) {
            JSONArray arr = new JSONArray();
            for (int i = 0; i < items.size() && i < max; i++) {
                Item it = items.get(i);
                JSONObject o = new JSONObject();
                try {
                    o.put("text", it.text);
                    o.put("center_x", it.centerX);
                    o.put("center_y", it.centerY);
                } catch (Exception ignored) {
                }
                arr.put(o);
            }
            return arr;
        }

        /** 面向模型的文字清单：每行 "(x, y) 文本" */
        public String formatLines(int max) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < items.size() && i < max; i++) {
                Item it = items.get(i);
                if (sb.length() > 0) sb.append('\n');
                sb.append("  (").append(it.centerX).append(", ").append(it.centerY).append(") ")
                        .append(it.text);
            }
            return sb.toString();
        }
    }

    private ScreenOcr() {
    }

    /**
     * 截取屏幕并做离线 OCR。
     *
     * @param display 0=主屏；&gt;0 虚拟屏 displayId
     */
    public static Result read(Context ctx, ShellManager shell, int display) {
        Result r = new Result();
        try {
            if (ctx == null || shell == null) {
                r.error = "上下文不可用";
                return r;
            }
            Bitmap bmp = capture(shell, display);
            if (bmp == null) {
                r.error = display > 0 ? "虚拟屏暂无画面" : "截屏失败";
                return r;
            }
            try {
                r.width = bmp.getWidth();
                r.height = bmp.getHeight();
                JSONArray lines = OcrHelper.recognize(ctx, bmp);
                for (int i = 0; i < lines.length(); i++) {
                    JSONObject o = lines.optJSONObject(i);
                    if (o == null) continue;
                    String t = o.optString("text", "").trim();
                    if (t.isEmpty() || t.length() > 120) continue;
                    int cx = o.optInt("center_x", -1);
                    int cy = o.optInt("center_y", -1);
                    if (cx < 0 || cy < 0) continue;
                    r.items.add(new Item(t, cx, cy));
                }
                r.used = true;
            } finally {
                bmp.recycle();
            }
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.toString() : t.getMessage();
            r.error = msg.length() > 160 ? msg.substring(0, 160) : msg;
            r.used = false;
        }
        return r;
    }

    /** 去重后的文字列表（≤120 字符，最多 max 条），供状态快照 visible_texts 使用 */
    /** 截取当前屏幕（主屏走 Shizuku screencap 回调，虚拟屏走宿主帧），失败返回 null */
    public static Bitmap capture(ShellManager shell, int display) {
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
}
