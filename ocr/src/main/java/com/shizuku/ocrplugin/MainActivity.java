package com.shizuku.ocrplugin;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 状态页：安装后用于肉眼确认插件就位。
 * 正常使用中不需要打开——识别全部通过 AIDL 服务完成。
 */
public class MainActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        int pad = (int) (32 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("ShizukuOCR 插件");
        title.setTextSize(24);
        title.setGravity(Gravity.CENTER);

        TextView body = new TextView(this);
        body.setText(
                "内置 ML Kit 中文离线 OCR 模型，为 AutoShizuku 的 ocr_find 工具提供视觉定位。\n\n"
                        + "插件版本 " + BuildConfig.VERSION_NAME + "\n"
                        + "模型随插件安装，离线运行，无需联网。\n\n"
                        + "这是插件状态页，正常情况下无需打开它。");
        body.setTextSize(15);
        body.setLineSpacing(6, 1);
        body.setGravity(Gravity.CENTER);

        root.addView(title);
        root.addView(body, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }
}
