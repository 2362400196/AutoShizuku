package com.shizuku.ocr.api;

/**
 * ShizukuOCR 插件对外契约（主 App AutoShizuku 与插件 App 共用）。
 * 插件 App 内置 ML Kit 中文离线模型，主 App 通过绑定此服务完成截屏文字识别。
 */
interface IShizukuOcr {

    /**
     * 全屏识别一帧。
     * @param jpegBytes JPEG 编码的截图（建议质量 85~92，体积 < 900KB 以免超出 Binder 限制）
     * @return JSON 数组字符串，元素结构：
     *         {"text": 行文字, "bounds": [l,t,r,b], "center_x": int, "center_y": int}
     *         坐标为原图像素坐标，可直接用于 input tap。
     *         失败时抛 RuntimeException，message 为可读原因。
     */
    String recognize(in byte[] jpegBytes);

    /** 插件版本号，用于主 App 校验与诊断。 */
    String version();
}
