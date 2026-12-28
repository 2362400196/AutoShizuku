package com.shizuku.toolbox.agent;

import org.json.JSONObject;

/**
 * APERT Runtime P2：RecoveryCoordinator 重新感知核实后的状态摘要（纯 Java，可 JVM 单测）。
 * 只携带恢复决策所需的非敏感现场信息（版本/前台/语义可用性），不保留页面文本原文。
 */
public final class RecoveryState {

    public boolean available;
    public long stateVersion = -1L;
    public String foregroundPackage = "";
    public boolean a11yConnected;
    public boolean treeEmpty;
    public boolean ocrAvailable;
    public String detail = "";

    public JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("available", available);
            if (stateVersion >= 0) {
                o.put("state_version", stateVersion);
            }
            if (foregroundPackage != null && !foregroundPackage.isEmpty()) {
                o.put("foreground_package", foregroundPackage);
            }
            o.put("a11y_connected", a11yConnected);
            o.put("tree_empty", treeEmpty);
            o.put("ocr_available", ocrAvailable);
            if (detail != null && !detail.isEmpty()) {
                o.put("detail", PrivacySanitizer.redactFreeText(detail));
            }
        } catch (Exception ignored) {
        }
        return o;
    }
}
