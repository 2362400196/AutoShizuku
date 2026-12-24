package com.shizuku.toolbox.mcp;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.IBinder;

import com.shizuku.ocr.api.IShizukuOcr;

import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * OCR 客户端：把截图 JPEG 发给独立插件 App（ShizukuOCR，com.shizuku.ocrplugin），
 * 由插件内的 ML Kit 中文离线模型完成识别，返回行级文字块 JSON。
 * 连接缓存复用（进程存活期间模型常驻）；插件未安装 / 服务异常时给出明确的安装提示。
 */
public final class OcrHelper {

    private static final String TAG = "OcrHelper";
    public static final String PLUGIN_PACKAGE = "com.shizuku.ocrplugin";
    private static final String PLUGIN_SERVICE = PLUGIN_PACKAGE + ".OcrService";
    private static final String PLUGIN_NOT_INSTALLED =
            "OCR 插件未安装：ocr_find 依赖独立插件 App ShizukuOCR（" + PLUGIN_PACKAGE
                    + "），请先安装 ShizukuOCR.apk 后重试。";
    private static final String PLUGIN_BIND_BLOCKED =
            "OCR 插件服务无法启动（插件已安装，但系统自启动管控拦截了跨应用绑定，常见于 MIUI/HyperOS）。"
                    + "解决办法（任选其一，推荐①）：① 系统设置 → 应用管理 → ShizukuOCR 插件 → 开启「自启动」；"
                    + "② 先手动打开一次插件 App——插件进程存活期间绑定不受限。解决后重试即可。";

    private static volatile IShizukuOcr sApi;
    private static ServiceConnection sConn;

    private OcrHelper() {
    }

    /**
     * 识别一帧。返回行级文字块数组：
     * [{text, bounds:[l,t,r,b], center_x, center_y}]（原图像素坐标，可直接喂 tap）。
     */
    public static JSONArray recognize(Context ctx, Bitmap bmp) throws Exception {
        IShizukuOcr api = ensureBound(ctx.getApplicationContext());
        String json = api.recognize(toJpeg(bmp));
        return new JSONArray(json);
    }

    /** 查询插件版本；插件不可用时返回 null。 */
    public static String pluginVersion(Context ctx) {
        try {
            IShizukuOcr api = ensureBound(ctx.getApplicationContext());
            return api.version();
        } catch (Exception e) {
            return null;
        }
    }

    /** 懒绑定：连接常驻缓存，断开/失效时重新绑定。 */
    private static IShizukuOcr ensureBound(Context app) throws Exception {
        IShizukuOcr api = sApi;
        if (api != null && api.asBinder().isBinderAlive()) {
            return api;
        }

        synchronized (OcrHelper.class) {
            api = sApi;
            if (api != null && api.asBinder().isBinderAlive()) {
                return api;
            }

            // 先明确区分「插件没装」和「服务绑定失败」
            try {
                app.getPackageManager().getPackageInfo(PLUGIN_PACKAGE, 0);
            } catch (PackageManager.NameNotFoundException e) {
                throw new IllegalStateException(PLUGIN_NOT_INSTALLED);
            }

            if (sConn != null) {
                try {
                    app.unbindService(sConn);
                } catch (Exception ignore) {
                }
                sConn = null;
                sApi = null;
            }

            CountDownLatch latch = new CountDownLatch(1);
            ServiceConnection conn = new ServiceConnection() {
                @Override
                public void onServiceConnected(ComponentName name, IBinder service) {
                    sApi = IShizukuOcr.Stub.asInterface(service);
                    latch.countDown();
                }

                @Override
                public void onServiceDisconnected(ComponentName name) {
                    sApi = null;
                }
            };

            Intent intent = new Intent().setComponent(
                    new ComponentName(PLUGIN_PACKAGE, PLUGIN_SERVICE));
            try {
                if (!app.bindService(intent, conn, Context.BIND_AUTO_CREATE)) {
                    throw new IllegalStateException(PLUGIN_BIND_BLOCKED);
                }
            } catch (IllegalArgumentException e) {
                // 插件装了但没有 OcrService（版本过旧）
                throw new IllegalStateException(
                        "OCR 插件版本过旧或损坏（找不到 " + PLUGIN_SERVICE + "），请更新 ShizukuOCR.apk");
            }
            sConn = conn;

            if (!latch.await(8, TimeUnit.SECONDS) || sApi == null) {
                try {
                    app.unbindService(conn);
                } catch (Exception ignore) {
                }
                sConn = null;
                throw new IllegalStateException(PLUGIN_BIND_BLOCKED);
            }
            android.util.Log.i(TAG, "OCR 插件已绑定：" + PLUGIN_PACKAGE);
            return sApi;
        }
    }

    /** Bitmap → JPEG（质量自适应，保证不超 Binder ~1MB 事务限制）。 */
    private static byte[] toJpeg(Bitmap bmp) {
        for (int quality : new int[]{92, 85, 75, 60}) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, bos);
            byte[] out = bos.toByteArray();
            if (out.length <= 900 * 1024) {
                return out;
            }
        }
        // 全部超限时降分辨率兜底（极端大屏场景）
        Bitmap scaled = Bitmap.createScaledBitmap(
                bmp, bmp.getWidth() / 2, bmp.getHeight() / 2, true);
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, 80, bos);
        if (scaled != bmp) {
            scaled.recycle();
        }
        return bos.toByteArray();
    }
}
