package com.shizuku.toolbox.mcp;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.IBinder;
import android.os.Parcel;
import android.util.Base64;
import android.util.Log;

import rikka.shizuku.Shizuku;

import com.shizuku.toolbox.Automation;
import com.shizuku.toolbox.BuildConfig;
import com.shizuku.toolbox.ShellManager;
import com.shizuku.toolbox.ShizukuState;
import com.shizuku.toolbox.agent.AgentModels;
import com.shizuku.toolbox.agent.AgentRuntime;
import com.shizuku.toolbox.agent.AgentConfirmation;
import com.shizuku.toolbox.agent.ConditionEvaluator;
import com.shizuku.toolbox.agent.PerceptionProvider;
import com.shizuku.toolbox.agent.PlanValidator;
import com.shizuku.toolbox.agent.TraceRecorder;
import com.shizuku.toolbox.agent.TrajectoryStore;
import com.shizuku.toolbox.agent.Verifier;
import com.shizuku.toolbox.record.RecordingStore;
import com.shizuku.toolbox.service.AutomationOverlayService;
import com.shizuku.toolbox.service.UiTreeService;
import com.shizuku.toolbox.util.ImeGuard;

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
                    + "推荐主路径（Agent Runtime，延迟最低）：① 先 agent_skill_list 查轨迹库（设备端 SQLite），命中参数化技能则 agent_skill_run 本地秒级重放，不必重新规划；"
                    + "② 未命中先用 agent_get_state 获取真实设备状态（前台应用、可见文本、动作白名单；可传 selector 细看节点、screenshot=true 拿截图、since_version 查变更）；"
                    + "③ 基于状态用 agent_execute_plan 提交一份 5~8 步的 ActionPlan（protocol_version 1.0）：每个动作带 timeout_ms 与 postcondition，"
                    + "手机端本地连续执行并逐步验证，条件不满足自动停止并返回 current_state 供你重新规划；"
                    + "③ 用 wait_until(condition) 等待页面加载，不要固定 sleep；优先用 click_node(selector) 操作控件，tap 坐标只作视觉兜底；"
                    + "④ 用 agent_verify_condition 或计划 completion 确认任务真的完成；"
                    + "⑤ 发送/删除/支付等高风险动作：置 risk=high 先征求用户同意，得到同意后置 confirmed=true 提交；"
                    + "计划内也可放 request_confirmation 动作让手机弹通知等用户点确认（agent_task_status 可查进度，agent_confirm_task 可代答）。"
                    + "注意：同一份计划（task_id+plan_id+动作序列）不能重复提交，防重放保护会拒绝；重试请换新 plan_id。"
                    + "【可靠性铁律】① 打开应用后必须先 wait_until 该页面的特征文本再操作，绝不假设已落在目标页（热启动常停留在上次页面，可用 launch_app 的 force_stop=true 强制冷启动获得确定状态）；"
                    + "② 技能/计划失败时严禁直接报告放弃：返回体自带 current_state（真实前台与可见文本），必须基于它重新规划续作，一次失败不等于任务失败；"
                    + "③ 声明 auto_reset_retry 的技能失败后会自动强杀应用冷启动重跑，无需云端干预。"
                    + "备用路径：单步调试可用 tap / swipe / screenshot / find_element / ui_dump；连续原子动作可用 actions；"
                    + "微信等 a11y 控件树为空的应用：agent_get_state 的 node_count=1 即说明该应用窗口不可读，此时用 ocr_find（依赖独立 OCR 插件 App ShizukuOCR，未安装时会报错提示安装；text 传目标文字，click=true 可一步找+点）替代 find_element/click_node，用 text_input 注入文字。"
                    + "打开应用直接用 open_app 或计划内 launch_app，不要回桌面找图标。"
                    + "screenshot 建议设置 maxWidth=640 左右、quality=50~60；所有坐标均为屏幕像素，使用 maxWidth 缩放截图时点按坐标仍须使用原始屏幕尺寸。"
            + "【虚拟屏】需要后台离屏跑任务、不占用用户手机主屏时：先 virtual_display(action=create) 创建虚拟屏，然后 open_app/screenshot/ocr_find/tap/swipe/long_press/key/text_input/actions 以及 Agent 路径（agent_get_state/agent_execute_plan/agent_skill_run/agent_verify_condition）传 display=\"virtual\"（或数字 displayId）即只作用于虚拟屏，用户可继续用主屏；虚拟屏内没有无障碍控件树：定位文字用 ocr_find 或 agent_get_state 返回的 OCR 可见文本，操作改用 tap/swipe；Agent 计划在虚拟屏可用 launch_app/tap/swipe/scroll/press_back/input_text/capture_screen/wait_until（visible_text/foreground_package 条件可用，文本来自 OCR），click_node/find_node/resource_id/focused_edit 不可用；用完 virtual_display(action=destroy) 释放。"
            + "App「MCP」页可设「默认目标屏=虚拟屏」：未传 display 的 AI/MCP 调用（含 Agent 路径）默认全部作用于虚拟屏；虚拟屏未开启或关闭后自动回落主屏。";

    private static final String TOOLS_JSON = "["
            + "{"
            + "  \"name\": \"screenshot\","
            + "  \"description\": \"截取当前手机屏幕并返回图片。默认 JPEG（体积较小），可指定 PNG。返回的文本会给出原始屏幕尺寸；图片坐标与屏幕像素坐标一致。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"format\": {\"type\": \"string\", \"enum\": [\"jpeg\", \"png\"], \"description\": \"图片格式，默认 jpeg\"},"
            + "      \"quality\": {\"type\": \"integer\", \"minimum\": 1, \"maximum\": 100, \"description\": \"JPEG 质量 1-100，默认 80\"},"
            + "      \"maxWidth\": {\"type\": \"integer\", \"minimum\": 0, \"description\": \"可选：把图片等比缩小到不超过该宽度（像素），0 或省略表示原始分辨率；缩放不影响屏幕坐标，点按仍使用原始坐标\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏。省略=默认目标屏（默认主屏）；virtual=虚拟屏（需先 virtual_display(action=create)）；也可传数字 displayId\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"virtual_display\","
            + "  \"description\": \"管理离屏虚拟屏：action=create 创建虚拟屏（不占主屏、不抢焦点，可用手机做别的事），action=status 查询状态，action=destroy 销毁。创建后 screenshot/tap/swipe/long_press/key/text_input/ocr_find/open_app/actions 均可传 display='virtual' 把感知与操作放进虚拟屏；虚拟屏内没有无障碍控件树，用 ocr_find 定位。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"action\": {\"type\": \"string\", \"enum\": [\"create\", \"status\", \"destroy\"], \"description\": \"操作类型，默认 status\"},"
            + "      \"width\": {\"type\": \"integer\", \"minimum\": 200, \"maximum\": 4096, \"description\": \"可选：虚拟屏宽（像素），默认与主屏一致\"},"
            + "      \"height\": {\"type\": \"integer\", \"minimum\": 200, \"maximum\": 4096, \"description\": \"可选：虚拟屏高（像素），默认与主屏一致\"},"
            + "      \"dpi\": {\"type\": \"integer\", \"minimum\": 72, \"maximum\": 1000, \"description\": \"可选：虚拟屏密度，默认与主屏一致\"}"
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
            + "      \"highlight\": {\"type\": \"boolean\", \"description\": \"点击前闪高亮圈，默认 false\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏）\"}"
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
            + "      \"duration\": {\"type\": \"integer\", \"minimum\": 50, \"maximum\": 5000, \"description\": \"滑动时长（毫秒），默认 300\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏）\"}"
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
            + "      \"duration\": {\"type\": \"integer\", \"minimum\": 300, \"maximum\": 3000, \"description\": \"长按时长（毫秒），默认 800\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏）\"}"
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
            + "      \"key\": {\"type\": \"string\", \"description\": \"按键名称或数字 keycode，例如 back、home、recents、66\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏）\"}"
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
            + "      \"submit\": {\"type\": \"boolean\", \"description\": \"输入后是否按回车键提交，默认 false\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏）\"}"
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
            + "  \"name\": \"ocr_find\","
            + "  \"description\": \"【OCR 视觉定位·无需控件树】截屏后由独立插件 App（ShizukuOCR）的离线中文 OCR 全屏识别，按关键词返回文字块的像素坐标，可直接 tap。适用于无障碍拿不到控件树的应用（微信等）——控件树为空时用它替代 find_element。click=true 时找到后立即点击首个匹配中心（找+点一步完成）。插件未安装时本工具会返回安装提示。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"text\": {\"type\": \"string\", \"description\": \"要查找的屏幕文字（默认包含匹配）；传 all 返回全屏文字清单\"},"
            + "      \"regex\": {\"type\": \"boolean\", \"description\": \"text 是否按正则解释，默认 false\"},"
            + "      \"click\": {\"type\": \"boolean\", \"description\": \"true 时找到后立即点击首个匹配中心，省一次 tap 往返\"},"
            + "      \"limit\": {\"type\": \"integer\", \"description\": \"最多返回几个匹配，默认 8\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏）\"}"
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
            + "  \"name\": \"debug_shizuku_apps\","
            + "  \"description\": \"【诊断】直接向 Shizuku 服务端 transact 10001（getApplications，与管理器应用列表相同的查询），返回原始结果或异常，用于诊断管理器应用列表为空的问题。\","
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
            + "      \"maxWidth\": {\"type\": \"integer\", \"minimum\": 0, \"description\": \"附带截图的缩放宽度，默认不缩放\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：整组动作的目标屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏），steps 里也可单独用 display 覆盖\"}"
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
            + "      \"maxWidth\": {\"type\": \"integer\", \"minimum\": 0, \"description\": \"附带截图的缩放宽度，默认不缩放\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：启动到哪块屏（省略=默认目标屏（默认主屏）；virtual=虚拟屏，需要先 virtual_display(action=create)）\"}"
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
            + "  \"description\": \"回放一个已保存的触摸录制：按录制顺序执行其中的 tap / swipe / long_press / wait 动作，可传 repeat 循环回放多次，结束时（默认）截屏返回。适合复现用户手动演示过的操作流程。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"name\": {\"type\": \"string\", \"description\": \"录制名称（recording_list 返回的 name）\"},"
            + "      \"repeat\": {\"type\": \"integer\", \"minimum\": 1, \"maximum\": 100, \"description\": \"可选：循环回放次数，默认 1（最多 100）\"},"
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
            + ","
            + "{"
            + "  \"name\": \"agent_execute_plan\","
            + "  \"description\": \"【Agent Runtime 快速路径·推荐】向手机端提交一份受约束的 ActionPlan（protocol_version 1.0），本地连续执行、逐步前置/后置验证、失败即停并返回真实设备状态供重新规划。支持 display 参数（virtual=虚拟屏：launch_app/tap/swipe/scroll/press_back/input_text/capture_screen/wait_until 可用，前台包名与 OCR 文本条件可用；click_node/find_node 无控件树不可用）。动作白名单：launch_app、click_node、long_click_node、find_node、input_text、scroll、tap、swipe、press_back、wait_until、capture_screen、request_confirmation。每个动作可带 precondition/postcondition(JSON 条件：visible_text/visible_text_contains/text_gone/resource_id/foreground_package/foreground_package_not/focused_edit/all/any)、timeout_ms、retry{max_attempts,backoff_ms}、on_failure(replan/stop/continue)、risk(low/medium/high)。计划建议 5~8 步；高风险动作需 confirmed=true。执行成功时第 4 项工具结果说明如何结束，条件不满足时返回 current_state 帮助你重规划。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"plan\": {"
            + "        \"type\": \"object\","
            + "        \"description\": \"ActionPlan JSON：{protocol_version:'1.0', task_id, plan_id, goal, confirmed?, actions:[{id,type,args,selector?,precondition?,postcondition?,timeout_ms?,retry?,on_failure?,risk?}], completion?}\","
            + "        \"properties\": {"
            + "          \"protocol_version\": {\"type\": \"string\", \"const\": \"1.0\"},"
            + "          \"task_id\": {\"type\": \"string\"},"
            + "          \"plan_id\": {\"type\": \"string\"},"
            + "          \"goal\": {\"type\": \"string\"},"
            + "          \"confirmed\": {\"type\": \"boolean\", \"description\": \"true 表示用户已确认计划中所有 high 风险动作\"},"
            + "          \"actions\": {\"type\": \"array\", \"items\": {\"type\": \"object\"}},"
            + "          \"completion\": {\"type\": \"object\", \"description\": \"整段计划的完成条件（JSON 条件）\"}"
            + "        },"
            + "        \"required\": [\"actions\"]"
            + "      },"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏。省略=App「默认目标屏」设置（默认主屏）；main/0=主屏；virtual=当前虚拟屏；也可传数字 displayId。虚拟屏无控件树：launch_app/tap/swipe/scroll/press_back/input_text/capture_screen/wait_until 可用，click_node/find_node 不可用\"}"
            + "    },"
            + "    \"required\": [\"plan\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_list\","
            + "  \"description\": \"【轨迹库】列出设备端已沉淀的技能/轨迹（SQLite 持久化）。两类来源：taught=显式教入的参数化技能；recorded=计划执行成功后自动录制的原始轨迹。优先查库命中则用 agent_skill_run 本地重放（秒级），未命中才现场规划。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"app_package\": {\"type\": \"string\", \"description\": \"可选，按应用包名过滤（如 com.ss.android.ugc.aweme）\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_save\","
            + "  \"description\": \"【轨迹库】教入/覆盖一条参数化技能。skill 对象：{skill_id(建议 'douyin.动作' 风格), app_package, intent_desc(一句话意图), params:[参数名], steps:[动作模板数组，可含 {param} 占位符，数值占位可放坐标], verify:{终态校验条件}, notes?}。steps 中的动作结构与 agent_execute_plan 的 actions 相同。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill\": {\"type\": \"object\", \"description\": \"技能定义对象\", \"properties\": {"
            + "        \"skill_id\": {\"type\": \"string\"},"
            + "        \"app_package\": {\"type\": \"string\"},"
            + "        \"intent_desc\": {\"type\": \"string\"},"
            + "        \"params\": {\"type\": \"array\", \"items\": {\"type\": \"string\"}},"
            + "        \"steps\": {\"type\": \"array\", \"items\": {\"type\": \"object\"}},"
            + "        \"verify\": {\"type\": \"object\"},"
            + "        \"notes\": {\"type\": \"string\"},"
            + "        \"auto_reset_retry\": {\"type\": \"boolean\", \"description\": \"失败后自动强杀目标应用冷启动重跑一次。仅无副作用技能（搜索/浏览/进主页）设 true；含点赞/发送等有副作用步骤的技能不要开启，避免重复执行\"}"
            + "      }, \"required\": [\"skill_id\", \"steps\"]}"
            + "    },"
            + "    \"required\": [\"skill\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_run\","
            + "  \"description\": \"【轨迹库】执行一条已保存的技能：本地查库 → 参数替换 → 走计划执行公共路径 → 成功/失败回写统计。等价于 agent_execute_plan 但无需重新构造计划，命中即秒级重放。支持 display 参数（virtual=虚拟屏执行，语义同 agent_execute_plan）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill_id\": {\"type\": \"string\"},"
            + "      \"params\": {\"type\": \"object\", \"description\": \"参数值，键对应 steps 中的 {param} 占位符；数值可直接替换为坐标等\"},"
            + "      \"confirmed\": {\"type\": \"boolean\", \"description\": \"技能内含 high 风险动作时需 true\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏。省略=App「默认目标屏」设置（默认主屏）；main/0=主屏；virtual=当前虚拟屏；也可传数字 displayId\"}"
            + "    },"
            + "    \"required\": [\"skill_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_delete\","
            + "  \"description\": \"【轨迹库】删除一条技能/轨迹。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill_id\": {\"type\": \"string\"}"
            + "    },"
            + "    \"required\": [\"skill_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_get_state\","
            + "  \"description\": \"获取当前设备结构化状态快照（Agent 感知层）：前台应用包名、焦点输入框、可见文本列表、状态版本号与动作白名单说明。规划 ActionPlan 前先调用它拿到真实状态，不要臆测页面。可选参数：display 指定目标屏（virtual=虚拟屏：无控件树，前台包名取自 dumpsys，可见文本为截图 OCR，text_source=ocr）；selector 返回匹配控件的详细信息（NEED_MORE_OBSERVATION 时用；虚拟屏不可用）；screenshot=true 附带截图（视觉兜底）；since_version 查询页面是否变化。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏。省略=App「默认目标屏」设置（默认主屏）；main/0=主屏；virtual=当前虚拟屏；也可传数字 displayId\"},"
            + "      \"selector\": {\"type\": \"object\", \"description\": \"可选：按 selector 返回匹配节点详情（text/resource_id/bounds/clickable 等），支持 index 指定第 N 个\"},"
            + "      \"screenshot\": {\"type\": \"boolean\", \"description\": \"可选：true 时附带一张压缩截图（默认 maxWidth 640）\"},"
            + "      \"since_version\": {\"type\": \"integer\", \"description\": \"可选：返回 changed=true/false 表示自该状态版本以来页面内容是否变化\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_verify_condition\","
            + "  \"description\": \"本地验证一个状态条件（不执行任何操作、不调模型）：condition 支持 visible_text / visible_text_contains / text_gone / resource_id / foreground_package / foreground_package_not / focused_edit / all / any。用于确认上一步操作是否真的生效。支持 display 参数（virtual=虚拟屏：可用 visible_text/foreground_package，文本来自 OCR；resource_id/focused_edit 不可用）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"condition\": {\"type\": \"object\", \"description\": \"JSON 条件，如 {visible_text:'张三'} 或 {any:[{visible_text:'发送'},{resource_id:'com.tencent.mm:id/send'}]}\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏。省略=App「默认目标屏」设置（默认主屏）；main/0=主屏；virtual=当前虚拟屏；也可传数字 displayId\"}"
            + "    },"
            + "    \"required\": [\"condition\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_cancel_task\","
            + "  \"description\": \"取消一个正在执行的任务计划（按 task_id）。执行中的 agent_execute_plan 会在当前步完成后尽快停止。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\", \"description\": \"要取消的任务 ID\"}"
            + "    },"
            + "    \"required\": [\"task_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_confirm_task\","
            + "  \"description\": \"应答设备上弹出的风险确认（request_confirmation 动作会暂停计划并弹手机通知）：grant=true 放行该动作，grant=false 拒绝并停止计划。用户也可直接在手机通知上点「确认执行/取消」。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\"},"
            + "      \"action_id\": {\"type\": \"string\", \"description\": \"可省略：省略时应用到该任务所有待确认动作\"},"
            + "      \"grant\": {\"type\": \"boolean\"}"
            + "    },"
            + "    \"required\": [\"task_id\", \"grant\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_task_status\","
            + "  \"description\": \"查询当前正在执行的 Agent 任务：task_id、goal、进行到第几步、当前动作类型；以及是否有等待中的风险确认。\","
            + "  \"inputSchema\": {\"type\": \"object\", \"properties\": {}}"
            + "},"
            + "{"
            + "  \"name\": \"agent_get_trace\","
            + "  \"description\": \"查看最近任务的执行轨迹与分段耗时（capture/action/wait/verify 各环节毫秒数、每步状态与失败原因），用于性能分析与失败定位。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"limit\": {\"type\": \"integer\", \"description\": \"返回最近 N 条轨迹，默认 1，最多 5\"}"
            + "    }"
            + "  }"
            + "}"
            + "]";

    private final Context appContext;
    private final Object toolLock = new Object();
    private final AgentRuntime agentRuntime;

    public McpCore(Context context) {
        this.appContext = context.getApplicationContext();
        this.agentRuntime = new AgentRuntime(this.appContext);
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
            if (name.startsWith("agent_") && !"agent_execute_plan".equals(name)
                    && !"agent_skill_run".equals(name)) {
                // 不进全局工具锁：执行中的计划（等待确认/长等待）需要被并发查询、应答与取消
                if ("agent_cancel_task".equals(name)) {
                    content = toolAgentCancelTask(args);
                } else if ("agent_confirm_task".equals(name)) {
                    content = toolAgentConfirmTask(args);
                } else if ("agent_task_status".equals(name)) {
                    content = toolAgentTaskStatus();
                } else if ("agent_get_trace".equals(name)) {
                    content = toolAgentGetTrace(args);
                } else if ("agent_get_state".equals(name)) {
                    content = toolAgentGetState(args);
                } else if ("agent_verify_condition".equals(name)) {
                    content = toolAgentVerifyCondition(args);
                } else if ("agent_skill_list".equals(name)) {
                    content = toolAgentSkillList(args);
                } else if ("agent_skill_save".equals(name)) {
                    content = toolAgentSkillSave(args);
                } else if ("agent_skill_delete".equals(name)) {
                    content = toolAgentSkillDelete(args);
                } else {
                    throw new ToolFailure("未知工具：" + name);
                }
            } else {
                synchronized (toolLock) {
                    switch (name) {
                    case "screenshot":
                        content = toolScreenshot(args);
                        break;
                    case "virtual_display":
                        content = toolVirtualDisplay(args);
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
                    case "ocr_find":
                        content = toolOcrFind(args);
                        break;
                    case "device_info":
                        content = toolDeviceInfo();
                        break;
                    case "debug_shizuku_apps":
                        content = toolDebugShizukuApps();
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
                    case "agent_execute_plan":
                        content = toolAgentExecutePlan(args);
                        break;
                    case "agent_skill_run":
                        content = toolAgentSkillRun(args);
                        break;
                    default:
                        throw new ToolFailure("未知工具：" + name);
                }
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
        int display = displayIdFromArgs(args);

        Bitmap bitmap = screenshotSync(display);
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
            info.append(display > 0 ? "虚拟屏截图（display " + display + "）：原始尺寸 " : "屏幕截图：原始尺寸 ")
                    .append(origW).append(" × ").append(origH).append(" px，")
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
        int display = displayIdFromArgs(args);
        if (display == 0 && args.optBoolean("highlight", false)) {
            AutomationOverlayService.flashHighlight(x, y);
        }
        guardVirtualIme(display);
        runCommand(inputPrefix(display) + " tap " + x + " " + y, 10);
        return textContent("已点击 (" + x + ", " + y + ")" + displayNote(display));
    }

    private JSONArray toolSwipe(JSONObject args) throws Exception {
        int x1 = requireInt(args, "x1");
        int y1 = requireInt(args, "y1");
        int x2 = requireInt(args, "x2");
        int y2 = requireInt(args, "y2");
        int duration = optIntClamped(args, "duration", Automation.DEFAULT_SWIPE_MS, 50, 5000);
        int display = displayIdFromArgs(args);
        guardVirtualIme(display);
        runCommand(inputPrefix(display) + " swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration, 12);
        return textContent("已滑动 (" + x1 + ", " + y1 + ") → (" + x2 + ", " + y2
                + ")，时长 " + duration + " ms" + displayNote(display));
    }

    private JSONArray toolLongPress(JSONObject args) throws Exception {
        int x = requireInt(args, "x");
        int y = requireInt(args, "y");
        int duration = optIntClamped(args, "duration", 800, 300, 3000);
        int display = displayIdFromArgs(args);
        if (display == 0 && args.optBoolean("highlight", false)) {
            AutomationOverlayService.flashHighlight(x, y);
        }
        guardVirtualIme(display);
        runCommand(inputPrefix(display) + " swipe " + x + " " + y + " " + x + " " + y + " " + duration, 10);
        return textContent("已长按 (" + x + ", " + y + ")，时长 " + duration + " ms" + displayNote(display));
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
        int display = displayIdFromArgs(args);
        guardVirtualIme(display);
        runCommand(inputPrefix(display) + " keyevent " + code, 10);
        return textContent("已发送按键 " + raw + "（keycode " + code + "）" + displayNote(display));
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
        int display = displayIdFromArgs(args);
        boolean ascii = true;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch > 0x7E || (ch < 0x20 && ch != '\t')) {
                ascii = false;
                break;
            }
        }
        String in = inputPrefix(display);
        guardVirtualIme(display);
        if (ascii) {
            // input text 用 %s 表示空格，且只支持 ASCII 字符
            String encoded = text.replace(" ", "%s");
            runCommand(in + " text " + shellQuote(encoded), 15);
            if (submit) {
                runCommand(in + " keyevent 66", 10);
            }
        } else {
            // 非 ASCII（如中文）：写剪贴板 + 粘贴键，不依赖第三方输入法
            // 1) 广播给工具箱内置接收器写入剪贴板；2) KEYCODE_PASTE(279) 粘贴到焦点输入框
            runCommand("am broadcast -n com.shizuku.toolbox/.service.ClipboardSetter --es text "
                    + shellQuote(text), 15);
            runCommand(in + " keyevent 279", 15);
            if (submit) {
                runCommand(in + " keyevent 66", 10);
            }
        }
        String shown = text.length() > 60 ? text.substring(0, 60) + "…" : text;
        return textContent("已输入文本（" + (ascii ? "ASCII" : "剪贴板粘贴") + "）"
                + (submit ? "并回车提交" : "") + "：" + shown + displayNote(display));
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

    private JSONArray toolDebugShizukuApps() {
        StringBuilder sb = new StringBuilder();
        IBinder binder;
        try {
            binder = Shizuku.getBinder();
        } catch (Throwable t) {
            binder = null;
            sb.append("getBinder 异常: ").append(t).append("\n");
        }
        if (binder == null || !binder.pingBinder()) {
            sb.append("Shizuku binder 不可用\n");
            return textContent(sb.toString());
        }
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken("moe.shizuku.server.IShizukuService");
            data.writeInt(-1); // userId=-1 全部用户
            binder.transact(10001, data, reply, 0);
            sb.append("transact 10001 完成\n");
            reply.readException();
            int total = reply.readInt();
            sb.append("total=").append(total).append("\n");
            if (total > 0) {
                int slice = reply.readInt();
                sb.append("slice1=").append(slice).append("\n");
                for (int i = 0; i < slice && i < 40; i++) {
                    PackageInfo pi = reply.readParcelable(PackageInfo.class.getClassLoader());
                    if (pi == null) {
                        sb.append(i).append(": <null>\n");
                        break;
                    }
                    int uid = pi.applicationInfo != null ? pi.applicationInfo.uid : -1;
                    sb.append(i).append(": ").append(pi.packageName).append(" uid=").append(uid).append("\n");
                }
                if (slice < total) {
                    sb.append("(还有 ").append(total - slice).append(" 个在后续 slice,未读)\n");
                }
            }
        } catch (Throwable t) {
            sb.append("异常: ").append(t.getClass().getName())
              .append(": ").append(t.getMessage()).append("\n");
        } finally {
            data.recycle();
            reply.recycle();
        }
        sb.append("myUid=").append(android.os.Process.myUid()).append("\n");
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
        String vd = "";
        try {
            vd = "\n-- virtual display --\n  " + shell().vdStatusSync();
        } catch (Throwable ignored) {
        }
        return textContent((out.isEmpty() ? "（无输出）" : out)
                + disp
                + "\n-- accessibility --\n  无障碍服务: " + a11y
                + vd);
    }

    // ------------------------------------------------------------ Agent Runtime（Planner–Executor–Verifier）

    /** 执行受约束的 ActionPlan：本地连续执行 + 前置/后置验证 + 失败即停 */
    private JSONArray toolAgentExecutePlan(JSONObject args) throws Exception {
        JSONObject planJson = args.optJSONObject("plan");
        if (planJson == null) {
            throw new IllegalArgumentException("缺少参数 plan（ActionPlan JSON 对象，"
                    + "参考 agent_get_state 返回的动作白名单说明）");
        }
        int display = displayIdFromArgs(args);
        return formatPlanResult(executePlanJson(planJson, display));
    }

    /** 计划执行公共路径：解析 → 执行 → 成功自动录制轨迹。agent_execute_plan 与 agent_skill_run 共用 */
    private JSONObject executePlanJson(JSONObject planJson, int display) throws Exception {
        // Shizuku 就绪检查下沉到动作层：request_confirmation / a11y 动作等
        // 不依赖 shell 的计划也能执行；shell 动作执行时自会返回 PERMISSION_DENIED
        AgentModels.ActionPlan plan;
        try {
            plan = AgentModels.parsePlan(planJson);
        } catch (AgentModels.ProtocolException e) {
            throw new IllegalArgumentException("INVALID_PLAN：" + e.getMessage());
        }
        JSONObject out;
        try {
            out = agentRuntime.executePlan(plan, display);
        } catch (Exception e) {
            throw new ToolFailure("计划执行异常：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        // 成功的计划自动录制进轨迹库（source=recorded，供后续提炼为技能）
        if ("SUCCESS".equals(out.optString("final_status"))) {
            try {
                TrajectoryStore.get().recordRun(planJson);
            } catch (Throwable t) {
                Log.w(TAG, "recordRun failed", t);
            }
        }
        return out;
    }

    /** 技能执行：查库 → 参数替换 → 走计划执行公共路径 → 回写统计。参数支持 {param} 占位；数值参数可放坐标 */
    private JSONArray toolAgentSkillRun(JSONObject args) throws Exception {
        String id = args.optString("skill_id", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        TrajectoryStore store = TrajectoryStore.get();
        JSONObject skill = store.getSkillWithSteps(id);
        if (skill == null) {
            throw new ToolFailure("技能不存在：" + id + "（可用 agent_skill_list 查看已有技能，"
                    + "或用 agent_skill_save 教入新技能）");
        }
        JSONArray steps = skill.optJSONArray("steps");
        if (steps == null || steps.length() == 0) {
            throw new ToolFailure("技能 " + id + " 缺少 steps");
        }
        JSONArray actions = TrajectoryStore.applyParams(steps, args.optJSONObject("params"));
        long ts = System.currentTimeMillis();
        int display = displayIdFromArgs(args);
        JSONObject planJson = new JSONObject()
                .put("protocol_version", "1.0")
                .put("task_id", "skill-" + ts)
                .put("plan_id", id.replace('/', '_') + "-r" + ts / 1000)
                .put("goal", skill.optString("intent_desc", id))
                .put("confirmed", args.optBoolean("confirmed", false))
                .put("actions", actions);
        JSONObject out = executePlanJson(planJson, display);
        boolean success = "SUCCESS".equals(out.optString("final_status"));

        // 失败自愈：技能声明 auto_reset_retry 时，强杀目标应用冷启动后自动重跑一次。
        // 典型场景：热启动落在非预期页面（用户主页/搜索残留页），前置等待误判或失败。
        // 仅对无副作用技能启用（教入时声明），避免重复执行点赞等有副作用步骤。
        boolean retried = false;
        if (!success && skill.optBoolean("auto_reset_retry", false)) {
            String appPkg = skill.optString("app_package", "").trim();
            if (!appPkg.isEmpty()) {
                JSONArray stepsRetry = new JSONArray(steps.toString());
                injectForceStop(stepsRetry, appPkg);
                long ts2 = System.currentTimeMillis();
                JSONArray actions2 = TrajectoryStore.applyParams(stepsRetry, args.optJSONObject("params"));
                JSONObject planJson2 = new JSONObject()
                        .put("protocol_version", "1.0")
                        .put("task_id", "skill-" + ts2)
                        .put("plan_id", id.replace('/', '_') + "-r" + ts2 / 1000)
                        .put("goal", skill.optString("intent_desc", id))
                        .put("confirmed", args.optBoolean("confirmed", false))
                        .put("actions", actions2);
                JSONObject out2 = executePlanJson(planJson2, display);
                if ("SUCCESS".equals(out2.optString("final_status"))) {
                    out = out2.put("auto_reset_retry", true);
                    success = true;
                    retried = true;
                }
            }
        }
        store.recordResult(id, success);
        JSONArray content = new JSONArray();
        StringBuilder sb = new StringBuilder();
        sb.append("技能执行 ").append(id)
                .append("：final_status=").append(out.optString("final_status", "?"))
                .append(retried ? "（首次失败后已自动复位重试成功）" : "")
                .append(success ? "（统计 +1 success）" : "（统计 +1 fail）");
        content.put(textObject(sb.toString()));
        JSONArray more = formatPlanResult(out);
        for (int i = 0; i < more.length(); i++) {
            content.put(more.opt(i));
        }
        return content;
    }

    /** 把 steps 中第一个 launch_app 改为强制冷启动（force_stop）；没有 launch_app 则在开头插入一个 */
    private void injectForceStop(JSONArray steps, String appPackage) throws Exception {
        for (int i = 0; i < steps.length(); i++) {
            JSONObject st = steps.optJSONObject(i);
            if (st != null && "launch_app".equals(st.optString("type"))) {
                JSONObject stArgs = st.optJSONObject("args");
                if (stArgs == null) {
                    stArgs = new JSONObject();
                    st.put("args", stArgs);
                }
                stArgs.put("force_stop", true);
                return;
            }
        }
        // 模板没有 launch_app：开头补一个强制冷启动
        try {
            JSONObject launch = new JSONObject()
                    .put("id", "auto_reset_launch")
                    .put("type", "launch_app")
                    .put("args", new JSONObject()
                            .put("package", appPackage)
                            .put("force_stop", true)
                            .put("wait_ms", 4000));
            JSONArray newArr = new JSONArray();
            newArr.put(launch);
            for (int i = 0; i < steps.length(); i++) newArr.put(steps.opt(i));
            for (int i = 0; i < newArr.length(); i++) steps.put(i, newArr.opt(i));
        } catch (Exception ignored) {
        }
    }

    private JSONArray toolAgentSkillList(JSONObject args) throws Exception {
        String app = args == null ? "" : args.optString("app_package", "").trim();
        JSONArray list = TrajectoryStore.get().listSkills(app.isEmpty() ? null : app);
        JSONArray content = new JSONArray();
        if (list.length() == 0) {
            content.put(textObject(app.isEmpty()
                    ? "轨迹库为空。用 agent_skill_save 教入技能，或执行一次 agent_execute_plan 自动录制。"
                    : "轨迹库中没有 " + app + " 的技能。"));
            return content;
        }
        StringBuilder sb = new StringBuilder();
        sb.append("轨迹库共 ").append(list.length()).append(" 条技能：\n");
        for (int i = 0; i < list.length(); i++) {
            JSONObject s = list.optJSONObject(i);
            sb.append(i + 1).append(". ").append(s.optString("skill_id"))
                    .append(" [").append(s.optString("source")).append("]")
                    .append(" 成功").append(s.optInt("success_count", 0))
                    .append("/失败").append(s.optInt("fail_count", 0));
            String intent = s.optString("intent_desc", "");
            if (!intent.isEmpty()) {
                sb.append("  ").append(intent.length() > 40 ? intent.substring(0, 40) + "…" : intent);
            }
            JSONArray ps = s.optJSONArray("params");
            if (ps != null && ps.length() > 0) {
                sb.append("  参数:").append(ps.toString());
            }
            sb.append('\n');
        }
        sb.append("用 agent_skill_run 执行（需 params），agent_skill_save 教入/覆盖。");
        content.put(textObject(sb.toString()));
        return content;
    }

    private JSONArray toolAgentSkillSave(JSONObject args) throws Exception {
        JSONObject skill = args == null ? null : args.optJSONObject("skill");
        if (skill == null) {
            throw new IllegalArgumentException("缺少 skill 对象（{skill_id, steps, ...}）");
        }
        TrajectoryStore.get().upsertSkill(skill);
        JSONArray content = new JSONArray();
        content.put(textObject("技能已保存：" + skill.optString("skill_id")
                + "（" + (skill.optJSONArray("steps") == null ? 0 : skill.optJSONArray("steps").length())
                + " 步，参数 " + (skill.optJSONArray("params") == null ? "[]" : skill.optJSONArray("params").toString())
                + "）。用 agent_skill_run 执行。"));
        return content;
    }

    private JSONArray toolAgentSkillDelete(JSONObject args) throws Exception {
        String id = args == null ? "" : args.optString("skill_id", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        boolean ok = TrajectoryStore.get().deleteSkill(id);
        JSONArray content = new JSONArray();
        content.put(textObject(ok ? "已删除技能：" + id : "技能不存在：" + id));
        return content;
    }

    /** 结果格式化：截图 / 错误 / 待确认 / 重规划提示 → content。executePlanJson 之后调用 */
    private JSONArray formatPlanResult(JSONObject out) throws Exception {
        JSONArray content = new JSONArray();
        // capture_screen 动作产生的截图
        JSONArray images = out.optJSONArray("images");
        if (images != null) {
            for (int i = 0; i < images.length(); i++) {
                String data = images.optString(i, "");
                if (!data.isEmpty()) {
                    content.put(new JSONObject()
                            .put("type", "image")
                            .put("data", data)
                            .put("mimeType", "image/jpeg"));
                }
            }
            out.remove("images");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("计划执行结束：final_status=").append(out.optString("final_status", "?"));
        JSONArray results = out.optJSONArray("results");
        if (results != null) {
            sb.append("，动作结果 ").append(results.length()).append(" 条");
        }
        if (out.has("error")) {
            sb.append("\n失败原因：").append(out.optString("error"));
        }
        if (out.has("pending_confirmations")) {
            sb.append("\n待确认动作：").append(out.optJSONArray("pending_confirmations").toString(2));
            sb.append('\n').append(out.optString("hint", ""));
        }
        if (out.has("replan_hint")) {
            sb.append("\n").append(out.optString("replan_hint"));
            JSONObject cur = out.optJSONObject("current_state");
            if (cur != null) {
                sb.append("\n当前前台=").append(cur.optString("foreground_package", "?"));
                JSONArray vt = cur.optJSONArray("visible_texts");
                if (vt != null) {
                    int n = Math.min(vt.length(), 15);
                    sb.append("\n可见文本：");
                    for (int i = 0; i < n; i++) {
                        if (i > 0) sb.append(" / ");
                        sb.append(vt.optString(i));
                    }
                }
            }
            out.remove("current_state");
            out.remove("replan_hint");
        }
        sb.append("\n完整结果 JSON：\n").append(out.toString(2));
        content.put(textObject(sb.toString()));
        return content;
    }

    /** 感知层：结构化状态快照 + 白名单说明（Planner 规划前必读）；支持 selector 细看 / 截图 / 变更检测 */
    private JSONArray toolAgentGetState(JSONObject args) throws Exception {
        JSONObject empty = args == null ? new JSONObject() : args;
        int display = displayIdFromArgs(empty);
        PerceptionProvider perception = agentRuntime.perception(display);
        ConditionEvaluator evaluator = agentRuntime.evaluator(display);
        Boolean changed = null;
        Long since = empty.has("since_version") ? empty.optLong("since_version", -1) : null;
        if (since != null && since >= 0) {
            changed = perception.changedSince(since);
        }
        PerceptionProvider.Snapshot s = perception.snapshotLight();
        StringBuilder sb = new StringBuilder();
        sb.append("当前设备状态（protocol ").append(AgentModels.PROTOCOL_VERSION);
        if (display > 0) {
            sb.append("，目标屏=虚拟屏 display ").append(display)
                    .append("，无无障碍控件树");
        }
        sb.append("）：\n");
        sb.append(s.describe()).append('\n');
        JSONObject sj = s.toJson();
        if (changed != null) {
            sj.put("changed", changed);
            sj.put("since_version", since);
        }
        sb.append("\nJSON：\n").append(sj.toString(2));

        // NEED_MORE_OBSERVATION：按 selector 返回匹配节点详情
        JSONObject sel = empty.optJSONObject("selector");
        if (sel != null) {
            try {
                AgentModels.Selector selector = AgentModels.parseSelector(sel);
                ConditionEvaluator.FindResult f = evaluator.find(selector);
                try {
                    if (!f.found) {
                        sb.append("\nselector 匹配：未找到（").append(f.detail).append("）");
                    } else {
                        sb.append("\nselector 匹配 ").append(f.candidates.size()).append(" 个节点：\n");
                        for (JSONObject c : f.candidates) {
                            sb.append(c.toString(2)).append('\n');
                        }
                    }
                } finally {
                    f.recycleAll();
                }
            } catch (AgentModels.ProtocolException e) {
                throw new IllegalArgumentException("selector 不合法：" + e.getMessage());
            }
        }

        // 视觉兜底：按需截图（主屏走 screencap，虚拟屏走宿主 ImageReader 帧）
        JSONArray content = new JSONArray();
        if (empty.optBoolean("screenshot", false)) {
            int quality = Math.max(1, Math.min(100, empty.optInt("quality", 55)));
            int maxWidth = Math.max(0, Math.min(10000, empty.optInt("maxWidth", 640)));
            try {
                Bitmap b = screenshotSync(display);
                Bitmap out = b;
                try {
                    if (maxWidth > 0 && b.getWidth() > maxWidth) {
                        int h = Math.max(1, Math.round(b.getHeight() * (maxWidth / (float) b.getWidth())));
                        out = Bitmap.createScaledBitmap(b, maxWidth, h, true);
                    }
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(256 * 1024);
                    out.compress(Bitmap.CompressFormat.JPEG, quality, bos);
                    content.put(new JSONObject()
                            .put("type", "image")
                            .put("data", Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP))
                            .put("mimeType", "image/jpeg"));
                } finally {
                    if (out != b) out.recycle();
                    b.recycle();
                }
            } catch (Exception e) {
                sb.append("\n截图失败：").append(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        }

        sb.append("\n").append(PlanValidator.describeWhitelist());
        sb.append("\n条件字段：visible_text / visible_text_contains / text_gone / resource_id / ");
        sb.append("foreground_package / foreground_package_not / focused_edit / all / any\n");
        sb.append("建议：规划 5~8 步短计划，用 agent_execute_plan 提交；");
        sb.append("执行失败会返回 current_state，基于它重新规划。");
        content.put(textObject(sb.toString()));
        return content;
    }

    /** 应答设备侧风险确认 */
    private JSONArray toolAgentConfirmTask(JSONObject args) throws Exception {
        String taskId = args.optString("task_id", "").trim();
        boolean grant = args.optBoolean("grant", false);
        String actionId = args.optString("action_id", "").trim();
        if (taskId.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 task_id");
        }
        boolean ok = actionId.isEmpty()
                ? com.shizuku.toolbox.agent.AgentConfirmation.respond(taskId, null, grant)
                : com.shizuku.toolbox.agent.AgentConfirmation.respond(taskId, actionId, grant);
        return textContent(ok
                ? ("已向任务 " + taskId + (actionId.isEmpty() ? "" : " 动作 " + actionId)
                + (grant ? " 放行确认" : " 传达取消确认"))
                : ("任务 " + taskId + " 当前没有等待中的确认请求"));
    }

    /** 当前运行任务状态 */
    private JSONArray toolAgentTaskStatus() throws Exception {
        JSONObject running = AgentRuntime.runningTask();
        JSONObject pending = com.shizuku.toolbox.agent.AgentConfirmation.pendingList();
        StringBuilder sb = new StringBuilder();
        if (running.length() == 0) {
            sb.append("当前没有正在执行的 Agent 任务。");
        } else {
            sb.append("正在执行：task_id=").append(running.optString("task_id"))
                    .append(" goal=").append(running.optString("goal"))
                    .append(" 第 ").append(running.optInt("step_index", 0)).append('/')
                    .append(running.optInt("total_steps", 0)).append(" 步")
                    .append(" 当前动作=").append(running.optString("current_type", ""));
        }
        if (pending.length() > 0) {
            sb.append("\n等待风险确认：\n").append(pending.toString(2));
            sb.append("\n用 agent_confirm_task（grant=true/false）应答，或让用户在手机通知上点按钮。");
        }
        return textContent(sb.toString());
    }

    /** 本地条件验证：确认上一步操作是否真的生效 */
    private JSONArray toolAgentVerifyCondition(JSONObject args) throws Exception {
        JSONObject cond = args.optJSONObject("condition");
        if (cond == null) {
            throw new IllegalArgumentException("缺少参数 condition（JSON 条件对象）");
        }
        AgentModels.Condition c;
        try {
            c = AgentModels.parseCondition(cond);
        } catch (AgentModels.ProtocolException e) {
            throw new IllegalArgumentException("条件不合法：" + e.getMessage());
        }
        int display = displayIdFromArgs(args);
        Verifier.VerifyResult r = agentRuntime.verifier(display).verifyNow(c);
        return textContent((r.success ? "条件满足" : "条件不满足")
                + (display > 0 ? "（虚拟屏 display " + display + "）" : "")
                + (r.detail == null || r.detail.isEmpty() ? "" : "：" + r.detail)
                + "（求值耗时 " + r.waitedMs + "ms）");
    }

    /** 取消任务：不持工具锁，可在计划执行中被调用 */
    private JSONArray toolAgentCancelTask(JSONObject args) {
        String taskId = args.optString("task_id", "").trim();
        if (taskId.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 task_id");
        }
        boolean ok = agentRuntime.requestCancel(taskId);
        return textContent(ok
                ? "已请求取消任务 " + taskId + "（执行中的计划会在当前步结束后停止）"
                : "任务 " + taskId + " 当前未在执行（可能已完成或已取消）");
    }

    /** 执行轨迹与分段耗时 */
    private JSONArray toolAgentGetTrace(JSONObject args) throws Exception {
        int limit = Math.max(1, Math.min(5, args.optInt("limit", 1)));
        JSONArray traces = TraceRecorder.recentTraces(limit);
        if (traces.length() == 0) {
            return textContent("还没有任务轨迹。先执行一次 agent_execute_plan。");
        }
        StringBuilder sb = new StringBuilder("最近 ").append(traces.length()).append(" 条任务轨迹：\n");
        sb.append(traces.toString(2));
        return textContent(sb.toString());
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

    /**
     * 【OCR 定位】截屏 → ML Kit 全屏识别 → 按关键词返回文字块坐标。
     * 适用无控件树的应用（微信等 a11y 拿不到节点的场景）。
     * click=true 时直接点击首个匹配中心（等价 find + tap 一步完成）。
     */
    private JSONArray toolOcrFind(JSONObject args) throws Exception {
        requireReady();
        String text = args.optString("text", "").trim();
        boolean regex = args.optBoolean("regex", false);
        boolean click = args.optBoolean("click", false);
        if (text.isEmpty() && !args.optBoolean("all", false)) {
            throw new IllegalArgumentException("缺少参数 text（要查找的屏幕文字；text=all 或 all=true 返回全屏文字清单）");
        }
        int maxResults = Math.max(1, Math.min(30, args.optInt("limit", 8)));
        int display = displayIdFromArgs(args);
        long t0 = System.currentTimeMillis();

        Bitmap bmp = screenshotSync(display);
        JSONArray lines;
        try {
            lines = OcrHelper.recognize(appContext, bmp);
        } finally {
            bmp.recycle();
        }
        long ocrMs = System.currentTimeMillis() - t0;

        java.util.regex.Pattern pattern;
        boolean findAll = text.equalsIgnoreCase("all") || args.optBoolean("all", false);
        if (findAll) {
            pattern = null;
        } else if (regex) {
            pattern = java.util.regex.Pattern.compile(text);
        } else {
            pattern = java.util.regex.Pattern.compile(java.util.regex.Pattern.quote(text));
        }

        JSONArray matches = new JSONArray();
        String firstText = null;
        int[] first = null;
        for (int i = 0; i < lines.length() && matches.length() < maxResults; i++) {
            JSONObject o = lines.optJSONObject(i);
            if (o == null) continue;
            String t = o.optString("text", "");
            if (pattern != null && !pattern.matcher(t).find()) continue;
            if (matches.length() == 0) {
                firstText = t;
                first = new int[]{o.optInt("center_x"), o.optInt("center_y")};
            }
            matches.put(o);
        }

        JSONObject out = new JSONObject()
                .put("query", findAll ? "all" : text)
                .put("ocr_ms", ocrMs)
                .put("total_lines", lines.length())
                .put("matches", matches);

        if (click) {
            if (first == null) {
                out.put("clicked", false).put("error", "未找到匹配「" + text + "」的文字，未点击");
            } else {
                // runCommand 失败会抛异常中断本调用，能走到这里说明 tap 已成功执行
                guardVirtualIme(display);
                runCommand(inputPrefix(display) + " tap " + first[0] + " " + first[1], 10);
                out.put("clicked", true)
                        .put("clicked_at", new JSONArray().put(first[0]).put(first[1]))
                        .put("clicked_text", firstText);
            }
        }

        StringBuilder sb = new StringBuilder();
        if (display > 0) {
            sb.append("虚拟屏（display ").append(display).append("）· ");
        }
        sb.append("OCR 识别 ").append(lines.length()).append(" 行（").append(ocrMs).append("ms）");
        if (findAll) {
            sb.append("，全屏文字清单：\n");
            for (int i = 0; i < Math.min(lines.length(), 50); i++) {
                JSONObject o = lines.optJSONObject(i);
                sb.append('[').append(o.optInt("center_x")).append(',').append(o.optInt("center_y"))
                        .append("] ").append(o.optString("text")).append('\n');
            }
        } else if (matches.length() == 0) {
            sb.append("，未找到匹配「").append(text).append("」。\n可用文字（前 30 行）：\n");
            for (int i = 0; i < Math.min(lines.length(), 30); i++) {
                JSONObject o = lines.optJSONObject(i);
                sb.append('[').append(o.optInt("center_x")).append(',').append(o.optInt("center_y"))
                        .append("] ").append(o.optString("text")).append('\n');
            }
        } else {
            sb.append("，匹配 ").append(matches.length()).append(" 项");
            if (first != null) {
                sb.append("，首个「").append(firstText).append("」中心 (").append(first[0]).append(',').append(first[1]).append(')');
            }
            if (click) {
                sb.append(out.optBoolean("clicked", false)
                        ? "，已点击 ✓"
                        : "，点击失败：" + out.optString("error"));
            }
        }
        JSONArray content = new JSONArray();
        content.put(textContent(sb.toString()));
        content.put(new JSONObject().put("type", "text")
                .put("text", "JSON：" + out.toString()));
        return content;
    }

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
        int actionDisplay = displayIdFromArgs(args);
        StringBuilder log = new StringBuilder();
        for (int i = 0; i < steps.length(); i++) {
            JSONObject s = steps.optJSONObject(i);
            if (s == null) {
                throw new IllegalArgumentException("steps[" + i + "] 必须是对象");
            }
            String type = s.optString("type", "").trim().toLowerCase(Locale.US);
            int stepDisplay = s.has("display") ? displayIdFromArgs(s) : actionDisplay;
            String in = inputPrefix(stepDisplay);
            switch (type) {
                case "tap": {
                    int x = requireInt(s, "x");
                    int y = requireInt(s, "y");
                    guardVirtualIme(stepDisplay);
                    runCommand(in + " tap " + x + " " + y, 10);
                    log.append("tap(").append(x).append(",").append(y).append(")");
                    break;
                }
                case "swipe": {
                    int x1 = requireInt(s, "x1");
                    int y1 = requireInt(s, "y1");
                    int x2 = requireInt(s, "x2");
                    int y2 = requireInt(s, "y2");
                    int duration = optIntClamped(s, "duration", Automation.DEFAULT_SWIPE_MS, 50, 5000);
                    guardVirtualIme(stepDisplay);
                    runCommand(in + " swipe " + x1 + " " + y1 + " " + x2 + " " + y2 + " " + duration, 12);
                    log.append("swipe(").append(x1).append(",").append(y1).append("→")
                            .append(x2).append(",").append(y2).append(",").append(duration).append("ms)");
                    break;
                }
                case "long_press": {
                    int x = requireInt(s, "x");
                    int y = requireInt(s, "y");
                    int duration = optIntClamped(s, "duration", 800, 300, 3000);
                    guardVirtualIme(stepDisplay);
                    runCommand(in + " swipe " + x + " " + y + " " + x + " " + y + " " + duration, 10);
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
                    guardVirtualIme(stepDisplay);
                    runCommand(in + " keyevent " + code, 10);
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
                    guardVirtualIme(stepDisplay);
                    runCommand(in + " text " + shellQuote(text.replace(" ", "%s")), 15);
                    if (submit) {
                        runCommand(in + " keyevent 66", 10);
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
            if (actionDisplay > 0) {
                shotArgs.put("display", String.valueOf(actionDisplay));
            }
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
        text.append("已按顺序执行 ").append(steps.length()).append(" 步").append(displayNote(actionDisplay))
                .append("：").append(log).append("\n");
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
        int display = displayIdFromArgs(args);
        String out;
        if (display > 0) {
            String comp = resolveLauncherComponent(pkg);
            out = runCommand("am start --display " + display + " -n " + comp + " -f 0x10200000", 15);
            if (out.contains("Error") || out.contains("Exception")) {
                throw new ToolFailure("无法启动 " + pkg + " 到虚拟屏（display " + display + "）："
                        + clip(out.replace('\n', ' '), 200));
            }
        } else {
            out = runCommand("monkey -p " + pkg + " -c android.intent.category.LAUNCHER 1", 12);
            if (out.contains("No activities found") || out.contains("monkey aborted")) {
                throw new ToolFailure("无法启动 " + pkg + "：没有可用的入口 Activity（" + clip(out.replace('\n', ' '), 160) + "）");
            }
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
            if (display > 0) {
                shotArgs.put("display", String.valueOf(display));
            }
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
                .append("，等待 ").append(waitMs).append(" ms").append(displayNote(display));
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
        int repeat = Math.max(1, Math.min(args.optInt("repeat", 1), 100));
        JSONArray content = null;
        for (int r = 0; r < repeat; r++) {
            JSONObject playArgs = new JSONObject();
            playArgs.put("steps", steps);
            // 中间轮次不截图，最后一轮按参数决定是否截屏
            playArgs.put("screenshot", r == repeat - 1 && args.optBoolean("screenshot", true));
            if (args.has("maxWidth")) {
                playArgs.put("maxWidth", args.optInt("maxWidth", 0));
            }
            content = toolActions(playArgs);
        }
        if (content == null) {
            content = textContent("回放「" + name + "」未执行");
        }
        for (int i = 0; i < content.length(); i++) {
            JSONObject item = content.optJSONObject(i);
            if (item != null && "text".equals(item.optString("type"))) {
                content.put(i, textObject("回放「" + name + "」"
                        + (repeat > 1 ? " × " + repeat + " 次" : "")
                        + "\n" + item.optString("text", "")));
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
        return screenshotSync(0);
    }

    /** 按屏截图：display=0 主屏（screencap 通道）；display>0 虚拟屏（UserService 的 ImageReader 帧） */
    private Bitmap screenshotSync(int display) throws Exception {
        if (display > 0) {
            Bitmap vd;
            try {
                vd = shell().vdScreenshotSync();
            } catch (Exception e) {
                throw new ToolFailure("虚拟屏截屏失败：" + e.getMessage());
            }
            if (vd == null) {
                throw new ToolFailure("虚拟屏暂无画面（虚拟屏未创建或还没有出帧，确认已 virtual_display(action=create)）");
            }
            return vd;
        }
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

    // ------------------------------------------------------------ 虚拟屏（离屏）工具与参数解析

    /**
     * 解析 display 参数：缺省 = App「默认目标屏」设置（默认主屏；设为虚拟屏且虚拟屏运行中才生效，
     * 虚拟屏未开启自动回落主屏）；"" / "main" / "0" = 主屏；"virtual"（或 vd）= 当前虚拟屏的 displayId；
     * 纯数字 = 指定 displayId。
     */
    private int displayIdFromArgs(JSONObject args) throws Exception {
        if (args == null || !args.has("display") || args.isNull("display")) {
            if (McpConfig.isDefaultVirtualDisplay(appContext)) {
                try {
                    JSONObject st = new JSONObject(shell().vdStatusSync());
                    if (st.optBoolean("active", false) && st.optInt("displayId", -1) > 0) {
                        return st.optInt("displayId");
                    }
                } catch (Throwable ignored) {
                }
            }
            return 0;
        }
        Object raw = args.opt("display");
        if (raw instanceof Number) {
            return ((Number) raw).intValue();
        }
        String s = String.valueOf(raw).trim().toLowerCase(Locale.US);
        if (s.isEmpty() || "main".equals(s) || "0".equals(s)) {
            return 0;
        }
        if ("default".equals(s)) {
            if (McpConfig.isDefaultVirtualDisplay(appContext)) {
                try {
                    JSONObject st = new JSONObject(shell().vdStatusSync());
                    if (st.optBoolean("active", false) && st.optInt("displayId", -1) > 0) {
                        return st.optInt("displayId");
                    }
                } catch (Throwable ignored) {
                }
            }
            return 0;
        }
        if ("virtual".equals(s) || "vd".equals(s) || "auto".equals(s)) {
            JSONObject st;
            try {
                st = new JSONObject(shell().vdStatusSync());
            } catch (Exception e) {
                throw new ToolFailure("虚拟屏状态查询失败：" + e.getMessage());
            }
            if (!st.optBoolean("active", false) || st.optInt("displayId", -1) <= 0) {
                throw new ToolFailure("虚拟屏未创建：先调用 virtual_display(action=create)");
            }
            return st.optInt("displayId");
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("display 只能是 \"main\"、\"virtual\" 或数字 displayId");
        }
    }

    /** input 命令的按屏前缀：主屏原样，其它屏加 -d */
    private static String inputPrefix(int display) {
        return display > 0 ? "input -d " + display : "input";
    }

    /** 目标是虚拟屏时：注入前临时屏蔽主屏输入法，避免键盘弹到主屏（空闲后自动恢复） */
    private void guardVirtualIme(int display) {
        if (display > 0) {
            try {
                ImeGuard.hold(appContext);
            } catch (Throwable ignored) {
            }
        }
    }

    private static String displayNote(int display) {
        return display > 0 ? "（虚拟屏 display " + display + "）" : "";
    }

    private JSONArray toolVirtualDisplay(JSONObject args) throws Exception {
        String action = args.optString("action", "status").toLowerCase(Locale.US).trim();
        if (action.isEmpty()) {
            action = "status";
        }
        requireReady();
        switch (action) {
            case "create": {
                int[] metrics = mainScreenMetrics();
                int width = optIntClamped(args, "width", metrics[0], 200, 4096);
                int height = optIntClamped(args, "height", metrics[1], 200, 4096);
                int dpi = optIntClamped(args, "dpi", metrics[2], 72, 1000);
                String resp;
                try {
                    resp = shell().vdCreateSync(width, height, dpi);
                } catch (Exception e) {
                    throw new ToolFailure("创建虚拟屏失败：" + e.getMessage());
                }
                JSONObject j;
                try {
                    j = new JSONObject(resp);
                } catch (Exception e) {
                    throw new ToolFailure("创建虚拟屏返回异常：" + clip(resp, 200));
                }
                if (!j.optBoolean("ok", false)) {
                    throw new ToolFailure("创建虚拟屏失败：" + j.optString("error", clip(resp, 200)));
                }
                int displayId = j.optInt("displayId");
                Thread.sleep(300);
                return textContent("虚拟屏已创建（离屏运行，不占用主屏）：displayId=" + displayId
                        + "，分辨率 " + width + "×" + height + "，DPI " + dpi + "\n"
                        + "接下来：open_app/screenshot/ocr_find/tap/swipe/long_press/key/text_input/actions 传 display=\"virtual\" 即只作用于虚拟屏；"
                        + "虚拟屏内没有无障碍控件树，定位文字用 ocr_find；用完 virtual_display(action=destroy) 释放。");
            }
            case "status": {
                String st;
                try {
                    st = shell().vdStatusSync();
                } catch (Exception e) {
                    throw new ToolFailure("虚拟屏状态查询失败：" + e.getMessage());
                }
                return textContent("虚拟屏状态：" + st);
            }
            case "destroy": {
                try {
                    shell().vdDestroySync();
                } catch (Exception e) {
                    throw new ToolFailure("销毁虚拟屏失败：" + e.getMessage());
                }
                try {
                    ImeGuard.release(appContext);
                } catch (Throwable ignored) {
                }
                return textContent("虚拟屏已销毁");
            }
            default:
                throw new IllegalArgumentException("action 只能是 create / status / destroy");
        }
    }

    /** 读取主屏物理分辨率与密度（虚拟屏默认取同规格，避免 App 察觉屏幕参数不一致） */
    private int[] mainScreenMetrics() {
        int w = 1080, h = 2400, dpi = 440;
        try {
            String out = runCommand("wm size; wm density", 10);
            java.util.regex.Matcher ms = java.util.regex.Pattern
                    .compile("(?:Physical|Override) size:\\s*(\\d+)x(\\d+)").matcher(out);
            while (ms.find()) {
                w = Integer.parseInt(ms.group(1));
                h = Integer.parseInt(ms.group(2));
            }
            java.util.regex.Matcher md = java.util.regex.Pattern
                    .compile("(?:Physical|Override) density:\\s*(\\d+)").matcher(out);
            while (md.find()) {
                dpi = Integer.parseInt(md.group(1));
            }
        } catch (Throwable ignored) {
        }
        return new int[]{w, h, dpi};
    }

    /** 解析应用启动入口组件（pkg/Activity），用于 am start --display */
    private String resolveLauncherComponent(String pkg) throws Exception {
        String out = runCommand("cmd package resolve-activity --brief -a android.intent.action.MAIN "
                + "-c android.intent.category.LAUNCHER " + pkg, 12);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([A-Za-z0-9._]+/[A-Za-z0-9._$]+)").matcher(out);
        String comp = null;
        while (m.find()) {
            comp = m.group(1);
        }
        if (comp == null) {
            throw new ToolFailure("找不到应用入口 Activity：" + pkg + "（" + clip(out.replace('\n', ' '), 160) + "）");
        }
        return comp;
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
