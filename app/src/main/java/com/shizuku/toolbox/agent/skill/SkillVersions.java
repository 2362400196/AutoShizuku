package com.shizuku.toolbox.agent.skill;

import java.util.regex.Pattern;

/**
 * Skill 语义化版本（semver）与版本比较工具。
 * 支持 MAJOR.MINOR.PATCH（可带 -prerelease / +build），比较时忽略 build 元数据。
 */
public final class SkillVersions {

    private static final Pattern SEMVER = Pattern.compile(
            "^(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+([0-9A-Za-z.-]+))?$");

    private SkillVersions() {
    }

    public static boolean isValid(String v) {
        return v != null && SEMVER.matcher(v).matches();
    }

    /** 解析为 {major, minor, patch, prerelease}；非法返回 null */
    private static Object[] parse(String v) {
        if (v == null) {
            return null;
        }
        java.util.regex.Matcher m = SEMVER.matcher(v);
        if (!m.matches()) {
            return null;
        }
        try {
            long major = Long.parseLong(m.group(1));
            long minor = Long.parseLong(m.group(2));
            long patch = Long.parseLong(m.group(3));
            String pre = m.group(4);
            return new Object[]{major, minor, patch, pre};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 比较两个 semver。a &lt; b 返回负数，a == b 返回 0，a &gt; b 返回正数。
     * 非 semver 字符串按普通字符串比较（仅用于兜底排序，不应用作版本校验）。
     */
    public static int compare(String a, String b) {
        Object[] pa = parse(a);
        Object[] pb = parse(b);
        if (pa == null || pb == null) {
            return String.valueOf(a).compareTo(String.valueOf(b));
        }
        for (int i = 0; i < 3; i++) {
            long x = (Long) pa[i];
            long y = (Long) pb[i];
            if (x != y) {
                return x < y ? -1 : 1;
            }
        }
        String preA = (String) pa[3];
        String preB = (String) pb[3];
        if (preA == null && preB == null) {
            return 0;
        }
        // 无 prerelease 的正式版大于同版本 prerelease
        if (preA == null) {
            return 1;
        }
        if (preB == null) {
            return -1;
        }
        String[] sa = preA.split("\\.");
        String[] sb = preB.split("\\.");
        int n = Math.max(sa.length, sb.length);
        for (int i = 0; i < n; i++) {
            if (i >= sa.length) {
                return -1;
            }
            if (i >= sb.length) {
                return 1;
            }
            String x = sa[i];
            String y = sb[i];
            boolean nx = x.matches("\\d+");
            boolean ny = y.matches("\\d+");
            if (nx && ny) {
                long lx = Long.parseLong(x);
                long ly = Long.parseLong(y);
                if (lx != ly) {
                    return lx < ly ? -1 : 1;
                }
            } else if (nx != ny) {
                // 数字标识符优先级低于字母标识符
                return nx ? -1 : 1;
            } else {
                int c = x.compareTo(y);
                if (c != 0) {
                    return c;
                }
            }
        }
        return 0;
    }

    public static boolean isLower(String a, String b) {
        return compare(a, b) < 0;
    }

    public static boolean isAtLeast(String runtimeVersion, String minVersion) {
        if (minVersion == null || minVersion.trim().isEmpty()) {
            return true;
        }
        // 任一侧不是合法 semver 一律按不兼容处理（fail-closed，避免字符串比较误放行）
        if (!isValid(minVersion) || !isValid(runtimeVersion)) {
            return false;
        }
        return compare(runtimeVersion, minVersion) >= 0;
    }
}
