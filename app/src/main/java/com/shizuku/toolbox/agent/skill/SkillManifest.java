package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Skill 标准 v1 · Manifest（manifest.json）解析与校验。
 *
 * 必填字段：schema_version("1.0") / id / name / version(semver) / runtime("workflow") / permissions([])
 * 可选字段：author / description / risk(low|medium|high, 默认 medium) / tags / min_runtime_version /
 *          compatibility{min_android_sdk, packages[]} / entry(必须为 workflow.json)
 */
public final class SkillManifest {

    public static final String SCHEMA_VERSION = "1.0";
    public static final String RUNTIME_WORKFLOW = "workflow";
    public static final String ENTRY_WORKFLOW = "workflow.json";

    /** id：小写字母/数字开头，段间用 . _ - 分隔，总长 2~64；不允许路径字符 */
    private static final Pattern ID_PATTERN = Pattern.compile("^[a-z0-9]+(?:[._-][a-z0-9]+)*$");
    private static final Pattern PACKAGE_PATTERN = Pattern.compile("^[A-Za-z0-9]+(?:\\.[A-Za-z0-9]+)+$");
    private static final Pattern TAG_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_.-]{0,23}$");

    /**
     * 权限词表（Skill 标准 v1）。安装时校验：workflow 中每个动作所需的权限必须由 manifest.permissions 显式声明；
     * 声明只是最小权限约束，实际执行仍逐动作经过设备端 RiskPolicy 与用户确认，不会被技能绕过。
     */
    public static final Set<String> ALLOWED_PERMISSIONS = Collections.unmodifiableSet(
            new LinkedHashSet<>(Arrays.asList(
                    "ui.launch",      // 启动应用（launch_app）
                    "ui.automation",  // 无障碍控件定位/点击（click_node / long_click_node / find_node）
                    "ui.gesture",     // 坐标点击、滑动、滚动（tap / swipe / scroll）
                    "ui.input",       // 输入文本（input_text）
                    "ui.navigation",  // 返回键（press_back）
                    "ui.capture"      // 截屏（capture_screen）
            )));

    private static final Set<String> KNOWN_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "schema_version", "id", "name", "version", "author", "description", "runtime",
            "permissions", "risk", "tags", "min_runtime_version", "compatibility", "entry")));

    public String schemaVersion;
    public String id;
    public String name;
    public String version;
    public String author = "";
    public String description = "";
    public String runtime;
    public String risk = "medium";
    public String minRuntimeVersion = "";
    public String entry = ENTRY_WORKFLOW;
    public final List<String> permissions = new ArrayList<>();
    public final List<String> tags = new ArrayList<>();
    public int minAndroidSdk = 0;
    public final List<String> compatibilityPackages = new ArrayList<>();

    private JSONObject rawJson;

    private SkillManifest() {
    }

    public static SkillManifest parse(JSONObject json) throws SkillValidationException {
        List<String> errs = new ArrayList<>();
        if (json == null) {
            throw new SkillValidationException("SKILL_MANIFEST_INVALID", "manifest 为空");
        }
        SkillManifest m = new SkillManifest();
        try {
            m.rawJson = new JSONObject(json.toString());
        } catch (Exception e) {
            throw new SkillValidationException("SKILL_MANIFEST_INVALID", "manifest 不是合法 JSON：" + e.getMessage());
        }

        Iterator<String> keys = json.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!KNOWN_KEYS.contains(k)) {
                errs.add("manifest." + k + ": 未知字段（支持：" + KNOWN_KEYS + "）");
            }
        }

        Object sv = json.opt("schema_version");
        if (!(sv instanceof String)) {
            errs.add("manifest.schema_version: 必填字符串 \"" + SCHEMA_VERSION + "\"");
        } else if (!SCHEMA_VERSION.equals(sv)) {
            errs.add("manifest.schema_version: 仅支持 \"" + SCHEMA_VERSION + "\"（当前 " + sv + "）");
        } else {
            m.schemaVersion = (String) sv;
        }

        Object idv = json.opt("id");
        if (!(idv instanceof String) || ((String) idv).trim().isEmpty()) {
            errs.add("manifest.id: 必填字符串（小写字母/数字，段间 . _ -，如 example.wechat_send）");
        } else {
            String id = ((String) idv).trim();
            if (id.length() < 2 || id.length() > 64) {
                errs.add("manifest.id: 长度需为 2~64（当前 " + id.length() + "）");
            } else if (!ID_PATTERN.matcher(id).matches()) {
                errs.add("manifest.id: 格式非法（" + id + "），仅允许小写字母/数字与 . _ - 分隔，不能含路径分隔符或 ..");
            } else {
                m.id = id;
            }
        }

        Object namev = json.opt("name");
        if (!(namev instanceof String) || ((String) namev).trim().isEmpty()) {
            errs.add("manifest.name: 必填非空字符串");
        } else if (((String) namev).trim().length() > 80) {
            errs.add("manifest.name: 长度不能超过 80");
        } else {
            m.name = ((String) namev).trim();
        }

        Object verv = json.opt("version");
        if (!(verv instanceof String) || !SkillVersions.isValid((String) verv)) {
            errs.add("manifest.version: 必填语义化版本，如 1.0.0（可带 -beta.1）");
        } else {
            m.version = (String) verv;
        }

        Object runv = json.opt("runtime");
        if (!(runv instanceof String)) {
            errs.add("manifest.runtime: 必填字符串 \"" + RUNTIME_WORKFLOW + "\"");
        } else if (!RUNTIME_WORKFLOW.equals(runv)) {
            errs.add("manifest.runtime: v1 仅支持 \"" + RUNTIME_WORKFLOW + "\"（当前 " + runv + "）");
        } else {
            m.runtime = (String) runv;
        }

        Object perms = json.opt("permissions");
        if (!(perms instanceof JSONArray)) {
            errs.add("manifest.permissions: 必填字符串数组（最小权限声明；无权限请写 []）");
        } else {
            JSONArray pa = (JSONArray) perms;
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < pa.length(); i++) {
                Object p = pa.opt(i);
                if (!(p instanceof String)) {
                    errs.add("manifest.permissions[" + i + "]: 必须是字符串");
                    continue;
                }
                String ps = ((String) p).trim();
                if (!ALLOWED_PERMISSIONS.contains(ps)) {
                    errs.add("manifest.permissions[" + i + "]: 不支持的权限 \"" + ps
                            + "\"（v1 支持：" + ALLOWED_PERMISSIONS + "）");
                } else if (!seen.add(ps)) {
                    errs.add("manifest.permissions[" + i + "]: 重复声明 " + ps);
                } else {
                    m.permissions.add(ps);
                }
            }
        }

        if (json.has("author")) {
            Object a = json.opt("author");
            if (!(a instanceof String)) {
                errs.add("manifest.author: 必须是字符串");
            } else if (((String) a).length() > 80) {
                errs.add("manifest.author: 长度不能超过 80");
            } else {
                m.author = ((String) a).trim();
            }
        }
        if (json.has("description")) {
            Object d = json.opt("description");
            if (!(d instanceof String)) {
                errs.add("manifest.description: 必须是字符串");
            } else if (((String) d).length() > 500) {
                errs.add("manifest.description: 长度不能超过 500");
            } else {
                m.description = ((String) d).trim();
            }
        }
        if (json.has("risk")) {
            Object r = json.opt("risk");
            if (!(r instanceof String) || !isRisk((String) r)) {
                errs.add("manifest.risk: 只能是 low / medium / high");
            } else {
                m.risk = (String) r;
            }
        }
        if (json.has("entry")) {
            Object e = json.opt("entry");
            if (!(e instanceof String)) {
                errs.add("manifest.entry: 必须是字符串");
            } else if (!ENTRY_WORKFLOW.equals(e)) {
                errs.add("manifest.entry: v1 仅支持 \"" + ENTRY_WORKFLOW + "\"");
            } else {
                m.entry = (String) e;
            }
        }
        if (json.has("min_runtime_version")) {
            Object mr = json.opt("min_runtime_version");
            if (!(mr instanceof String) || !SkillVersions.isValid((String) mr)) {
                errs.add("manifest.min_runtime_version: 需为语义化版本，如 1.29.0");
            } else {
                m.minRuntimeVersion = (String) mr;
            }
        }
        if (json.has("tags")) {
            Object t = json.opt("tags");
            if (!(t instanceof JSONArray)) {
                errs.add("manifest.tags: 必须是字符串数组");
            } else {
                JSONArray ta = (JSONArray) t;
                if (ta.length() > 10) {
                    errs.add("manifest.tags: 最多 10 个标签");
                }
                Set<String> seenTags = new HashSet<>();
                for (int i = 0; i < ta.length(); i++) {
                    Object x = ta.opt(i);
                    if (!(x instanceof String) || !TAG_PATTERN.matcher((String) x).matches()) {
                        errs.add("manifest.tags[" + i + "]: 需为小写字母/数字/_.- 组成、长度 1~24 的标签");
                    } else if (!seenTags.add((String) x)) {
                        errs.add("manifest.tags[" + i + "]: 重复标签 " + x);
                    } else {
                        m.tags.add((String) x);
                    }
                }
            }
        }
        if (json.has("compatibility")) {
            Object comp = json.opt("compatibility");
            if (!(comp instanceof JSONObject)) {
                errs.add("manifest.compatibility: 必须是对象 {min_android_sdk?, packages?}");
            } else {
                JSONObject co = (JSONObject) comp;
                Iterator<String> ck = co.keys();
                while (ck.hasNext()) {
                    String k = ck.next();
                    if (!"min_android_sdk".equals(k) && !"packages".equals(k)) {
                        errs.add("manifest.compatibility." + k + ": 未知字段（支持 min_android_sdk / packages）");
                    }
                }
                if (co.has("min_android_sdk")) {
                    Object sdk = co.opt("min_android_sdk");
                    if (!(sdk instanceof Number) || ((Number) sdk).doubleValue() != Math.floor(((Number) sdk).doubleValue())
                            || ((Number) sdk).longValue() < 1 || ((Number) sdk).longValue() > 100) {
                        errs.add("manifest.compatibility.min_android_sdk: 需为 1~100 的整数");
                    } else {
                        m.minAndroidSdk = ((Number) sdk).intValue();
                    }
                }
                if (co.has("packages")) {
                    Object pk = co.opt("packages");
                    if (!(pk instanceof JSONArray)) {
                        errs.add("manifest.compatibility.packages: 必须是包名字符串数组");
                    } else {
                        JSONArray pka = (JSONArray) pk;
                        for (int i = 0; i < pka.length(); i++) {
                            Object x = pka.opt(i);
                            if (!(x instanceof String) || !PACKAGE_PATTERN.matcher((String) x).matches()) {
                                errs.add("manifest.compatibility.packages[" + i + "]: 包名格式非法");
                            } else {
                                m.compatibilityPackages.add((String) x);
                            }
                        }
                    }
                }
            }
        }

        if (!errs.isEmpty()) {
            throw new SkillValidationException("SKILL_MANIFEST_INVALID",
                    "manifest 校验失败：" + errs.get(0) + (errs.size() > 1 ? " 等 " + errs.size() + " 项" : ""), errs);
        }
        return m;
    }

    private static boolean isRisk(String r) {
        return "low".equals(r) || "medium".equals(r) || "high".equals(r);
    }

    public static int riskRank(String r) {
        if ("low".equals(r)) return 0;
        if ("high".equals(r)) return 2;
        return 1;
    }

    /** 规范化输出（只包含已识别字段；不丢字段值） */
    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("schema_version", schemaVersion == null ? SCHEMA_VERSION : schemaVersion);
            if (id != null) o.put("id", id);
            if (name != null) o.put("name", name);
            if (version != null) o.put("version", version);
            if (runtime != null) o.put("runtime", runtime);
            o.put("permissions", new JSONArray(permissions));
            o.put("risk", risk);
            o.put("entry", entry);
            if (!author.isEmpty()) o.put("author", author);
            if (!description.isEmpty()) o.put("description", description);
            if (!tags.isEmpty()) o.put("tags", new JSONArray(tags));
            if (!minRuntimeVersion.isEmpty()) o.put("min_runtime_version", minRuntimeVersion);
            if (minAndroidSdk > 0 || !compatibilityPackages.isEmpty()) {
                JSONObject c = new JSONObject();
                if (minAndroidSdk > 0) c.put("min_android_sdk", minAndroidSdk);
                if (!compatibilityPackages.isEmpty()) c.put("packages", new JSONArray(compatibilityPackages));
                o.put("compatibility", c);
            }
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 原始 manifest JSON（保留字段顺序/未知字段不会出现，因为未知字段已拒绝） */
    public JSONObject rawJson() {
        if (rawJson == null) {
            return toJson();
        }
        try {
            return new JSONObject(rawJson.toString());
        } catch (Exception e) {
            return toJson();
        }
    }
}
