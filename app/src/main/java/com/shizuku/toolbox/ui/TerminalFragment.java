package com.shizuku.toolbox.ui;

import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import com.google.android.material.button.MaterialButton;
import com.shizuku.toolbox.R;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.util.Ui;

public class TerminalFragment extends Fragment {

    private static final String[] QUICK_COMMANDS = {
            "id",
            "getprop ro.build.version.release",
            "getprop ro.product.model",
            "pm list packages -3",
            "dumpsys battery",
            "wm size",
            "df -h /data",
            "uptime"
    };
    private static final int MAX_BUFFER = 120_000;

    private final StringBuilder buffer = new StringBuilder();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private TextView tvOutput;
    private TextView tvStatus;
    private ScrollView scrollOutput;
    private EditText etCommand;
    private MaterialButton btnSend;
    private ProgressBar progress;
    private View dotStatus;
    private ShellManager shell;

    private boolean running;

    private final ShizukuState.Listener shizukuListener = this::updateStatus;
    private final ShellManager.StateListener shellListener = this::updateStatus;

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_terminal, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View view, @Nullable Bundle savedInstanceState) {
        super.onViewCreated(view, savedInstanceState);

        dotStatus = view.findViewById(R.id.dot_terminal);
        tvStatus = view.findViewById(R.id.tv_terminal_status);
        tvOutput = view.findViewById(R.id.tv_output);
        scrollOutput = view.findViewById(R.id.scroll_output);
        etCommand = view.findViewById(R.id.et_command);
        btnSend = view.findViewById(R.id.btn_send);
        progress = view.findViewById(R.id.progress_shell);
        shell = ShellManager.get(requireContext());

        if (buffer.length() == 0) {
            buffer.append("Shizuku Shell · 由 Shizuku（shell / root 身份）执行\n\n");
        }
        renderOutput();

        LinearLayout chipContainer = view.findViewById(R.id.chip_container);
        for (String cmd : QUICK_COMMANDS) {
            chipContainer.addView(createChip(cmd));
        }

        btnSend.setOnClickListener(v -> submit());
        etCommand.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEND
                    || (event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN)) {
                submit();
                return true;
            }
            return false;
        });

        ShizukuState.addListener(shizukuListener);
        shell.addListener(shellListener);

        updateStatus();
    }

    @Override
    public void onResume() {
        super.onResume();
        ShizukuState.refresh();
        updateStatus();
    }

    @Override
    public void onDestroyView() {
        ShizukuState.removeListener(shizukuListener);
        if (shell != null) {
            shell.removeListener(shellListener);
        }
        super.onDestroyView();
    }

    private MaterialButton createChip(String cmd) {
        MaterialButton chip = new MaterialButton(requireContext(), null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        chip.setText(cmd);
        chip.setTextSize(12f);
        chip.setAllCaps(false);
        chip.setMinHeight(0);
        chip.setMinimumHeight(0);
        chip.setInsetTop(0);
        chip.setInsetBottom(0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(dp(8));
        chip.setLayoutParams(lp);
        chip.setOnClickListener(v -> {
            etCommand.setText(cmd);
            etCommand.setSelection(cmd.length());
            if (!ShizukuState.isReady()) {
                toast(ShizukuState.isBinderAlive()
                        ? "请先在「概览」页授予 Shizuku 权限"
                        : "Shizuku 服务未运行");
            } else if (running) {
                toast("上一条命令仍在执行");
            } else {
                runCommand(cmd);
            }
        });
        return chip;
    }

    private void submit() {
        String cmd = etCommand.getText().toString().trim();
        if (cmd.isEmpty()) {
            return;
        }
        if (!ShizukuState.isReady()) {
            toast(ShizukuState.isBinderAlive()
                    ? "请先在「概览」页授予 Shizuku 权限"
                    : "Shizuku 服务未运行");
            return;
        }
        if (running) {
            toast("上一条命令仍在执行");
            return;
        }
        etCommand.setText("");
        runCommand(cmd);
    }

    private void runCommand(String cmd) {
        running = true;
        progress.setVisibility(View.VISIBLE);
        btnSend.setEnabled(false);
        append("\n$ " + cmd + "\n");

        shell.exec(cmd, 25, result -> {
            running = false;
            if (getView() == null) {
                return;
            }
            progress.setVisibility(View.INVISIBLE);
            updateStatus();
            if (!result.output.isEmpty()) {
                append(result.output);
                if (!result.output.endsWith("\n")) {
                    append("\n");
                }
            }
            append("[退出码 " + result.exitCode + (result.timedOut ? " · 超时" : "") + "]\n");
        });
    }

    private void append(String text) {
        buffer.append(text);
        if (buffer.length() > MAX_BUFFER) {
            int newline = buffer.indexOf("\n", 20000);
            buffer.delete(0, newline > 0 ? newline + 1 : 20000);
        }
        renderOutput();
    }

    private void renderOutput() {
        if (tvOutput == null) {
            return;
        }
        tvOutput.setText(buffer.toString());
        if (scrollOutput != null) {
            scrollOutput.post(() -> scrollOutput.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void updateStatus() {
        if (getView() == null || shell == null) {
            return;
        }
        boolean ready = ShizukuState.isReady();
        if (shell.isConnected()) {
            String identity = shell.getIdentityText();
            tvStatus.setText("UserService 已连接" + (identity == null ? "" : " · " + identity));
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.success));
            btnSend.setEnabled(true);
        } else if (shell.isRemoteMode() && ready) {
            String identity = shell.getRemoteIdentityText();
            tvStatus.setText("远程进程模式（UserService 不可用）" + (identity == null ? "" : " · " + identity));
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.success));
            btnSend.setEnabled(true);
        } else if (ready) {
            tvStatus.setText(shell.isBinding()
                    ? "正在连接 UserService…"
                    : "执行命令时自动选择执行通道");
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.warning));
            btnSend.setEnabled(true);
        } else {
            boolean alive = ShizukuState.isBinderAlive();
            tvStatus.setText(alive
                    ? "尚未授予 Shizuku 权限，请到「概览」页授权"
                    : "Shizuku 服务未运行，请先启动 Shizuku");
            Ui.setDot(dotStatus, ContextCompat.getColor(requireContext(), R.color.outline));
            btnSend.setEnabled(false);
        }
        progress.setVisibility(running ? View.VISIBLE : View.INVISIBLE);
        if (running) {
            btnSend.setEnabled(false);
        }
    }

    private int dp(int value) {
        return Math.round(value * requireContext().getResources().getDisplayMetrics().density);
    }

    private void toast(String message) {
        if (isAdded()) {
            Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show();
        }
    }
}
