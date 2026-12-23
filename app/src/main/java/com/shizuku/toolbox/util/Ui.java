package com.shizuku.toolbox.util;

import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.TextView;

public final class Ui {

    private Ui() {
    }

    public static void setDot(View dot, int color) {
        Drawable background = dot.getBackground();
        if (background != null) {
            background.mutate().setTint(color);
        }
    }

    public static void pill(TextView textView, int backgroundColor, int textColor) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setCornerRadius(999f);
        drawable.setColor(backgroundColor);
        textView.setBackground(drawable);
        textView.setTextColor(textColor);
    }
}
