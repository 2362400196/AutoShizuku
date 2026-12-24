package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.util.Base64;
import android.util.Log;

import com.shizuku.toolbox.Automation;
import com.shizuku.toolbox.BuildConfig;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.record.RecordingStore;
import com.shizuku.toolbox.service.AutomationOverlayService;
import com.shizuku.toolbox.service.UiTreeService;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.InputSource;

import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * MCP 协议核心：实现 JSON-RPC 的 initialize / ping / tools/list / tools/call，
 * 并把截屏、点击、滑动等能力封装为 MCP 工具。
 * 所有工具执行都串行化，通过 ShellManager 以 Shizuku 的 shell / root 身份执行。
 */
public final class McpCore {

    private static final String TAG = "McpCore";
    public static final String SERVER_NAME = "autoshizuku";
    public static final String SERVER_VERSION = BuildConfig.VERSION_NAME;
    private static final String[] PROTOCOL_VERSIONS = {"2025-06-18", "2025-03-26", "2024-11-05"};
    private static final String NOT_READY =
            "Shizuku 服务未运行或未授权：请先启动 Shizuku 并在应用的「概览」页完成授权。";
    private static final int MAX_UI_LINES = 400;
    private static final String UI_DUMP_PATH = "/data/local/tmp/mcp_ui_dump.xml";

    public static final class JsonRpcError extends Exception {
        public final int code;
        public final Object data;

        public JsonRpcError(int code, String message) {
            this(code, message, null);
        }

        public JsonRpcError(int code, String message, Object data) {
            super(message);
            this.code = code;
            this.data = data;
        }
    }

    /** 工具层可预期的失败（直接把 message 返回给调用方） */
    private static final class ToolFailure extends Exception {
        ToolFailure(String message) {
            super(message);
        }
    }

    private static final String INSTRUCTIONS =
            "此 MCP 服务运行在一台 Android 手机上，通过 Shizuku 以 shell 身份执行截屏与输入注入，可操控任意前台应用完成 UI 自动化。"
                    + "速度优先：① 打开应用直接用 open_app（传应用名或包名，可内嵌等待并返回截图），不要回桌面逐页找图标；"
                    + "② 连续动作（如滑动后等加载再截图）用 actions 一次调用完成：steps 里按顺序写 tap / swipe / long_press / key / text_input / wait，"
                    + "默认结束时附带一张截图，省去多次往返；"
                    + "③ screenshot 建议设置 maxWidth=640 左右、quality=50~60，图片更小更快，返回的文本会给出原始屏幕尺寸，图片坐标与屏幕像素一致；"
                    + "④ 需要按文字定位控件时用 find_element（需要开启无障碍服务），传 text 返回中心坐标后直接 tap；要看整屏控件列表再用 ui_dump。"
                    + "所有坐标均为屏幕像素；使用 maxWidth 缩放截图时，点按坐标仍须使用原始屏幕尺寸。";

    private static final String TOOLS_JSON = "["
            + "{"
            + "  \"name\": \"screenshot\","
            + "  \"description\": \"截取当前手机屏幕并返回图片。默认 JPEG（体积较小），可指定 PNG。返回的文本会给出原始屏幕尺寸；图片坐标与屏幕像素坐标一致。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"format\": {\"type\": \"string\", \"enum\": [\"jpeg\", \"png\"], \"description\": \"图片格式，默认 jpeg\"},"
            + "      \"quality\": {\"type\": \"integer\", \"minimum\": 1, \"maximum\": 100, \"description\": \"JPEG 质量 1-100，默认 80\"},"
            + "      \"maxWidth\": {\"type\": \"integer\", \"minimum\": 0, \"description\": \"可选：把图片等比缩小到不超过该宽度（像素），0 或省略表示原始分辨率；缩放不影响屏幕坐标，点按仍使用原始坐标\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"tap\","
            + "  \"description\": \"点击屏幕上的指定坐标。可选 highlight=true 时点击前在目标处闪一个红色高亮圈（便于肉眼确认点对了位置）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"x\": {\"type\": \"integer\", \"description\": \"X 坐标（像素）\"},"
            + "      \"y\": {\"type\": \"integer\", \"description\": \"Y 坐标（像素）\"},"
            + "      \"highlight\": {\"type\": \"boolean\", \"description\": \"点击前闪高亮圈，默认 false\"}"
            + "    },"
            + "    \"required\": [\"x\", \"y\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"swipe\","
            + "  \"description\": \"从一点滑动到另一点，可用于滚动列表、下拉通知栏、解锁、拖拽等。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"x1\": {\"type\": \"integer\", \"description\": \"起点 X\"},"
            + "      \"y1\": {\"type\": \"integer\", \"description\": \"起点 Y\"},"
            + "      \"x2\": {\"type\": \"integer\", \"description\": \"终点 X\"},"
            + "      \"y2\": {\"type\": \"integer\", \"description\": \"终点 Y\"},"
            + "      \"duration\": {\"type\": \"integer\", \"minimum\": 50, \"maximum\": 5000, \"description\": \"滑动时长（毫秒），默认 300\"}"
            + "    },"
            + "    \"required\": [\"x1\", \"y1\", \"x2\", \"y2\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"long_press\","
            + "  \"description\": \"长按屏幕上的指定坐标。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"x\": {\"type\": \"integer\", \"description\": \"X 坐标（像素）\"},"
            + "      \"y\": {\"type\": \"integer\", \"description\": \"Y 坐标（像素）\"},"
            + "      \"duration\": {\"type\": \"integer\", \"minimum\": 300, \"maximum\": 3000, \"description\": \"长按时长（毫秒），默认 800\"}"
            + "    },"
            + "    \"required\": [\"x\", \"y\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"key\","
            + "  \"description\": \"发送系统按键。支持名称：back、home、recents、enter、delete、menu、power、volume_up、volume_down、wakeup、dpad_up/down/left/right、center、tab、escape、search，或直接传数字 keycode。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"key\": {\"type\": \"string\", \"description\": \"按键名称或数字 keycode，例如 back、home、recents、66\"}"
            + "    },"
            + "    \"required\": [\"key\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"text_input\","
            + "  \"description\": \"向当前获得输入焦点的输入框键入文本，可同时按回车提交。支持中文：非 ASCII 通过写剪贴板+粘贴键注入（输入框必须已聚焦）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"text\": {\"type\": \"string\", \"description\": \"要输入的文本，支持中文\"},"
            + "      \"submit\": {\"type\": \"boolean\", \"description\": \"输入后是否按回车键提交，默认 false\"}"
            + "    },"
            + "    \"required\": [\"text\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"ui_dump\","
            + "  \"description\": \"导出当前界面的控件树，包含文本、resource-id、content-desc、可点击性与坐标范围。优先走无障碍直读（更快、无需等待界面空闲），失败回退 uiautomator。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"raw\": {\"type\": \"boolean\", \"description\": \"为 true 时返回原始 XML（默认 false，返回精简后的控件列表）\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"find_element\","
            + "  \"description\": \"【需要无障碍服务】按文本或 content-desc 在当前屏幕控件树中查找元素并返回中心坐标（无障碍直读，无需等待界面空闲）。找到后可直接 tap 返回的坐标。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"text\": {\"type\": \"string\", \"description\": \"要查找的文本 / content-desc，默认包含匹配\"},"
            + "      \"regex\": {\"type\": \"boolean\", \"description\": \"text 是否按正则解释，默认 false\"},"
            + "      \"limit\": {\"type\": \"integer\", \"description\": \"最多返回几个匹配，默认 8\"}"
            + "    },"
            + "    \"required\": [\"text\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"device_info\","
            + "  \"description\": \"获取设备屏幕分辨率、密度以及当前前台窗口/应用信息。\","
            + "  \"inputSchema\": {\"type\": \"object\", \"properties\": {}}"
            + "},"
            + "{"
            + "  \"name\": \"stream_status\","
            + "  \"description\": \"查询 H.264 实时推流状态：运行/泵线程/已推帧数/码率/最近成功推流距今毫秒/编码器重建次数。推流异常时用于诊断。\","
            + "  \"inputSchema\": {\"type\": \"object\", \"properties\": {}}"
            + "},"
            + "{"
            + "  \"name\": \"actions\","
            + "  \"description\": \"一次调用按顺序执行多个动作并（默认）在结束时截屏返回，减少往返、显著加快操作。steps 中每个元素含 type，可为：tap{x,y}、swipe{x1,y1,x2,y2,duration}、long_press{x,y,duration}、key{key}、text_input{text,submit,支持中文}、wait{ms}。典型用法：刷视频/翻页 = [{type:'swipe',x1:640,y1:2150,x2:640,y2:650,duration:220},{type:'wait',ms:1200}] 且 screenshot=true。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"steps\": {"
            + "        \"type\": \"array\","
            + "        \"description\": \"按顺序执行的动作列表，最多 40 步\","
            + "        \"items\": {"
            + "          \"type\": \"object\","
            + "          \"properties\": {"
            + "            \"type\": {\"type\": \"string\", \"enum\": [\"tap\", \"swipe\", \"long_press\", \"key\", \"text_input\", \"wait\"], \"description\": \"动作类型\"},"
            + "            \"x\": {\"type\": \"integer\"}, \"y\": {\"type\": \"integer\"},"
            + "            \"x1\": {\"type\": \"integer\"}, \"y1\": {\"type\": \"integer\"}, \"x2\": {\"type\": \"integer\"}, \"y2\": {\"type\": \"integer\"},"
            + "            \"duration\": {\"type\": \"integer\", \"description\": \"swipe/long_press 时长（毫秒）\"},"
            + "            \"key\": {\"type\": \"string\", \"description\": \"key 动作的按键名或 keycode\"},"
            + "            \"text\": {\"type\": \"string\", \"description\": \"text_input 的文本，支持中文\"},"
            + "            \"submit\": {\"type\": \"boolean\", \"description\": \"text_input 后是否回车，默认 false\"},"
            + "            \"ms\": {\"type\": \"integer\", \"description\": \"wait 的等待毫秒数（0-10000）\"}"
            + "          },"
            + "          \"required\": [\"type\"]"
            + "        }"
            + "      },"
            + "      \"screenshot\": {\"type\": \"boolean\", \"description\": \"结束时是否附带截图，默认 true\"},"
            + "      \"quality\": {\"type\": \"integer\", \"minimum\": 1, \"maximum\": 100, \"description\": \"附带截图的 JPEG 质量，默认 80\"},"
            + "      \"maxWidth\": {\"type\": \"integer\", \"minimum\": 0, \"description\": \"附带截图的缩放宽度，默认不缩放\"}"
            + "    },"
            + "    \"required\": [\"steps\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"open_app\","
            + "  \"description\": \"直接按应用名或包名打开一个已安装应用（无需回桌面找图标），可等待一段指定时间后截图返回，是打开应用最快的方式。应用名支持中文，精确匹配优先，找不到时会尝试包含匹配。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"app\": {\"type\": \"string\", \"description\": \"应用显示名或包名\"},"
            + "      \"package\": {\"type\": \"string\", \"description\": \"应用包名（如 com.ss.android.ugc.aweme），与 app 二选一\"},"
            + "      \"wait\": {\"type\": \"integer\", \"minimum\": 0, \"maximum\": 15000, \"description\": \"启动后等待毫秒数，默认 2500\"},"
            + "      \"screenshot\": {\"type\": \"boolean\", \"description\": \"结束时是否附带截图，默认 true\"},"
            + "      \"quality\": {\"type\": \"integer\", \"minimum\": 1, \"maximum\": 100, \"description\": \"附带截图的 JPEG 质量，默认 80\"},"
            + "      \"maxWidth\": {\"type\": \"integer\", \"minimum\": 0, \"description\": \"附带截图的缩放宽度，默认不缩放\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"recording_list\","
            + "  \"description\": \"列出手机上已保存的触摸录制（由悬浮球面板「录制」按钮产生），含名称、步骤数与创建时间。\","
            + "  \"inputSchema\": {\"type\": \"object\", \"properties\": {}}"
            + "},"
            + "{"
            + "  \"name\": \"recording_play\","
            + "  \"description\": \"回放一个已保存的触摸录制：按录制顺序执行其中的 tap / swipe / long_press / wait 动作，结束时（默认）截屏返回。适合复现用户手动演示过的操作流程。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"name\": {\"type\": \"string\", \"description\": \"录制名称（recording_list 返回的 name）\"},"
            + "      \"screenshot\": {\"type\": \"boolean\", \"description\": \"结束时是否附带截图，默认 true\"}"
            + "    },"
            + "    \"required\": [\"name\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"recording_get\","
            + "  \"description\": \"读取一个触摸录制的完整步骤 JSON（actions 工具格式），可用于在 steps 基础上修改后再用 actions 执行。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"name\": {\"type\": \"string\", \"description\": \"录制名称\"}"
            + "    },"
            + "    \"required\": [\"name\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"recording_delete\","
            + "  \"description\": \"删除一个已保存的触摸录制。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"name\": {\"type\": \"string\", \"description\": \"录制名称\"}"
            + "    },"
            + "    \"required\": [\"name\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"pick_element\","
            + "  \"description\": \"【需要悬浮球】进入手机端元素选取模式：屏幕出现提示条，用户点按任意控件，工具返回该点坐标与控件信息（文本/desc/类名/边界，走无障碍）。适合让用户手动指出目标，AI 再用 tap 精准点击。超时或取消返回错误。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"timeout\": {\"type\": \"integer\", \"minimum\": 5, \"maximum\": 60, \"description\": \"等待用户点选的秒数，默认 30\"}"
            + "    }"
            + "  }"
            + "}"
            + "]";

    private final Context appContext;
    private final Object toolLock = new Object();

    public McpCore(Context context) {
        this.appContext = context.getApplicationContext();
    }

    // ------------------------------------------------------------ JSON-RPC 路由

    public JSONObject route(JSONObject request) throws JsonRpcError {
        String method = request.optString("method", "");
        if (method.isEmpty()) {
            throw new JsonRpcError(-32600, "Invalid Request: missing method");
        }
        JSONObject params = request.optJSONObject("params");
        if (params == null) {
            params = new JSONObject();
        }
        try {
            switch (method) {
                case "initialize":
                    return initialize(params);
                case "ping":
                    return new JSONObject();
                case "tools/list":
                    return new JSONObject().put("tools", new JSONArray(TOOLS_JSON));
                case "tools/call":
                    return callTool(params);
                case "resources/list":
                    return new JSONObject().put("resources", new JSONArray());
                case "resources/templates/list":
                    return new JSONObject().put("resourceTemplates", new JSONArray());
                case "prompts/list":
                    return new JSONObject().put("prompts", new JSONArray());
                default:
                    throw new JsonRpcError(-32601, "Method not found: " + method);
            }
        } catch (JsonRpcError e) {
            throw e;
        } catch (JSONException e) {
            throw new JsonRpcError(-32603, "Internal error: " + e.getMessage());
        }
    }

    private JSONObject initialize(JSONObject params) throws JSONException {
        String requested = params.optString("protocolVersion", "");
        String version = PROTOCOL_VERSIONS[0];
        if (!requested.isEmpty()) {
            for (String v : PROTOCOL_VERSIONS) {
                if (v.equals(requested)) {
                    version = v;
                    break;
                }
            }
        }
        JSONObject toolsCap = new JSONObject().put("listChanged", false);
        JSONObject capabilities = new JSONObject().put("tools", toolsCap);
        JSONObject serverInfo = new JSONObject()
                .put("name", SERVER_NAME)
                .put("title", "Shizuku 手机自动化")
                .put("version", SERVER_VERSION);
        return new JSONObject()
                .put("protocolVersion", version)
                .put("capabilities", capabilities)
                .put("serverInfo", serverInfo)
                .put("instructions", INSTRUCTIONS);
    }

    // ------------------------------------------------------------ 工具调用

    private JSONObject callTool(JSONObject params) throws JsonRpcError {
        String name = params.optString("name", "");
        if (name.isEmpty()) {
            throw new JsonRpcError(-32602, "Invalid params: missing tool name");
        }
        JSONObject args = params.optJSONObject("arguments");
        if (args == null) {
            args = new JSONObject();
        }
        JSONArray content;
        boolean isError = false;
        try {
            synchronized (toolLock) {
                switch (name) {
                    case "screenshot":
                        content = toolScreenshot(args);
                        break;
                    case "tap":
                        content = toolTap(args);
                        break;
                    case "pick_element":
                        content = toolPickElement(args);
                        break;
                    case "swipe":
                        content = toolSwipe(args);
                        break;
                    case "long_press":
                        content = toolLongPress(args);
                        break;
                    case "key":
                        content = toolKey(args);
                        break;
                    case "text_input":
                        content = toolTextInput(args);
                        break;
                    case "ui_dump":
                        content = toolUiDump(args);
                        break;
                    case "find_element":
                        content = toolFindElement(args);
                        break;
                    case "device_info":
                        content = toolDeviceInfo();
                        break;
                    case "stream_status":
                        content = toolStreamStatus();
                        break;
                    case "actions":
                        content = toolActions(args);
                        break;
                    case "open_app":
                        content = toolOpenApp(args);
                        break;
                    case "recording_list":
                        content = toolRecordingList();
                        break;
                    case "recording_play":
                        content = toolRecordingPlay(args);
                        break;
                    case "recording_get":
                        content = toolRecordingGet(args);
                        break;
                    case "recording_delete":
                        content = toolRecordingDelete(args);
                        break;
                    default:
                        throw new ToolFailure("未知工具：" + name);
                }
            }
        } catch (ToolFailure e) {
            isError = true;
            content = textContent(e.getMessage());
        } catch (IllegalArgumentException e) {
            isError = true;
            content = textContent("参数错误：" + e.getMessage());
        } catch (Throwable t) {
            Log.w(TAG, "tool " + name + " failed", t);
            isError = true;
            content = textContent("工具执行失败：" + (t.getMessage() == null ? t.toString() : t.getMessage()));
        }
        try {
            return new JSONObject()
                    .put("content", content)
                    .put("isError", isError);
        } catch (JSONException e) {
            throw new JsonRpcError(-32603, "Internal error: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ 各工具实现

    private JSONArray toolScreenshot(JSONObject args) throws Exception {
        requireReady();
        String format = args.optString("format", "jpeg").toLowerCase(Locale.US).trim();
        boolean png;
        if ("png".equals(format)) {
            png = true;
        } else if ("jpeg".equals(format) || "jpg".equals(format) || format.isEmpty()) {
            png = false;
        } else {
            throw new IllegalArgumentException("format 只能是 jpeg 或 png");
        }
        int quality = optIntClamped(args, "quality", 80, 1, 100);
        int maxWidth = Math.max(0, optIntClamped(args, "maxWidth", 0, 0, 10000));

        Bitmap bitmap = screenshotSync();
        int origW = bitmap.getWidth();
        int origH = bitmap.getHeight();
        Bitmap outBitmap = bitmap;
        int outW = origW;
        int outH = origH;
        boolean scaled = false;
        try {
            if (maxWidth > 0 && origW > maxWidth) {
                outW = maxWidth;
                outH = Math.max(1, Math.round(origH * (outW / (float) origW)));
                outBitmap = Bitmap.createScaledBitmap(bitmap, outW, outH, true);
                scaled = true;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream(512 * 1024);
            Bitmap.CompressFormat cf = png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            boolean compressed = outBitmap.compress(cf, quality, bos);
            if (!compressed || bos.size() == 0) {
                throw new ToolFailure("截图编码失败");
            }
            byte[] bytes = bos.toByteArray();
            String base64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
            JSONObject image = new JSONObject()
                    .put("type", "image")
                    .put("data", base64)
                    .put("mimeType", png ? "image/png" : "image/jpeg");
            StringBuilder info = new StringBuilder();
            info.append("屏幕截图：原始尺寸 ").append(origW).append(" × ").append(origH).append(" px，")
                    .append(png ? "PNG" : "JPEG（质量 " + quality + "）")
                    .append("，约 ").append(Math.max(1, bytes.length / 1024)).append(" KB");
            if (scaled) {
                info.append("；图片已缩放为 ").append(outW).append(" × ").append(outH)
                        .append("，点击坐标仍使用原始屏幕坐标（X: 0-").append(origW - 1)
                        .append("，Y: 0-").append(origH - 1).append("）");
            } else {
                info.append("；图片尺寸与屏幕坐标一致（X: 0-").append(origW - 1)
                        .append("，Y: 0-").append(origH - 1).append("）");
            }
            JSONArray content = new JSONArray();
            content.put(image);
            content.put(textObject(info.toString()));
            return content;
        } finally {
            if (outBitmap != bitmap) {
                try {
                    outBitmap.recycle();
                } catch (Throwable ignored) {
                }
            }
            try {
                bitmap.recycle();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 元素选取：屏幕上出现提示层，用户点按目标控件，
     * 返回点选坐标 + 该处控件信息（文本/desc/类名/边界，走无障碍）。
     */
    private JSONArray toolPickElement(JSONObject args) throws Exception {
        int timeout = optIntClamped(args, "timeout", 30, 5, 60);
        if (!AutomationOverlayService.isRunning()) {
            throw new ToolFailure("悬浮球未开启：请先在 App「操控」页开启悬浮球（选取模式由悬浮球实现）");
        }
        final java.util.concurrent.atomic.AtomicReference<JSONObject> picked =
                new java.util.concurrent.atomic.AtomicReference<>();
        final java.util.concurrent.atomic.AtomicReference<String> cancelReason =
                new java.util.concurrent.atomic.AtomicReference<>();
        final CountDownLatch latch = new CountDownLatch(1);
        boolean ok = AutomationOverlayService.startPickMode(
                new AutomationOverlayService.PickCallback() {
                    @Override
                    public void onPicked(int x, int y) {
                        try {
                            JSONObject result = new JSONObject();
                            result.put("x", x);
                            result.put("y", y);
                            JSONObject node = UiTreeService.describeNodeAt(x, y, 1500);
                            if (node != null) {
                                result.put("element", node);
                            }
                            picked.set(result);
                        } catch (Throwable t) {
                            cancelReason.set("解析控件失败：" + t.getMessage());
                        }
                        latch.countDown();
                    }

                    @Override
                    public void onCancelled(String reason) {
                        cancelReason.set(reason);
                        latch.countDown();
                    }
                });
        if (!ok) {
            throw new ToolFailure("无法进入选取模式（悬浮球服务异常）");
        }
        if (!latch.await(timeout, TimeUnit.SECONDS)) {
            throw new ToolFailure("选取超时（" + timeout + "s）：用户未点选任何元素");
        }
        JSONObject r = picked.get();
        if (r == null) {
            throw new ToolFailure("选取已取消：" + (cancelReason.get() == null ? "未知原因" : cancelReason.get()));
        }
        StringBuilder sb = new StringBuilder("已选取 (")
                .append(r.getInt("x")).append(", ").append(r.getInt("y")).append(")");
        JSONObject el = r.optJSONObject("element");
        if (el != null) {
            String label = el.optString("text", "");
            if (label.isEmpty()) {
                label = el.optString("desc", "");
            }
            if (!label.isEmpty()) {
                sb.append(" · 「").append(label).append("」");
            }
            sb.append("\n可直接 tap 该坐标；控件详情：\n").append(r.toString(2));
        } else {
            sb.append("\n（无障碍未读到该处控件信息，仅返回坐标）\n").append(r.toString(2));
        }
        return textContent(sb.toString());
    }

    private JSONArray toolTap(JSONObject args) throws Exception {
        int x = requireInt(args, "x");
        int y = requireInt(args, "y");
        if (args.optBoolean("highlight", false)) {
            AutomationOverlayService.flashHighlight(x, y);
        }
        runCommand("input tap " + x + " " + y, 10);
        return textContent("已点击 (" + x + ", " + y + ")");
    }

    private JSONArray toolSwipe(JSONObject args) throws Exception {
        int x1 = requireInt(args, "x1");
        int y1 = requireInt(args, "y1");
        int x2 = requireInt(args, "x2");
        int y2 = requireInt(args, "y2");
        int duration = optIntClamped(args, "duration", Automation.DEFAULT_SWIPE_MS, 50, 5000);
        runCommand("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration, 12);
        return textContent("已滑动 (" + x1 + ", " + y1 + ") → (" + x2 + ", " + y2
                + ")，时长 " + duration + " ms");
    }

    private JSONArray toolLongPress(JSONObject args) throws Exception {
        int x = requireInt(args, "x");
        int y = requireInt(args, "y");
        int duration = optIntClamped(args, "duration", 800, 300, 3000);
        if (args.optBoolean("highlight", false)) {
            AutomationOverlayService.flashHighlight(x, y);
        }
        runCommand("input swipe " + x + " " + y + " " + x + " " + y + " " + duration, 10);
        return textContent("已长按 (" + x + ", " + y + ")，时长 " + duration + " ms");
    }

    private JSONArray toolKey(JSONObject args) throws Exception {
        String raw = args.optString("key", "").trim();
        if (raw.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 key");
        }
        int code = resolveKeyCode(raw);
        if (code <= 0) {
            throw new IllegalArgumentException("未知按键：" + raw);
        }
        runCommand("input keyevent " + code, 10);
        return textContent("已发送按键 " + raw + "（keycode " + code + "）");
    }

    private JSONArray toolTextInput(JSONObject args) throws Exception {
        if (!args.has("text") || args.isNull("text")) {
            throw new IllegalArgumentException("缺少参数 text");
        }
        String text = args.optString("text", "");
        if (text.isEmpty()) {
            throw new IllegalArgumentException("text 不能为空");
        }
        boolean submit = args.optBoolean("submit", false);
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch > 0x7E || (ch < 0x20 && ch != '\t')) {
                ascii = false;
                break;
            }
        }
        if (ascii) {
            // input text 用 %s 表示空格，且只支持 ASCII 字符
            String encoded = text.replace(" ", "%s");
            runCommand("input text " + shellQuote(encoded), 15);
            if (submit) {
                runCommand("input keyevent 66", 10);
            }
        } else {
            // 非 ASCII（如中文）：写剪贴板 + 粘贴键，不依赖第三方输入法
            // 1) 广播给工具箱内置接收器写入剪贴板；2) KEYCODE_PASTE(279) 粘贴到焦点输入框
            runCommand("am broadcast -n com.shizuku.toolbox/.service.ClipboardSetter --es text "
                    + shellQuote(text), 15);
            runCommand("input keyevent 279", 15);
            if (submit) {
                runCommand("input keyevent 66", 10);
            }
        }
        String shown = text.length() > 60 ? text.substring(0, 60) + "…" : text;
        return textContent("已输入文本（" + (ascii ? "ASCII" : "剪贴板粘贴") + "）"
                + (submit ? "并回车提交" : "") + "：" + shown);
    }

    private JSONArray toolUiDump(JSONObject args) throws Exception {
        requireReady();
        if (!args.optBoolean("raw", false)) {
            // 优先走无障碍直读：不等界面空闲，毫秒级返回
            String a11y = accessibilityDump(400);
            if (a11y != null) {
                return textContent(a11y);
            }
        }
        boolean raw = args.optBoolean("raw", false);
        String cmd = "rm -f " + UI_DUMP_PATH
                + "; uiautomator dump " + UI_DUMP_PATH + " >/dev/null 2>&1; cat " + UI_DUMP_PATH + " 2>/dev/null";
        ShellManager.ExecResult r = execSync(cmd, 25);
        String out = r.output == null ? "" : r.output;
        int start = out.indexOf("<hierarchy");
        if (start < 0) {
            String detail = out.trim();
            if (r.timedOut) {
                throw new ToolFailure("获取界面控件超时（uiautomator dump 未在 25 秒内完成）");
            }
            throw new ToolFailure("获取界面控件失败" + (detail.isEmpty()
                    ? "：无输出（无障碍未开启且 uiautomator 也不可用）" : "：" + clip(detail, 200)));
        }
        String xml = out.substring(start);
        int end = xml.indexOf("</hierarchy>");
        if (end >= 0) {
            xml = xml.substring(0, end + "</hierarchy>".length());
        }
        if (raw) {
            return textContent(clip(xml, 100_000));
        }
        return textContent(summarizeUiXml(xml));
    }

    private JSONArray toolStreamStatus() throws Exception {
        StringBuilder sb = new StringBuilder("-- stream --\n");
        sb.append("running: ").append(com.shizuku.toolbox.stream.StreamService.isRunning()).append('\n');
        sb.append("drainAlive: ").append(com.shizuku.toolbox.stream.StreamService.isDrainAlive()).append('\n');
        sb.append("frames: ").append(com.shizuku.toolbox.stream.StreamService.getFrameCount()).append('\n');
        sb.append("bitrate: ").append(com.shizuku.toolbox.stream.StreamService.getBitrate()).append('\n');
        sb.append("lastPushAgoMs: ").append(com.shizuku.toolbox.stream.StreamService.getLastPushAgoMs()).append('\n');
        sb.append("rebuilds: ").append(com.shizuku.toolbox.stream.StreamService.getRebuildCount()).append('\n');
        return textContent(sb.toString());
    }

    private JSONArray toolDeviceInfo() throws Exception {
        String cmd = "echo '-- size --'; wm size; echo '-- density --'; wm density; "
                + "echo '-- focus --'; dumpsys window | grep -E 'mCurrentFocus|mFocusedApp' | head -4";
        String out = runCommand(cmd, 15);
        String a11y = UiTreeService.isConnected()
                ? "已启用（ui_dump / find_element 可用）"
                : "未启用（请在系统设置 → 无障碍 中开启「AutoShizuku · 界面读取」）";
        // 当前旋转后的实际显示尺寸：input tap/swipe 用此坐标系（wm size 恒为物理竖屏口径）
        String disp = "";
        try {
            android.hardware.display.DisplayManager dm = (android.hardware.display.DisplayManager)
                    appContext.getSystemService(Context.DISPLAY_SERVICE);
            android.view.Display d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY);
            android.graphics.Point p = new android.graphics.Point();
            d.getRealSize(p);
            if (p.x > 0 && p.y > 0) {
                disp = "\n-- display --\n  cur_display=" + p.x + "x" + p.y + " rot=" + d.getRotation();
            }
        } catch (Exception ignored) {
        }
        return textContent((out.isEmpty() ? "（无输出）" : out)
                + disp
                + "\n-- accessibility --\n  无障碍服务: " + a11y);
    }

    // ------------------------------------------------------------ 无障碍控件树（ui_dump / find_element 核心）

    /** 深度遍历无障碍控件树，返回摘要文本；树不可用时返回 null。 */
    private String accessibilityDump(int maxNodes) {
        android.view.accessibility.AccessibilityNodeInfo root = UiTreeService.rootOrNull(2000);
        if (root == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        int[] count = {0};
        try {
            dumpNode(root, 0, sb, count, maxNodes, null, null, false);
        } finally {
            root.recycle();
        }
        return count[0] == 0 ? null : sb.toString().trim();
    }

    private void dumpNode(android.view.accessibility.AccessibilityNodeInfo node, int depth,
                          StringBuilder sb, int[] count, int maxNodes,
                          java.util.regex.Pattern pattern, int[][] firstMatch, boolean findMode) {
        if (count[0] >= maxNodes || depth > 40) {
            return;
        }
        android.graphics.Rect b = new android.graphics.Rect();
        node.getBoundsInScreen(b);
        CharSequence text = node.getText();
        CharSequence desc = node.getContentDescription();
        CharSequence cls = node.getClassName();
        String id = node.getViewIdResourceName();
        String tid = id == null ? "" : id.substring(id.indexOf('/') + 1);
        String t = text == null ? "" : text.toString();
        String d = desc == null ? "" : desc.toString();
        String label = !t.isEmpty() ? t : d;

        boolean matched = false;
        if (findMode && pattern != null) {
            try {
                matched = pattern.matcher(t).find() || pattern.matcher(d).find();
            } catch (Throwable ignored) {
            }
        }

        if (!findMode) {
            count[0]++;
            sb.append('[').append(b.left).append(',').append(b.top).append("][")
                    .append(b.right).append(',').append(b.bottom).append("] ");
            sb.append(cls == null ? "?" : cls.toString().substring(cls.toString().lastIndexOf('.') + 1));
            if (!label.isEmpty()) {
                sb.append(' ').append('"').append(clip(label, 60)).append('"');
            }
            if (!tid.isEmpty()) {
                sb.append(" id=").append(tid);
            }
            if (node.isClickable()) {
                sb.append(" clickable");
            }
            sb.append('\n');
        } else if (matched) {
            count[0]++;
            if (firstMatch != null && firstMatch[0] == null) {
                firstMatch[0] = new int[]{(b.left + b.right) / 2, (b.top + b.bottom) / 2,
                        b.left, b.top, b.right, b.bottom};
            }
            sb.append('[').append(b.left).append(',').append(b.top).append("][")
                    .append(b.right).append(',').append(b.bottom).append("] 中心 (")
                    .append((b.left + b.right) / 2).append(',').append((b.top + b.bottom) / 2)
                    .append(") \"").append(clip(label.isEmpty()
                            ? (cls == null ? "?" : cls.toString()) : label, 80)).append('"');
            if (node.isClickable()) {
                sb.append(" clickable");
            }
            sb.append('\n');
        }

        for (int i = 0; i < node.getChildCount() && count[0] < maxNodes; i++) {
            android.view.accessibility.AccessibilityNodeInfo c = node.getChild(i);
            if (c != null) {
                try {
                    dumpNode(c, depth + 1, sb, count, maxNodes, pattern, firstMatch, findMode);
                } finally {
                    c.recycle();
                }
            }
        }
    }

    /** find_element：按文本 / content-desc（支持正则）在无障碍控件树中找元素并返回坐标。 */
    private JSONArray toolFindElement(JSONObject args) throws Exception {
        requireReady();
        String text = args.optString("text", "").trim();
        if (text.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 text（要查找的文本或 content-desc，可用正则）");
        }
        boolean regex = args.optBoolean("regex", false);
        java.util.regex.Pattern pattern;
        if (regex) {
            pattern = java.util.regex.Pattern.compile(text);
        } else {
            pattern = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(text));
        }
        int maxResults = Math.max(1, Math.min(20, args.optInt("limit", 8)));

        android.view.accessibility.AccessibilityNodeInfo root = UiTreeService.rootOrNull(2500);
        if (root == null) {
            throw new ToolFailure("无障碍服务未连接。请在系统设置 → 无障碍 → 已下载的应用 中开启"
                    + "「AutoShizuku · 界面读取」，或在 MCP 页查看引导。");
        }
        StringBuilder sb = new StringBuilder();
        int[] count = {0};
        int[][] first = {null};
        try {
            dumpNode(root, 0, sb, count, maxResults, pattern, first, true);
        } finally {
            root.recycle();
        }
        if (count[0] == 0) {
            throw new ToolFailure("未找到匹配「" + text + "」的元素（可用 regex:true 换正则，"
                    + "或先用 ui_dump 查看当前屏幕有哪些控件）");
        }
        StringBuilder out = new StringBuilder("找到 ").append(count[0]).append(" 个匹配（")
                .append(first[0] == null ? "?" : ("中心 " + first[0][0] + "," + first[0][1]))
                .append("）：\n");
        out.append(sb);
        if (first[0] != null) {
            out.append("建议直接 tap (").append(first[0][0]).append(", ").append(first[0][1]).append(")");
        }
        return textContent(out.toString());
    }

    // ------------------------------------------------------------ 批量动作 / 打开应用（提速）

    /** 一次调用按顺序执行多个动作，可选附带结尾截图；把多次 MCP 往返压缩成一次。 */
    private JSONArray toolActions(JSONObject args) throws Exception {
        JSONArray steps = args.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            throw new IllegalArgumentException("缺少参数 steps（动作数组）");
        }
        if (steps.length() > 40) {
            throw new IllegalArgumentException("steps 最多 40 步");
        }
        requireReady();
        StringBuilder log = new StringBuilder();
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) {
                throw new IllegalArgumentException("steps[" + i + "] 必须是对象");
            }
            String type = s.optString("type", "").trim().toLowerCase(Locale.US);
            switch (type) {
                case "tap": {
                    int x = requireInt(s, "x");
                    int y = requireInt(s, "y");
                    runCommand("input tap " + x + " " + y, 10);
                    log.append("tap(").append(x).append(",").append(y).append(")");
                    break;
                }
                case "swipe": {
                    int x1 = requireInt(s, "x1");
                    int y1 = requireInt(s, "y1");
                    int x2 = requireInt(s, "x2");
                    int y2 = requireInt(s, "y2");
                    int duration = optIntClamped(s, "duration", Automation.DEFAULT_SWIPE_MS, 50, 5000);
                    runCommand("input swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration, 12);
                    log.append("swipe(").append(x1).append(",").append(y1).append("→")
                            .append(x2).append(",").append(y2).append(",").append(duration).append("ms)");
                    break;
                }
                case "long_press": {
                    int x = requireInt(s, "x");
                    int y = requireInt(s, "y");
                    int duration = optIntClamped(s, "duration", 800, 300, 3000);
                    runCommand("input swipe " + x + " " + y + " " + x + " " + y + " " + duration, 10);
                    log.append("long_press(").append(x).append(",").append(y).append(",").append(duration).append("ms)");
                    break;
                }
                case "key": {
                    String raw = s.optString("key", "").trim();
                    if (raw.isEmpty()) {
                        throw new IllegalArgumentException("steps[" + i + "] key 动作缺少 key");
                    }
                    int code = resolveKeyCode(raw);
                    if (code <= 0) {
                        throw new IllegalArgumentException("steps[" + i + "] 未知按键：" + raw);
                    }
                    runCommand("input keyevent " + code, 10);
                    log.append("key(").append(raw).append(")");
                    break;
                }
                case "text_input": {
                    if (!s.has("text") || s.isNull("text")) {
                        throw new IllegalArgumentException("steps[" + i + "] text_input 缺少 text");
                    }
                    String text = s.optString("text", "");
                    if (text.isEmpty()) {
                        throw new IllegalArgumentException("steps[" + i + "] text 不能为空");
                    }
                    boolean submit = s.optBoolean("submit", false);
                    runCommand("input text " + shellQuote(text.replace(" ", "%s")), 15);
                    if (submit) {
                        runCommand("input keyevent 66", 10);
                    }
                    log.append("text_input(").append(text.length() > 20 ? text.substring(0, 20) + "…" : text).append(")");
                    break;
                }
                case "wait": {
                    int ms = optIntClamped(s, "ms", 500, 0, 10000);
                    if (ms > 0) {
                        Thread.sleep(ms);
                    }
                    log.append("wait(").append(ms).append("ms)");
                    break;
                }
                default:
                    throw new IllegalArgumentException("steps[" + i + "] 未知动作类型：" + type
                            + "（支持 tap / swipe / long_press / key / text_input / wait）");
            }
            if (i < steps.length() - 1) {
                log.append(" → ");
            }
        }
        boolean withShot = args.optBoolean("screenshot", true);
        JSONArray content = new JSONArray();
        String shotInfo = "";
        if (withShot) {
            JSONObject shotArgs = new JSONObject();
            shotArgs.put("format", "jpeg");
            if (args.has("quality")) {
                shotArgs.put("quality", optIntClamped(args, "quality", 80, 1, 100));
            }
            if (args.has("maxWidth")) {
                shotArgs.put("maxWidth", Math.max(0, optIntClamped(args, "maxWidth", 0, 0, 10000)));
            }
            JSONArray shot = toolScreenshot(shotArgs);
            for (int i = 0; i < shot.length(); i++) {
                JSONObject item = shot.optJSONObject(i);
                if (item != null && "text".equals(item.optString("type"))) {
                    shotInfo = item.optString("text", "");
                } else {
                    content.put(shot.opt(i));
                }
            }
        }
        StringBuilder text = new StringBuilder();
        text.append("已按顺序执行 ").append(steps.length()).append(" 步：").append(log).append("\n");
        if (!shotInfo.isEmpty()) {
            text.append(shotInfo);
        }
        content.put(textObject(text.toString().trim()));
        return content;
    }

    /** 直接按应用名/包名打开应用，可选等待并附带截图。 */
    private JSONArray toolOpenApp(JSONObject args) throws Exception {
        requireReady();
        String pkg = args.optString("package", "").trim();
        String app = args.optString("app", "").trim();
        if (pkg.isEmpty() && app.isEmpty()) {
            throw new IllegalArgumentException("需要 package（包名）或 app（应用名）");
        }
        String matchedLabel = null;
        if (pkg.isEmpty()) {
            PackageManager pm = appContext.getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            ApplicationInfo best = null;
            String bestLabel = null;
            String lowered = app.toLowerCase(Locale.ROOT);
            for (ApplicationInfo ai : apps) {
                CharSequence cs = ai.loadLabel(pm);
                String label = cs == null ? "" : cs.toString();
                if (ai.packageName.equalsIgnoreCase(app) || label.equalsIgnoreCase(app)) {
                    best = ai;
                    bestLabel = label;
                    break;
                }
                if (best == null && (label.toLowerCase(Locale.ROOT).contains(lowered)
                        || ai.packageName.toLowerCase(Locale.ROOT).contains(lowered))) {
                    best = ai;
                    bestLabel = label;
                }
            }
            if (best == null) {
                throw new ToolFailure("未找到应用：" + app + "（请确认已安装，或改用 package 传包名）");
            }
            pkg = best.packageName;
            matchedLabel = bestLabel;
        }
        if (!pkg.matches("[A-Za-z0-9._]+")) {
            throw new IllegalArgumentException("包名不合法：" + pkg);
        }
        String out = runCommand("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1", 12);
        if (out.contains("No activities found") || out.contains("monkey aborted")) {
            throw new ToolFailure("无法启动 " + pkg + "：没有可用的入口 Activity（" + clip(out.replace('\n', ' '), 160) + "）");
        }
        int waitMs = optIntClamped(args, "wait", 2500, 0, 15000);
        if (waitMs > 0) {
            Thread.sleep(waitMs);
        }
        boolean withShot = args.optBoolean("screenshot", true);
        JSONArray content = new JSONArray();
        String shotInfo = "";
        if (withShot) {
            JSONObject shotArgs = new JSONObject();
            shotArgs.put("format", "jpeg");
            if (args.has("quality")) {
                shotArgs.put("quality", optIntClamped(args, "quality", 80, 1, 100));
            }
            if (args.has("maxWidth")) {
                shotArgs.put("maxWidth", Math.max(0, optIntClamped(args, "maxWidth", 0, 0, 10000)));
            }
            JSONArray shot = toolScreenshot(shotArgs);
            for (int i = 0; i < shot.length(); i++) {
                JSONObject item = shot.optJSONObject(i);
                if (item != null && "text".equals(item.optString("type"))) {
                    shotInfo = item.optString("text", "");
                } else {
                    content.put(shot.opt(i));
                }
            }
        }
        String namePart = matchedLabel == null ? "" : matchedLabel + "（" + pkg + "）";
        StringBuilder text = new StringBuilder();
        text.append("已打开应用 ").append(namePart.isEmpty() ? pkg : namePart)
                .append("，等待 ").append(waitMs).append(" ms");
        if (!shotInfo.isEmpty()) {
            text.append("\n").append(shotInfo);
        }
        content.put(textObject(text.toString()));
        return content;
    }

    // ------------------------------------------------------------ 触摸录制（悬浮球面板录制，回放复用 actions 执行器）

    private JSONArray toolRecordingList() {
        JSONArray list = RecordingStore.list(appContext);
        StringBuilder sb = new StringBuilder();
        int n = list.length();
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
        sb.append("共 ").append(n).append(" 个录制：\n");
        for (int i = 0; i < n; i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) {
                continue;
            }
            sb.append("· ").append(item.optString("name", "?"))
                    .append("（").append(item.optInt("stepCount", 0)).append(" 步，")
                    .append(fmt.format(new java.util.Date(item.optLong("createdAt", 0))))
                    .append("）");
            if (i < n - 1) {
                sb.append("\n");
            }
        }
        if (n == 0) {
            sb.setLength(0);
            sb.append("还没有录制。在手机上打开悬浮球面板，点「录制」即可录制一段触摸操作。");
        }
        return textContent(sb.toString());
    }

    private JSONArray toolRecordingPlay(JSONObject args) throws Exception {
        requireReady();
        String name = args.optString("name", "").trim();
        if (name.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 name（recording_list 中的名称）");
        }
        JSONObject doc = RecordingStore.load(appContext, name);
        if (doc == null) {
            throw new ToolFailure("找不到录制「" + name + "」，先用 recording_list 查看已有录制");
        }
        JSONArray steps = doc.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            throw new ToolFailure("录制「" + name + "」没有步骤");
        }
        JSONObject playArgs = new JSONObject();
        playArgs.put("steps", steps);
        playArgs.put("screenshot", args.optBoolean("screenshot", true));
        if (args.has("maxWidth")) {
            playArgs.put("maxWidth", args.optInt("maxWidth", 0));
        }
        JSONArray content = toolActions(playArgs);
        for (int i = 0; i < content.length(); i++) {
            JSONObject item = content.optJSONObject(i);
            if (item != null && "text".equals(item.optString("type"))) {
                content.put(i, textObject("回放「" + name + "」\n" + item.optString("text", "")));
                break;
            }
        }
        return content;
    }

    private JSONArray toolRecordingGet(JSONObject args) throws ToolFailure {
        String name = args.optString("name", "").trim();
        if (name.isEmpty()) {
            throw new ToolFailure("缺少参数 name");
        }
        JSONObject doc = RecordingStore.load(appContext, name);
        if (doc == null) {
            throw new ToolFailure("找不到录制「" + name + "」");
        }
        JSONArray steps = doc.optJSONArray("steps");
        StringBuilder sb = new StringBuilder("录制「").append(name).append("」共 ")
                .append(steps == null ? 0 : steps.length()).append(" 步，steps 内容：\n");
        sb.append(steps == null ? "[]" : steps.toString());
        return textContent(sb.toString());
    }

    private JSONArray toolRecordingDelete(JSONObject args) throws ToolFailure {
        String name = args.optString("name", "").trim();
        if (name.isEmpty()) {
            throw new ToolFailure("缺少参数 name");
        }
        boolean ok = RecordingStore.delete(appContext, name);
        if (!ok) {
            throw new ToolFailure("删除失败：找不到录制「" + name + "」");
        }
        return textContent("已删除录制「" + name + "」");
    }

    private ShellManager shell() {
        return ShellManager.get(appContext);
    }

    private void requireReady() throws ToolFailure {
        if (!ShizukuState.isReady()) {
            throw new ToolFailure(NOT_READY);
        }
    }

    private String runCommand(String command, int timeoutSec) throws Exception {
        requireReady();
        ShellManager.ExecResult r = execSync(command, timeoutSec);
        if (!r.ok) {
            throw new ToolFailure(describeFailure(r));
        }
        return r.output == null ? "" : r.output.trim();
    }

    private ShellManager.ExecResult execSync(String command, int timeoutSec) throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<ShellManager.ExecResult> ref = new AtomicReference<>();
        shell().exec(command, timeoutSec, result -> {
            ref.set(result);
            latch.countDown();
        });
        if (!latch.await(timeoutSec + 6L, TimeUnit.SECONDS)) {
            return new ShellManager.ExecResult(-1, "执行超时", true, false);
        }
        ShellManager.ExecResult r = ref.get();
        return r == null ? new ShellManager.ExecResult(-1, "无返回结果", false, false) : r;
    }

    private Bitmap screenshotSync() throws Exception {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Bitmap> bmp = new AtomicReference<>();
        final AtomicReference<String> err = new AtomicReference<>();
        shell().screenshot((bitmap, error) -> {
            bmp.set(bitmap);
            err.set(error);
            latch.countDown();
        });
        if (!latch.await(30, TimeUnit.SECONDS)) {
            throw new ToolFailure("截屏超时");
        }
        Bitmap b = bmp.get();
        if (b == null) {
            String e = err.get();
            throw new ToolFailure("截屏失败：" + (e == null ? "未知错误" : e));
        }
        return b;
    }

    private static String describeFailure(ShellManager.ExecResult r) {
        if (r == null) {
            return "无返回结果";
        }
        if (r.timedOut) {
            return "命令执行超时";
        }
        String out = r.output == null ? "" : r.output.trim();
        if (!out.isEmpty()) {
            return out.length() > 300 ? out.substring(0, 300) + "…" : out;
        }
        return "命令执行失败，退出码 " + r.exitCode;
    }

    // ------------------------------------------------------------ 参数解析与工具函数

    private static int requireInt(JSONObject args, String key) {
        if (!args.has(key) || args.isNull(key)) {
            throw new IllegalArgumentException("缺少参数 " + key);
        }
        Object v = args.opt(key);
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            throw new IllegalArgumentException(key + " 必须是整数");
        }
    }

    private static int optIntClamped(JSONObject args, String key, int def, int min, int max) {
        if (!args.has(key) || args.isNull(key)) {
            return def;
        }
        int v = requireInt(args, key);
        return Math.max(min, Math.min(max, v));
    }

    private static int resolveKeyCode(String raw) {
        String key = raw.toLowerCase(Locale.US).trim();
        switch (key) {
            case "back":
                return Automation.KEY_BACK;
            case "home":
                return Automation.KEY_HOME;
            case "recents":
            case "recent":
            case "app_switch":
            case "appswitch":
                return Automation.KEY_APP_SWITCH;
            case "enter":
                return 66;
            case "delete":
            case "del":
            case "backspace":
                return 67;
            case "menu":
                return 82;
            case "power":
                return 26;
            case "volume_up":
                return 24;
            case "volume_down":
                return 25;
            case "volume_mute":
            case "mute":
                return 164;
            case "wakeup":
            case "wake_up":
                return 224;
            case "sleep":
                return 223;
            case "dpad_up":
                return 19;
            case "dpad_down":
                return 20;
            case "dpad_left":
                return 21;
            case "dpad_right":
                return 22;
            case "center":
                return 23;
            case "tab":
                return 61;
            case "escape":
            case "esc":
                return 111;
            case "search":
                return 84;
            case "camera":
                return 27;
            default:
                try {
                    int code = Integer.parseInt(key);
                    return code > 0 && code <= 500 ? code : -1;
                } catch (NumberFormatException e) {
                    return -1;
                }
        }
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    private static String clip(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…（已截断）";
    }

    private static JSONObject textObject(String text) throws JSONException {
        return new JSONObject().put("type", "text").put("text", text);
    }

    private static JSONArray textContent(String text) {
        JSONArray arr = new JSONArray();
        try {
            arr.put(textObject(text == null ? "" : text));
        } catch (JSONException ignored) {
        }
        return arr;
    }

    // ------------------------------------------------------------ 控件树解析

    private static String summarizeUiXml(String xml) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(false);
            factory.setExpandEntityReferences(false);
            Document doc = factory.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
            Element root = doc.getDocumentElement();
            String rotation = root.getAttribute("rotation");
            StringBuilder sb = new StringBuilder();
            sb.append("当前界面控件（rotation=").append(rotation.isEmpty() ? "0" : rotation)
                    .append("，坐标为屏幕像素）：\n");
            int[] count = {0};
            walkUi(root, sb, count);
            if (count[0] == 0) {
                sb.append("（没有找到带文本或可交互的控件，可尝试 raw=true 查看原始 XML）");
            } else if (count[0] >= MAX_UI_LINES) {
                sb.append("…（控件过多，已截断到 ").append(MAX_UI_LINES).append(" 条）");
            }
            return sb.toString().trim();
        } catch (Throwable t) {
            return "解析控件树失败：" + t.getMessage();
        }
    }

    private static void walkUi(Node node, StringBuilder sb, int[] count) {
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (!(child instanceof Element)) {
                continue;
            }
            Element el = (Element) child;
            if (!"node".equals(el.getTagName())) {
                walkUi(el, sb, count);
                continue;
            }
            if (count[0] < MAX_UI_LINES) {
                String text = el.getAttribute("text");
                String desc = el.getAttribute("content-desc");
                String rid = el.getAttribute("resource-id");
                String cls = el.getAttribute("class");
                String bounds = el.getAttribute("bounds");
                boolean clickable = "true".equals(el.getAttribute("clickable"));
                boolean longClickable = "true".equals(el.getAttribute("long-clickable"));
                boolean scrollable = "true".equals(el.getAttribute("scrollable"));
                boolean checkable = "true".equals(el.getAttribute("checkable"));
                boolean checked = "true".equals(el.getAttribute("checked"));
                boolean selected = "true".equals(el.getAttribute("selected"));
                boolean focused = "true".equals(el.getAttribute("focused"));
                boolean enabled = !"false".equals(el.getAttribute("enabled"));
                String simpleCls = cls.contains(".")
                        ? cls.substring(cls.lastIndexOf('.') + 1) : cls;
                boolean isEdit = simpleCls.endsWith("EditText");
                boolean interesting = !text.isEmpty() || !desc.isEmpty() || clickable
                        || longClickable || scrollable || checkable || checked || selected
                        || focused || isEdit;
                if (interesting) {
                    count[0]++;
                    sb.append(bounds == null || bounds.isEmpty() ? "[]" : bounds)
                            .append(' ').append(simpleCls.isEmpty() ? "View" : simpleCls);
                    if (!text.isEmpty()) {
                        sb.append(" text=\"").append(escAttr(text)).append('"');
                    }
                    if (!desc.isEmpty()) {
                        sb.append(" desc=\"").append(escAttr(desc)).append('"');
                    }
                    if (!rid.isEmpty()) {
                        sb.append(" id=").append(rid);
                    }
                    if (clickable) {
                        sb.append(" clickable");
                    }
                    if (longClickable) {
                        sb.append(" long-clickable");
                    }
                    if (scrollable) {
                        sb.append(" scrollable");
                    }
                    if (checkable) {
                        sb.append(" checkable");
                    }
                    if (checked) {
                        sb.append(" checked");
                    }
                    if (selected) {
                        sb.append(" selected");
                    }
                    if (focused) {
                        sb.append(" focused");
                    }
                    if (!enabled) {
                        sb.append(" disabled");
                    }
                    sb.append('\n');
                }
            }
            walkUi(el, sb, count);
        }
    }

    private static String escAttr(String s) {
        String v = s.replace("\n", "\\n").replace("\r", "").replace("\"", "'");
        return v.length() > 160 ? v.substring(0, 160) + "…" : v;
    }
}
