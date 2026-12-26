package com.shizuku.toolbox.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 设备端信任应用白名单（第三轮改造 Stage 5 / L1 普通信任）：
 * 仅由手机本机配置（SharedPreferences 持久化），计划内容不能自行声明白名单，避免远程模型自我提权。
 *
 * - 白名单绑定「packageName + 签名证书摘要（SHA-256）」：同包名但签名被替换（仿冒/重打包）的应用
 *   不会被视为受信任；未安装或无法解析签名的包也不会加入（fail-closed）。
 * - 命中白名单仅豁免中/低风险的逐动作确认；高风险/副作用动作（发送/删除/支付/发布/授权/敏感输入）
 *   仍必须设备端逐动作确认（由 RiskPolicy 强制，见 TRUST-001）。
 * - 计划里显式声明的 request_confirmation 确认门不受白名单影响。
 */
public final class AgentPolicy {

    private static final String PREFS = "agent_policy";
    private static final String KEY_TRUSTED = "trusted_packages";
    private static final String KEY_DIGESTS = "trusted_digests";
    private static final String PKG_RE = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+";

    private AgentPolicy() {
    }

    public static boolean isValidPackage(String pkg) {
        if (pkg == null) {
            return false;
        }
        String p = pkg.trim();
        return p.length() > 2 && p.length() <= 200 && p.matches(PKG_RE);
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 当前信任应用列表（按字母排序，返回副本） */
    public static synchronized List<String> list(Context ctx) {
        Set<String> set = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        List<String> out = new ArrayList<>();
        if (set != null) {
            out.addAll(set);
        }
        Collections.sort(out);
        return out;
    }

    /** 白名单校验：包名在名单中且当前安装包的签名证书摘要与登记一致才受信任 */
    public static synchronized boolean isTrusted(Context ctx, String pkg) {
        if (ctx == null || pkg == null) {
            return false;
        }
        String p = pkg.trim();
        if (p.isEmpty()) {
            return false;
        }
        Set<String> set = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        if (set == null || !set.contains(p)) {
            return false;
        }
        String pinned = pinnedDigest(ctx, p);
        if (pinned.isEmpty()) {
            return false;
        }
        String actual = signingDigest(ctx, p);
        return !actual.isEmpty() && constantTimeEquals(pinned, actual);
    }

    /** 某包是否因签名变化/无法解析而被白名单拒绝（供状态查询/审计用） */
    public static boolean isTrustedSignatureInvalid(Context ctx, String pkg) {
        if (ctx == null || pkg == null) {
            return false;
        }
        String p = pkg.trim();
        Set<String> set = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        if (set == null || !set.contains(p)) {
            return false;
        }
        String pinned = pinnedDigest(ctx, p);
        String actual = signingDigest(ctx, p);
        return pinned.isEmpty() || actual.isEmpty() || !constantTimeEquals(pinned, actual);
    }

    private static String pinnedDigest(Context ctx, String pkg) {
        Set<String> digests = prefs(ctx).getStringSet(KEY_DIGESTS, null);
        if (digests == null) {
            return "";
        }
        String prefix = pkg + "|";
        for (String d : digests) {
            if (d != null && d.startsWith(prefix)) {
                return d.substring(prefix.length());
            }
        }
        return "";
    }

    /** 当前安装包的签名证书 SHA-256（十六进制小写）；无法获取返回空串 */
    public static String signingDigest(Context ctx, String pkg) {
        if (ctx == null || pkg == null || pkg.isEmpty()) {
            return "";
        }
        try {
            PackageManager pm = ctx.getApplicationContext().getPackageManager();
            Signature[] sigs = null;
            if (Build.VERSION.SDK_INT >= 28) {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES);
                SigningInfo si = pi.signingInfo;
                if (si != null) {
                    sigs = si.hasMultipleSigners()
                            ? si.getApkContentsSigners() : si.getSigningCertificateHistory();
                }
            } else {
                PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES);
                sigs = pi.signatures;
            }
            if (sigs == null || sigs.length == 0) {
                return "";
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(sigs[0].toByteArray());
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) {
                sb.append(String.format(Locale.US, "%02x", b & 0xff));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        byte[] x = a.getBytes(StandardCharsets.UTF_8);
        byte[] y = b.getBytes(StandardCharsets.UTF_8);
        if (x.length != y.length) {
            return false;
        }
        int diff = 0;
        for (int i = 0; i < x.length; i++) {
            diff |= x[i] ^ y[i];
        }
        return diff == 0;
    }

    /**
     * 新增白名单：绑定 packageName + 当前签名证书摘要。未安装/无法解析签名的包不加入（fail-closed）。
     * 返回实际新增（原列表不存在且签名可绑定）的包名。
     */
    public static synchronized List<String> add(Context ctx, List<String> packages) {
        Set<String> set = new HashSet<>();
        Set<String> digests = new HashSet<>();
        Set<String> old = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        if (old != null) {
            set.addAll(old);
        }
        Set<String> oldDigests = prefs(ctx).getStringSet(KEY_DIGESTS, null);
        if (oldDigests != null) {
            digests.addAll(oldDigests);
        }
        List<String> added = new ArrayList<>();
        for (String pkg : packages) {
            if (!isValidPackage(pkg)) {
                continue;
            }
            String p = pkg.trim();
            String dg = signingDigest(ctx, p);
            if (dg.isEmpty()) {
                // 未安装或无法解析签名：不加入白名单
                continue;
            }
            // 清理该包旧的摘要条目（重装/更新后重新绑定）
            String prefix = p + "|";
            digests.removeIf(s -> s != null && s.startsWith(prefix));
            boolean isNew = set.add(p);
            digests.add(prefix + dg);
            if (isNew) {
                added.add(p);
            }
        }
        if (!added.isEmpty()) {
            prefs(ctx).edit()
                    .putStringSet(KEY_TRUSTED, new HashSet<>(set))
                    .putStringSet(KEY_DIGESTS, new HashSet<>(digests))
                    .apply();
        }
        return added;
    }

    /** 移除白名单包名及其签名绑定；返回实际移除的包名 */
    public static synchronized List<String> remove(Context ctx, List<String> packages) {
        Set<String> set = new HashSet<>();
        Set<String> old = prefs(ctx).getStringSet(KEY_TRUSTED, null);
        if (old != null) {
            set.addAll(old);
        }
        Set<String> digests = new HashSet<>();
        Set<String> oldDigests = prefs(ctx).getStringSet(KEY_DIGESTS, null);
        if (oldDigests != null) {
            digests.addAll(oldDigests);
        }
        List<String> removed = new ArrayList<>();
        for (String pkg : packages) {
            if (pkg == null) {
                continue;
            }
            String p = pkg.trim();
            if (set.remove(p)) {
                removed.add(p);
            }
            String prefix = p + "|";
            digests.removeIf(s -> s != null && s.startsWith(prefix));
        }
        if (!removed.isEmpty()) {
            SharedPreferences.Editor e = prefs(ctx).edit();
            e.putStringSet(KEY_TRUSTED, new HashSet<>(set));
            e.putStringSet(KEY_DIGESTS, new HashSet<>(digests));
            e.apply();
        }
        return removed;
    }

    /** 一键撤销全部信任应用 */
    public static synchronized void clear(Context ctx) {
        prefs(ctx).edit().remove(KEY_TRUSTED).remove(KEY_DIGESTS).apply();
    }
}
