package com.shizuku.toolbox.record;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 录制脚本存储：App 私有目录 files/recordings/<name>.json。
 * 文件格式：{"name":…, "createdAt":毫秒, "steps":[…与 actions 工具相同的步骤对象…]}
 */
public final class RecordingStore {

    private static final String TAG = "RecordingStore";

    private RecordingStore() {
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "recordings");
        if (!d.exists() && !d.mkdirs()) {
            Log.w(TAG, "cannot create recordings dir");
        }
        return d;
    }

    /** 清洗文件名里的非法字符 */
    public static String sanitize(String name) {
        String s = name == null ? "" : name.trim();
        s = s.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]", "_");
        if (s.length() > 40) {
            s = s.substring(0, 40);
        }
        return s;
    }

    public static boolean save(Context ctx, String name, List<JSONObject> steps) {
        String safe = sanitize(name);
        if (safe.isEmpty() || steps == null || steps.isEmpty()) {
            return false;
        }
        try {
            JSONObject doc = new JSONObject();
            doc.put("name", safe);
            doc.put("createdAt", System.currentTimeMillis());
            JSONArray arr = new JSONArray();
            for (JSONObject s : steps) {
                arr.put(s);
            }
            doc.put("steps", arr);
            File f = new File(dir(ctx), safe + ".json");
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(doc.toString().getBytes(StandardCharsets.UTF_8));
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "save failed", t);
            return false;
        }
    }

    /** 读取一条录制，找不到返回 null */
    public static JSONObject load(Context ctx, String name) {
        File f = new File(dir(ctx), sanitize(name) + ".json");
        if (!f.exists()) {
            return null;
        }
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int read = in.read(buf);
            if (read <= 0) {
                return null;
            }
            return new JSONObject(new String(buf, 0, read, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "load failed", t);
            return null;
        }
    }

    /** 列出全部录制（按创建时间倒序）：[{name, createdAt, stepCount}] */
    public static JSONArray list(Context ctx) {
        JSONArray out = new JSONArray();
        File[] files = dir(ctx).listFiles((d, n) -> n.endsWith(".json"));
        if (files == null) {
            return out;
        }
        List<File> sorted = new ArrayList<>();
        Collections.addAll(sorted, files);
        sorted.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        for (File f : sorted) {
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[(int) f.length()];
                int read = in.read(buf);
                if (read <= 0) {
                    continue;
                }
                JSONObject doc = new JSONObject(new String(buf, 0, read, StandardCharsets.UTF_8));
                JSONObject item = new JSONObject();
                item.put("name", doc.optString("name", f.getName()));
                item.put("createdAt", doc.optLong("createdAt", f.lastModified()));
                item.put("stepCount", doc.optJSONArray("steps") == null ? 0 : doc.optJSONArray("steps").length());
                out.put(item);
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    public static boolean delete(Context ctx, String name) {
        File f = new File(dir(ctx), sanitize(name) + ".json");
        return f.exists() && f.delete();
    }
}
