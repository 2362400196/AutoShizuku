package com.shizuku.toolbox.agent.skill;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Skill 标准 v1 · 本地技能包仓库（Skill Registry）。
 *
 * 持久化布局（应用私有目录 filesDir/skills/）：
 *   registry.json                  ← 已安装索引：{skills:{id:{current, versions[], installed_ms, updated_ms}}}
 *   <id>/<version>/manifest.json
 *   <id>/<version>/input.schema.json
 *   <id>/<version>/workflow.json
 *   <id>/<version>/verifier.json
 *   <id>/<version>/skill.md
 *
 * 版本隔离：同 id 的多个版本并存互不覆盖；current 指向当前生效版本（运行时不指定版本一律用 current）。
 * 生命周期：校验（结构+权限+占位符+运行环境）→ 原子写入版本目录 → 更新索引；升级/回退不丢旧版本；
 * 卸载可只删某一版本或整包移除。所有写入均在私有目录内并校验路径，防止路径穿越。
 */
public final class SkillRegistry {

    public static final String INDEX_FILE = "registry.json";
    public static final String SCHEMA_VERSION = "1.0";

    private static volatile SkillRegistry sInstance;

    private final File root;
    private final String runtimeVersion;
    private final int androidSdk;

    public SkillRegistry(File root, String runtimeVersion, int androidSdk) {
        if (root == null) {
            throw new IllegalArgumentException("root 不能为空");
        }
        this.root = root;
        this.runtimeVersion = runtimeVersion == null ? "" : runtimeVersion;
        this.androidSdk = androidSdk;
    }

    public static synchronized void init(Context appContext, String runtimeVersion, int androidSdk) {
        sInstance = new SkillRegistry(new File(appContext.getFilesDir(), "skills"), runtimeVersion, androidSdk);
    }

    public static SkillRegistry get() {
        if (sInstance == null) {
            throw new IllegalStateException("SkillRegistry 未初始化");
        }
        return sInstance;
    }

    public File rootDir() {
        return root;
    }

    public String runtimeVersion() {
        return runtimeVersion;
    }

    // ------------------------------------------------------------ 演练校验

    /**
     * 校验技能包（不落盘、不改索引）。返回：{valid, errors[], warnings[], manifest 摘要,
     * required_permissions[], steps, already_installed, installed_versions[], would_downgrade}
     */
    public JSONObject dryRun(JSONObject bundle) {
        JSONObject out = new JSONObject();
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        SkillPackage pkg = null;
        try {
            pkg = SkillPackage.fromBundle(bundle);
        } catch (SkillValidationException e) {
            if (e.errors != null && e.errors.length() > 0) {
                for (int i = 0; i < e.errors.length(); i++) {
                    errors.add(e.errors.optString(i, ""));
                }
            } else {
                errors.add(e.getMessage());
            }
        }
        JSONObject summary = new JSONObject();
        if (pkg != null) {
            errors.addAll(pkg.checkEnvironment(runtimeVersion, androidSdk));
            warnings.addAll(pkg.warnings());
            SkillManifest m = pkg.manifest();
            putQuiet(summary, "id", m.id);
            putQuiet(summary, "name", m.name);
            putQuiet(summary, "version", m.version);
            putQuiet(summary, "author", m.author);
            putQuiet(summary, "description", m.description);
            putQuiet(summary, "risk", m.risk);
            putQuiet(summary, "runtime", m.runtime);
            putQuiet(summary, "permissions", new JSONArray(m.permissions));
            putQuiet(summary, "declared_required_permissions", new JSONArray(new ArrayList<>(pkg.workflow().permissions())));
            putQuiet(summary, "tags", new JSONArray(m.tags));
            putQuiet(summary, "steps", pkg.workflow().steps.length());
            putQuiet(summary, "app_package", pkg.workflow().appPackage);
            putQuiet(summary, "params", new JSONArray(pkg.schema().propertyNames()));
            putQuiet(summary, "required_params", pkg.schema().requiredNames());
        }
        try {
            putQuiet(out, "valid", errors.isEmpty());
            putQuiet(out, "errors", new JSONArray(toJsonList(errors)));
            putQuiet(out, "warnings", new JSONArray(toJsonList(warnings)));
            if (summary.has("id")) {
                String id = summary.optString("id", "");
                String ver = summary.optString("version", "");
                JSONObject allSkills = loadIndex().optJSONObject("skills");
                JSONObject entry = allSkills == null ? null : allSkills.optJSONObject(id);
                boolean installed = entry != null && indexHasVersion(entry, ver);
                boolean downgrade = entry != null && !entry.optString("current", "").isEmpty()
                        && SkillVersions.compare(ver, entry.optString("current", "")) < 0;
                putQuiet(summary, "already_installed", installed);
                putQuiet(summary, "would_downgrade", downgrade);
                putQuiet(summary, "installed_versions",
                        entry == null ? new JSONArray() : entry.optJSONArray("versions"));
                out.put("manifest", summary);
            }
            if (pkg != null) {
                putQuiet(out, "required_permissions", new JSONArray(new ArrayList<>(pkg.workflow().permissions())));
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    private static List<String> toJsonList(List<String> in) {
        return in == null ? new ArrayList<String>() : in;
    }

    // ------------------------------------------------------------ 安装 / 激活 / 卸载

    /**
     * 安装（或覆盖同版本）技能包。
     *
     * @param activate       是否设为当前生效版本；首次安装始终生效
     * @param allowDowngrade 目标版本低于当前版本时是否允许回退安装
     * @return 已安装的 SkillPackage；调用方可通过 currentVersion(id) 判断是否生效
     */
    public synchronized SkillPackage install(JSONObject bundle, boolean activate, boolean allowDowngrade)
            throws SkillValidationException {
        SkillPackage pkg = parseForEnvironment(bundle);
        SkillManifest m = pkg.manifest();
        String id = m.id;
        String ver = m.version;
        JSONObject idx = loadIndex();
        JSONObject skills = idx.optJSONObject("skills");
        if (skills == null) {
            skills = new JSONObject();
            putQuiet(idx, "skills", skills);
        }
        JSONObject entry = skills.optJSONObject(id);
        String current = entry == null ? "" : entry.optString("current", "");
        if (!current.isEmpty() && SkillVersions.compare(ver, current) < 0 && !allowDowngrade) {
            throw new SkillValidationException("SKILL_VERSION_DOWNGRADE",
                    "拒绝降级安装：" + id + " 当前版本 " + current + " 高于待安装版本 " + ver
                            + "（如需回退请显式传 allow_downgrade=true，或对已安装旧版本调用 activate）");
        }
        // 1) 先写入版本目录（临时目录 → 原子替换），失败不影响现有索引
        writeVersionDir(pkg, ver);
        // 2) 更新索引
        long now = System.currentTimeMillis();
        if (entry == null) {
            entry = new JSONObject();
            putQuiet(entry, "versions", new JSONArray());
            putQuiet(entry, "installed_ms", now);
            putQuiet(skills, id, entry);
        }
        JSONArray versions = entry.optJSONArray("versions");
        if (versions == null) {
            versions = new JSONArray();
            putQuiet(entry, "versions", versions);
        }
        if (!indexHasVersion(entry, ver)) {
            versions.put(ver);
        }
        boolean first = current.isEmpty();
        String newCurrent = (activate || first) ? ver : current;
        putQuiet(entry, "current", newCurrent);
        putQuiet(entry, "updated_ms", now);
        saveIndex(idx);
        return pkg;
    }

    /** 切换当前生效版本（用于回退/灰度并存） */
    public synchronized SkillPackage activate(String id, String version) throws SkillValidationException {
        JSONObject idx = loadIndex();
        JSONObject skills = idx.optJSONObject("skills");
        JSONObject entry = skills == null ? null : skills.optJSONObject(id);
        if (entry == null) {
            throw new SkillValidationException("SKILL_NOT_FOUND", "技能未安装：" + id);
        }
        if (!indexHasVersion(entry, version)) {
            throw new SkillValidationException("SKILL_VERSION_NOT_FOUND",
                    "技能 " + id + " 未安装版本 " + version + "（已安装：" + entry.optJSONArray("versions") + "）");
        }
        File dir = versionDir(id, version);
        if (!dir.isDirectory()) {
            throw new SkillValidationException("SKILL_NOT_FOUND",
                    "技能 " + id + "@" + version + " 文件缺失，请重新安装");
        }
        SkillPackage pkg = SkillPackage.readFromDirectory(dir);
        putQuiet(entry, "current", version);
        putQuiet(entry, "updated_ms", System.currentTimeMillis());
        saveIndex(idx);
        return pkg;
    }

    /**
     * 卸载技能包：version 为空 = 删除全部版本与索引；指定版本 = 仅删该版本，
     * 若删除的是当前版本则自动切到剩余最高版本；无剩余版本则整包移除。
     * 返回 {skill_id, removed_versions, remaining_versions, current, removed_all}
     */
    public synchronized JSONObject uninstall(String id, String versionOpt) throws SkillValidationException {
        JSONObject idx = loadIndex();
        JSONObject skills = idx.optJSONObject("skills");
        JSONObject entry = skills == null ? null : skills.optJSONObject(id);
        if (entry == null) {
            throw new SkillValidationException("SKILL_NOT_FOUND", "技能未安装：" + id);
        }
        JSONArray versions = entry.optJSONArray("versions");
        String current = entry.optString("current", "");
        JSONArray removed = new JSONArray();
        JSONObject result = new JSONObject();
        putQuiet(result, "skill_id", id);
        if (versionOpt == null || versionOpt.trim().isEmpty()) {
            List<String> all = toStringList(versions);
            deleteRecursively(idDir(id));
            skills.remove(id);
            saveIndex(idx);
            putQuiet(result, "removed_versions", new JSONArray(all));
            putQuiet(result, "remaining_versions", new JSONArray());
            putQuiet(result, "current", "");
            putQuiet(result, "removed_all", true);
            return result;
        }
        String ver = versionOpt.trim();
        if (!indexHasVersion(entry, ver)) {
            throw new SkillValidationException("SKILL_VERSION_NOT_FOUND",
                    "技能 " + id + " 未安装版本 " + ver + "（已安装：" + versions + "）");
        }
        deleteRecursively(versionDir(id, ver));
        removed.put(ver);
        JSONArray remaining = new JSONArray();
        String newCurrent = current;
        String highest = "";
        for (int i = 0; i < versions.length(); i++) {
            String v = versions.optString(i, "");
            if (v.equals(ver)) {
                continue;
            }
            remaining.put(v);
            if (highest.isEmpty() || SkillVersions.compare(v, highest) > 0) {
                highest = v;
            }
        }
        if (remaining.length() == 0) {
            deleteRecursively(idDir(id));
            skills.remove(id);
            newCurrent = "";
        } else {
            if (ver.equals(current)) {
                newCurrent = highest;
            }
            putQuiet(entry, "versions", remaining);
            putQuiet(entry, "current", newCurrent);
            putQuiet(entry, "updated_ms", System.currentTimeMillis());
        }
        saveIndex(idx);
        putQuiet(result, "removed_versions", removed);
        putQuiet(result, "remaining_versions", remaining);
        putQuiet(result, "current", newCurrent);
        putQuiet(result, "removed_all", remaining.length() == 0);
        return result;
    }

    // ------------------------------------------------------------ 查询 / 导出

    public synchronized SkillPackage get(String id, String versionOpt) throws SkillValidationException {
        String ver = versionOpt == null ? "" : versionOpt.trim();
        if (ver.isEmpty()) {
            ver = currentVersion(id);
            if (ver.isEmpty()) {
                throw new SkillValidationException("SKILL_NOT_FOUND", "技能未安装：" + id);
            }
        }
        JSONObject idx = loadIndex();
        JSONObject skills = idx.optJSONObject("skills");
        JSONObject entry = skills == null ? null : skills.optJSONObject(id);
        if (entry == null || !indexHasVersion(entry, ver)) {
            throw new SkillValidationException("SKILL_NOT_FOUND",
                    "技能 " + id + "@" + ver + " 未安装");
        }
        File dir = versionDir(id, ver);
        if (!dir.isDirectory()) {
            throw new SkillValidationException("SKILL_NOT_FOUND",
                    "技能 " + id + "@" + ver + " 文件缺失，请重新安装");
        }
        return SkillPackage.readFromDirectory(dir);
    }

    public synchronized String currentVersion(String id) {
        try {
            JSONObject skills = loadIndex().optJSONObject("skills");
            JSONObject entry = skills == null ? null : skills.optJSONObject(id);
            return entry == null ? "" : entry.optString("current", "");
        } catch (Exception e) {
            return "";
        }
    }

    public synchronized JSONArray versions(String id) {
        try {
            JSONObject skills = loadIndex().optJSONObject("skills");
            JSONObject entry = skills == null ? null : skills.optJSONObject(id);
            JSONArray v = entry == null ? null : entry.optJSONArray("versions");
            return v == null ? new JSONArray() : new JSONArray(v.toString());
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    public synchronized boolean isInstalled(String id) {
        return !currentVersion(id).isEmpty();
    }

    /** 列出所有已安装技能包（按 id 排序，包含当前版本 manifest 摘要与全部版本列表） */
    public synchronized JSONArray list() {
        JSONArray out = new JSONArray();
        JSONObject skills = loadIndex().optJSONObject("skills");
        if (skills == null) {
            return out;
        }
        TreeSet<String> ids = new TreeSet<>();
        Iterator<String> it = skills.keys();
        while (it.hasNext()) {
            ids.add(it.next());
        }
        for (String id : ids) {
            JSONObject entry = skills.optJSONObject(id);
            if (entry == null) {
                continue;
            }
            String current = entry.optString("current", "");
            JSONObject item = new JSONObject();
            putQuiet(item, "skill_id", id);
            putQuiet(item, "current", current);
            putQuiet(item, "versions", entry.optJSONArray("versions"));
            putQuiet(item, "installed_ms", entry.optLong("installed_ms", 0L));
            putQuiet(item, "updated_ms", entry.optLong("updated_ms", 0L));
            try {
                SkillPackage pkg = get(id, current);
                SkillManifest m = pkg.manifest();
                putQuiet(item, "name", m.name);
                putQuiet(item, "version", current);
                putQuiet(item, "author", m.author);
                putQuiet(item, "description", m.description);
                putQuiet(item, "risk", m.risk);
                putQuiet(item, "permissions", new JSONArray(m.permissions));
                putQuiet(item, "tags", new JSONArray(m.tags));
                putQuiet(item, "app_package", pkg.workflow().appPackage);
                putQuiet(item, "steps", pkg.workflow().steps.length());
                putQuiet(item, "params", new JSONArray(pkg.schema().propertyNames()));
            } catch (SkillValidationException e) {
                putQuiet(item, "error", "无法读取当前版本 " + current + "：" + e.getMessage());
            }
            out.put(item);
        }
        return out;
    }

    public JSONObject exportBundle(String id, String versionOpt) throws SkillValidationException {
        return get(id, versionOpt).toBundle();
    }

    /** 命令行式校验：解析 + 运行环境兼容性；失败抛异常（带稳定 code） */
    private SkillPackage parseForEnvironment(JSONObject bundle) throws SkillValidationException {
        SkillPackage pkg = SkillPackage.fromBundle(bundle);
        List<String> env = pkg.checkEnvironment(runtimeVersion, androidSdk);
        if (!env.isEmpty()) {
            throw new SkillValidationException("SKILL_RUNTIME_INCOMPATIBLE",
                    "技能包与当前运行环境不兼容：" + env.get(0) + (env.size() > 1 ? " 等 " + env.size() + " 项" : ""), env);
        }
        return pkg;
    }

    // ------------------------------------------------------------ 索引与文件

    JSONObject loadIndex() {
        File f = new File(root, INDEX_FILE);
        if (!f.isFile()) {
            return newEmptyIndex();
        }
        try {
            String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            JSONObject o = new JSONObject(s);
            if (!(o.opt("skills") instanceof JSONObject)) {
                putQuiet(o, "skills", new JSONObject());
            }
            return o;
        } catch (Exception e) {
            return newEmptyIndex();
        }
    }

    private static JSONObject newEmptyIndex() {
        JSONObject o = new JSONObject();
        putQuiet(o, "schema_version", SCHEMA_VERSION);
        putQuiet(o, "skills", new JSONObject());
        return o;
    }

    private void saveIndex(JSONObject idx) throws SkillValidationException {
        if (!root.exists() && !root.mkdirs()) {
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "无法创建技能目录：" + root.getAbsolutePath());
        }
        File tmp = new File(root, ".registry-" + System.nanoTime() + ".tmp");
        File dst = new File(root, INDEX_FILE);
        try {
            Files.write(tmp.toPath(), pretty(idx).getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(tmp.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "写入技能索引失败：" + e.getMessage());
        }
    }

    private void writeVersionDir(SkillPackage pkg, String ver) throws SkillValidationException {
        if (!root.exists() && !root.mkdirs()) {
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "无法创建技能目录：" + root.getAbsolutePath());
        }
        File idDir = idDir(pkg.manifest().id);
        if (!idDir.exists() && !idDir.mkdirs()) {
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "无法创建技能目录：" + idDir.getAbsolutePath());
        }
        File target = versionDir(pkg.manifest().id, ver);
        File tmp = new File(idDir, ".tmp-" + ver + "-" + System.nanoTime());
        try {
            pkg.writeToDirectory(tmp);
            if (target.exists()) {
                deleteRecursively(target);
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE);
            } catch (Exception e) {
                Files.move(tmp.toPath(), target.toPath());
            }
        } catch (SkillValidationException e) {
            deleteRecursively(tmp);
            throw e;
        } catch (IOException e) {
            deleteRecursively(tmp);
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "写入技能版本目录失败：" + e.getMessage());
        } finally {
            if (tmp.exists()) {
                deleteRecursively(tmp);
            }
        }
    }

    private File idDir(String id) {
        return safeChild(root, id);
    }

    private File versionDir(String id, String ver) {
        return safeChild(idDir(id), ver);
    }

    private static File safeChild(File parent, String name) {
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.contains("..") || name.startsWith(".")) {
            throw new IllegalArgumentException("非法路径片段：" + name);
        }
        try {
            File p = parent.getCanonicalFile();
            File c = new File(p, name).getCanonicalFile();
            if (!c.getPath().startsWith(p.getPath() + File.separator)) {
                throw new IllegalArgumentException("路径越界：" + name);
            }
            return c;
        } catch (IOException e) {
            throw new IllegalArgumentException("路径非法：" + name);
        }
    }

    private static boolean indexHasVersion(JSONObject entry, String ver) {
        JSONArray versions = entry == null ? null : entry.optJSONArray("versions");
        if (versions == null) {
            return false;
        }
        for (int i = 0; i < versions.length(); i++) {
            if (ver.equals(versions.optString(i, ""))) {
                return true;
            }
        }
        return false;
    }

    private static List<String> toStringList(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "");
                if (!s.isEmpty()) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        File[] children = f.listFiles();
        if (children != null) {
            for (File c : children) {
                deleteRecursively(c);
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String pretty(JSONObject o) {
        try {
            return o.toString(2);
        } catch (Exception e) {
            return o.toString();
        }
    }

    private static void putQuiet(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }
}
