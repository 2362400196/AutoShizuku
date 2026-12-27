package com.shizuku.toolbox.agent.skill;

import org.json.JSONArray;

/**
 * Skill 标准 v1（manifest / input schema / workflow / registry）校验或生命周期异常。
 * code 用于调用方与测试稳定识别，errors 保存逐项明细（字段路径 + 原因）。
 */
public class SkillValidationException extends Exception {

    public final String code;
    public final JSONArray errors;

    public SkillValidationException(String code, String message) {
        this(code, message, new java.util.ArrayList<String>());
    }

    public SkillValidationException(String code, String message, Iterable<String> errorList) {
        super(message);
        this.code = code == null ? "SKILL_INVALID" : code;
        JSONArray arr = new JSONArray();
        if (errorList != null) {
            for (String e : errorList) {
                arr.put(e == null ? "" : e);
            }
        }
        this.errors = arr;
    }
}
