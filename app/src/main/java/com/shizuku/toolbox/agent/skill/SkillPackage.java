package com.shizuku.toolbox.agent.skill;

import com.shizuku.toolbox.agent.AgentModels;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Skill 标准 v1 · Skill 包（manifest + input_schema + workflow + verifier + skill.md）。
 *
 * 校验规则：
 * 1. manifest / input_schema / workflow / verifier 各自结构合法；
 * 2. workflow（含 precondition）与 verifier 里引用的 {param} 必须在 input_schema.properties 中声明；
 * 3. workflow 使用的能力权限必须由 manifest.permissions 完整声明（最小权限，不能靠模型/工作流自行扩大）；
 * 4. 运行环境兼容性（min_runtime_version / min_android_sdk）由 SkillRegistry 按当前版本校验。
 */
public final class SkillPackage {

    public static final String FILE_MANIFEST = "manifest.json";
    public static final String FILE_SCHEMA = "input.schema.json";
    public static final String FILE_WORKFLOW = "workflow.json";
    public static final String FILE_VERIFIER = "verifier.json";
    public static final String FILE_SKILL_MD = "skill.md";

    private JSONObject rawManifest;
    private SkillManifest manifest;
    private SkillInputSchema schema;
    private SkillWorkflow workflow;
    private JSONObject verifier = new JSONObject();
    private String skillMd = "";
    private JSONObject rawBundle;
    private final List<String> warnings = new ArrayList<>();

    private SkillPackage() {
    }

    public static SkillPackage fromBundle(JSONObject bundle) throws SkillValidationException {
        if (bundle == null) {
            throw new SkillValidationException("SKILL_PACKAGE_INVALID", "技能包为空（需要 {manifest, input_schema, workflow, verifier?, skill_md?}）");
        }
        List<String> errs = new ArrayList<>();
        JSONObject root;
        try {
            root = new JSONObject(bundle.toString());
        } catch (Exception e) {
            throw new SkillValidationException("SKILL_PACKAGE_INVALID", "技能包不是合法 JSON：" + e.getMessage());
        }
        SkillPackage pkg = new SkillPackage();
        pkg.rawBundle = root;

        // manifest
        Object mo = root.opt("manifest");
        if (!(mo instanceof JSONObject)) {
            errs.add("package.manifest: 缺少 manifest 对象");
        } else {
            try {
                pkg.rawManifest = copyObject((JSONObject) mo);
                pkg.manifest = SkillManifest.parse((JSONObject) mo);
            } catch (SkillValidationException e) {
                addPrefixed(e, "manifest", errs);
            }
        }

        // input_schema
        Object so = root.opt("input_schema");
        if (!(so instanceof JSONObject)) {
            errs.add("package.input_schema: 缺少 input_schema 对象（即使无参数也要 {\"type\":\"object\",\"properties\":{}}）");
        } else {
            try {
                pkg.schema = SkillInputSchema.parse((JSONObject) so);
            } catch (SkillValidationException e) {
                addPrefixed(e, "input_schema", errs);
            }
        }

        // workflow
        Object wo = root.opt("workflow");
        if (!(wo instanceof JSONObject)) {
            errs.add("package.workflow: 缺少 workflow 对象");
        } else {
            try {
                pkg.workflow = SkillWorkflow.parse((JSONObject) wo);
            } catch (SkillValidationException e) {
                addPrefixed(e, "workflow", errs);
            }
        }

        // verifier（可选；空对象表示不额外校验完成条件）
        if (root.has("verifier") && !isNull(root.opt("verifier"))) {
            Object vo = root.opt("verifier");
            if (!(vo instanceof JSONObject)) {
                errs.add("package.verifier: 必须是条件对象（JSON 对象）");
            } else {
                JSONObject v = copyObject((JSONObject) vo);
                if (v.length() > 0) {
                    try {
                        AgentModels.parseCondition(v);
                        pkg.verifier = v;
                    } catch (AgentModels.ProtocolException e) {
                        errs.add("verifier: " + e.getMessage());
                    }
                } else {
                    pkg.verifier = v;
                }
            }
        }

        // skill.md（可选）
        if (root.has("skill_md") && !isNull(root.opt("skill_md"))) {
            Object md = root.opt("skill_md");
            if (!(md instanceof String)) {
                errs.add("package.skill_md: 必须是字符串（Markdown 说明文档）");
            } else if (((String) md).length() > 20_000) {
                errs.add("package.skill_md: 长度不能超过 20000 字符");
            } else {
                pkg.skillMd = (String) md;
            }
        }

        if (!errs.isEmpty()) {
            throw new SkillValidationException("SKILL_PACKAGE_INVALID",
                    "技能包校验失败：" + errs.get(0) + (errs.size() > 1 ? " 等 " + errs.size() + " 项" : ""), errs);
        }

        // ---- 交叉校验 1：占位符必须在 input_schema 中声明
        List<String> cross = new ArrayList<>();
        Set<String> declared = new TreeSet<>(pkg.schema.propertyNames());
        Set<String> used = new TreeSet<>(pkg.workflow.placeholders());
        Set<String> verPlaceholders = new TreeSet<>();
        SkillWorkflow.collectPlaceholders(pkg.verifier, verPlaceholders);
        used.addAll(verPlaceholders);
        for (String ph : used) {
            if (!declared.contains(ph)) {
                cross.add("workflow/verifier 引用了 input_schema 未声明的参数 {" + ph + "}（已声明：" + declared + "）");
            }
        }
        // ---- 交叉校验 2：工作流所需权限必须在 manifest.permissions 中声明
        for (String perm : pkg.workflow.permissions()) {
            if (!pkg.manifest.permissions.contains(perm)) {
                cross.add("workflow 使用的能力需要权限 " + perm
                        + "，但 manifest.permissions 未声明（已声明：" + pkg.manifest.permissions + "）");
            }
        }
        if (!cross.isEmpty()) {
            throw new SkillValidationException("SKILL_PERMISSION_OR_PARAM_UNDECLARED",
                    "技能包校验失败：" + cross.get(0) + (cross.size() > 1 ? " 等 " + cross.size() + " 项" : ""), cross);
        }

        // 非阻断提示
        if (pkg.manifest.description.isEmpty()) {
            pkg.warnings.add("manifest.description 为空：建议补充一句话说明技能用途，便于检索与展示");
        }
        if (pkg.skillMd.isEmpty()) {
            pkg.warnings.add("缺少 skill.md：导出/安装时会按 manifest 自动生成占位说明");
        }
        return pkg;
    }

    /** 运行环境兼容性校验（由 SkillRegistry 调用；errors 为空表示兼容） */
    public List<String> checkEnvironment(String runtimeVersion, int androidSdk) {
        List<String> errs = new ArrayList<>();
        if (manifest == null) {
            errs.add("manifest 未解析");
            return errs;
        }
        if (!manifest.minRuntimeVersion.isEmpty() && !SkillVersions.isAtLeast(runtimeVersion, manifest.minRuntimeVersion)) {
            errs.add("runtime 版本不兼容：manifest.min_runtime_version=" + manifest.minRuntimeVersion
                    + "，当前运行时版本=" + runtimeVersion);
        }
        if (manifest.minAndroidSdk > 0 && androidSdk > 0 && androidSdk < manifest.minAndroidSdk) {
            errs.add("Android SDK 不兼容：manifest.compatibility.min_android_sdk=" + manifest.minAndroidSdk
                    + "，当前设备 SDK=" + androidSdk);
        }
        return errs;
    }

    public SkillManifest manifest() {
        return manifest;
    }

    public SkillInputSchema schema() {
        return schema;
    }

    public SkillWorkflow workflow() {
        return workflow;
    }

    public JSONObject verifier() {
        return copyObject(verifier);
    }

    public String skillMd() {
        return skillMd;
    }

    public List<String> warnings() {
        return Collections.unmodifiableList(warnings);
    }

    /** 导出为标准技能包 JSON（可直接作为 agent_skill_package_install 的 package 入参） */
    public JSONObject toBundle() {
        JSONObject o = new JSONObject();
        putQuiet(o, "manifest", manifest.rawJson());
        putQuiet(o, "input_schema", schema.toJson());
        putQuiet(o, "workflow", workflow.toJson());
        putQuiet(o, "verifier", copyObject(verifier));
        String md = resolvedSkillMd();
        if (!md.isEmpty()) {
            putQuiet(o, "skill_md", md);
        }
        return o;
    }

    public String resolvedSkillMd() {
        if (!skillMd.trim().isEmpty()) {
            return skillMd;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(manifest.name).append("\n\n");
        if (!manifest.description.isEmpty()) {
            sb.append(manifest.description).append("\n\n");
        }
        sb.append("- id: `").append(manifest.id).append("`\n");
        sb.append("- version: `").append(manifest.version).append("`\n");
        if (!manifest.author.isEmpty()) {
            sb.append("- author: ").append(manifest.author).append("\n");
        }
        sb.append("- risk: ").append(manifest.risk).append("\n");
        sb.append("- permissions: ").append(manifest.permissions).append("\n");
        List<String> params = schema.propertyNames();
        sb.append("\n## 参数\n\n");
        if (params.isEmpty()) {
            sb.append("无参数。\n");
        } else {
            Set<String> req = new TreeSet<>();
            JSONArray ra = schema.requiredNames();
            for (int i = 0; i < ra.length(); i++) {
                req.add(ra.optString(i, ""));
            }
            for (String p : params) {
                sb.append("- `").append(p).append("`").append(req.contains(p) ? "（必填）" : "（可选）").append("\n");
            }
        }
        sb.append("\n## 步骤\n\n");
        for (int i = 0; i < workflow.steps.length(); i++) {
            JSONObject s = workflow.steps.optJSONObject(i);
            if (s != null) {
                sb.append(i + 1).append(". `").append(s.optString("type")).append("` (id=")
                        .append(s.optString("id")).append(")\n");
            }
        }
        return sb.toString();
    }

    public JSONObject toSkillRecord() {
        return workflow.toSkillRecord(manifest, schema, verifier);
    }

    // ------------------------------------------------------------ 目录读写（Skill 包格式）

    public void writeToDirectory(File dir) throws SkillValidationException {
        if (dir == null) {
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "目标目录为空");
        }
        if (!dir.exists() && !dir.mkdirs()) {
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "无法创建目录：" + dir.getAbsolutePath());
        }
        try {
            writeText(new File(dir, FILE_MANIFEST), pretty(manifest.toJson()));
            writeText(new File(dir, FILE_SCHEMA), pretty(schema.toJson()));
            writeText(new File(dir, FILE_WORKFLOW), pretty(workflow.toJson()));
            writeText(new File(dir, FILE_VERIFIER), pretty(verifier));
            writeText(new File(dir, FILE_SKILL_MD), resolvedSkillMd());
        } catch (IOException e) {
            throw new SkillValidationException("SKILL_STORAGE_ERROR", "写入技能包文件失败：" + e.getMessage());
        }
    }

    public static SkillPackage readFromDirectory(File dir) throws SkillValidationException {
        if (dir == null || !dir.isDirectory()) {
            throw new SkillValidationException("SKILL_NOT_FOUND", "技能目录不存在：" + (dir == null ? "null" : dir.getAbsolutePath()));
        }
        List<String> errs = new ArrayList<>();
        JSONObject bundle = new JSONObject();
        try {
            putQuiet(bundle, "manifest", readJson(new File(dir, FILE_MANIFEST)));
        } catch (Exception e) {
            errs.add(FILE_MANIFEST + ": " + e.getMessage());
        }
        try {
            putQuiet(bundle, "input_schema", readJson(new File(dir, FILE_SCHEMA)));
        } catch (Exception e) {
            errs.add(FILE_SCHEMA + ": " + e.getMessage());
        }
        try {
            putQuiet(bundle, "workflow", readJson(new File(dir, FILE_WORKFLOW)));
        } catch (Exception e) {
            errs.add(FILE_WORKFLOW + ": " + e.getMessage());
        }
        File vf = new File(dir, FILE_VERIFIER);
        if (vf.isFile()) {
            try {
                putQuiet(bundle, "verifier", readJson(vf));
            } catch (Exception e) {
                errs.add(FILE_VERIFIER + ": " + e.getMessage());
            }
        }
        File md = new File(dir, FILE_SKILL_MD);
        if (md.isFile()) {
            try {
                putQuiet(bundle, "skill_md", new String(Files.readAllBytes(md.toPath()), StandardCharsets.UTF_8));
            } catch (IOException ignored) {
            }
        }
        if (!errs.isEmpty()) {
            throw new SkillValidationException("SKILL_PACKAGE_INVALID", "读取技能目录失败：" + errs.get(0), errs);
        }
        return fromBundle(bundle);
    }

    private static JSONObject readJson(File f) throws Exception {
        if (!f.isFile()) {
            throw new IOException("缺少文件 " + f.getName());
        }
        String s = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        if (s.trim().isEmpty()) {
            throw new IOException(f.getName() + " 为空");
        }
        return new JSONObject(s);
    }

    private static void writeText(File f, String text) throws IOException {
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------ 工具方法

    private static void addPrefixed(SkillValidationException e, String prefix, List<String> out) {
        if (e.errors != null && e.errors.length() > 0) {
            for (int i = 0; i < e.errors.length(); i++) {
                out.add(prefix + ": " + e.errors.optString(i, ""));
            }
        } else {
            out.add(prefix + ": " + e.getMessage());
        }
    }

    private static boolean isNull(Object v) {
        return v == null || v == JSONObject.NULL;
    }

    private static String pretty(JSONObject o) {
        try {
            return o.toString(2);
        } catch (Exception e) {
            return o.toString();
        }
    }

    private static JSONObject copyObject(JSONObject o) {
        if (o == null) {
            return new JSONObject();
        }
        try {
            return new JSONObject(o.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static void putQuiet(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }
}
