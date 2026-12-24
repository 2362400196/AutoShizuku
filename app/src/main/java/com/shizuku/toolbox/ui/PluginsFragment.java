package com.shizuku.toolbox.ui;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.FileProvider;
import androidx.fragment.app.Fragment;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.mcp.OcrHelper;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 插件管理页：展示本自动化体系的能力插件（OCR 等）与主 App 自身更新。
 * 版本信息实时从 GitHub Releases 获取，支持下载 APK 并调起系统安装器；
 * MIUI/HyperOS 额外提供「自启动设置」直达入口（跨应用绑定依赖自启动权限）。
 */
public class PluginsFragment extends Fragment {

    private static final String RELEASES_API =
            "https://api.github.com/repos/2362400196/AutoShizuku/releases/latest";
    private static final String OCR_PACKAGE = "com.shizuku.ocrplugin";
    private static final String OCR_ASSET_PREFIX = "ShizukuOCR";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** 版本检查等 API 请求：短超时 */
    private final OkHttpClient http = new OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();
    /** APK 下载：46MB 大文件，放宽超时避免网络稍慢就 timeout */
    private final OkHttpClient downloadHttp = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build();

    private LinearLayout llCards;
    private TextView tvSummary;

    private TextView tvOcrBadge, tvOcrVersion, tvOcrNote;
    private Button btnOcrUpdate;

    private String ocrLatestTag, ocrLatestUrl;
    private volatile int ocrRemoteCmp = 0;
    private boolean fetching;

    private okhttp3.Call downloadCall;
    private volatile boolean downloading;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_plugins, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);
        tvSummary = view.findViewById(R.id.tv_plugins_summary);
        llCards = view.findViewById(R.id.ll_plugin_cards);

        buildOcrCard();
        refresh();
    }

    // ------------------------------------------------------------ 卡片构建

    private com.google.android.material.card.MaterialCardView buildCard(String title, String desc) {
        com.google.android.material.card.MaterialCardView card =
                new com.google.android.material.card.MaterialCardView(requireContext());
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(10);
        card.setLayoutParams(cardLp);
        card.setRadius(dp(14));
        card.setStrokeWidth(dp(1));
        card.setStrokeColor(0x1F000000);
        card.setContentPadding(dp(16), dp(14), dp(16), dp(14));

        LinearLayout col = new LinearLayout(requireContext());
        col.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(requireContext());
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(android.view.Gravity.CENTER_VERTICAL);

        TextView tvTitle = new TextView(requireContext());
        tvTitle.setText(title);
        tvTitle.setTextSize(16);
        tvTitle.setTypeface(null, android.graphics.Typeface.BOLD);
        tvTitle.setTextColor(0xFF10201E);
        titleRow.addView(tvTitle, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView badge = new TextView(requireContext());
        badge.setTextSize(11);
        badge.setPadding(dp(8), dp(3), dp(8), dp(3));
        titleRow.addView(badge, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        col.addView(titleRow);

        TextView tvDesc = new TextView(requireContext());
        tvDesc.setText(desc);
        tvDesc.setTextSize(12);
        tvDesc.setTextColor(0xFF4B635F);
        tvDesc.setPadding(0, dp(4), 0, dp(6));
        col.addView(tvDesc);

        TextView tvVersion = new TextView(requireContext());
        tvVersion.setTextSize(13);
        tvVersion.setTextColor(0xFF10201E);
        col.addView(tvVersion);

        TextView tvNote = new TextView(requireContext());
        tvNote.setTextSize(12);
        tvNote.setTextColor(0xFF4B635F);
        tvNote.setPadding(0, dp(2), 0, dp(8));
        col.addView(tvNote);

        LinearLayout btnRow = new LinearLayout(requireContext());
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(android.view.Gravity.END);
        col.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        card.addView(col);
        llCards.addView(card);

        // 依构建顺序暴露引用：0=版本行 1=备注行 2=按钮行；badge 通过 titleRow 查找
        tvVersion.setTag("version");
        tvNote.setTag("note");
        btnRow.setTag("btnrow");
        badge.setTag("badge");
        card.setTag(col);
        return card;
    }

    private void buildOcrCard() {
        com.google.android.material.card.MaterialCardView card =
                buildCard("ShizukuOCR（OCR 插件）",
                "内置 ML Kit 中文离线模型，为 ocr_find 提供截图文字识别；"
                        + "MIUI/HyperOS 需开启「自启动」否则插件进程无法被主 App 唤起");
        LinearLayout col = (LinearLayout) card.getTag();
        tvOcrVersion = (TextView) findRow(col, "version");
        tvOcrNote = (TextView) findRow(col, "note");
        LinearLayout btnRow = (LinearLayout) findRow(col, "btnrow");
        tvOcrBadge = findBadge(col, "badge");

        btnOcrUpdate = makeButton("下载安装", true);
        btnOcrUpdate.setOnClickListener(v -> downloadAndInstall(
                ocrLatestUrl, ocrLatestTag, btnOcrUpdate));
        btnRow.addView(btnOcrUpdate, rowParams());
    }

    private Button makeButton(String text, boolean primary) {
        com.google.android.material.button.MaterialButton b =
                new com.google.android.material.button.MaterialButton(requireContext());
        b.setText(text);
        b.setTextSize(13);
        b.setPadding(dp(16), dp(8), dp(16), dp(8));
        b.setInsetTop(dp(4));
        b.setInsetBottom(dp(4));
        if (primary) {
            b.setTextColor(0xFFFFFFFF);
            b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFF1976D2));
        } else {
            b.setTextColor(0xFF1976D2);
            b.setBackgroundTintList(android.content.res.ColorStateList.valueOf(0xFFE3F2FD));
        }
        return b;
    }

    // ------------------------------------------------------------ 刷新

    private void refresh() {
        renderLocal();
        fetchRemote();
        probeOcrService();
    }

    private void renderLocal() {
        String ocrV = installedVersion(OCR_PACKAGE);
        boolean ocrInstalled = ocrV != null;

        if (tvOcrVersion != null) {
            tvOcrVersion.setText(ocrInstalled
                    ? "已安装 · v" + ocrV + " · 包名 " + OCR_PACKAGE
                    : "未安装 · ocr_find 需要 OCR 插件支持");
        }
        setBadge(tvOcrBadge, ocrInstalled ? "已安装" : "未安装",
                ocrInstalled ? R.drawable.bg_badge_ok : R.drawable.bg_badge_warn);
        if (!ocrInstalled && tvOcrNote != null) {
            tvOcrNote.setText("尚未安装：下载安装后，再到系统设置开启插件「自启动」（MIUI 必需）");
        }
        tvSummary.setText("插件与更新 · GitHub 版本检查中…");
    }

    /** 异步探测插件服务能否绑定（顺带把插件进程拉活） */
    private void probeOcrService() {
        if (installedVersion(OCR_PACKAGE) == null) {
            return;
        }
        final Context app = requireContext().getApplicationContext();
        executor.execute(() -> {
            final String v = OcrHelper.pluginVersion(app);
            mainHandler.post(() -> {
                if (!isAdded() || tvOcrNote == null) {
                    return;
                }
                String svc = v != null
                        ? "服务连通 ✓ 插件版本 " + v + " · ocr_find 可用"
                        : "服务未连通：多为 MIUI 自启动管控拦截，请在系统设置中为插件开启「自启动」后重试";
                // 有新版本提示时不覆盖，追加在下方
                if (ocrRemoteCmp < 0) {
                    tvOcrNote.setText(tvOcrNote.getText() + "\n" + svc);
                } else {
                    tvOcrNote.setText(svc);
                }
            });
        });
    }

    private void fetchRemote() {
        if (fetching) {
            return;
        }
        fetching = true;
        executor.execute(() -> {
            String releaseTag = null;
            String ocrTag = null, ocrUrl = null;
            String error = null;
            try {
                Request req = new Request.Builder()
                        .url(RELEASES_API)
                        .header("Accept", "application/vnd.github+json")
                        .build();
                try (Response resp = http.newCall(req).execute();
                     ResponseBody body = resp.body()) {
                    if (!resp.isSuccessful() || body == null) {
                        throw new IllegalStateException("HTTP " + resp.code());
                    }
                    JSONObject rel = new JSONObject(body.string());
                    releaseTag = rel.optString("tag_name", null);
                    org.json.JSONArray assets = rel.optJSONArray("assets");
                    for (int i = 0; assets != null && i < assets.length(); i++) {
                        JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        String name = a.optString("name", "");
                        String url = a.optString("browser_download_url", "");
                        // 插件版本取自己资产文件名（如 ShizukuOCR-v1.0.0.apk → v1.0.0），
                        // 不用 Release tag——那是主 App 的版本号
                        String ver = assetVersion(name);
                        if (name.startsWith(OCR_ASSET_PREFIX)) {
                            ocrUrl = url;
                            ocrTag = ver != null ? ver : releaseTag;
                        }
                    }
                }
            } catch (Exception e) {
                error = e.getMessage();
            }
            final String fOcrTag = ocrTag, fOcr = ocrUrl, fErr = error;
            mainHandler.post(() -> {
                fetching = false;
                if (!isAdded()) {
                    return;
                }
                if (fErr != null) {
                    tvSummary.setText("插件与更新 · GitHub 版本检查失败（" + fErr + "），稍后自动重试");
                    return;
                }
                ocrLatestTag = fOcrTag;
                ocrLatestUrl = fOcr;
                applyRemoteState();
            });
        });
    }

    /** "ShizukuOCR-v1.0.0.apk" → "v1.0.0"；不匹配返回 null */
    private static String assetVersion(String fileName) {
        if (fileName == null) return null;
        String name = fileName.trim();
        int dot = name.toLowerCase().lastIndexOf(".apk");
        if (dot > 0) name = name.substring(0, dot);
        int dash = name.indexOf('-');
        return dash > 0 ? name.substring(dash + 1) : null;
    }

    private void applyRemoteState() {
        String latestLabel = "GitHub 最新" + (ocrLatestTag != null ? " " + ocrLatestTag : "：无 Release");
        String ocrV = installedVersion(OCR_PACKAGE);

        // OCR 插件卡片
        if (ocrLatestTag == null || ocrLatestUrl == null) {
            tvOcrNote.setText(tvOcrNote.getText() + "\n仓库暂无 Release，请从 GitHub 手动下载");
            btnOcrUpdate.setEnabled(false);
            ocrRemoteCmp = 0;
        } else if (ocrV == null) {
            ocrRemoteCmp = -1;
            tvOcrNote.setText("尚未安装：点「下载安装」从 GitHub 下载 " + ocrLatestTag
                    + " 并调起系统安装器");
            setBadge(tvOcrBadge, "未安装", R.drawable.bg_badge_warn);
            btnOcrUpdate.setEnabled(true);
            btnOcrUpdate.setText("下载安装");
        } else {
            int cmp = compareVersion(ocrV, ocrLatestTag);
            ocrRemoteCmp = cmp;
            btnOcrUpdate.setEnabled(true);   // 始终可点：没新版也能下载 APK（重装/取包）
            if (cmp < 0) {
                tvOcrNote.setText("发现新版本 " + ocrLatestTag + "（当前 v" + ocrV + "）\n"
                        + "点「下载安装」从 GitHub 下载并调起系统安装器");
                setBadge(tvOcrBadge, "有新版本", R.drawable.bg_badge_warn);
                btnOcrUpdate.setText("下载安装");
            } else {
                tvOcrNote.setText(tvOcrNote.getText() + "\n已是最新版本 ✓ 点「下载 APK」可重装或取包");
                setBadge(tvOcrBadge, "已安装", R.drawable.bg_badge_ok);
                btnOcrUpdate.setText("下载 APK");
            }
        }
        tvSummary.setText("插件与更新 · " + latestLabel);
    }

    // ------------------------------------------------------------ 下载与安装

    /**
     * 下载插件 APK 并调起系统安装器。下载中再点一次 = 取消。
     */
    private void downloadAndInstall(String url, String tag, Button button) {
        if (downloading) {
            // 二次点击 = 取消
            okhttp3.Call c = downloadCall;
            if (c != null) {
                c.cancel();
            }
            downloading = false;
            button.setText("下载安装");
            toast("已取消下载");
            return;
        }
        if (url == null) {
            toast("还没有可用的下载地址（GitHub 检查未成功）");
            return;
        }
        final Context ctx = requireContext().getApplicationContext();
        final String fileName = url.substring(url.lastIndexOf('/') + 1);
        downloading = true;
        button.setEnabled(true);
        button.setText("下载中 0%");

        executor.execute(() -> {
            File out = null;
            String err = null;
            boolean canceled = false;
            try {
                File dir = new File(ctx.getCacheDir(), "apks");
                if (!dir.exists()) {
                    dir.mkdirs();
                }
                out = new File(dir, fileName);
                Request req = new Request.Builder().url(url).build();
                okhttp3.Call call = downloadHttp.newCall(req);
                downloadCall = call;
                try (Response resp = call.execute();
                     ResponseBody body = resp.body();
                     FileOutputStream fos = new FileOutputStream(out)) {
                    if (!resp.isSuccessful() || body == null) {
                        throw new IllegalStateException("HTTP " + resp.code());
                    }
                    long total = body.contentLength();
                    long written = 0;
                    java.io.InputStream in = body.byteStream();
                    byte[] buf = new byte[65536];
                    int n;
                    long lastTick = 0;
                    while ((n = in.read(buf)) > 0) {
                        fos.write(buf, 0, n);
                        written += n;
                        final long now = System.currentTimeMillis();
                        if (now - lastTick > 300) {
                            lastTick = now;
                            final String text = total > 0
                                    ? String.format("下载中 %d%%", written * 100 / total)
                                    : String.format("下载中 %.1fMB", written / 1048576f);
                            mainHandler.post(() -> {
                                if (isAdded() && downloading) {
                                    button.setText(text);
                                }
                            });
                        }
                    }
                }
            } catch (Exception e) {
                if (e instanceof java.io.IOException && e.getMessage() != null
                        && e.getMessage().contains("Canceled")) {
                    canceled = true;
                } else {
                    err = e.getMessage();
                }
                if (out != null) {
                    out.delete();
                }
            }
            final File fOut = out;
            final String fErr = err;
            final boolean fCanceled = canceled;
            mainHandler.post(() -> {
                downloading = false;
                downloadCall = null;
                if (!isAdded()) {
                    return;
                }
                refreshOcrButton();
                if (fCanceled) {
                    return;
                }
                if (fErr != null) {
                    String friendly = fErr != null && fErr.toLowerCase().contains("timeout")
                            ? "网络超时：GitHub 连接太慢或不稳定（插件包约 46MB）。\n建议换 Wi-Fi 或稍后重试；如果多次失败，可从浏览器打开\n"
                              + "github.com/2362400196/AutoShizuku/releases 手动下载。"
                            : fErr;
                    showOutputDialog("下载失败", friendly + "\n\n文件未落盘，可点击「下载 APK」重试。");
                    return;
                }
                android.util.Log.i("PluginsFragment", "下载完成，调起安装器：" + fOut.getAbsolutePath());
                installApk(fOut);
            });
        });
    }

    /** 按当前版本对比结果恢复下载按钮文案（下载结束/取消后调用） */
    private void refreshOcrButton() {
        if (btnOcrUpdate == null || !isAdded()) {
            return;
        }
        String ocrV = installedVersion(OCR_PACKAGE);
        boolean hasNew = ocrLatestTag != null && ocrLatestUrl != null
                && (ocrV == null || compareVersion(ocrV, ocrLatestTag) < 0);
        btnOcrUpdate.setText(hasNew ? "下载安装" : "下载 APK");
    }

    private void installApk(File apk) {
        Context ctx = requireContext();
        // 安装未知应用权限（Android 8+ 按应用授权）：没有就先引导授权
        if (!ctx.getPackageManager().canRequestPackageInstalls()) {
            showOutputDialog("需要「安装未知应用」权限",
                    "系统默认禁止本应用安装下载的 APK。\n\n"
                            + "下一步：在弹出的页面打开「允许安装此来源的应用」→ 返回后再点一次「下载 APK」即可完成安装。");
            try {
                startActivity(new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                        .setData(Uri.parse("package:" + ctx.getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            } catch (Exception e) {
                toast("请到 系统设置 → 应用 → AutoShizuku → 安装未知应用 手动开启");
            }
            return;
        }
        // 用 Activity 上下文调起：MIUI/HyperOS 可能拦截后台 Context 启动安装器
        Intent i = new Intent(Intent.ACTION_VIEW)
                .setDataAndType(FileProvider.getUriForFile(ctx,
                                ctx.getPackageName() + ".fileprovider", apk),
                        "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
            toast("已调起安装器，请在弹出的页面确认安装");
        } catch (Exception e) {
            showOutputDialog("无法调起安装器", e + "\n\nAPK 已下载到应用缓存，"
                    + "可到系统设置手动安装，或截图此信息反馈。");
        }
    }

    // ------------------------------------------------------------ 工具

    private String installedVersion(String pkg) {
        try {
            PackageInfo pi = requireContext().getPackageManager()
                    .getPackageInfo(pkg, 0);
            return pi.versionName;
        } catch (Exception e) {
            return null;
        }
    }

    /** 比较 "1.15.0" 与 "v1.16.0"；返回 <0 本地旧 / =0 相同 / >0 本地新 */
    private int compareVersion(String local, String remoteTag) {
        int[] a = parse(local), b = parse(remoteTag);
        for (int i = 0; i < 3; i++) {
            if (a[i] != b[i]) return Integer.compare(a[i], b[i]);
        }
        return 0;
    }

    private int[] parse(String v) {
        int[] out = new int[3];
        if (v == null) return out;
        String s = v.trim().toLowerCase().replaceFirst("^v", "");
        String[] parts = s.split("\\.");
        for (int i = 0; i < 3 && i < parts.length; i++) {
            try {
                out[i] = Integer.parseInt(parts[i].trim());
            } catch (NumberFormatException ignore) {
            }
        }
        return out;
    }

    private void setBadge(TextView badge, String text, int bgRes) {
        if (badge == null) return;
        badge.setText(text);
        badge.setBackgroundResource(bgRes);
        badge.setTextColor(text.contains("新版本") || text.contains("未安装")
                ? 0xFFB26A00 : 0xFF1565C0);
    }

    private View findRow(LinearLayout col, String tag) {
        for (int i = 0; i < col.getChildCount(); i++) {
            View c = col.getChildAt(i);
            if (tag.equals(c.getTag())) return c;
        }
        return null;
    }

    private TextView findBadge(LinearLayout col, String tag) {
        for (int i = 0; i < col.getChildCount(); i++) {
            View row = col.getChildAt(i);
            if (row instanceof LinearLayout) {
                for (int j = 0; j < ((LinearLayout) row).getChildCount(); j++) {
                    View c = ((LinearLayout) row).getChildAt(j);
                    if (tag.equals(c.getTag())) return (TextView) c;
                }
            }
        }
        return null;
    }

    private LinearLayout.LayoutParams rowParams() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        if (isAdded()) {
            Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show();
        }
    }

    /** 可选中文本的错误详情对话框（Toast 容易被错过） */
    private void showOutputDialog(String title, String text) {
        if (!isAdded()) {
            return;
        }
        String content = text.length() > 4000 ? text.substring(0, 4000) + "\n…（已截断）" : text;

        TextView textView = new TextView(requireContext());
        textView.setText(content);
        textView.setTypeface(Typeface.MONOSPACE);
        textView.setTextSize(12);
        textView.setTextIsSelectable(true);
        int pad = dp(20);
        textView.setPadding(pad, dp(12), pad, pad);

        ScrollView scrollView = new ScrollView(requireContext());
        scrollView.addView(textView, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(title)
                .setView(scrollView)
                .setPositiveButton("关闭", null)
                .show();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }
}
