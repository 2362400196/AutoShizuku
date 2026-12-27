package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Skill 标准 v1 · Input Schema（input.schema.json）解析、结构校验与参数校验/默认值填充。
 *
 * 支持 JSON Schema 子集（严格模式，未知关键字直接报错，避免「写了不生效」）：
 * - 顶层与嵌套对象：type=object、properties、required、additionalProperties（默认 false，未知参数拒绝）
 * - 类型：string / integer / number / boolean / array / object
 * - 约束：enum、default、minimum、maximum、minLength、maxLength、pattern、
 *         minItems、maxItems、items（数组元素 schema）
 */
public final class SkillInputSchema {

    private static final Set<String> TYPES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "object", "array", "string", "integer", "number", "boolean")));

    private static final Set<String> COMMON_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
            "type", "title", "description", "default", "enum")));
    private static final Set<String> OBJECT_KEYS = union(COMMON_KEYS, "properties", "required", "additionalProperties");
    private static final Set<String> ARRAY_KEYS = union(COMMON_KEYS, "items", "minItems", "maxItems");
    private static final Set<String> STRING_KEYS = union(COMMON_KEYS, "minLength", "maxLength", "pattern");
    private static final Set<String> NUMBER_KEYS = union(COMMON_KEYS, "minimum", "maximum");
    private static final Set<String> BOOLEAN_KEYS = COMMON_KEYS;

    private final JSONObject schemaJson;
    private final JSONObject properties;
    private final JSONArray required;
    private final boolean additionalProperties;

    /** 参数校验结果：ok() 为 true 时 params 为补齐默认值后的规范化参数 */
    public static final class Result {
        public final JSONObject params;
        public final List<String> errors;
        public final List<String> warnings;

        Result(JSONObject params, List<String> errors, List<String> warnings) {
            this.params = params;
            this.errors = errors;
            this.warnings = warnings;
        }

        public boolean ok() {
            return errors.isEmpty();
        }

        public JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("valid", ok());
                o.put("errors", new JSONArray(errors));
                o.put("warnings", new JSONArray(warnings));
                if (ok()) {
                    o.put("params", params);
                }
            } catch (Exception ignored) {
            }
            return o;
        }
    }

    private SkillInputSchema(JSONObject schemaJson) {
        this.schemaJson = copyObject(schemaJson);
        JSONObject p = this.schemaJson.optJSONObject("properties");
        this.properties = p == null ? new JSONObject() : p;
        JSONArray r = this.schemaJson.optJSONArray("required");
        this.required = r == null ? new JSONArray() : r;
        this.additionalProperties = this.schemaJson.optBoolean("additionalProperties", false);
    }

    private static Set<String> union(Set<String> base, String... extra) {
        Set<String> s = new HashSet<>(base);
        Collections.addAll(s, extra);
        return Collections.unmodifiableSet(s);
    }

    public static SkillInputSchema parse(JSONObject schema) throws SkillValidationException {
        List<String> errors = new ArrayList<>();
        if (schema == null) {
            throw new SkillValidationException("SKILL_SCHEMA_INVALID", "缺少 input.schema.json 对象");
        }
        validateSchemaNode(schema, "$", true, errors);
        if (!errors.isEmpty()) {
            throw new SkillValidationException("SKILL_SCHEMA_INVALID",
                    "input.schema.json 校验失败：" + errors.get(0)
                            + (errors.size() > 1 ? " 等 " + errors.size() + " 项" : ""), errors);
        }
        return new SkillInputSchema(schema);
    }

    /** 解析字符串；空串/空白返回 null（表示无 schema） */
    public static SkillInputSchema fromJson(String json) throws SkillValidationException {
        if (json == null || json.trim().isEmpty()) {
            return null;
        }
        JSONObject o;
        try {
            o = new JSONObject(json);
        } catch (Exception e) {
            throw new SkillValidationException("SKILL_SCHEMA_INVALID", "input.schema.json 不是合法 JSON：" + e.getMessage());
        }
        return parse(o);
    }

    public JSONObject toJson() {
        return copyObject(schemaJson);
    }

    /** 全部已声明参数名（排序保证输出稳定） */
    public List<String> propertyNames() {
        TreeSet<String> names = new TreeSet<>();
        Iterator<String> it = properties.keys();
        while (it.hasNext()) {
            names.add(it.next());
        }
        return new ArrayList<>(names);
    }

    public JSONArray requiredNames() {
        JSONArray copy = new JSONArray();
        for (int i = 0; i < required.length(); i++) {
            String n = required.optString(i, "");
            if (!n.isEmpty()) {
                copy.put(n);
            }
        }
        return copy;
    }

    private boolean isRequired(String name) {
        for (int i = 0; i < required.length(); i++) {
            if (name.equals(required.optString(i, ""))) {
                return true;
            }
        }
        return false;
    }

    public boolean hasProperty(String name) {
        return properties.has(name);
    }

    /**
     * 校验并规范化参数：未知参数拒绝（additionalProperties=false 时）、必填检查、类型/范围/枚举/正则、
     * 以及未提供时填充 default。成功时 Result.params 可直接用于 {param} 替换。
     */
    public Result validate(JSONObject input) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        JSONObject out = new JSONObject();
        JSONObject in = input == null ? new JSONObject() : input;
        Iterator<String> it = in.keys();
        while (it.hasNext()) {
            String k = it.next();
            Object v = in.opt(k);
            if (!properties.has(k)) {
                if (additionalProperties) {
                    putQuiet(out, k, copyJson(v));
                } else {
                    errors.add("params." + k + ": 未在 input.schema.json 中声明的参数");
                }
                continue;
            }
            if (isNull(v)) {
                continue; // 显式 null 视同未提供，走 default / required 逻辑
            }
            JSONObject prop = properties.optJSONObject(k);
            Object checked = checkValue(prop, v, "params." + k, errors);
            if (checked != null) {
                putQuiet(out, k, checked);
            }
        }
        for (String name : propertyNames()) {
            if (out.has(name) && !isNull(out.opt(name))) {
                continue;
            }
            JSONObject prop = properties.optJSONObject(name);
            if (prop != null && prop.has("default")) {
                Object checked = checkValue(prop, prop.opt("default"), "params." + name, errors);
                if (checked != null) {
                    putQuiet(out, name, checked);
                }
            } else if (isRequired(name)) {
                errors.add("params." + name + ": 缺少必填参数");
            }
        }
        return new Result(out, errors, warnings);
    }

    // ------------------------------------------------------------ schema 结构校验

    private static void validateSchemaNode(JSONObject node, String path, boolean topLevel, List<String> errors) {
        Object tv = node.opt("type");
        String type;
        if (!(tv instanceof String)) {
            errors.add(path + ".type: 必填（" + TYPES + "）");
            return;
        }
        type = (String) tv;
        if (!TYPES.contains(type)) {
            errors.add(path + ".type: 不支持的类型 \"" + type + "\"（支持 " + TYPES + "）");
            return;
        }
        if (topLevel && !"object".equals(type)) {
            errors.add(path + ".type: 顶层 input.schema.json 必须是 object");
            return;
        }
        Set<String> allowed;
        switch (type) {
            case "object":
                allowed = OBJECT_KEYS;
                break;
            case "array":
                allowed = ARRAY_KEYS;
                break;
            case "string":
                allowed = STRING_KEYS;
                break;
            case "integer":
            case "number":
                allowed = NUMBER_KEYS;
                break;
            default:
                allowed = BOOLEAN_KEYS;
                break;
        }
        Iterator<String> keys = node.keys();
        while (keys.hasNext()) {
            String k = keys.next();
            if (!allowed.contains(k)) {
                errors.add(path + "." + k + ": 不支持的 schema 关键字（type=" + type + " 允许 " + allowed + "）");
            }
        }
        if (node.has("title") && !(node.opt("title") instanceof String)) {
            errors.add(path + ".title: 必须是字符串");
        }
        if (node.has("description") && !(node.opt("description") instanceof String)) {
            errors.add(path + ".description: 必须是字符串");
        }
        if (node.has("enum")) {
            Object ev = node.opt("enum");
            if (!(ev instanceof JSONArray) || ((JSONArray) ev).length() == 0) {
                errors.add(path + ".enum: 必须是非空数组");
            } else {
                JSONArray ea = (JSONArray) ev;
                for (int i = 0; i < ea.length(); i++) {
                    Object item = ea.opt(i);
                    if (!matchesType(type, item)) {
                        errors.add(path + ".enum[" + i + "]: 与 type=" + type + " 不匹配");
                    }
                }
            }
        }
        switch (type) {
            case "object": {
                if (node.has("properties")) {
                    Object pv = node.opt("properties");
                    if (!(pv instanceof JSONObject)) {
                        errors.add(path + ".properties: 必须是对象（参数名 -> schema）");
                    } else {
                        JSONObject props = (JSONObject) pv;
                        Iterator<String> pk = props.keys();
                        while (pk.hasNext()) {
                            String k = pk.next();
                            Object child = props.opt(k);
                            if (!(child instanceof JSONObject)) {
                                errors.add(path + ".properties." + k + ": 必须是 schema 对象");
                            } else {
                                validateSchemaNode((JSONObject) child, path + ".properties." + k, false, errors);
                            }
                        }
                    }
                }
                JSONObject props = node.optJSONObject("properties");
                if (node.has("required")) {
                    Object rv = node.opt("required");
                    if (!(rv instanceof JSONArray)) {
                        errors.add(path + ".required: 必须是参数名字符串数组");
                    } else {
                        JSONArray ra = (JSONArray) rv;
                        Set<String> seen = new HashSet<>();
                        for (int i = 0; i < ra.length(); i++) {
                            Object r = ra.opt(i);
                            if (!(r instanceof String) || ((String) r).trim().isEmpty()) {
                                errors.add(path + ".required[" + i + "]: 必须是非空字符串");
                            } else {
                                String rn = (String) r;
                                if (!seen.add(rn)) {
                                    errors.add(path + ".required[" + i + "]: 重复 " + rn);
                                }
                                if (props == null || !props.has(rn)) {
                                    errors.add(path + ".required[" + i + "]: 引用了未在 properties 声明的参数 " + rn);
                                }
                            }
                        }
                    }
                }
                if (node.has("additionalProperties")) {
                    Object ap = node.opt("additionalProperties");
                    if (!(ap instanceof Boolean)) {
                        errors.add(path + ".additionalProperties: 必须是布尔值（默认 false）");
                    }
                }
                break;
            }
            case "array": {
                Object iv = node.opt("items");
                if (!(iv instanceof JSONObject)) {
                    errors.add(path + ".items: 数组元素必须声明 items schema（对象）");
                } else {
                    validateSchemaNode((JSONObject) iv, path + ".items", false, errors);
                }
                checkIntKeyword(node, "minItems", 0, path, errors);
                checkIntKeyword(node, "maxItems", 0, path, errors);
                if (node.has("minItems") && node.has("maxItems")
                        && node.optInt("minItems", 0) > node.optInt("maxItems", 0)) {
                    errors.add(path + ": minItems 不能大于 maxItems");
                }
                break;
            }
            case "string": {
                checkIntKeyword(node, "minLength", 0, path, errors);
                checkIntKeyword(node, "maxLength", 0, path, errors);
                if (node.has("minLength") && node.has("maxLength")
                        && node.optInt("minLength", 0) > node.optInt("maxLength", 0)) {
                    errors.add(path + ": minLength 不能大于 maxLength");
                }
                if (node.has("pattern")) {
                    Object pat = node.opt("pattern");
                    if (!(pat instanceof String)) {
                        errors.add(path + ".pattern: 必须是正则字符串");
                    } else {
                        try {
                            Pattern.compile((String) pat);
                        } catch (PatternSyntaxException e) {
                            errors.add(path + ".pattern: 正则语法错误：" + e.getDescription());
                        }
                    }
                }
                break;
            }
            case "integer":
            case "number": {
                Object min = node.opt("minimum");
                Object max = node.opt("maximum");
                if (node.has("minimum") && !(min instanceof Number)) {
                    errors.add(path + ".minimum: 必须是数字");
                }
                if (node.has("maximum") && !(max instanceof Number)) {
                    errors.add(path + ".maximum: 必须是数字");
                }
                if (min instanceof Number && max instanceof Number
                        && ((Number) min).doubleValue() > ((Number) max).doubleValue()) {
                    errors.add(path + ": minimum 不能大于 maximum");
                }
                if ("integer".equals(type) && min instanceof Number
                        && ((Number) min).doubleValue() != Math.floor(((Number) min).doubleValue())) {
                    errors.add(path + ".minimum: integer 的 minimum 必须是整数");
                }
                if ("integer".equals(type) && max instanceof Number
                        && ((Number) max).doubleValue() != Math.floor(((Number) max).doubleValue())) {
                    errors.add(path + ".maximum: integer 的 maximum 必须是整数");
                }
                break;
            }
            default:
                break;
        }
        // default 必须自身通过校验（含 enum / 约束）
        if (node.has("default")) {
            List<String> defErrs = new ArrayList<>();
            checkValue(node, node.opt("default"), path + ".default", defErrs);
            errors.addAll(defErrs);
        }
    }

    private static void checkIntKeyword(JSONObject node, String key, int min, String path, List<String> errors) {
        if (!node.has(key)) {
            return;
        }
        Object v = node.opt(key);
        if (!(v instanceof Number)) {
            errors.add(path + "." + key + ": 必须是整数");
            return;
        }
        double d = ((Number) v).doubleValue();
        if (d != Math.floor(d) || d < min) {
            errors.add(path + "." + key + ": 必须是 >= " + min + " 的整数");
        }
    }

    // ------------------------------------------------------------ 值校验

    private static Object checkValue(JSONObject schema, Object value, String path, List<String> errors) {
        if (schema == null || value == null || isNull(value)) {
            return null;
        }
        String type = schema.optString("type", "");
        int before = errors.size();
        Object normalized;
        switch (type) {
            case "string": {
                if (!(value instanceof String)) {
                    errors.add(path + ": 应为 string（实际 " + typeName(value) + "）");
                    return null;
                }
                String s = (String) value;
                int len = s.codePointCount(0, s.length());
                if (schema.has("minLength") && len < schema.optInt("minLength", 0)) {
                    errors.add(path + ": 长度不能小于 " + schema.optInt("minLength", 0) + "（当前 " + len + "）");
                }
                if (schema.has("maxLength") && len > schema.optInt("maxLength", 0)) {
                    errors.add(path + ": 长度不能大于 " + schema.optInt("maxLength", 0) + "（当前 " + len + "）");
                }
                if (schema.has("pattern")) {
                    String pat = schema.optString("pattern", "");
                    try {
                        if (!Pattern.compile(pat).matcher(s).find()) {
                            errors.add(path + ": 不匹配正则 " + pat);
                        }
                    } catch (PatternSyntaxException ignored) {
                        // 结构校验阶段已拦截
                    }
                }
                normalized = s;
                break;
            }
            case "integer": {
                Long lv = asLong(value);
                if (lv == null) {
                    errors.add(path + ": 应为 integer（实际 " + typeName(value) + "）");
                    return null;
                }
                if (schema.has("minimum") && lv < ((Number) schema.opt("minimum")).longValue()) {
                    errors.add(path + ": 不能小于 " + ((Number) schema.opt("minimum")).longValue());
                }
                if (schema.has("maximum") && lv > ((Number) schema.opt("maximum")).longValue()) {
                    errors.add(path + ": 不能大于 " + ((Number) schema.opt("maximum")).longValue());
                }
                normalized = lv;
                break;
            }
            case "number": {
                if (!(value instanceof Number)) {
                    errors.add(path + ": 应为 number（实际 " + typeName(value) + "）");
                    return null;
                }
                double dv = ((Number) value).doubleValue();
                if (schema.has("minimum") && dv < ((Number) schema.opt("minimum")).doubleValue()) {
                    errors.add(path + ": 不能小于 " + schema.opt("minimum"));
                }
                if (schema.has("maximum") && dv > ((Number) schema.opt("maximum")).doubleValue()) {
                    errors.add(path + ": 不能大于 " + schema.opt("maximum"));
                }
                normalized = value instanceof Integer || value instanceof Long
                        || value instanceof Double || value instanceof Float
                        ? value : Double.valueOf(dv);
                break;
            }
            case "boolean": {
                if (!(value instanceof Boolean)) {
                    errors.add(path + ": 应为 boolean（实际 " + typeName(value) + "）");
                    return null;
                }
                normalized = value;
                break;
            }
            case "array": {
                if (!(value instanceof JSONArray)) {
                    errors.add(path + ": 应为 array（实际 " + typeName(value) + "）");
                    return null;
                }
                JSONArray in = (JSONArray) value;
                if (schema.has("minItems") && in.length() < schema.optInt("minItems", 0)) {
                    errors.add(path + ": 元素个数不能小于 " + schema.optInt("minItems", 0) + "（当前 " + in.length() + "）");
                }
                if (schema.has("maxItems") && in.length() > schema.optInt("maxItems", 0)) {
                    errors.add(path + ": 元素个数不能大于 " + schema.optInt("maxItems", 0) + "（当前 " + in.length() + "）");
                }
                JSONObject itemSchema = schema.optJSONObject("items");
                JSONArray out = new JSONArray();
                for (int i = 0; i < in.length(); i++) {
                    Object v = in.opt(i);
                    if (isNull(v)) {
                        errors.add(path + "[" + i + "]: 不允许 null 元素");
                        continue;
                    }
                    Object nv = checkValue(itemSchema, v, path + "[" + i + "]", errors);
                    if (nv != null) {
                        out.put(nv);
                    }
                }
                normalized = out;
                break;
            }
            case "object": {
                if (!(value instanceof JSONObject)) {
                    errors.add(path + ": 应为 object（实际 " + typeName(value) + "）");
                    return null;
                }
                JSONObject in = (JSONObject) value;
                JSONObject out = new JSONObject();
                JSONObject props = schema.optJSONObject("properties");
                if (props == null) {
                    props = new JSONObject();
                }
                boolean addl = schema.optBoolean("additionalProperties", false);
                Iterator<String> it = in.keys();
                while (it.hasNext()) {
                    String k = it.next();
                    Object v = in.opt(k);
                    if (!props.has(k)) {
                        if (addl) {
                            putQuiet(out, k, copyJson(v));
                        } else {
                            errors.add(path + "." + k + ": 未在 properties 中声明的字段");
                        }
                        continue;
                    }
                    if (isNull(v)) {
                        continue;
                    }
                    Object nv = checkValue(props.optJSONObject(k), v, path + "." + k, errors);
                    if (nv != null) {
                        putQuiet(out, k, nv);
                    }
                }
                // 先为未提供的字段补默认值（嵌套对象与顶层同规则）
                Iterator<String> pk = props.keys();
                while (pk.hasNext()) {
                    String pn = pk.next();
                    if (out.has(pn) && !isNull(out.opt(pn))) {
                        continue;
                    }
                    JSONObject child = props.optJSONObject(pn);
                    if (child != null && child.has("default")) {
                        Object dv = checkValue(child, child.opt("default"), path + "." + pn, errors);
                        if (dv != null) {
                            putQuiet(out, pn, dv);
                        }
                    }
                }
                JSONArray req = schema.optJSONArray("required");
                if (req != null) {
                    for (int i = 0; i < req.length(); i++) {
                        String rn = req.optString(i, "");
                        if (!rn.isEmpty() && !out.has(rn)) {
                            errors.add(path + "." + rn + ": 缺少必填字段");
                        }
                    }
                }
                normalized = out;
                break;
            }
            default: {
                errors.add(path + ": schema 缺少合法 type");
                return null;
            }
        }
        // enum 校验（在校验完具体类型后）
        if (errors.size() == before && schema.has("enum")) {
            JSONArray ea = schema.optJSONArray("enum");
            boolean found = false;
            if (ea != null) {
                for (int i = 0; i < ea.length(); i++) {
                    if (enumEquals(ea.opt(i), normalized)) {
                        found = true;
                        break;
                    }
                }
            }
            if (!found) {
                errors.add(path + ": 取值不在枚举范围 " + schema.opt("enum"));
            }
        }
        return errors.size() == before ? normalized : null;
    }

    private static boolean matchesType(String type, Object v) {
        if (v == null || isNull(v)) {
            return false;
        }
        switch (type) {
            case "string":
                return v instanceof String;
            case "integer":
                return asLong(v) != null;
            case "number":
                return v instanceof Number;
            case "boolean":
                return v instanceof Boolean;
            case "array":
                return v instanceof JSONArray;
            case "object":
                return v instanceof JSONObject;
            default:
                return false;
        }
    }

    private static Long asLong(Object v) {
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) {
            return ((Number) v).longValue();
        }
        if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isFinite(d) && d == Math.floor(d)
                    && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
                return (long) d;
            }
        }
        return null;
    }

    private static boolean enumEquals(Object a, Object b) {
        if (a == null || b == null || isNull(a) || isNull(b)) {
            return false;
        }
        if (a instanceof Number && b instanceof Number) {
            return ((Number) a).doubleValue() == ((Number) b).doubleValue();
        }
        if (a instanceof String || a instanceof Boolean) {
            return a.equals(b);
        }
        // 数组/对象枚举：按 JSON 文本比较
        return String.valueOf(a).equals(String.valueOf(b));
    }

    private static boolean isNull(Object v) {
        return v == null || v == JSONObject.NULL;
    }

    private static String typeName(Object v) {
        if (v == null || isNull(v)) return "null";
        if (v instanceof String) return "string";
        if (v instanceof Boolean) return "boolean";
        if (v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte) return "integer";
        if (v instanceof Number) return "number";
        if (v instanceof JSONArray) return "array";
        if (v instanceof JSONObject) return "object";
        return v.getClass().getSimpleName();
    }

    private static void putQuiet(JSONObject o, String k, Object v) {
        try {
            o.put(k, v);
        } catch (Exception ignored) {
        }
    }

    private static JSONObject copyObject(JSONObject o) {
        try {
            return new JSONObject(o.toString());
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private static Object copyJson(Object v) {
        if (v instanceof JSONObject) {
            return copyObject((JSONObject) v);
        }
        if (v instanceof JSONArray) {
            try {
                return new JSONArray(v.toString());
            } catch (Exception e) {
                return new JSONArray();
            }
        }
        return v;
    }
}
