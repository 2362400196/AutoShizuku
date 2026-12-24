package com.shizuku.toolbox.agent;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 轨迹库（技能库）：设备端持久化的「验证过的操作经验」。
 *
 * 设计（与云端 Planner 的分工）：
 * - 意图消歧（"打开抖音"→搜索/刷视频/进商城）不在这里做，属于 Planner 层；
 * - 本库只存参数化的原子技能（skill_id + steps 模板 + 参数占位符 + 终态校验）；
 * - 两类来源：
 *   taught   —— 云端通过 agent_skill_save 显式教入（参数化模板，可复用）；
 *   recorded —— 计划执行成功后自动录制的原始轨迹（agent_execute_plan 成功即写，
 *               skill_id = "recorded/<plan_id>"，供云端观察后提炼升级为 taught 技能）。
 * - 命中即本地重放（秒级），未命中降级为云端教学；执行结果回写 stats。
 */
public final class TrajectoryStore {

    private static final String TAG = "TrajectoryStore";
    private static final String DB_NAME = "agent_trajectories.db";
    private static final String TABLE = "skills";

    private static volatile TrajectoryStore sInstance;

    public static TrajectoryStore init(Context appContext) {
        if (sInstance == null) {
            synchronized (TrajectoryStore.class) {
                if (sInstance == null) {
                    sInstance = new TrajectoryStore(appContext.getApplicationContext());
                }
            }
        }
        return sInstance;
    }

    public static TrajectoryStore get() {
        if (sInstance == null) {
            throw new IllegalStateException("TrajectoryStore 未初始化");
        }
        return sInstance;
    }

    private final SQLiteOpenHelper helper;

    private TrajectoryStore(Context appContext) {
        this.helper = new SQLiteOpenHelper(appContext, DB_NAME, null, 2) {
            @Override
            public void onCreate(SQLiteDatabase db) {
                db.execSQL("CREATE TABLE IF NOT EXISTS " + TABLE + " ("
                        + "skill_id TEXT PRIMARY KEY NOT NULL,"
                        + "app_package TEXT NOT NULL DEFAULT '',"
                        + "intent_desc TEXT NOT NULL DEFAULT '',"
                        + "params TEXT NOT NULL DEFAULT '[]',"      // 参数名数组
                        + "steps TEXT NOT NULL DEFAULT '[]',"       // 动作模板数组（可含 {param} 占位）
                        + "verify TEXT NOT NULL DEFAULT '{}',"      // 终态校验条件（JSON 条件）
                        + "notes TEXT NOT NULL DEFAULT '',"
                        + "source TEXT NOT NULL DEFAULT 'taught',"  // taught | recorded
                        + "auto_reset_retry INTEGER NOT NULL DEFAULT 0," // 失败自动强杀冷启动重跑（无副作用技能用）
                        + "success_count INTEGER NOT NULL DEFAULT 0,"
                        + "fail_count INTEGER NOT NULL DEFAULT 0,"
                        + "last_success_ms INTEGER NOT NULL DEFAULT 0,"
                        + "created_ms INTEGER NOT NULL DEFAULT 0,"
                        + "updated_ms INTEGER NOT NULL DEFAULT 0)");
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_" + TABLE + "_app ON " + TABLE + "(app_package)");
            }

            @Override
            public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
                if (oldVersion < 2) {
                    db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN auto_reset_retry INTEGER NOT NULL DEFAULT 0");
                }
            }
        };
    }

    // ------------------------------------------------------------ 技能 CRUD

    /** 保存/覆盖技能。skill: {skill_id, app_package, intent_desc, params:[], steps:[], verify:{}, notes?} */
    public void upsertSkill(JSONObject skill) throws Exception {
        String id = skill.optString("skill_id", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        JSONArray steps = skill.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            throw new IllegalArgumentException("缺少 steps（动作模板数组）");
        }
        // steps 里每项必须是带 type 的合法动作骨架
        for (int i = 0; i < steps.length(); i++) {
            JSONObject a = steps.optJSONObject(i);
            if (a == null || a.optString("type", "").isEmpty()) {
                throw new IllegalArgumentException("steps[" + i + "] 不是合法动作（缺 type）");
            }
        }
        long now = System.currentTimeMillis();
        JSONObject existing = getSkill(id);
        ContentValues cv = new ContentValues();
        cv.put("skill_id", id);
        cv.put("app_package", skill.optString("app_package", existing == null ? "" : existing.optString("app_package")));
        cv.put("intent_desc", skill.optString("intent_desc", existing == null ? "" : existing.optString("intent_desc")));
        JSONArray params = skill.optJSONArray("params");
        cv.put("params", params == null
                ? (existing == null ? "[]" : existing.optString("params", "[]"))
                : params.toString());
        cv.put("steps", steps.toString());
        JSONObject verify = skill.optJSONObject("verify");
        cv.put("verify", verify == null
                ? (existing == null ? "{}" : existing.optString("verify", "{}"))
                : verify.toString());
        cv.put("notes", skill.optString("notes", existing == null ? "" : existing.optString("notes")));
        cv.put("source", skill.optString("source", existing == null ? "taught" : existing.optString("source", "taught")));
        cv.put("auto_reset_retry", skill.optBoolean("auto_reset_retry", false) ? 1 : 0);
        cv.put("updated_ms", now);
        if (existing == null) {
            cv.put("created_ms", now);
            helper.getWritableDatabase().insertWithOnConflict(TABLE, null, cv,
                    SQLiteDatabase.CONFLICT_REPLACE);
        } else {
            // 保留历史统计
            cv.put("success_count", existing.optInt("success_count", 0));
            cv.put("fail_count", existing.optInt("fail_count", 0));
            cv.put("last_success_ms", existing.optLong("last_success_ms", 0));
            cv.put("created_ms", existing.optLong("created_ms", now));
            helper.getWritableDatabase().update(TABLE, cv, "skill_id=?", new String[]{id});
        }
    }

    public JSONObject getSkill(String id) {
        if (id == null || id.isEmpty()) {
            return null;
        }
        Cursor c = helper.getReadableDatabase().query(TABLE, null,
                "skill_id=?", new String[]{id}, null, null, null);
        try {
            if (c.moveToFirst()) {
                return rowToJson(c);
            }
            return null;
        } finally {
            c.close();
        }
    }

    /** 列出技能；appPackage 为空则全部。按成功次数降序、最近成功降序。 */
    public JSONArray listSkills(String appPackage) {
        Cursor c = helper.getReadableDatabase().query(TABLE, null,
                (appPackage == null || appPackage.isEmpty()) ? null : "app_package=?",
                (appPackage == null || appPackage.isEmpty()) ? null : new String[]{appPackage},
                null, null, "success_count DESC, last_success_ms DESC");
        JSONArray arr = new JSONArray();
        try {
            while (c.moveToNext()) {
                arr.put(rowToJson(c));
            }
        } finally {
            c.close();
        }
        return arr;
    }

    public boolean deleteSkill(String id) {
        return helper.getWritableDatabase().delete(TABLE, "skill_id=?", new String[]{id}) > 0;
    }

    /** 执行统计回写 */
    public void recordResult(String id, boolean success) {
        JSONObject s = getSkill(id);
        if (s == null) {
            return;
        }
        ContentValues cv = new ContentValues();
        cv.put("success_count", s.optInt("success_count", 0) + (success ? 1 : 0));
        cv.put("fail_count", s.optInt("fail_count", 0) + (success ? 0 : 1));
        if (success) {
            cv.put("last_success_ms", System.currentTimeMillis());
        }
        cv.put("updated_ms", System.currentTimeMillis());
        try {
            helper.getWritableDatabase().update(TABLE, cv, "skill_id=?", new String[]{id});
        } catch (Exception e) {
            Log.w(TAG, "recordResult", e);
        }
    }

    // ------------------------------------------------------------ 自动录制

    /**
     * 计划执行成功后自动录制原始轨迹（source=recorded，skill_id="recorded/<plan_id>"）。
     * 仅做原样留档；提炼/参数化是云端的事（观察后用 agent_skill_save 写 taught 技能）。
     */
    public void recordRun(JSONObject planJson) {
        try {
            String planId = planJson.optString("plan_id", "");
            if (planId.isEmpty()) {
                return;
            }
            JSONObject skill = new JSONObject()
                    .put("skill_id", "recorded/" + planId)
                    .put("app_package", guessForegroundPackage(planJson))
                    .put("intent_desc", planJson.optString("goal", ""))
                    .put("params", new JSONArray())
                    .put("steps", planJson.optJSONArray("actions"))
                    .put("verify", planJson.optJSONObject("completion") == null
                            ? new JSONObject() : planJson.optJSONObject("completion"))
                    .put("notes", "自动录制于 " + System.currentTimeMillis()
                            + "，待云端提炼为 taught 技能")
                    .put("source", "recorded");
            upsertSkill(skill);
        } catch (Exception e) {
            Log.w(TAG, "recordRun", e);
        }
    }

    private String guessForegroundPackage(JSONObject planJson) {
        // 从首个 launch_app 动作推断所属应用；否则留空
        JSONArray actions = planJson.optJSONArray("actions");
        if (actions != null) {
            for (int i = 0; i < actions.length(); i++) {
                JSONObject a = actions.optJSONObject(i);
                if (a != null && "launch_app".equals(a.optString("type"))) {
                    String pkg = a.optJSONObject("args") == null
                            ? "" : a.optJSONObject("args").optString("package", "");
                    if (!pkg.isEmpty()) {
                        return pkg;
                    }
                }
            }
        }
        return "";
    }

    // ------------------------------------------------------------ 参数替换

    /**
     * 将 steps 模板中的 "{param}" 占位替换为实际参数值，返回可直接 parsePlan 的 actions。
     * 规则：字符串整体等于 "{key}" 且参数为数值/布尔 → 直接使用该类型值（可放坐标等）；
     * 其余在字符串内部做子串替换。
     */
    public static JSONArray applyParams(JSONArray steps, JSONObject params) throws Exception {
        JSONObject p = params == null ? new JSONObject() : params;
        JSONArray out = new JSONArray();
        for (int i = 0; i < steps.length(); i++) {
            out.put(substitute(steps.get(i), p));
        }
        return out;
    }

    private static Object substitute(Object value, JSONObject params) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject src = (JSONObject) value;
            JSONObject dst = new JSONObject();
            java.util.Iterator<String> it = src.keys();
            while (it.hasNext()) {
                String k = it.next();
                dst.put(k, substitute(src.opt(k), params));
            }
            return dst;
        }
        if (value instanceof JSONArray) {
            JSONArray src = (JSONArray) value;
            JSONArray dst = new JSONArray();
            for (int i = 0; i < src.length(); i++) {
                dst.put(substitute(src.opt(i), params));
            }
            return dst;
        }
        if (value instanceof String) {
            String s = (String) value;
            java.util.regex.Matcher m =
                    java.util.regex.Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_]*)\\}").matcher(s);
            // 整串单占位 → 尝试类型透传
            if (m.matches()) {
                Object v = params.opt(m.group(1));
                if (v instanceof Integer || v instanceof Long || v instanceof Double
                        || v instanceof Boolean || v instanceof JSONObject || v instanceof JSONArray) {
                    return v;
                }
            }
            StringBuffer sb = new StringBuffer();
            m.reset();
            while (m.find()) {
                Object v = params.opt(m.group(1));
                m.appendReplacement(sb,
                        java.util.regex.Matcher.quoteReplacement(
                                v == null ? m.group(0) : String.valueOf(v)));
            }
            m.appendTail(sb);
            return sb.toString();
        }
        return value;
    }

    // ------------------------------------------------------------ 序列化

    private JSONObject rowToJson(Cursor c) {
        try {
            return rowToJsonInner(c);
        } catch (Exception e) {
            Log.w(TAG, "rowToJson", e);
            return new JSONObject();
        }
    }

    private JSONObject rowToJsonInner(Cursor c) throws Exception {
        JSONObject o = new JSONObject();
        o.put("skill_id", c.getString(c.getColumnIndexOrThrow("skill_id")));
        o.put("app_package", c.getString(c.getColumnIndexOrThrow("app_package")));
        o.put("intent_desc", c.getString(c.getColumnIndexOrThrow("intent_desc")));
        o.put("params", new JSONArray(c.getString(c.getColumnIndexOrThrow("params"))));
        o.put("verify", new JSONObject(c.getString(c.getColumnIndexOrThrow("verify"))));
        o.put("notes", c.getString(c.getColumnIndexOrThrow("notes")));
        o.put("source", c.getString(c.getColumnIndexOrThrow("source")));
        o.put("auto_reset_retry", c.getInt(c.getColumnIndexOrThrow("auto_reset_retry")) == 1);
        o.put("success_count", c.getInt(c.getColumnIndexOrThrow("success_count")));
        o.put("fail_count", c.getInt(c.getColumnIndexOrThrow("fail_count")));
        o.put("last_success_ms", c.getLong(c.getColumnIndexOrThrow("last_success_ms")));
        o.put("created_ms", c.getLong(c.getColumnIndexOrThrow("created_ms")));
        o.put("updated_ms", c.getLong(c.getColumnIndexOrThrow("updated_ms")));
        // steps 体积较大：list 接口不返回，getSkill 单独附带
        return o;
    }

    /** getSkill 附带 steps（列表不返回，避免大响应） */
    public JSONObject getSkillWithSteps(String id) throws Exception {
        JSONObject o = getSkill(id);
        if (o == null) {
            return null;
        }
        Cursor c = helper.getReadableDatabase().query(TABLE,
                new String[]{"steps"}, "skill_id=?", new String[]{id}, null, null, null);
        try {
            if (c.moveToFirst()) {
                o.put("steps", new JSONArray(c.getString(0)));
            }
        } finally {
            c.close();
        }
        return o;
    }
}
