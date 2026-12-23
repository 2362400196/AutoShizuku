package com.shizuku.toolbox.ui;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.model.AppEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public class AppsFragment extends Fragment implements AppListAdapter.OnAppClickListener {

    private static final String[] COMMON_PERMISSIONS = {
            "android.permission.CAMERA",
            "android.permission.RECORD_AUDIO",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
            "android.permission.READ_CONTACTS",
            "android.permission.READ_CALENDAR",
            "android.permission.READ_PHONE_STATE",
            "android.permission.CALL_PHONE",
            "android.permission.READ_SMS",
            "android.permission.SEND_SMS",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.POST_NOTIFICATIONS"
    };
    private static final Pattern PERMISSION_PATTERN = Pattern.compile("[A-Za-z0-9_.]+");
    private static final int MAX_DIALOG_TEXT = 30000;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final List<AppEntry> allApps = new ArrayList<>();

    private AppListAdapter adapter;
    private EditText etSearch;
    private TextView tvSummary;
    private TextView tvEmpty;
    private ProgressBar progress;
    private RecyclerView rvApps;

    private boolean loading;
    private boolean loaded;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_apps, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        etSearch = view.findViewById(R.id.et_search);
        tvSummary = view.findViewById(R.id.tv_apps_summary);
        tvEmpty = view.findViewById(R.id.tv_apps_empty);
        progress = view.findViewById(R.id.progress_apps);
        rvApps = view.findViewById(R.id.rv_apps);

        rvApps.setLayoutManager(new LinearLayoutManager(requireContext()));
        adapter = new AppListAdapter(this);
        rvApps.setAdapter(adapter);

        etSearch.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                applyFilter();
            }
        });

        view.findViewById(R.id.btn_reload).setOnClickListener(v -> loadApps(true));

        loadApps(false);
    }

    private void loadApps(boolean force) {
        if (loading) {
            return;
        }
        if (loaded && !force) {
            return;
        }
        loading = true;
        progress.setVisibility(View.VISIBLE);
        tvEmpty.setVisibility(View.GONE);
        if (force) {
            tvSummary.setText("正在刷新应用列表…");
        }

        final Context appContext = requireContext().getApplicationContext();
        executor.execute(() -> {
            List<AppEntry> result = new ArrayList<>();
            String error = null;
            try {
                PackageManager pm = appContext.getPackageManager();
                List<ApplicationInfo> apps = pm.getInstalledApplications(PackageManager.GET_META_DATA);
                for (ApplicationInfo ai : apps) {
                    CharSequence labelCs = ai.loadLabel(pm);
                    String label = labelCs == null ? ai.packageName : labelCs.toString();
                    Drawable icon;
                    try {
                        icon = ai.loadIcon(pm);
                    } catch (Throwable t) {
                        icon = null;
                    }
                    boolean systemApp = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    result.add(new AppEntry(label, ai.packageName, systemApp, ai.uid, icon));
                }
                Collections.sort(result, (a, b) -> {
                    if (a.systemApp != b.systemApp) {
                        return a.systemApp ? 1 : -1;
                    }
                    return a.label.compareToIgnoreCase(b.label);
                });
            } catch (Throwable t) {
                error = t.toString();
            }

            final List<AppEntry> finalResult = result;
            final String finalError = error;
            mainHandler.post(() -> {
                loading = false;
                if (getView() == null) {
                    return;
                }
                progress.setVisibility(View.GONE);
                if (finalError != null) {
                    tvSummary.setText("加载失败：" + finalError);
                    Toast.makeText(requireContext(), "加载应用列表失败", Toast.LENGTH_LONG).show();
                    return;
                }
                allApps.clear();
                allApps.addAll(finalResult);
                loaded = true;
                int userCount = 0;
                for (AppEntry entry : finalResult) {
                    if (!entry.systemApp) {
                        userCount++;
                    }
                }
                tvSummary.setText("共 " + finalResult.size() + " 个应用 · 用户应用 " + userCount
                        + " · 系统应用 " + (finalResult.size() - userCount));
                applyFilter();
            });
        });
    }

    private void applyFilter() {
        if (adapter == null || tvEmpty == null) {
            return;
        }
        String query = etSearch.getText().toString().trim().toLowerCase(Locale.ROOT);
        List<AppEntry> filtered = new ArrayList<>();
        for (AppEntry entry : allApps) {
            if (query.isEmpty()
                    || entry.label.toLowerCase(Locale.ROOT).contains(query)
                    || entry.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                filtered.add(entry);
            }
        }
        adapter.submit(filtered);

        boolean empty = loaded && !loading && filtered.isEmpty();
        tvEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        rvApps.setVisibility(filtered.isEmpty() ? View.GONE : View.VISIBLE);
    }

    @Override
    public void onAppClick(AppEntry entry) {
        if (getView() == null) {
            return;
        }
        String[] actions = {"强制停止", "停用应用", "启用应用", "授予权限", "撤销权限", "查看 dumpsys 信息"};
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle(entry.label)
                .setMessage(entry.packageName + "\nUID " + entry.uid
                        + (entry.systemApp ? " · 系统应用" : " · 用户应用"))
                .setItems(actions, (dialog, which) -> {
                    switch (which) {
                        case 0:
                            doForceStop(entry);
                            break;
                        case 1:
                            confirmDisable(entry);
                            break;
                        case 2:
                            if (ensureReady()) {
                                runShell("pm enable " + entry.packageName,
                                        "已启用：" + entry.label,
                                        "启用失败：" + entry.label);
                            }
                            break;
                        case 3:
                            showPermissionPicker(entry, true);
                            break;
                        case 4:
                            showPermissionPicker(entry, false);
                            break;
                        case 5:
                            showDumpsys(entry);
                            break;
                        default:
                            break;
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private void doForceStop(AppEntry entry) {
        if (!ShizukuState.isReady()) {
            toast("请先在「概览」页授予 Shizuku 权限");
            return;
        }
        runShell("am force-stop " + entry.packageName,
                "已强制停止：" + entry.label,
                "强制停止失败：" + entry.label);
    }

    private void confirmDisable(AppEntry entry) {
        if (!ensureReady()) {
            return;
        }
        new MaterialAlertDialogBuilder(requireContext())
                .setTitle("停用应用？")
                .setMessage("将执行：\npm disable-user --user 0 " + entry.packageName
                        + "\n\n停用后该应用会从桌面隐藏且无法运行，可随时在本菜单中重新启用。")
                .setPositiveButton("停用", (dialog, which) ->
                        runShell("pm disable-user --user 0 " + entry.packageName,
                                "已停用：" + entry.label,
                                "停用失败：" + entry.label))
                .setNegativeButton("取消", null)
                .show();
    }

    private void showPermissionPicker(AppEntry entry, boolean grant) {
        if (!ensureReady()) {
            return;
        }
        String[] labels = new String[COMMON_PERMISSIONS.length + 1];
        for (int i = 0; i < COMMON_PERMISSIONS.length; i++) {
            labels[i] = COMMON_PERMISSIONS[i].replace("android.permission.", "");
        }
        labels[COMMON_PERMISSIONS.length] = "自定义权限…";

        new MaterialAlertDialogBuilder(requireContext())
                .setTitle((grant ? "授予权限 · " : "撤销权限 · ") + entry.label)
                .setItems(labels, (dialog, which) -> {
                    if (which == COMMON_PERMISSIONS.length) {
                        showCustomPermissionDialog(entry, grant);
                    } else {
                        applyPermission(entry, COMMON_PERMISSIONS[which], grant);
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showCustomPermissionDialog(AppEntry entry, boolean grant) {
        if (getView() == null) {
            return;
        }
        EditText input = new EditText(requireContext());
        input.setHint("android.permission.XXX");
        input.setSingleLine(true);

        FrameLayout container = new FrameLayout(requireContext());
        int side = dp(24);
        container.setPadding(side, dp(8), side, 0);
        container.addView(input, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        new MaterialAlertDialogBuilder(requireContext())
                .setTitle((grant ? "授予自定义权限" : "撤销自定义权限") + " · " + entry.label)
                .setView(container)
                .setPositiveButton("确定", (dialog, which) -> {
                    String perm = input.getText().toString().trim();
                    if (!perm.contains(".")) {
                        perm = "android.permission." + perm;
                    }
                    if (!PERMISSION_PATTERN.matcher(perm).matches()) {
                        toast("权限名格式不正确");
                        return;
                    }
                    applyPermission(entry, perm, grant);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyPermission(AppEntry entry, String permission, boolean grant) {
        String cmd = "pm " + (grant ? "grant" : "revoke") + " " + entry.packageName + " " + permission;
        String shortName = permission.replace("android.permission.", "");
        runShell(cmd,
                (grant ? "已授予 " : "已撤销 ") + shortName,
                (grant ? "授予失败：" : "撤销失败：") + shortName);
    }

    private void showDumpsys(AppEntry entry) {
        if (!ensureReady()) {
            return;
        }
        ShellManager.get(requireContext()).exec("dumpsys package " + entry.packageName, 30, result -> {
            if (getView() == null) {
                return;
            }
            String text = result.output;
            if (result.timedOut) {
                text = text + "\n[命令执行超时]";
            }
            showOutputDialog("dumpsys · " + entry.label, text.trim().isEmpty() ? "（无输出）" : text);
        });
    }

    private void runShell(String cmd, String successMessage, String failureTitle) {
        if (!ensureReady()) {
            return;
        }
        ShellManager.get(requireContext()).exec(cmd, 25, result -> {
            if (getView() == null) {
                return;
            }
            if (!failed(result)) {
                toast(successMessage);
            } else {
                String output = result.output.trim().isEmpty() ? "（无输出）" : result.output;
                showOutputDialog(failureTitle, output + "\n[退出码 " + result.exitCode
                        + (result.timedOut ? "，超时" : "") + "]");
            }
        });
    }

    private boolean failed(ShellManager.ExecResult result) {
        if (!result.ok) {
            return true;
        }
        String lower = result.output.toLowerCase(Locale.ROOT);
        return lower.contains("error")
                || lower.contains("failure")
                || lower.contains("exception")
                || lower.contains("denial")
                || lower.contains("unknown")
                || lower.contains("not found");
    }

    private void showOutputDialog(String title, String text) {
        if (getView() == null) {
            return;
        }
        String content = text;
        if (content.length() > MAX_DIALOG_TEXT) {
            content = content.substring(0, MAX_DIALOG_TEXT) + "\n…（内容过长，已截断）";
        }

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

    private boolean ensureReady() {
        if (ShizukuState.isReady()) {
            return true;
        }
        toast("请先在「概览」页授予 Shizuku 权限");
        return false;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        if (isAdded()) {
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
        }
    }
}
