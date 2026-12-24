package com.shizuku.ocrplugin;

import android.app.Service;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Rect;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import com.google.android.gms.tasks.Tasks;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;
import com.shizuku.ocr.api.IShizukuOcr;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

/**
 * OCR 插件服务：内置 ML Kit 中文离线模型。
 * 收到主 App 发来的 JPEG 截图 → 解码 → 全屏识别 → 返回行级文字块 JSON。
 * 模型常驻（onCreate 预热），进程存活期间稳态识别 ~500ms/帧。
 */
public class OcrService extends Service {

    private static final String TAG = "OcrService";
    /** 只允许主 App 调用 */
    private static final String ALLOWED_CALLER = "com.shizuku.toolbox";
    private static final long RECOGNIZE_TIMEOUT_MS = 20_000;

    private volatile TextRecognizer recognizer;

    private final IShizukuOcr.Stub binder = new IShizukuOcr.Stub() {

        @Override
        public String recognize(byte[] jpegBytes) {
            checkCaller();
            Bitmap bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.length);
            if (bmp == null) {
                throw new IllegalStateException("OCR 插件：JPEG 解码失败（收到 "
                        + (jpegBytes == null ? 0 : jpegBytes.length) + " 字节）");
            }
            try {
                InputImage image = InputImage.fromBitmap(bmp, 0);
                Text result = Tasks.await(getRecognizer().process(image),
                        RECOGNIZE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                JSONArray arr = new JSONArray();
                if (result != null) {
                    for (Text.TextBlock block : result.getTextBlocks()) {
                        for (Text.Line line : block.getLines()) {
                            Rect b = line.getBoundingBox();
                            if (b == null || b.isEmpty()) {
                                continue;
                            }
                            arr.put(new JSONObject()
                                    .put("text", line.getText())
                                    .put("bounds", new JSONArray()
                                            .put(b.left).put(b.top).put(b.right).put(b.bottom))
                                    .put("center_x", (b.left + b.right) / 2)
                                    .put("center_y", (b.top + b.bottom) / 2));
                        }
                    }
                }
                return arr.toString();
            } catch (Exception e) {
                Log.e(TAG, "recognize failed", e);
                // IllegalStateException 能跨 Binder 传回客户端，且 message 保留可读原因
                throw new IllegalStateException("OCR 插件识别失败：" + e.getMessage());
            } finally {
                bmp.recycle();
            }
        }

        @Override
        public String version() {
            checkCaller();
            return BuildConfig.VERSION_NAME;
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        // 预热：提前加载模型与 native 库，首次识别不承担初始化开销
        getRecognizer();
        Log.i(TAG, "OCR 服务已启动，模型预热完成");
    }

    private synchronized TextRecognizer getRecognizer() {
        if (recognizer == null) {
            recognizer = TextRecognition.getClient(
                    new ChineseTextRecognizerOptions.Builder().build());
        }
        return recognizer;
    }

    /** 只允许主 App（com.shizuku.toolbox）跨进程调用 */
    private void checkCaller() {
        String caller = getPackageManager().getNameForUid(Binder.getCallingUid());
        if (!ALLOWED_CALLER.equals(caller)) {
            throw new SecurityException("ShizukuOCR 插件仅允许 " + ALLOWED_CALLER + " 调用，当前：" + caller);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        TextRecognizer r = recognizer;
        if (r != null) {
            r.close();
            recognizer = null;
        }
        super.onDestroy();
    }
}
