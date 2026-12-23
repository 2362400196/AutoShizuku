package com.shizuku.toolbox.model;

import android.graphics.drawable.Drawable;

public class AppEntry {
    public final String label;
    public final String packageName;
    public final boolean systemApp;
    public final int uid;
    public final Drawable icon;

    public AppEntry(String label, String packageName, boolean systemApp, int uid, Drawable icon) {
        this.label = label;
        this.packageName = packageName;
        this.systemApp = systemApp;
        this.uid = uid;
        this.icon = icon;
    }
}
