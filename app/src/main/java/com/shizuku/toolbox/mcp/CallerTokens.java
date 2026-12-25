package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 调用方令牌（按模型 / 客户端区分权限）：
 * 在 App「设置」页本机创建，每个令牌有名称（如「模型A」）和信任开关（免逐动作风险确认）。
 * 与主访问令牌（McpConfig.getToken）并存：主令牌照常可用，但始终按普通调用方处理（需逐动作确认）。
 * 令牌列表只保存在本机 SharedPreferences，MCP 工具无法创建/修改/提权，避免远程模型自我提权。
 */
public final class CallerTokens {

    private static final String PREFS = "mcp_config";
    private static final String KEY_LIST = "caller_tokens";

    private CallerTokens() {
    }

    public static final class Entry {
        public String id = "";
        public String name = "";
        public String token = "";
        public boolean trusted;
        public long createdAt;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static List<Entry> loadRaw(Context ctx) {
        List<Entry> out = new ArrayList<>();
        try {
            String raw = prefs(ctx).getString(KEY_LIST, "");
            if (raw == null || raw.isEmpty()) {
                return out;
            }
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                Entry e = new Entry();
                e.id = o.optString("id", "");
                e.name = o.optString("name", "");
                e.token = o.optString("token", "");
                e.trusted = o.optBoolean("trusted", false);
                e.createdAt = o.optLong("created_at", 0);
                if (!e.id.isEmpty() && !e.token.isEmpty()) {
                    out.add(e);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void saveRaw(Context ctx, List<Entry> list) {
        JSONArray arr = new JSONArray();
        for (Entry e : list) {
            try {
                arr.put(new JSONObject()
                        .put("id", e.id)
                        .put("name", e.name)
                        .put("token", e.token)
                        .put("trusted", e.trusted)
                        .put("created_at", e.createdAt));
            } catch (Throwable ignored) {
            }
        }
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).apply();
    }

    public static synchronized List<Entry> list(Context ctx) {
        return loadRaw(ctx);
    }

    public static synchronized Entry findById(Context ctx, String id) {
        for (Entry e : loadRaw(ctx)) {
            if (e.id.equals(id)) {
                return e;
            }
        }
        return null;
    }

    /** 按令牌值查找（常量时间比较）；找不到返回 null */
    public static synchronized Entry findByToken(Context ctx, String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        String t = token.trim();
        for (Entry e : loadRaw(ctx)) {
            if (constantTimeEquals(e.token, t)) {
                return e;
            }
        }
        return null;
    }

    public static synchronized Entry create(Context ctx, String name, boolean trusted) {
        String n = name == null ? "" : name.trim();
        if (n.length() > 40) {
            n = n.substring(0, 40);
        }
        List<Entry> list = loadRaw(ctx);
        Entry e = new Entry();
        e.id = generateId();
        e.name = n.isEmpty() ? ("调用方" + (list.size() + 1)) : n;
        e.token = generateToken();
        e.trusted = trusted;
        e.createdAt = System.currentTimeMillis();
        list.add(e);
        saveRaw(ctx, list);
        return e;
    }

    public static synchronized boolean setTrusted(Context ctx, String id, boolean trusted) {
        List<Entry> list = loadRaw(ctx);
        boolean changed = false;
        for (Entry e : list) {
            if (e.id.equals(id)) {
                e.trusted = trusted;
                changed = true;
                break;
            }
        }
        if (changed) {
            saveRaw(ctx, list);
        }
        return changed;
    }

    public static synchronized boolean delete(Context ctx, String id) {
        List<Entry> list = loadRaw(ctx);
        boolean removed = false;
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).id.equals(id)) {
                list.remove(i);
                removed = true;
            }
        }
        if (removed) {
            saveRaw(ctx, list);
        }
        return removed;
    }

    /** 生成 32 位十六进制随机令牌 */
    public static String generateToken() {
        byte[] bytes = new byte[16];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static String generateId() {
        byte[] bytes = new byte[6];
        new SecureRandom().nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b & 0xff));
        }
        return sb.toString();
    }

    private static boolean constantTimeEquals(String a, String b) {
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        return MessageDigest.isEqual(x, y);
    }
}
