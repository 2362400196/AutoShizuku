package com.shizuku.toolbox.mcp;

import android.graphics.Bitmap;
import android.graphics.Rect;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.google.mlkit.vision.text.TextRecognizer;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

/**
 * 设备端离线 OCR（ML Kit 中文，bundled 模型，无 GMS 依赖）。
 * 为无控件树的应用（如微信）提供文字定位：截屏 → 全屏识别 → 文字块+像素坐标。
 * 语义理解（找什么）在云端 AI，设备端只负责「识别 + 按关键词筛选」。
 */
public final class OcrHelper {

    private static volatile TextRecognizer sRecognizer;

    private OcrHelper() {
    }

    private static TextRecognizer get() {
        if (sRecognizer == null) {
            synchronized (OcrHelper.class) {
                if (sRecognizer == null) {
                    sRecognizer = TextRecognition.getClient(
                            new ChineseTextRecognizerOptions.Builder().build());
                }
            }
        }
        return sRecognizer;
    }

    /**
     * 全屏识别一帧。返回行级文字块数组：
     * [{text, bounds:[l,t,r,b], center_x, center_y}]（按屏幕坐标，可直接喂 tap）。
     * 注意：ML Kit 不输出置信度，行坐标为像素级精确外接矩形。
     */
    public static JSONArray recognize(Bitmap bmp) throws Exception {
        InputImage image = InputImage.fromBitmap(bmp, 0);
        Text result = Tasks.await(get().process(image), 20, TimeUnit.SECONDS);
        JSONArray arr = new JSONArray();
        if (result == null) {
            return arr;
        }
        for (Text.TextBlock block : result.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                Rect b = line.getBoundingBox();
                if (b == null || b.isEmpty()) {
                    continue;
                }
                JSONObject o = new JSONObject()
                        .put("text", line.getText())
                        .put("bounds", new JSONArray()
                                .put(b.left).put(b.top).put(b.right).put(b.bottom))
                        .put("center_x", (b.left + b.right) / 2)
                        .put("center_y", (b.top + b.bottom) / 2);
                arr.put(o);
            }
        }
        return arr;
    }

    public static void close() {
        if (sRecognizer != null) {
            sRecognizer.close();
            sRecognizer = null;
        }
    }
}
