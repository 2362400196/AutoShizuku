package com.shizuku.toolbox.agent;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import com.shizuku.toolbox.agent.skill.SkillPackage;
import com.shizuku.toolbox.agent.skill.SkillRegistry;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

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
 *   package  —— v1.29 Skill 标准 v1 技能包（SkillRegistry 安装的 manifest/schema/workflow/verifier），
 *               本表仅作为 agent_skill_run 查询用的镜像 + 执行统计；文件包为源（filesDir/skills/）。
 * - 第二轮改造：
 *   · 录制默认脱敏：input_text 的实际文本替换为 {text} 占位符并登记参数，敏感字段直接打码；
 *   · recorded 技能默认保留 7 天（expires_ms），自动清理过期与超量记录；
 *   · 技能带 version / precondition / max_replays / max_fail_streak 等重放安全元数据。
 */
public final class TrajectoryStore {

    private static final String TAG = "TrajectoryStore";
    private static final String DB_NAME = "agent_trajectories.db";
    private static final String TABLE = "skills";
    private static final int DB_VERSION = 4;

    /** recorded 技能默认保留期：7 天 */
    public static final long RECORDED_TTL_MS = 7L * 24L * 3600L * 1000L;
    /** recorded 技能最多保留条数（超出删除最旧） */
    public static final int MAX_RECORDED_SKILLS = 40;
    /** 默认最大重放次数（技能未显式设置 max_replays 时） */
    public static final int DEFAULT_MAX_REPLAYS = 50;
    /** 默认连续失败熔断阈值 */
    public static final int DEFAULT_MAX_FAIL_STREAK = 3;

    private static volatile TrajectoryStore sInstance;
    private final Context appContext;

    public static TrajectoryStore init(Context appContext) {
        if (sInstance == null) {
            synchronized (TrajectoryStore.class) {
                if (sInstance == null) {
                    sInstance = new TrajectoryStore(appContext.getApplicationContext());
                    try {
                        sInstance.sanitizeLegacyRecorded();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        return sInstance;
    }

    /**
     * 一次性迁移旧版 recorded 轨迹（升级前录制、expires_ms=0）：按当前规则脱敏
     * （input_text 原文替换为 {text} 占位符、敏感字段打码）并补上保留期。
     * 新录制的轨迹都会带 expires_ms（即使 save_input_text=true 也如此），不会命中这里。
     */
    private int sanitizeLegacyRecorded() {
        int fixed = 0;
        try {
            SQLiteDatabase db = helper.getWritableDatabase();
            long now = System.currentTimeMillis();
            java.util.List<String[]> rows = new java.util.ArrayList<>();
            Cursor c = db.query(TABLE, new String[]{"skill_id", "steps", "params", "updated_ms"},
                    "source='recorded' AND expires_ms=0", null, null, null, null);
            try {
                while (c.moveToNext()) {
                    rows.add(new String[]{c.getString(0), c.getString(1), c.getString(2),
                            String.valueOf(c.getLong(3))});
                }
            } finally {
                c.close();
            }
            for (String[] row : rows) {
                try {
                    JSONArray oldSteps = new JSONArray(row[1]);
                    JSONArray oldParams = new JSONArray(row[2]);
                    JSONArray params = new JSONArray();
                    for (int i = 0; i < oldParams.length(); i++) {
                        String pn = oldParams.optString(i, "");
                        if (!pn.isEmpty()) {
                            addParam(params, pn);
                        }
                    }
                    JSONArray masked = new JSONArray();
                    JSONArray kept = new JSONArray();
                    JSONArray clean = sanitizeSteps(oldSteps, false, params, masked, kept);
                    long upd = Long.parseLong(row[3]);
                    long exp = (upd > 0 ? upd : now) + RECORDED_TTL_MS;
                    ContentValues cv = new ContentValues();
                    cv.put("steps", clean.toString());
                    cv.put("params", params.toString());
                    cv.put("redacted", 1);
                    cv.put("expires_ms", exp);
                    fixed += db.update(TABLE, cv, "skill_id=?", new String[]{row[0]});
                } catch (Throwable ignored) {
                    try {
                        ContentValues cv = new ContentValues();
                        cv.put("expires_ms", now + RECORDED_TTL_MS);
                        db.update(TABLE, cv, "skill_id=?", new String[]{row[0]});
                    } catch (Throwable ignored2) {
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "sanitizeLegacyRecorded", t);
        }
        return fixed;
    }

    public static TrajectoryStore get() {
        if (sInstance == null) {
            throw new IllegalStateException("TrajectoryStore 未初始化");
        }
        return sInstance;
    }

    private final SQLiteOpenHelper helper;

    private TrajectoryStore(Context appContext) {
        this.appContext = appContext;
        this.helper = new SQLiteOpenHelper(appContext, DB_NAME, null, DB_VERSION) {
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
                        + "source TEXT NOT NULL DEFAULT 'taught',"  // taught | recorded | package
                        + "auto_reset_retry INTEGER NOT NULL DEFAULT 0," // 失败自动强杀冷启动重跑（无副作用技能用）
                        + "success_count INTEGER NOT NULL DEFAULT 0,"
                        + "fail_count INTEGER NOT NULL DEFAULT 0,"
                        + "last_success_ms INTEGER NOT NULL DEFAULT 0,"
                        + "created_ms INTEGER NOT NULL DEFAULT 0,"
                        + "updated_ms INTEGER NOT NULL DEFAULT 0,"
                        + "version INTEGER NOT NULL DEFAULT 1,"
                        + "precondition TEXT NOT NULL DEFAULT '',"
                        + "total_timeout_ms INTEGER NOT NULL DEFAULT 0,"
                        + "max_replays INTEGER NOT NULL DEFAULT 0,"
                        + "replay_count INTEGER NOT NULL DEFAULT 0,"
                        + "fail_streak INTEGER NOT NULL DEFAULT 0,"
                        + "max_fail_streak INTEGER NOT NULL DEFAULT " + DEFAULT_MAX_FAIL_STREAK + ","
                        + "redacted INTEGER NOT NULL DEFAULT 0,"
                        + "expires_ms INTEGER NOT NULL DEFAULT 0,"
                        // ---- v4（Skill 标准 v1 技能包镜像）
                        + "input_schema TEXT NOT NULL DEFAULT '',"   // input.schema.json（空=无 schema）
                        + "package_version TEXT NOT NULL DEFAULT ''," // 技能包 semver（source=package）
                        + "permissions TEXT NOT NULL DEFAULT '[]')"); // manifest.permissions（声明式最小权限）
                db.execSQL("CREATE INDEX IF NOT EXISTS idx_" + TABLE + "_app ON " + TABLE + "(app_package)");
            }

            @Override
            public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
                if (oldVersion < 2) {
                    try {
                        db.execSQL("ALTER TABLE " + TABLE
                                + " ADD COLUMN auto_reset_retry INTEGER NOT NULL DEFAULT 0");
                    } catch (Exception ignored) {
                    }
                }
                if (oldVersion < 3) {
                    String[] cols = {
                            "version INTEGER NOT NULL DEFAULT 1",
                            "precondition TEXT NOT NULL DEFAULT ''",
                            "total_timeout_ms INTEGER NOT NULL DEFAULT 0",
                            "max_replays INTEGER NOT NULL DEFAULT 0",
                            "replay_count INTEGER NOT NULL DEFAULT 0",
                            "fail_streak INTEGER NOT NULL DEFAULT 0",
                            "max_fail_streak INTEGER NOT NULL DEFAULT " + DEFAULT_MAX_FAIL_STREAK,
                            "redacted INTEGER NOT NULL DEFAULT 0",
                            "expires_ms INTEGER NOT NULL DEFAULT 0"
                    };
                    for (String c : cols) {
                        try {
                            db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + c);
                        } catch (Exception ignored) {
                        }
                    }
                }
                if (oldVersion < 4) {
                    String[] cols = {
                            "input_schema TEXT NOT NULL DEFAULT ''",
                            "package_version TEXT NOT NULL DEFAULT ''",
                            "permissions TEXT NOT NULL DEFAULT '[]'"
                    };
                    for (String c : cols) {
                        try {
                            db.execSQL("ALTER TABLE " + TABLE + " ADD COLUMN " + c);
                        } catch (Exception ignored) {
                        }
                    }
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
        String source = skill.optString("source", existing == null ? "taught" : existing.optString("source", "taught"));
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
        cv.put("source", source);
        cv.put("auto_reset_retry", skill.optBoolean("auto_reset_retry", false) ? 1 : 0);
        JSONObject precondition = skill.optJSONObject("precondition");
        cv.put("precondition", precondition != null ? precondition.toString()
                : (existing == null ? "" : existing.optString("precondition", "")));
        cv.put("total_timeout_ms", skill.optInt("total_timeout_ms",
                existing == null ? 0 : existing.optInt("total_timeout_ms", 0)));
        cv.put("max_replays", skill.optInt("max_replays",
                existing == null ? 0 : existing.optInt("max_replays", 0)));
        cv.put("max_fail_streak", skill.optInt("max_fail_streak",
                existing == null ? DEFAULT_MAX_FAIL_STREAK : existing.optInt("max_fail_streak", DEFAULT_MAX_FAIL_STREAK)));
        cv.put("redacted", skill.optBoolean("redacted", false) ? 1 : 0);
        long expires = skill.has("expires_ms")
                ? skill.optLong("expires_ms", 0L)
                : (existing != null ? existing.optLong("expires_ms", 0L)
                : ("recorded".equals(source) ? now + RECORDED_TTL_MS : 0L));
        cv.put("expires_ms", expires);
        // v4：技能包镜像字段（input_schema / package_version / permissions）
        JSONObject inputSchema = skill.optJSONObject("input_schema");
        String schemaStr;
        if (inputSchema != null) {
            schemaStr = inputSchema.length() == 0 ? "" : inputSchema.toString();
        } else {
            JSONObject exSchema = existing == null ? null : existing.optJSONObject("input_schema");
            schemaStr = exSchema == null ? "" : exSchema.toString();
        }
        cv.put("input_schema", schemaStr);
        cv.put("package_version", skill.optString("package_version",
                existing == null ? "" : existing.optString("package_version", "")));
        JSONArray perms = skill.optJSONArray("permissions");
        JSONArray exPerms = existing == null ? null : existing.optJSONArray("permissions");
        cv.put("permissions", perms != null ? perms.toString()
                : (exPerms == null ? "[]" : exPerms.toString()));
        cv.put("updated_ms", now);
        if (existing == null) {
            cv.put("created_ms", now);
            cv.put("version", Math.max(1, skill.optInt("version", 1)));
            cv.put("replay_count", 0);
            cv.put("fail_streak", 0);
            helper.getWritableDatabase().insertWithOnConflict(TABLE, null, cv,
                    SQLiteDatabase.CONFLICT_REPLACE);
        } else {
            // 保留历史统计；版本号递增（新版本重置重放计数与熔断状态，需重新校验）
            cv.put("success_count", existing.optInt("success_count", 0));
            cv.put("fail_count", existing.optInt("fail_count", 0));
            cv.put("last_success_ms", existing.optLong("last_success_ms", 0));
            cv.put("created_ms", existing.optLong("created_ms", now));
            boolean sameSteps = steps.toString().equalsIgnoreCase(
                    existing.optString("steps_raw", ""));
            cv.put("version", existing.optInt("version", 1) + 1);
            cv.put("replay_count", 0);
            cv.put("fail_streak", 0);
            helper.getWritableDatabase().update(TABLE, cv, "skill_id=?", new String[]{id});
        }
    }

    /**
     * 技能包镜像入库（SkillRegistry 安装/激活/回滚时调用）：
     * - 不存在：按普通技能插入（source=package，version=1，统计为 0）；
     * - 已存在且同为 package 源、package_version 一致（同版本重装）：仅刷新定义内容，
     *   保留执行统计 / SQLite version / 重放计数与熔断状态；
     * - 版本变化（升级/回退/切换）或覆盖了非 package 技能：走 upsertSkill（version+1，重置重放计数与熔断）。
     */
    public JSONObject upsertPackageSkill(JSONObject record) throws Exception {
        String id = record.optString("skill_id", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        record.put("source", "package");
        record.put("expires_ms", 0L);
        JSONObject existing = getSkill(id);
        if (existing == null) {
            upsertSkill(record);
            return getSkill(id);
        }
        String oldVer = existing.optString("package_version", "");
        String newVer = record.optString("package_version", "");
        if (!"package".equals(existing.optString("source", "")) || !oldVer.equals(newVer)) {
            upsertSkill(record);
            return getSkill(id);
        }
        JSONArray steps = record.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            throw new IllegalArgumentException("缺少 steps（动作模板数组）");
        }
        ContentValues cv = new ContentValues();
        cv.put("app_package", record.optString("app_package", existing.optString("app_package", "")));
        cv.put("intent_desc", record.optString("intent_desc", existing.optString("intent_desc", "")));
        JSONArray params = record.optJSONArray("params");
        cv.put("params", params == null ? existing.optString("params", "[]") : params.toString());
        cv.put("steps", steps.toString());
        JSONObject verify = record.optJSONObject("verify");
        cv.put("verify", verify == null ? existing.optString("verify", "{}") : verify.toString());
        cv.put("notes", record.optString("notes", existing.optString("notes", "")));
        cv.put("source", "package");
        cv.put("expires_ms", 0L);
        cv.put("auto_reset_retry", record.optBoolean("auto_reset_retry", false) ? 1 : 0);
        JSONObject precondition = record.optJSONObject("precondition");
        cv.put("precondition", precondition != null ? precondition.toString()
                : existing.optString("precondition", ""));
        cv.put("total_timeout_ms", record.optInt("total_timeout_ms",
                existing.optInt("total_timeout_ms", 0)));
        cv.put("max_replays", record.optInt("max_replays", existing.optInt("max_replays", 0)));
        cv.put("max_fail_streak", record.optInt("max_fail_streak",
                existing.optInt("max_fail_streak", DEFAULT_MAX_FAIL_STREAK)));
        JSONObject schema = record.optJSONObject("input_schema");
        cv.put("input_schema", schema == null || schema.length() == 0 ? "" : schema.toString());
        cv.put("package_version", newVer);
        JSONArray perms = record.optJSONArray("permissions");
        JSONArray exPerms = existing.optJSONArray("permissions");
        cv.put("permissions", perms != null ? perms.toString()
                : (exPerms == null ? "[]" : exPerms.toString()));
        cv.put("updated_ms", System.currentTimeMillis());
        helper.getWritableDatabase().update(TABLE, cv, "skill_id=?", new String[]{id});
        return getSkill(id);
    }

    /**
     * 启动时把 SkillRegistry 已安装技能包的当前版本同步进本表（镜像 + 统计），
     * 并清理仓库中已不存在的 package 镜像。返回变更条数。
     */
    public int syncPackages() {
        int changed = 0;
        SkillRegistry reg;
        try {
            reg = SkillRegistry.get();
        } catch (Throwable t) {
            return 0;
        }
        java.util.Set<String> keep = new java.util.HashSet<>();
        try {
            JSONArray list = reg.list();
            for (int i = 0; i < list.length(); i++) {
                JSONObject item = list.optJSONObject(i);
                if (item == null) {
                    continue;
                }
                String id = item.optString("skill_id", "");
                if (id.isEmpty()) {
                    continue;
                }
                keep.add(id);
                try {
                    SkillPackage pkg = reg.get(id, null);
                    JSONObject rec = pkg.toSkillRecord();
                    JSONObject existing = getSkill(id);
                    if (existing != null && "package".equals(existing.optString("source", ""))
                            && rec.optString("package_version", "")
                            .equals(existing.optString("package_version", ""))) {
                        continue;
                    }
                    upsertPackageSkill(rec);
                    changed++;
                } catch (Throwable ignored) {
                }
            }
            Cursor c = helper.getWritableDatabase().query(TABLE, new String[]{"skill_id"},
                    "source='package'", null, null, null, null);
            List<String> stale = new ArrayList<>();
            try {
                while (c.moveToNext()) {
                    String id = c.getString(0);
                    if (!keep.contains(id)) {
                        stale.add(id);
                    }
                }
            } finally {
                c.close();
            }
            for (String id : stale) {
                if (deleteSkill(id)) {
                    changed++;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncPackages", t);
        }
        return changed;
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

    /** 列出技能；appPackage 为空则全部。按成功次数降序、最近成功降序；同时清理过期 recorded。 */
    public JSONArray listSkills(String appPackage) {
        cleanupExpired();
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

    /**
     * 清理过期与超量 recorded 技能（taught 技能永不自动删除）。
     * 返回删除条数。
     */
    public int cleanupExpired() {
        int removed = 0;
        try {
            SQLiteDatabase db = helper.getWritableDatabase();
            long now = System.currentTimeMillis();
            removed += db.delete(TABLE, "source='recorded' AND expires_ms > 0 AND expires_ms < ?",
                    new String[]{String.valueOf(now)});
            // 超量：仅保留最新 MAX_RECORDED_SKILLS 条 recorded
            List<String> ids = new ArrayList<>();
            Cursor c = db.query(TABLE, new String[]{"skill_id"}, "source='recorded'",
                    null, null, null, "updated_ms DESC");
            try {
                while (c.moveToNext()) {
                    ids.add(c.getString(0));
                }
            } finally {
                c.close();
            }
            for (int i = MAX_RECORDED_SKILLS; i < ids.size(); i++) {
                removed += db.delete(TABLE, "skill_id=? AND source='recorded'", new String[]{ids.get(i)});
            }
        } catch (Throwable t) {
            Log.w(TAG, "cleanupExpired", t);
        }
        return removed;
    }

    /** 删除 updated_ms 早于 cutoffMs 的 recorded 轨迹（keep_days 清理用）；taught 技能不受影响 */
    public int cleanupRecordedOlderThan(long cutoffMs) {
        try {
            return helper.getWritableDatabase().delete(TABLE,
                    "source='recorded' AND updated_ms < ?",
                    new String[]{String.valueOf(cutoffMs)});
        } catch (Throwable e) {
            Log.w(TAG, "cleanupRecordedOlderThan", e);
            return 0;
        }
    }

    /** 执行统计回写（兼容旧接口） */
    public void recordResult(String id, boolean success) {
        recordReplayResult(id, success);
    }

    /**
     * 重放结果回写：累计成功/失败次数 + 重放次数 + 连续失败计数（成功清零，失败 +1 用于熔断）。
     */
    public JSONObject recordReplayResult(String id, boolean success) {
        JSONObject out = new JSONObject();
        JSONObject s = getSkill(id);
        if (s == null) {
            return out;
        }
        ContentValues cv = new ContentValues();
        cv.put("success_count", s.optInt("success_count", 0) + (success ? 1 : 0));
        cv.put("fail_count", s.optInt("fail_count", 0) + (success ? 0 : 1));
        cv.put("replay_count", s.optInt("replay_count", 0) + 1);
        cv.put("fail_streak", success ? 0 : s.optInt("fail_streak", 0) + 1);
        if (success) {
            cv.put("last_success_ms", System.currentTimeMillis());
        }
        cv.put("updated_ms", System.currentTimeMillis());
        try {
            helper.getWritableDatabase().update(TABLE, cv, "skill_id=?", new String[]{id});
        } catch (Exception e) {
            Log.w(TAG, "recordReplayResult", e);
        }
        try {
            out.put("replay_count", s.optInt("replay_count", 0) + 1)
                    .put("fail_streak", success ? 0 : s.optInt("fail_streak", 0) + 1);
        } catch (Exception ignored) {
        }
        return out;
    }

    // ------------------------------------------------------------ 自动录制

    /** 兼容旧调用：默认脱敏录制（不保存 input_text 原文） */
    public void recordRun(JSONObject planJson) {
        recordRun(planJson, false);
    }

    /**
     * 计划执行成功后自动录制（source=recorded，skill_id="recorded/<plan_id>"）。
     * 默认脱敏：input_text 的实际文本替换为 {text} 占位符并登记参数 text；
     * 敏感字段（密码/验证码/令牌/银行卡等）打码；只有 saveInputText=true 时才保留原文。
     * 录制内容会先记录一条审计预览（脱敏），并受保留期与条数上限约束。
     */
    public JSONObject recordRun(JSONObject planJson, boolean saveInputText) {
        JSONObject summary = new JSONObject();
        try {
            String planId = planJson.optString("plan_id", "");
            if (planId.isEmpty()) {
                return summary;
            }
            // 模型参数 save_input_text=true 不构成授权（第三轮改造 Stage 2）：
            // 只有设备端显式授权（PrivacyConsent，带范围/用途/期限）时才允许保存输入原文，否则一律脱敏。
            boolean deviceConsent = PrivacyConsent.isRawInputAllowed(appContext);
            boolean rawAllowed = saveInputText && deviceConsent;
            if (saveInputText && !deviceConsent) {
                AuditLog.write("raw_text_save_denied", PrivacyConsent.describe(appContext));
            }
            String skillId = "recorded/" + planId;
            JSONArray params = new JSONArray();
            JSONArray maskedInputs = new JSONArray();
            JSONArray keptInputs = new JSONArray();
            JSONArray steps = sanitizeSteps(planJson.optJSONArray("actions"), rawAllowed,
                    params, maskedInputs, keptInputs);
            String appPkg = guessForegroundPackage(steps);
            long now = System.currentTimeMillis();

            // 保存前展示将被保存的内容（审计日志只写脱敏预览）
            JSONObject preview = new JSONObject();
            preview.put("skill_id", skillId)
                    .put("save_input_text", rawAllowed)
                    .put("raw_text_authorized", deviceConsent)
                    .put("steps", steps.length())
                    .put("params", params)
                    .put("input_text_masked_preview", maskedInputs);
            AuditLog.write("trajectory_record_preview", preview);

            JSONObject skill = new JSONObject()
                    .put("skill_id", skillId)
                    .put("app_package", appPkg)
                    // 意图描述（自然语言目标）统一脱敏：只保留长度 + 不可逆摘要
                    .put("intent_desc", PrivacySanitizer.goalSummary(planJson.optString("goal", "")))
                    .put("params", params)
                    .put("steps", steps)
                    .put("verify", planJson.optJSONObject("completion") == null
                            ? new JSONObject() : planJson.optJSONObject("completion"))
                    .put("notes", "自动录制于 " + now
                            + (rawAllowed ? "（设备端已授权保存输入原文）" : "（已脱敏，输入原文未保存）"))
                    .put("source", "recorded")
                    .put("redacted", !rawAllowed)
                    .put("expires_ms", now + RECORDED_TTL_MS);
            upsertSkill(skill);
            cleanupExpired();

            summary.put("skill_id", skillId).put("saved", true)
                    .put("save_input_text", rawAllowed)
                    .put("raw_text_authorized", deviceConsent)
                    .put("redacted", !rawAllowed)
                    .put("params", params)
                    .put("expires_ms", now + RECORDED_TTL_MS);
            if (!rawAllowed && maskedInputs.length() > 0) {
                summary.put("note", "input_text 原文未落库，已替换为占位符 {" + joinParams(params) + "}；"
                        + "保存输入原文需用户在手机端设备授权（带范围与期限），模型参数 save_input_text=true 不构成授权");
            }
            if (rawAllowed && keptInputs.length() > 0) {
                summary.put("saved_input_text_preview", keptInputs);
            }
        } catch (Exception e) {
            Log.w(TAG, "recordRun", e);
            try {
                summary.put("saved", false).put("error", e.getMessage() == null ? e.toString() : e.getMessage());
            } catch (Exception ignored) {
            }
        }
        return summary;
    }

    private static String joinParams(JSONArray params) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.length(); i++) {
            if (i > 0) sb.append(',');
            sb.append(params.optString(i));
        }
        return sb.toString();
    }

    /**
     * 录制脱敏：拷贝 actions 并处理 input_text 与敏感字段。
     */
    private static JSONArray sanitizeSteps(JSONArray actions, boolean saveInputText,
                                           JSONArray params, JSONArray maskedInputs,
                                           JSONArray keptInputs) throws Exception {
        JSONArray out = new JSONArray();
        if (actions == null) {
            return out;
        }
        for (int i = 0; i < actions.length(); i++) {
            JSONObject src = actions.optJSONObject(i);
            if (src == null) {
                continue;
            }
            JSONObject a = new JSONObject(src.toString());
            String type = a.optString("type", "");
            JSONObject args = a.optJSONObject("args");
            if (args != null) {
                JSONObject clean = new JSONObject();
                Iterator<String> it = args.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = args.opt(k);
                    if ("input_text".equals(type) && "text".equals(k) && v instanceof String) {
                        String text = (String) v;
                        String masked = AuditLog.maskText(text);
                        maskedInputs.put(masked);
                        if (saveInputText) {
                            keptInputs.put(text.length() > 80 ? text.substring(0, 80) + "…" : text);
                            clean.put(k, text);
                        } else {
                            clean.put(k, "{text}");
                            addParam(params, "text");
                        }
                    } else if (AuditLog.isSensitiveKey(k)) {
                        // 密码/验证码/令牌/支付/身份类字段：一律不保存原值
                        clean.put(k, "***");
                    } else if (v instanceof JSONObject) {
                        clean.put(k, AuditLog.sanitizeArgs((JSONObject) v));
                    } else {
                        clean.put(k, v);
                    }
                }
                a.put("args", clean);
            }
            // selector 只保留目标定位信息（文本本身是控件标签，不是输入内容）
            out.put(a);
        }
        return out;
    }

    private static void addParam(JSONArray params, String name) {
        for (int i = 0; i < params.length(); i++) {
            if (name.equals(params.optString(i))) {
                return;
            }
        }
        params.put(name);
    }

    private String guessForegroundPackage(JSONArray actions) {
        // 从首个 launch_app 动作推断所属应用；否则留空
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

    /** 检查必填参数是否齐全（返回缺失的参数名列表） */
    public static List<String> missingParams(JSONObject skill, JSONObject provided) {
        List<String> missing = new ArrayList<>();
        JSONArray need = skill == null ? null : skill.optJSONArray("params");
        if (need == null) {
            return missing;
        }
        JSONObject p = provided == null ? new JSONObject() : provided;
        for (int i = 0; i < need.length(); i++) {
            String name = need.optString(i, "");
            if (name.isEmpty()) {
                continue;
            }
            Object v = p.opt(name);
            if (v == null || JSONObject.NULL.equals(v) || (v instanceof String && ((String) v).isEmpty())) {
                missing.add(name);
            }
        }
        return missing;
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
        String source = c.getString(c.getColumnIndexOrThrow("source"));
        o.put("source", source);
        // 审阅状态：recorded 自动录制即技能草稿，待用户收下/丢弃；taught 为已采纳的长期技能
        o.put("review_state", "recorded".equals(source) ? "draft" : "adopted");
        o.put("auto_reset_retry", c.getInt(c.getColumnIndexOrThrow("auto_reset_retry")) == 1);
        o.put("success_count", c.getInt(c.getColumnIndexOrThrow("success_count")));
        o.put("fail_count", c.getInt(c.getColumnIndexOrThrow("fail_count")));
        o.put("last_success_ms", c.getLong(c.getColumnIndexOrThrow("last_success_ms")));
        o.put("created_ms", c.getLong(c.getColumnIndexOrThrow("created_ms")));
        o.put("updated_ms", c.getLong(c.getColumnIndexOrThrow("updated_ms")));
        o.put("version", optIntCol(c, "version", 1));
        String pre = optStringCol(c, "precondition", "");
        o.put("precondition", pre.isEmpty() ? "" : pre);
        o.put("total_timeout_ms", optLongCol(c, "total_timeout_ms", 0));
        o.put("max_replays", optIntCol(c, "max_replays", 0));
        o.put("replay_count", optIntCol(c, "replay_count", 0));
        o.put("fail_streak", optIntCol(c, "fail_streak", 0));
        o.put("max_fail_streak", optIntCol(c, "max_fail_streak", DEFAULT_MAX_FAIL_STREAK));
        o.put("redacted", optIntCol(c, "redacted", 0) == 1);
        o.put("expires_ms", optLongCol(c, "expires_ms", 0));
        // v4：技能包镜像字段
        o.put("package_version", optStringCol(c, "package_version", ""));
        String permsStr = optStringCol(c, "permissions", "[]");
        try {
            o.put("permissions", new JSONArray(permsStr == null || permsStr.isEmpty() ? "[]" : permsStr));
        } catch (Exception pe) {
            o.put("permissions", new JSONArray());
        }
        String inputSchemaStr = optStringCol(c, "input_schema", "");
        if (inputSchemaStr != null && !inputSchemaStr.isEmpty()) {
            try {
                o.put("input_schema", new JSONObject(inputSchemaStr));
            } catch (Exception ignored) {
            }
        }
        // steps 体积较大：list 接口不返回，getSkill 单独附带
        return o;
    }

    private static int optIntCol(Cursor c, String name, int def) {
        int idx = c.getColumnIndex(name);
        if (idx < 0) {
            return def;
        }
        try {
            return c.getInt(idx);
        } catch (Exception e) {
            return def;
        }
    }

    private static long optLongCol(Cursor c, String name, long def) {
        int idx = c.getColumnIndex(name);
        if (idx < 0) {
            return def;
        }
        try {
            return c.getLong(idx);
        } catch (Exception e) {
            return def;
        }
    }

    private static String optStringCol(Cursor c, String name, String def) {
        int idx = c.getColumnIndex(name);
        if (idx < 0) {
            return def;
        }
        try {
            String s = c.getString(idx);
            return s == null ? def : s;
        } catch (Exception e) {
            return def;
        }
    }

    /**
     * 把自动录制（source=recorded）的技能草稿转为长期 taught 技能（用户审阅收下，v1.24）：
     * 保留 steps/params/verify/precondition，取消 7 天保留期（expires_ms=0），版本号 +1 并重置重放计数/熔断。
     *
     * @param draftId      草稿 skill_id（recorded/...）
     * @param newSkillId   可选：转正后的 skill_id（为空则沿用 draftId 原 id 转正）
     * @param intentDesc   可选：用户修订后的意图描述
     * @param autoResetRetry 是否允许无副作用技能失败后自动冷启动重跑
     * @return 转正后的技能摘要（含 skill_id / version / source）
     */
    public JSONObject adoptRecorded(String draftId, String newSkillId, String intentDesc,
                                    boolean autoResetRetry) throws Exception {
        JSONObject draft = getSkillWithSteps(draftId);
        if (draft == null) {
            throw new IllegalArgumentException("草稿不存在：" + draftId);
        }
        String id = newSkillId == null ? "" : newSkillId.trim();
        if (id.isEmpty()) {
            id = draftId;
        }
        if (!id.equals(draftId) && getSkill(id) != null) {
            throw new IllegalArgumentException("目标 skill_id 已存在：" + id + "（请换一个 skill_id，或直接使用原草稿 id 转正）");
        }
        long now = System.currentTimeMillis();
        JSONObject adopted = new JSONObject(draft.toString());
        adopted.put("skill_id", id);
        adopted.put("source", "taught");
        adopted.put("expires_ms", 0L);
        adopted.put("auto_reset_retry", autoResetRetry);
        if (intentDesc != null && !intentDesc.trim().isEmpty()) {
            adopted.put("intent_desc", intentDesc.trim());
        }
        String notes = draft.optString("notes", "");
        adopted.put("notes", (notes.isEmpty() ? "" : notes + "；")
                + "用户审阅通过（" + now + "），转为长期 taught 技能");
        adopted.put("version", draft.optInt("version", 1));
        adopted.put("replay_count", 0);
        adopted.put("fail_streak", 0);
        if (!id.equals(draftId)) {
            upsertSkill(adopted);
            deleteSkill(draftId);
        } else {
            // 同一 id：直接更新不会递增版本；手工 +1 并重置统计，视为新版本
            ContentValues cv = new ContentValues();
            cv.put("source", "taught");
            cv.put("expires_ms", 0L);
            cv.put("auto_reset_retry", autoResetRetry ? 1 : 0);
            cv.put("intent_desc", adopted.optString("intent_desc", draft.optString("intent_desc", "")));
            cv.put("notes", adopted.optString("notes", ""));
            cv.put("version", draft.optInt("version", 1) + 1);
            cv.put("replay_count", 0);
            cv.put("fail_streak", 0);
            cv.put("updated_ms", now);
            helper.getWritableDatabase().update(TABLE, cv, "skill_id=?", new String[]{id});
        }
        JSONObject saved = getSkill(id);
        JSONObject out = new JSONObject();
        out.put("skill_id", id);
        out.put("source", "taught");
        out.put("review_state", "adopted");
        out.put("version", saved == null ? 1 : saved.optInt("version", 1));
        out.put("params", adopted.optJSONArray("params") == null ? new JSONArray() : adopted.optJSONArray("params"));
        out.put("steps", adopted.optJSONArray("steps") == null ? 0 : adopted.optJSONArray("steps").length());
        out.put("renamed_from", id.equals(draftId) ? "" : draftId);
        return out;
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
