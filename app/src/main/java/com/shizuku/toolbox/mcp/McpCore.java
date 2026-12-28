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
import com.shizuku.toolbox.agent.ActionGrants;
import com.shizuku.toolbox.agent.AgentModels;
import com.shizuku.toolbox.agent.AgentPolicy;
import com.shizuku.toolbox.agent.AppGuard;
import com.shizuku.toolbox.agent.AgentRuntime;
import com.shizuku.toolbox.agent.AuditLog;
import com.shizuku.toolbox.agent.CallerContext;
import com.shizuku.toolbox.agent.RiskPolicy;
import com.shizuku.toolbox.agent.RuntimeMetrics;
import com.shizuku.toolbox.agent.AgentConfirmation;
import com.shizuku.toolbox.agent.ConditionEvaluator;
import com.shizuku.toolbox.agent.PerceptionProvider;
import com.shizuku.toolbox.agent.PlanApproval;
import com.shizuku.toolbox.agent.PlanValidator;
import com.shizuku.toolbox.agent.ScreenOcr;
import com.shizuku.toolbox.agent.TraceRecorder;
import com.shizuku.toolbox.agent.TrajectoryStore;
import com.shizuku.toolbox.agent.Verifier;
import com.shizuku.toolbox.agent.VoiceInputSwitcher;
import com.shizuku.toolbox.agent.skill.SkillInputSchema;
import com.shizuku.toolbox.agent.skill.SkillManifest;
import com.shizuku.toolbox.agent.skill.SkillPackage;
import com.shizuku.toolbox.agent.skill.SkillRegistry;
import com.shizuku.toolbox.agent.skill.SkillRuntimePolicy;
import com.shizuku.toolbox.agent.skill.SkillValidationException;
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
import java.util.ArrayList;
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
                    + "② 未命中先用 agent_get_state 获取真实设备状态（前台应用、可见文本、state_version、state_hash、动作白名单；可传 selector 细看节点、screenshot=true 拿截图、since_version 查变更）；"
                    + "③ 基于状态用 agent_execute_plan 提交一份 5~8 步的 ActionPlan（protocol_version 1.0）：必须带 based_on_state_version（取自 agent_get_state 的 state_version，可选 based_on_state_hash），"
                    + "每个动作带 timeout_ms 与 postcondition；手机端本地连续执行并逐步验证，条件不满足自动停止并返回 current_state 供你重新规划；状态已变化时返回 STALE_PLAN（不执行任何动作；state_version 只跟页面结构/稳定文本走，点赞数、时间、弹幕、按钮选中态、轮播文案等动态内容不会让它过期）；"
                    + "③ 用 wait_until(condition) 等待页面加载，不要固定 sleep；优先用 click_node(selector) 操作控件，tap 坐标只作视觉兜底；"
                    + "④ 用 agent_verify_condition 或计划 completion 确认任务真的完成；"
                    + "⑤ 风险确认由设备端 RiskPolicy 独立判定（发送/删除/支付/转账/发布/授权/敏感输入/回车提交等判为 high；模型 risk 字段只是提示，不能降级，模型自报 high 会升级为 high；通用 click_node/tap/swipe 至少 medium）；"
                    + "返回 NEED_CONFIRMATION 时设备端已自动在手机弹出确认卡片/通知：向用户逐条展示 pending_confirmations 的 action_summary 并请用户在手机确认卡片/通知上点『允许一次』（远程工具不能签发授权或放行，agent_confirm_action 已废弃）；"
                    + "用户允许后原样重发同一计划（相同 task_id 与 plan_id），设备端校验并一次性消费该动作的授权（绑定动作摘要、默认 120 秒有效、单次消费）。一个动作的确认不能授权整份计划或其他动作；plan.confirmed 不能单独放行。"
                    + "计划内也可放 request_confirmation 动作让手机弹通知等用户点确认（agent_task_status / agent_get_pending_confirmation 可查进度，agent_cancel_confirmation 可取消；远程不能代答放行）。"
                    + "设备本机可用 agent_policy_whitelist 为指定应用包名配置信任白名单（仅本机持久化配置，计划与模型不能自声明；按「包名+应用签名」绑定，应用重装/换签自动失效）："
                    + "白名单应用在前台时仅豁免中低风险动作的逐动作确认（原风险等级仍保留并在结果/审计中标记 whitelisted=true、trust_level=L1），发送/删除/支付/输入密码等高风险或有副作用动作永不豁免（matched_rule=high_risk_never_exempt）；受信任调用方（trust_level=L2）同样只豁免中低风险动作（add/remove/clear 仅主令牌或受信任调用方令牌可执行，未受信任调用方只能 list）；"
                    + "request_confirmation 确认门、STALE_PLAN、DEVICE_BUSY、防重放与技能安全校验不受白名单影响。"
                    + "应用级护栏（agent_app_guard）：系统设置/权限管理与支付金融类应用默认 user_only（不自动代操作），"
                    + "计划命中时返回 NEEDS_USER（needs_user/handoff_hint）交还用户手动完成，不要绕过（如改用坐标点按）；"
                    + "也可按包名设 confirm（该应用前台时操作类动作强制逐动作确认，不受白名单/受信任令牌豁免）或 allow。"
                    + "动作效果核实：主屏无障碍可用时动作返回成功后会核实效果（输入框回读/窗口变化），结果带 effect_status（confirmed/uncertain）；"
                    + "uncertain 表示已派发但未核实到变化，会列入 uncertain_actions 且不自动重试——必须先 agent_get_state 核实，不要直接重放（防重复发送/支付）。"
                    + "计划动作可带 optional=true（目标缺失或候选无法消歧时记为 SKIPPED 继续后续动作）；条件支持 text_equals（输入框/可见文本完全一致，适合确认输入回读）。"
                    + "计划成功自动录制的 recorded 轨迹即技能草稿（review_state=draft）：请向用户展示并询问是否收下——收下用 agent_skill_adopt(draft_id, action=accept)（可带改写后的 intent_desc/skill_id），用户不要则用 agent_skill_adopt(draft_id, action=discard) 丢弃；未征得用户同意不要自动转正。"
                    + "另外 MCP 连接按访问令牌区分调用方：App「设置」页可创建多个「调用方令牌」（如模型A、模型B）并分别设置信任开关；"
                    + "主访问令牌（默认令牌）默认按受信任处理（App「设置」页「信任默认令牌」开关，默认开启）："
                    + "受信任调用方（受信任令牌 / 默认信任的主令牌）的计划内动作与直接动作工具免逐动作确认（动作结果/审计标记 trusted_caller=true、caller=名称）；"
                    + "若关闭「信任默认令牌」或使用未受信任令牌/未鉴权调用方，则 fail-closed：计划内除 low（只读/launch_app/press_back）外的动作（含 tap/swipe/scroll/click_node/input_text 等 medium 动作）都返回 NEED_CONFIRMATION 需逐动作确认；"
                    + "直接动作工具（tap/swipe/long_press/key/text_input/actions/ocr_find(click=true)/recording_play/recording_delete）也会在手机弹出确认卡片/通知阻塞等待用户点「确认执行」（45 秒超时拦截），"
                    + "取消/超时返回“安全拦截”错误且不执行；远程 MCP 工具不能放行任何确认或签发动作授权（agent_confirm_task 只能取消，grant=true 会被拒绝；agent_confirm_action 已废弃），"
                    + "调用方令牌、信任白名单、应用白名单与原文保存授权只能在本机 App「设置」页由真实用户配置，模型无法创建或自我提权；remember / remember_ms / ttl_ms / save_input_text 等 MCP 参数不能创建或扩大信任/授权。"
                    + "同一屏幕（display）同一时刻只允许一个任务执行，第二个会返回 DEVICE_BUSY（running_task_id 为占用者）；主屏与虚拟屏按 displayId 隔离。"
                    + "同一 task_id 全局唯一（并发/重复使用同一 task_id 会返回 TASK_ALREADY_RUNNING）；执行中前台应用与计划预期不一致会停止剩余动作并返回 REPLAN_REQUIRED。"
                    + "注意：同一份计划（task_id+plan_id+动作序列）不能重复提交，防重放保护会拒绝；重试请换新 plan_id。"
                    + "【可靠性铁律】① 打开应用后必须先 wait_until 该页面的特征文本再操作，绝不假设已落在目标页（热启动常停留在上次页面，可用 launch_app 的 force_stop=true 强制冷启动获得确定状态）；"
                    + "② 技能/计划失败时严禁直接报告放弃：返回体自带 current_state（真实前台与可见文本），必须基于它重新规划续作，一次失败不等于任务失败；"
                    + "③ 声明 auto_reset_retry 的技能失败后会自动强杀应用冷启动重跑；但含发送/删除/支付/发布等副作用动作的技能不会自动重放，必须逐动作确认。"
                    + "④ 轨迹库：recorded 轨迹默认脱敏（input_text 原文替换为 {text} 占位符，不落库；保留 7 天，超出自动清理）；"
                    + "审计 / 轨迹 / Trace / goal 一律脱敏不保留原文（短文本也不留原文）；保存输入原文必须由用户在手机端设备授权（带范围与期限），save_input_text=true 只是请求、不构成授权；"
                    + "agent_skill_run 重放前会校验参数完整性、页面前置条件（precondition）与所属应用，不匹配返回 SKILL_PRECONDITION_FAILED；"
                    + "连续失败过多会熔断（SKILL_CIRCUIT_OPEN），重放次数超限返回 SKILL_REPLAY_LIMIT；用 agent_skill_cleanup 清理过期 recorded 轨迹，agent_metrics 查看端到端指标。"
                    + "Skill 标准 v1 技能包（v1.29，source=package）：标准包=manifest.json（id/semver/risk/permissions/min_runtime_version）+ input.schema.json（参数 Schema）+ workflow.json（动作模板+前置/后置条件+fallback）+ verifier.json + skill.md，版本隔离并存、声明式最小权限（ui.launch/ui.automation/ui.gesture/ui.input/ui.navigation/ui.capture）；"
                    + "agent_skill_package_list 查看已安装技能包，agent_skill_package_validate 只校验不落盘（返回权限清单/风险/步骤/参数/警告），安装第三方技能包前必须先 validate 并把权限与风险展示给用户、征得同意后再 agent_skill_package_install（activate=false 仅并存不切换，allow_downgrade=true 仅用户明确要求回退时使用）；"
                    + "技能包同样用 agent_skill_run 执行：带 input_schema 时按 Schema 校验参数并自动补默认值（未知参数/缺参/类型或范围不符返回 SKILL_PRECONDITION_FAILED），执行仍走 public 计划路径，逐动作 RiskPolicy/设备端确认/AppGuard/状态版本校验一个都不能绕过；"
                    + "agent_skill_package_activate 切换生效版本，agent_skill_package_export 导出标准包，agent_skill_package_uninstall 卸载（可按版本或整包）。"
                    + "Skill Runtime（v1.30）执行期语义：workflow.timeout_ms 作为技能总超时上限在运行时强制执行（覆盖计划执行/自动复位重试/终态校验，超时 final_status=TOTAL_TIMEOUT、timeout_kind=total_timeout，不自动重试）；"
                    + "verifier.json 在执行成功后自动做终态校验（占位符用实际参数替换；不通过 final_status=SKILL_VERIFIER_FAILED，结果带 verifier_ok/verifier_detail/replan_hint，并计入失败统计）；"
                    + "fallback.on_failure=replan（默认）失败返回 replan_required=true 与技能级 replan_hint 供重新规划；=abort 返回 aborted=true、replan_required=false、禁用 auto_reset_retry 并停止自动重规划，需由用户确认后重新发起。"
                    + "备用路径：单步调试可用 tap / swipe / screenshot / find_element / ui_dump；连续原子动作可用 actions；"
                    + "微信等屏蔽无障碍、控件树为空的应用（agent_get_state 返回 node_count=1 / a11y_tree_empty=true / text_source=ocr）：这只说明控件树不可读，不代表页面空白或任务失败，严禁因此停止或放弃任务；"
                    + "平台已做 OCR 自动兜底（依赖独立 OCR 插件 App ShizukuOCR）：agent_get_state 自动用屏幕 OCR 填充 visible_texts 与 visible_items（含 center_x/center_y，可直接 tap），ui_dump 返回 OCR 文字坐标清单，find_element 自动改用 OCR 匹配；"
                    + "Agent 计划里用 tap 坐标 + visible_text 条件（不要用 click_node/find_node/resource_id，它们会因控件树为空失败并提示改用 OCR）；单步调试用 ocr_find(text=..., click=true) 一步找+点，用 text_input 注入文字。"
                    + "微信等应用聊天输入栏可能停留在语音输入模式（底部是「按住 说话」按钮）：该模式点输入框不弹键盘、直接输入也不会生效；"
                    + "text_input / input_text 会在输入前自动识别并点击左侧键盘切换按钮、聚焦输入框后再输入（返回说明里带自动切换提示）；若返回语音输入模式相关错误，请先点输入框左侧的键盘图标切回键盘输入再重试。"
                    + "打开应用直接用 open_app 或计划内 launch_app，不要回桌面找图标。"
                    + "screenshot 建议设置 maxWidth=640 左右、quality=50~60；所有坐标均为屏幕像素，使用 maxWidth 缩放截图时点按坐标仍须使用原始屏幕尺寸。"
            + "【虚拟屏】需要后台离屏跑任务、不占用用户手机主屏时：先 virtual_display(action=create) 创建虚拟屏，然后 open_app/screenshot/ocr_find/tap/swipe/long_press/key/text_input/actions 以及 Agent 路径（agent_get_state/agent_execute_plan/agent_skill_run/agent_verify_condition）传 display=\"virtual\"（或数字 displayId）即只作用于虚拟屏，用户可继续用主屏；虚拟屏内没有无障碍控件树：定位文字用 ocr_find 或 agent_get_state 返回的 OCR 可见文本，操作改用 tap/swipe；Agent 计划在虚拟屏可用 launch_app/tap/swipe/scroll/press_back/input_text/capture_screen/wait_until（visible_text/foreground_package 条件可用，文本来自 OCR），click_node/find_node/resource_id/focused_edit 不可用；用完 virtual_display(action=destroy) 释放。"
            + "App「设置」页可设「默认目标屏=虚拟屏」：未传 display 的 AI/MCP 调用（含 Agent 路径）默认全部作用于虚拟屏；虚拟屏未开启或关闭后自动回落主屏。";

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
            + "  \"description\": \"向当前获得输入焦点的输入框键入文本，可同时按回车提交。支持中文：非 ASCII 通过写剪贴板+粘贴键注入（输入框必须已聚焦）。输入前会自动预检：若输入框处于语音输入模式（如微信底部为「按住 说话」按钮，点输入框不弹键盘），自动点击左侧键盘切换按钮并聚焦输入框后再输入，返回说明会注明已自动切换；无法自动切换时返回明确错误而不是假装成功。\","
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
            + "  \"description\": \"导出当前界面的控件树，包含文本、resource-id、content-desc、可点击性与坐标范围。优先走无障碍直读（更快、无需等待界面空闲），失败回退 uiautomator。若目标应用屏蔽无障碍导致控件树为空（如微信），会自动改用屏幕 OCR 返回文字及中心坐标并说明，不要据此认为页面空白。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"raw\": {\"type\": \"boolean\", \"description\": \"为 true 时返回原始 XML（默认 false，返回精简后的控件列表）\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"find_element\","
            + "  \"description\": \"【需要无障碍服务】按文本或 content-desc 在当前屏幕控件树中查找元素并返回中心坐标（无障碍直读，无需等待界面空闲）。找到后可直接 tap 返回的坐标。若页面控件树为空（应用屏蔽无障碍，如微信），会自动改用屏幕 OCR 查找并返回坐标，不视为失败。\","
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
            + "  \"description\": \"【OCR 视觉定位·无需控件树】截屏后由独立插件 App（ShizukuOCR）的离线中文 OCR 全屏识别，按关键词返回文字块的像素坐标，可直接 tap。适用于无障碍拿不到控件树的应用（微信等）——控件树为空时自动兜底同样走 OCR。click=true 时找到后立即点击首个匹配中心（找+点一步完成）。插件未安装时本工具会返回安装提示。\","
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
            + "  \"description\": \"【Agent Runtime 快速路径·推荐】向手机端提交一份受约束的 ActionPlan（protocol_version 1.0），本地连续执行、逐步前置/后置验证、失败即停并返回真实设备状态供重新规划。支持 display 参数（virtual=虚拟屏：launch_app/tap/swipe/scroll/press_back/input_text/capture_screen/wait_until 可用，前台包名与 OCR 文本条件可用；click_node/find_node 无控件树不可用）。动作白名单：launch_app、click_node、long_click_node、find_node、input_text、scroll、tap、swipe、press_back、wait_until、capture_screen、request_confirmation（input_text 输入前会自动预检：若输入框处于语音输入模式如微信「按住 说话」，自动点左侧键盘切换按钮并聚焦输入框后再输入，动作结果带 note 说明；无法切换时返回 PRECONDITION_FAILED 与明确原因）。动作可带 optional=true：目标不存在或候选无法唯一消歧时记为 SKIPPED 并继续后续动作（其他错误不跳过，高风险/中风险确认照常生效）。每个动作可带 precondition/postcondition(JSON 条件：visible_text/visible_text_contains/text_gone/resource_id/foreground_package/foreground_package_not/focused_edit/text_equals/all/any；text_equals 表示输入框内容或可见文本中存在完全一致的一条，适合确认输入回读)、timeout_ms、retry{max_attempts,backoff_ms}、on_failure(replan/stop/continue)、risk(仅提示，设备端 RiskPolicy 独立判定，不能降级)。动作结果带 effect_status：主屏无障碍可用时派发后会自动核实效果（输入框回读/窗口变化=confirmed；返回成功但未观察到变化=uncertain，并列入 uncertain_actions 且不自动重试，请先 agent_get_state 核实再决定是否重规划，不要直接重放）。应用级护栏（agent_app_guard）命中 user_only 的应用（系统设置/权限/支付金融等）时计划不执行并返回 NEEDS_USER（needs_user/handoff_hint），交还用户手动操作；confirm 应用的操作类动作强制逐动作确认。计划必须带 based_on_state_version（来自 agent_get_state），状态变化会返回 STALE_PLAN 且不执行任何动作；同一 display 并发会返回 DEVICE_BUSY；高风险动作、以及未受信任调用方（关闭「信任默认令牌」时的主令牌/未信任调用方令牌/未鉴权）计划内除 low（只读/launch_app/press_back）外的所有动作（含 tap/swipe/scroll/click_node/input_text 等 medium 动作）都返回 NEED_CONFIRMATION（pending_confirmations 带 action_digest、policy_risk、reasons、device_approval_required=true），同时设备端已在手机弹出确认卡片/通知：由用户在手机上点『允许一次』后原样重发（相同 task_id/plan_id），设备端本地签发并一次性消费授权（远程 agent_confirm_action 已废弃、agent_confirm_task 仅能取消，均不能放行；remember/ttl 参数无效）；模型自报 risk=high 会被设备端升级为 high；白名单/受信任调用方仅豁免中低风险，高风险与有副作用动作永不豁免；同一 task_id 全局唯一（并发返回 TASK_ALREADY_RUNNING），执行中前台应用变化会返回 REPLAN_REQUIRED；主访问令牌默认受信任（App「设置」页可关闭），受信任调用方的动作免逐动作确认；执行成功自动录制脱敏轨迹（原文保存需设备端授权，save_input_text=true 仅请求）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"plan\": {"
            + "        \"type\": \"object\","
            + "        \"description\": \"ActionPlan JSON：{protocol_version:'1.0', task_id, plan_id, goal, based_on_state_version, based_on_state_hash?, actions:[{id,type,args,selector?,precondition?,postcondition?,timeout_ms?,retry?,on_failure?,risk?,optional?}], completion?}\","
            + "        \"properties\": {"
            + "          \"protocol_version\": {\"type\": \"string\", \"const\": \"1.0\"},"
            + "          \"task_id\": {\"type\": \"string\"},"
            + "          \"plan_id\": {\"type\": \"string\"},"
            + "          \"goal\": {\"type\": \"string\"},"
            + "          \"based_on_state_version\": {\"type\": \"integer\", \"description\": \"必填整数：计划所基于的 state_version（agent_get_state 返回值）；缺失/非整数/负数返回 INVALID_PLAN，与当前不一致返回 STALE_PLAN，均不执行任何动作\"},"
            + "          \"based_on_state_hash\": {\"type\": \"string\", \"description\": \"可选：计划所基于的 state_hash，提供时一并校验\"},"
            + "          \"confirmed\": {\"type\": \"boolean\", \"description\": \"已废弃：不能放行任何动作；授权必须来自设备端用户在确认卡片/通知上的点击\"},"
            + "          \"actions\": {\"type\": \"array\", \"items\": {\"type\": \"object\"}},"
            + "          \"completion\": {\"type\": \"object\", \"description\": \"整段计划的完成条件（JSON 条件）\"}"
            + "        },"
            + "        \"required\": [\"actions\", \"based_on_state_version\"]"
            + "      },"
            + "      \"save_input_text\": {\"type\": \"boolean\", \"description\": \"可选：默认 false；仅作为保存输入原文的请求，实际保存必须由用户在手机端设备授权（带范围与期限）；未授权时轨迹一律脱敏\"},"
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
            + "  \"description\": \"【轨迹库】教入/覆盖一条参数化技能（覆盖会递增版本号并重置重放计数/熔断）。skill 对象：{skill_id(建议 'douyin.动作' 风格), app_package, intent_desc(一句话意图), params:[参数名], steps:[动作模板数组，可含 {param} 占位符，数值占位可放坐标], verify:{终态校验条件，执行成功后自动校验}, precondition?:{页面前置条件}, total_timeout_ms?, fallback_on_failure?:'replan'|'abort', max_replays?, max_fail_streak?, notes?}。steps 中的动作结构与 agent_execute_plan 的 actions 相同。含发送/删除/支付等副作用动作的技能不会自动重跑（auto_reset_retry 无效），重放需逐动作确认。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill\": {\"type\": \"object\", \"description\": \"技能定义对象\", \"properties\": {"
            + "        \"skill_id\": {\"type\": \"string\"},"
            + "        \"app_package\": {\"type\": \"string\"},"
            + "        \"intent_desc\": {\"type\": \"string\"},"
            + "        \"params\": {\"type\": \"array\", \"items\": {\"type\": \"string\"}},"
            + "        \"steps\": {\"type\": \"array\", \"items\": {\"type\": \"object\"}},"
            + "        \"verify\": {\"type\": \"object\", \"description\": \"可选：终态校验条件（结构同 postcondition，可用 {param} 占位符）；执行成功后自动校验，不通过 final_status=SKILL_VERIFIER_FAILED\"},"
            + "        \"precondition\": {\"type\": \"object\", \"description\": \"可选：重放前必须满足的页面条件（结构同 postcondition），不匹配返回 SKILL_PRECONDITION_FAILED\"},"
            + "        \"total_timeout_ms\": {\"type\": \"integer\", \"minimum\": 1000, \"maximum\": 180000, \"description\": \"可选：技能总超时上限（毫秒，1000~180000），运行时强制执行，超时 final_status=TOTAL_TIMEOUT\"},"
            + "        \"fallback_on_failure\": {\"type\": \"string\", \"enum\": [\"replan\", \"abort\"], \"description\": \"可选：失败恢复策略，默认 replan（返回 replan_required=true 供重新规划）；abort 表示失败即中止（aborted=true、不再自动重规划、禁用 auto_reset_retry）\"},"
            + "        \"max_replays\": {\"type\": \"integer\", \"description\": \"可选：最大重放次数，默认 50，超过返回 SKILL_REPLAY_LIMIT\"},"
            + "        \"max_fail_streak\": {\"type\": \"integer\", \"description\": \"可选：连续失败熔断阈值，默认 3，达到后返回 SKILL_CIRCUIT_OPEN\"},"
            + "        \"notes\": {\"type\": \"string\"},"
            + "        \"auto_reset_retry\": {\"type\": \"boolean\", \"description\": \"失败后自动强杀目标应用冷启动重跑一次。仅无副作用技能（搜索/浏览/进主页）设 true；含发送/删除/点赞等副作用动作的技能该配置会被忽略\"}"
            + "      }, \"required\": [\"skill_id\", \"steps\"]}"
            + "    },"
            + "    \"required\": [\"skill\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_run\","
            + "  \"description\": \"【轨迹库 / Skill Runtime】执行一条已保存的技能（含标准技能包）：本地查库 → 参数完整性/前置条件/重放上限校验 → 参数替换 → 走计划执行公共路径 → verifier 终态校验 → 回写统计。前置不匹配返回 SKILL_PRECONDITION_FAILED，连续失败熔断返回 SKILL_CIRCUIT_OPEN，超重放次数返回 SKILL_REPLAY_LIMIT。运行时强制执行技能总超时（workflow.timeout_ms → 超时 final_status=TOTAL_TIMEOUT、timeout_kind=total_timeout，不自动重试）；执行成功后自动用 verifier.json 做终态校验（占位符替换为实际参数），不通过返回 SKILL_VERIFIER_FAILED（带 verifier_ok/verifier_detail/replan_hint）并计入失败统计；失败时按 fallback.on_failure 处理：replan（默认）返回 replan_required=true 供重新规划，abort 返回 aborted=true/replan_required=false 并禁用 auto_reset_retry，需用户确认后再发起。必须传 based_on_state_version（取自 agent_get_state，缺失返回 INVALID_PLAN）；高风险/副作用动作返回 NEED_CONFIRMATION 后由用户在手机确认卡片/通知点『允许一次』，再用相同 skill_id/params/task_id/plan_id 原样重发（远程 agent_confirm_action 不能签发授权）。支持 display 参数。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill_id\": {\"type\": \"string\"},"
            + "      \"params\": {\"type\": \"object\", \"description\": \"参数值，键对应 steps 中的 {param} 占位符；数值可直接替换为坐标等；技能声明的 params 必须齐全\"},"
            + "      \"task_id\": {\"type\": \"string\", \"description\": \"可选：指定 task_id（重复执行副作用技能时传新的 task_id/plan_id 以触发新的确认流程）\"},"
            + "      \"plan_id\": {\"type\": \"string\", \"description\": \"可选：指定 plan_id\"},"
            + "      \"based_on_state_version\": {\"type\": \"integer\", \"description\": \"必填：技能执行所基于的 state_version（agent_get_state 返回值）；缺失/非整数返回 INVALID_PLAN，与当前不一致返回 STALE_PLAN\"},"
            + "      \"confirmed\": {\"type\": \"boolean\", \"description\": \"已废弃：不能放行任何动作；授权必须来自设备端确认卡片/通知的点击\"},"
            + "      \"save_input_text\": {\"type\": \"boolean\", \"description\": \"可选：默认 false，仅作为保存原文的请求，实际需设备端授权；未授权时自动录制脱敏（input_text 不保存原文）\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：目标屏。省略=App「默认目标屏」设置（默认主屏）；main/0=主屏；virtual=当前虚拟屏；也可传数字 displayId\"}"
            + "    },"
            + "    \"required\": [\"skill_id\", \"based_on_state_version\"]"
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
            + "  \"name\": \"agent_skill_cleanup\","
            + "  \"description\": \"【轨迹库】清理 recorded 自动录制轨迹：默认删除已过期（7 天）与超过 40 条的旧记录；taught 技能不受影响。可传 keep_days 额外删除超过该天数的 recorded 轨迹。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"keep_days\": {\"type\": \"integer\", \"description\": \"可选：只保留最近 N 天的 recorded 轨迹（默认按 7 天过期规则清理）\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_adopt\","
            + "  \"description\": \"【技能草稿审阅】把自动录制的技能草稿（recorded，review_state=draft）按用户意愿处理：action=accept 收下并转为长期 taught 技能（去掉 7 天保留期、版本 +1、重置重放计数与熔断）；action=discard 不要并删除草稿。请先向用户展示草稿的意图/步骤/参数并征得同意再调用；用户要求修改时可用 intent_desc 改写意图或改用 agent_skill_save 教入修订版。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"draft_id\": {\"type\": \"string\", \"description\": \"草稿 id（recording.skill_id，形如 recorded/<plan_id>）\"},"
            + "      \"action\": {\"type\": \"string\", \"enum\": [\"accept\", \"discard\"], \"description\": \"accept=收下转正；discard=丢弃删除\"},"
            + "      \"skill_id\": {\"type\": \"string\", \"description\": \"可选：accept 时改用的新 skill_id（默认沿用草稿 id 转正）\"},"
            + "      \"intent_desc\": {\"type\": \"string\", \"description\": \"可选：accept 时用户修订后的意图描述\"},"
            + "      \"auto_reset_retry\": {\"type\": \"boolean\", \"description\": \"可选：收下后是否允许失败自动冷启动重跑一次（含副作用动作的技能仍不会自动重跑）\"}"
            + "    },"
            + "    \"required\": [\"draft_id\", \"action\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_package_validate\","
            + "  \"description\": \"【Skill 包 · Skill 标准 v1】只校验不落盘（dry-run）。输入标准技能包 {manifest, input_schema, workflow, verifier?, skill_md?}，校验：manifest 必填字段（schema_version/id/name/version semver/runtime/permissions）、input_schema（JSON Schema 严格子集）、workflow 步骤与前置/后置条件、workflow/verifier 中的 {param} 占位符必须在 input_schema.properties 声明、工作流所需权限必须由 manifest.permissions 完整声明（最小权限，未声明即非法）、运行环境兼容性（min_runtime_version / compatibility.min_android_sdk）以及是否已安装/是否降级。返回 {valid, errors[], warnings[], manifest{...}, required_permissions[]}。安装第三方技能包前必须先调用本工具，并把权限清单/风险等级/步骤数展示给用户确认。错误码：SKILL_PACKAGE_INVALID / SKILL_MANIFEST_INVALID / SKILL_SCHEMA_INVALID / SKILL_WORKFLOW_INVALID / SKILL_PERMISSION_OR_PARAM_UNDECLARED / SKILL_RUNTIME_INCOMPATIBLE。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"package\": {\"type\": \"object\", \"description\": \"技能包对象 {manifest, input_schema, workflow, verifier?, skill_md?}；权限词表 ui.launch/ui.automation/ui.gesture/ui.input/ui.navigation/ui.capture\"}"
            + "    },"
            + "    \"required\": [\"package\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_package_install\","
            + "  \"description\": \"【Skill 包】安装（或同版本覆盖）标准技能包到设备端技能仓库（filesDir/skills/<id>/<version>/，含 manifest.json / input.schema.json / workflow.json / verifier.json / skill.md）：先完整校验（同 agent_skill_package_validate，含环境兼容性），再原子写入版本目录并更新索引。默认安装即设为当前生效版本（activate=true）；activate=false 仅并存新版本不切换。同 id 多版本并存互不覆盖；默认拒绝降级安装（目标 semver 低于当前生效版本返回 SKILL_VERSION_DOWNGRADE，仅当用户明确要求回退才传 allow_downgrade=true，更推荐直接 agent_skill_package_activate 激活已装旧版本）。安装前请先 agent_skill_package_validate 并把 permissions/risk/步骤数展示给用户征得同意。manifest.permissions 只是该包执行所需能力声明，不构成动作授权：执行仍走 agent_skill_run → 公共计划路径，逐动作 RiskPolicy、设备端确认、AppGuard、状态版本校验与副作用保护全部保留，技能包不能获得 Shell/文件访问权限。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"package\": {\"type\": \"object\", \"description\": \"同上标准技能包对象\"},"
            + "      \"activate\": {\"type\": \"boolean\", \"description\": \"可选：是否设为当前生效版本，默认 true；首次安装始终生效\"},"
            + "      \"allow_downgrade\": {\"type\": \"boolean\", \"description\": \"可选：默认 false；目标版本低于当前版本时拒绝安装（SKILL_VERSION_DOWNGRADE），仅在用户明确要求回退时传 true\"}"
            + "    },"
            + "    \"required\": [\"package\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_package_list\","
            + "  \"description\": \"【Skill 包】列出设备端技能仓库中已安装的标准技能包（按 skill_id 排序）：每条含 skill_id、current（当前生效版本）、versions（全部已装版本）、name/version/author/description/risk/permissions/tags、app_package、steps（步骤数）、params（schema 属性名）。用 agent_skill_run(skill_id, params, based_on_state_version) 执行（不传版本时使用 current）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {}"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_package_activate\","
            + "  \"description\": \"【Skill 包】切换某个已安装技能包的当前生效版本（current），用于回退/灰度并存；会把该版本同步进轨迹库并重置重放计数与熔断状态。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill_id\": {\"type\": \"string\"},"
            + "      \"version\": {\"type\": \"string\", \"description\": \"已安装的 semver 版本号（如 1.0.0）\"}"
            + "    },"
            + "    \"required\": [\"skill_id\", \"version\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_package_export\","
            + "  \"description\": \"【Skill 包】导出已安装技能包的标准 JSON（{manifest, input_schema, workflow, verifier, skill_md}），可直接交给他人用 agent_skill_package_install 安装或再分发/归档。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill_id\": {\"type\": \"string\"},"
            + "      \"version\": {\"type\": \"string\", \"description\": \"可选：省略=当前生效版本\"}"
            + "    },"
            + "    \"required\": [\"skill_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_skill_package_uninstall\","
            + "  \"description\": \"【Skill 包】卸载技能包：省略 version=删除整包（全部版本与目录）；指定 version=仅删除该版本，若删的是当前生效版本则自动切到剩余最高版本，无剩余则整包移除；同步清理/更新轨迹库镜像。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"skill_id\": {\"type\": \"string\"},"
            + "      \"version\": {\"type\": \"string\", \"description\": \"可选：只卸载该版本；省略=卸载整包\"}"
            + "    },"
            + "    \"required\": [\"skill_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_get_state\","
            + "  \"description\": \"获取当前设备结构化状态快照（Agent 感知层）：前台应用包名、焦点输入框、可见文本列表、state_version（状态版本，内容/结构不变则复用同一版本，页面结构变化才递增；计数/时间/弹幕/按钮状态/长文案等动态文本已从指纹剔除，抖音等信息流页不会因内容轮播频繁过期）、state_hash（内容指纹）与动作白名单说明。规划 ActionPlan 前先调用它拿到真实状态，并把 state_version 原样填入计划的 based_on_state_version。可选参数：display 指定目标屏（virtual=虚拟屏：无控件树，前台包名取自 dumpsys，可见文本为截图 OCR，text_source=ocr）；主屏应用屏蔽无障碍时（如微信，控件树只有空节点）自动改用屏幕 OCR 填充 visible_texts 与 visible_items（含 center_x/center_y）、text_source=ocr、a11y_tree_empty=true 与 hint——这只是控件树不可读，不代表页面空白，可用 visible_items 坐标 tap 或 visible_text 条件继续规划；selector 返回匹配控件的详细信息（NEED_MORE_OBSERVATION 时用；虚拟屏不可用）；screenshot=true 附带截图（视觉兜底）；since_version 查询页面是否变化。\","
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
            + "  \"name\": \"agent_confirm_action\","
            + "  \"description\": \"【已废弃·仅兼容】第三轮改造起远程 MCP 不能再签发任何动作级授权：调用本工具不会产生 Grant，只会被拒绝并记审计。需要确认的动作在 agent_execute_plan 返回 NEED_CONFIRMATION 时已由设备端自动弹出手机确认卡片/通知；请让真实用户在手机上点『允许一次』，设备端会在本地绑定 task_instance_id + plan_fingerprint + action_index + action_digest（及 task_id / plan_id / action_id）签发一次性授权（默认 120 秒有效），随后原样重发同一计划即可执行（跨任务实例/动作位置/参数篡改均无效）。可用 agent_get_pending_confirmation 查看状态、agent_cancel_confirmation 取消。ttl_ms / note / remember / remember_ms 参数均已失效。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\", \"description\": \"仅用于审计记录\"},"
            + "      \"plan_id\": {\"type\": \"string\", \"description\": \"仅用于审计记录\"},"
            + "      \"action_id\": {\"type\": \"string\", \"description\": \"仅用于审计记录\"},"
            + "      \"action_digest\": {\"type\": \"string\", \"description\": \"仅用于审计记录\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_get_pending_confirmation\","
            + "  \"description\": \"查询设备端待确认项（只读）：pending_approvals=计划动作级待确认（等待用户在手机确认卡片/通知点『允许一次』，含 action_summary / policy_risk / action_digest / state / remaining_ms，不含任何可伪造授权的凭据）；pending_confirmations=request_confirmation 或未受信任调用方直接动作的等待中确认。可传 task_id 过滤。备注：远程工具只能查询或取消（agent_cancel_confirmation），不能放行。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\", \"description\": \"可选：只返回该任务的待确认项\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_cancel_confirmation\","
            + "  \"description\": \"取消设备端待确认项（远程只能取消，不能放行）：撤销该任务的待确认动作并回收未消费授权，等待中的确认门按用户拒绝处理。可传 action_id 只取消单个动作。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\", \"description\": \"目标任务 task_id\"},"
            + "      \"action_id\": {\"type\": \"string\", \"description\": \"可选：只取消该动作；省略则取消该任务全部待确认项\"}"
            + "    },"
            + "    \"required\": [\"task_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_metrics\","
            + "  \"description\": \"端到端运行指标（task/step 两级，trace_id 贯穿）：12 项指标 task_total_latency_ms / planning_latency_ms / model_call_count / snapshot_latency_ms / ui_tree_latency_ms / dispatch_latency_ms / event_wait_latency_ms / verification_latency_ms / replan_count / recovery_count / task_success_rate / uncertain_side_effect_count，均用单调时钟并给出 P50/P90/P95；groups 按任务类型(task_type)/设备型号/Android 版本分组的成功率与耗时分布；recent_tasks 按 trace_id 关联模型调用/感知/派发/等待/验证/恢复与步骤明细；同时保留旧字段（tasks_total/success_rate/task_p50_ms/task_p95_ms/action_count 等）兼容。可选 action=reset 重置统计。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"action\": {\"type\": \"string\", \"enum\": [\"snapshot\", \"reset\"], \"description\": \"默认 snapshot 返回当前指标；reset 清零统计\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_policy_whitelist\","
            + "  \"description\": \"【风险白名单】管理设备端信任应用白名单（按「应用包名 + 应用签名摘要」绑定并持久化，仅本机配置，计划/模型不能自行声明；应用重装/换签后自动失效）：action=list 查看当前白名单（默认）；add 加入包名（需已安装且能解析签名，未安装不入）；remove 移除；clear 清空。add/remove/clear 仅主访问令牌或受信任调用方令牌可执行，未受信任调用方只能 list。白名单应用处于前台时，设备端 RiskPolicy 仅豁免中低风险动作的逐动作确认（trust_level=L1、exempted=true，原风险等级仍保留用于审计并在动作结果与审计中标记 whitelisted=true）；发送/删除/支付/输入密码等高风险或有副作用动作永不豁免（仍需用户在手机确认卡片/通知点『允许一次』，matched_rule=high_risk_never_exempt）；request_confirmation 确认门、STALE_PLAN、DEVICE_BUSY、防重放与技能重放安全校验不受影响。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"action\": {\"type\": \"string\", \"enum\": [\"list\", \"add\", \"remove\", \"clear\"], \"description\": \"默认 list 查看当前白名单；add/remove 需配合 packages；clear 清空\"},"
            + "      \"packages\": {\"type\": \"array\", \"items\": {\"type\": \"string\"}, \"description\": \"应用包名列表（如 [\\\"com.android.settings\\\"]），也兼容逗号分隔字符串\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_app_guard\","
            + "  \"description\": \"【应用级操作护栏】按应用包名配置三档规则（SharedPreferences 持久化，仅本机配置）：allow=照常按 RiskPolicy 判定；confirm=该应用处于前台时所有操作类动作（点击/长按/输入/滚动/点按/滑动）强制逐动作确认，不受信任白名单/受信任调用方令牌豁免；user_only=不自动代操作，计划直接返回 NEEDS_USER 交还用户（适用于系统设置/权限管理/支付金融等）。内置默认：系统设置/权限控制器/安全中心与支付金融类应用为 user_only；可由用户显式覆盖。action=list 查看（默认）；set 需配合 packages 与 rule；clear 清除指定包名覆盖或（不传 packages 时）全部覆盖。set/clear 仅主访问令牌或受信任调用方令牌可执行。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"action\": {\"type\": \"string\", \"enum\": [\"list\", \"set\", \"clear\"], \"description\": \"默认 list 查看；set 设置规则；clear 清除显式覆盖\"},"
            + "      \"packages\": {\"type\": \"array\", \"items\": {\"type\": \"string\"}, \"description\": \"应用包名列表（也兼容逗号分隔字符串）；set 必填，clear 省略表示清除全部显式覆盖\"},"
            + "      \"rule\": {\"type\": \"string\", \"enum\": [\"allow\", \"confirm\", \"user_only\"], \"description\": \"set 时必填：目标规则\"}"
            + "    }"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_verify_condition\","
            + "  \"description\": \"本地验证一个状态条件（不执行任何操作、不调模型）：condition 支持 visible_text / visible_text_contains / text_gone / resource_id / foreground_package / foreground_package_not / focused_edit / text_equals（输入框或可见文本完全一致）/ all / any。用于确认上一步操作是否真的生效。支持 display 参数（virtual=虚拟屏：可用 visible_text/foreground_package，文本来自 OCR；resource_id/focused_edit 不可用）。\","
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
            + "  \"description\": \"取消一个正在执行的任务计划（按 task_id）。执行中的 agent_execute_plan 会在当前步完成后尽快停止。可传 display 校验任务所属屏幕，不属于该 display 时拒绝取消（避免误取消其他任务）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\", \"description\": \"要取消的任务 ID\"},"
            + "      \"display\": {\"type\": \"string\", \"description\": \"可选：任务所在目标屏（校验用）；省略则不校验 display\"}"
            + "    },"
            + "    \"required\": [\"task_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_confirm_task\","
            + "  \"description\": \"应答设备端等待中的确认（第三轮改造后已降权）：远程只能取消，不能放行。grant=true 一律拒绝并记审计；grant=false 取消等待中的确认（request_confirmation 动作或未受信任调用方直接动作工具的确认拦截，按拒绝处理）。直接工具的确认 task_id 形如 direct-<tool>-<序号>、action_id=<tool>，可在 agent_task_status / agent_get_pending_confirmation 查到，或等待 45 秒超时自动拒绝。放行只能由真实用户在手机确认卡片/通知上点「允许/确认执行」；remember / remember_ms 参数已失效（不能创建或扩大信任）。计划动作的授权需用户在手机确认卡片/通知点『允许一次』（agent_confirm_action 已废弃）。\","
            + "  \"inputSchema\": {"
            + "    \"type\": \"object\","
            + "    \"properties\": {"
            + "      \"task_id\": {\"type\": \"string\"},"
            + "      \"action_id\": {\"type\": \"string\", \"description\": \"可省略：省略时仅当该任务只有一个等待中的确认才处理\"},"
            + "      \"grant\": {\"type\": \"boolean\", \"description\": \"已弃用：传 true 会被拒绝；仅 false（取消）生效\"}"
            + "    },"
            + "    \"required\": [\"task_id\"]"
            + "  }"
            + "},"
            + "{"
            + "  \"name\": \"agent_task_status\","
            + "  \"description\": \"查询 Agent 任务状态：全部运行中任务（task_id、task_instance_id、display_id、第几步、当前动作、状态 RUNNING/WAITING_CONFIRMATION、可取消性、开始时间），各 display 占用情况，等待中的确认（request_confirmation）、待用户确认的计划动作（pending_approvals）与有效动作授权（仅设备端确认签发）。\","
            + "  \"inputSchema\": {\"type\": \"object\", \"properties\": {\"task_id\": {\"type\": \"string\", \"description\": \"可选：查询指定任务（含最近完成）\"}}}"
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
    private int directConfirmSeq = 0;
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
        com.shizuku.toolbox.agent.RuntimeMetrics.incMcpCall();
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
            if (name.startsWith("agent_")) {
                // 不进全局工具锁：计划执行/等待确认/长等待需要被并发查询、应答与取消；
                // 并发控制由 AgentRuntime 的 display 级互斥锁（DEVICE_BUSY）负责
                if ("agent_execute_plan".equals(name)) {
                    content = toolAgentExecutePlan(args);
                } else if ("agent_skill_run".equals(name)) {
                    content = toolAgentSkillRun(args);
                } else if ("agent_cancel_task".equals(name)) {
                    content = toolAgentCancelTask(args);
                } else if ("agent_confirm_task".equals(name)) {
                    content = toolAgentConfirmTask(args);
                } else if ("agent_confirm_action".equals(name)) {
                    content = toolAgentConfirmAction(args);
                } else if ("agent_get_pending_confirmation".equals(name)) {
                    content = toolAgentGetPendingConfirmation(args);
                } else if ("agent_cancel_confirmation".equals(name)) {
                    content = toolAgentCancelConfirmation(args);
                } else if ("agent_metrics".equals(name)) {
                    content = toolAgentMetrics(args);
                } else if ("agent_policy_whitelist".equals(name)) {
                    content = toolAgentPolicyWhitelist(args);
                } else if ("agent_app_guard".equals(name)) {
                    content = toolAgentAppGuard(args);
                } else if ("agent_task_status".equals(name)) {
                    content = toolAgentTaskStatus(args);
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
                } else if ("agent_skill_cleanup".equals(name)) {
                    content = toolAgentSkillCleanup(args);
                } else if ("agent_skill_adopt".equals(name)) {
                    content = toolAgentSkillAdopt(args);
                } else if ("agent_skill_package_validate".equals(name)) {
                    content = toolAgentSkillPackageValidate(args);
                } else if ("agent_skill_package_install".equals(name)) {
                    content = toolAgentSkillPackageInstall(args);
                } else if ("agent_skill_package_list".equals(name)) {
                    content = toolAgentSkillPackageList(args);
                } else if ("agent_skill_package_activate".equals(name)) {
                    content = toolAgentSkillPackageActivate(args);
                } else if ("agent_skill_package_export".equals(name)) {
                    content = toolAgentSkillPackageExport(args);
                } else if ("agent_skill_package_uninstall".equals(name)) {
                    content = toolAgentSkillPackageUninstall(args);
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
                        confirmUntrustedDirectAction("tap", summarizeTapArgs(args));
                        content = toolTap(args);
                        break;
                    case "pick_element":
                        content = toolPickElement(args);
                        break;
                    case "swipe":
                        confirmUntrustedDirectAction("swipe", summarizeSwipeArgs(args));
                        content = toolSwipe(args);
                        break;
                    case "long_press":
                        confirmUntrustedDirectAction("long_press", "长按 (" + args.optString("x", "?")
                                + ", " + args.optString("y", "?") + ") · duration="
                                + args.optString("duration", "800") + "ms");
                        content = toolLongPress(args);
                        break;
                    case "key":
                        confirmUntrustedDirectAction("key", "按键 " + args.optString("key", "?"));
                        content = toolKey(args);
                        break;
                    case "text_input":
                        confirmUntrustedDirectAction("text_input", summarizeTextInputArgs(args));
                        content = toolTextInput(args);
                        break;
                    case "ui_dump":
                        content = toolUiDump(args);
                        break;
                    case "find_element":
                        content = toolFindElement(args);
                        break;
                    case "ocr_find":
                        if (args.optBoolean("click", false)) {
                            confirmUntrustedDirectAction("ocr_find", summarizeOcrClickArgs(args));
                        }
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
                        confirmUntrustedDirectAction("actions", summarizeActionsArgs(args));
                        content = toolActions(args);
                        break;
                    case "open_app":
                        content = toolOpenApp(args);
                        break;
                    case "recording_list":
                        content = toolRecordingList();
                        break;
                    case "recording_play":
                        confirmUntrustedDirectAction("recording_play",
                                "回放录制「" + args.optString("name", "?") + "」×"
                                        + args.optString("repeat", "1") + "（会执行录制的点击/滑动/按键序列）");
                        content = toolRecordingPlay(args);
                        break;
                    case "recording_get":
                        content = toolRecordingGet(args);
                        break;
                    case "recording_delete":
                        confirmUntrustedDirectAction("recording_delete",
                                "删除录制「" + args.optString("name", "?") + "」");
                        content = toolRecordingDelete(args);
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

    // ------------------------------------------------------------ 未受信任调用方直接工具拦截（v1.23，v1.26 默认信任主令牌）

    /**
     * 未受信任调用方的直接动作工具必须经设备端逐动作确认（fail-closed）：
     * 未受信任调用方（关闭了「信任默认令牌」时的主令牌、未受信任调用方令牌、未鉴权调用方）调用
     * tap/swipe/long_press/key/text_input/actions/ocr_find(click=true)/recording_play/recording_delete 时，
     * 手机弹出确认卡片/通知并阻塞等待；只有用户在手机确认卡片/通知上点「允许/确认执行」才放行
     * （第三轮改造 Stage 1：远程 MCP 工具不能放行任何确认项，只能查询或取消），取消/超时抛 ToolFailure 拦截。
     * 受信任调用方令牌、开启「信任默认令牌」的主令牌、会话信任有效期内的调用方与非 MCP 线程（本机 UI）直接放行；
     * 只读工具不受影响。
     */
    private void confirmUntrustedDirectAction(String tool, String summary) throws Exception {
        CallerContext.Caller c = CallerContext.get();
        if (c == null || CallerContext.isTrusted(c)) {
            return;
        }
        String callerName = c.name == null || c.name.isEmpty() ? "未鉴权调用方" : c.name;
        String taskId = "direct-" + tool + "-" + (++directConfirmSeq);
        long timeoutMs = 45_000L;
        String reason = "调用方「" + callerName + "」的令牌未受信任，直接执行 " + tool + " 前需要你确认";
        String verdict = AgentConfirmation.await(appContext, taskId, tool, reason,
                summary == null ? "" : summary, timeoutMs, null);
        JSONObject audit = new JSONObject();
        try {
            audit.put("task_id", taskId);
            audit.put("tool", tool);
            audit.put("caller", callerName);
            audit.put("caller_kind", c.kind == null ? "" : c.kind);
            audit.put("verdict", verdict);
            audit.put("summary", summary == null ? "" : summary);
        } catch (Exception ignored) {
        }
        AuditLog.write("direct_action_guard", audit);
        if ("granted".equals(verdict)) {
            return;
        }
        String why = "timeout".equals(verdict) ? "45 秒内未确认，已超时拦截" : "用户已取消";
        throw new ToolFailure("安全拦截（" + why + "）：未执行 " + tool + "（" + summary + "）。"
                + "未受信任调用方「" + callerName + "」不能直接执行会改变手机状态的动作工具，必须逐动作确认。"
                + "请让用户在手机确认卡片/通知上点「允许/确认执行」后重试（本次 task_id=" + taskId
                + "、action_id=" + tool + "，已结束失效）；等待期间可用 agent_get_pending_confirmation 查询待确认状态，"
                + "或用 agent_cancel_confirmation 取消（远程工具不能放行）。"
                + "或改用 agent_execute_plan（返回 NEED_CONFIRMATION，由用户在手机确认卡片/通知上点『允许一次』后原样重发）；"
                + "也可在 App「设置」页打开「信任默认令牌」、改用受信任调用方令牌，或把当前应用加入信任应用白名单。"
                + "只读工具（screenshot/agent_get_state/ui_dump/find_element/ocr_find(不点击) 等）不受限。");
    }

    private static String displaySuffix(JSONObject args) {
        String d = args == null ? "" : args.optString("display", "");
        return d == null || d.isEmpty() ? "" : " · display=" + d;
    }

    private static String summarizeTapArgs(JSONObject a) {
        return "点击 (" + a.optString("x", "?") + ", " + a.optString("y", "?") + ")" + displaySuffix(a);
    }

    private static String summarizeSwipeArgs(JSONObject a) {
        return "滑动 (" + a.optString("x1", "?") + ", " + a.optString("y1", "?") + ") → ("
                + a.optString("x2", "?") + ", " + a.optString("y2", "?") + ") · duration="
                + a.optString("duration", "300") + "ms" + displaySuffix(a);
    }

    private static String summarizeTextInputArgs(JSONObject a) {
        String text = a.optString("text", "");
        String preview = text.length() <= 20 ? (text.length() <= 2 ? "**" : text.substring(0, 1) + "…") : text.substring(0, 12) + "…";
        return "输入文本（" + text.length() + " 字，预览「" + preview + "」，submit="
                + a.optBoolean("submit", false) + "）" + displaySuffix(a);
    }

    private static String summarizeOcrClickArgs(JSONObject a) {
        String t = a.optString("text", "");
        if (t.length() > 30) {
            t = t.substring(0, 30) + "…";
        }
        return "ocr_find 命中「" + t + "」后立即点击首个匹配中心" + displaySuffix(a);
    }

    private static String summarizeActionsArgs(JSONObject a) {
        JSONArray steps = a.optJSONArray("steps");
        StringBuilder sb = new StringBuilder("批量执行 ");
        if (steps == null) {
            sb.append("actions");
        } else {
            sb.append(steps.length()).append(" 步：");
            for (int i = 0; i < steps.length() && i < 12; i++) {
                JSONObject s = steps.optJSONObject(i);
                if (i > 0) {
                    sb.append(" → ");
                }
                sb.append(s == null ? "?" : s.optString("type", "?"));
            }
            if (steps.length() > 12) {
                sb.append(" → …");
            }
        }
        return sb.append(displaySuffix(a)).toString();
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
        // 文本输入前预检：输入框若停留在语音输入模式（如微信「按住 说话」：点输入框不弹键盘、文字静默丢失），
        // 自动点击左侧键盘切换按钮并聚焦输入框；切不回来则明确报错，而不是假装输入成功
        VoiceInputSwitcher.Result sw = VoiceInputSwitcher.ensureKeyboardMode(appContext, shell(), display);
        if (sw.detected && !sw.switched) {
            throw new ToolFailure(sw.message);
        }
        String autoNote = sw.message == null || sw.message.isEmpty() ? "" : "（" + sw.message + "）";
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
                + autoNote
                + (submit ? "并回车提交" : "") + "：" + shown + displayNote(display));
    }

    private JSONArray toolUiDump(JSONObject args) throws Exception {
        requireReady();
        boolean raw = args.optBoolean("raw", false);
        if (!raw) {
            // 优先走无障碍直读：不等界面空闲，毫秒级返回
            int[] nodeCount = {0};
            String a11y = accessibilityDump(400, nodeCount);
            if (a11y != null) {
                if (nodeCount[0] <= 1) {
                    // 微信等屏蔽无障碍的应用：控件树只有空节点。直接给出 OCR 文字与坐标，避免模型以为页面为空而停止
                    return textContent(emptyTreeOcrDump(a11y));
                }
                return textContent(a11y);
            }
        }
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
        String summary = summarizeUiXml(xml);
        if (summary.contains("没有找到带文本或可交互的控件")) {
            return textContent(emptyTreeOcrDump(""));
        }
        return textContent(summary);
    }

    /**
     * 控件树为空（微信等屏蔽无障碍）时的 ui_dump 返回：
     * 明确「不是空页面」，并自动改用屏幕 OCR 给出文字 + 中心坐标，模型可直接 tap 或 ocr_find。
     */
    private String emptyTreeOcrDump(String rawTreeLine) {
        StringBuilder sb = new StringBuilder();
        sb.append("当前界面无障碍控件树为空")
                .append(rawTreeLine == null || rawTreeLine.isEmpty() ? "（0 个节点）" : "（仅有空节点，无可用控件）")
                .append("——该应用屏蔽了无障碍读取（常见于微信），这不代表页面空白或操作失败。\n");
        ScreenOcr.Result r = ScreenOcr.read(appContext, shell(), 0);
        if (!r.ok()) {
            sb.append("屏幕 OCR 也不可用：").append(r.error)
                    .append("。可改用 screenshot 查看画面后按坐标 tap，或检查 ShizukuOCR 插件；不要仅因控件树为空而停止任务。");
            return sb.toString();
        }
        if (r.items.isEmpty()) {
            sb.append("屏幕 OCR 未识别到文字，可用 screenshot 查看画面后按坐标 tap；不要仅因控件树为空而停止任务。");
            return sb.toString();
        }
        sb.append("以下为当前屏幕 OCR 识别到的文字及中心坐标（可直接 tap(x,y)，或 ocr_find(text=..., click=true)）：\n");
        sb.append(r.formatLines(60));
        sb.append("\n提示：该页面 find_element / click_node 同样拿不到控件树，请以本 OCR 清单或 ocr_find 定位；不要因控件树为空而停止任务。");
        return sb.toString();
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
        boolean saveInputText = args.optBoolean("save_input_text", false);
        // APERT Runtime P5：本次计划提交对应一次外部规划（model_call_count=1），
        // 规划耗时用最近一次 agent_get_state 到本次提交的间隔估算（planning_latency_ms）
        RuntimeMetrics.armPlanningFromState();
        try {
            return formatPlanResult(executePlanJson(planJson, display, saveInputText));
        } finally {
            RuntimeMetrics.clearPendingPlanning();
        }
    }

    /** 计划执行公共路径：解析 → 执行 → 成功自动录制脱敏轨迹。agent_execute_plan 与 agent_skill_run 共用 */
    private JSONObject executePlanJson(JSONObject planJson, int display) throws Exception {
        return executePlanJson(planJson, display, false);
    }

    private JSONObject executePlanJson(JSONObject planJson, int display, boolean saveInputText) throws Exception {
        return executePlanJson(planJson, display, saveInputText, 0L, true);
    }

    /** totalTimeoutMs > 0 时作为本次计划执行的总超时预算（Skill Runtime 的 workflow.timeout_ms） */
    private JSONObject executePlanJson(JSONObject planJson, int display, boolean saveInputText,
                                       long totalTimeoutMs) throws Exception {
        return executePlanJson(planJson, display, saveInputText, totalTimeoutMs, true);
    }

    /**
     * recordDraft=false 时不把本次执行录成 recorded 技能草稿（技能重放专用：
     * 技能本身已在库中，且 verifier 终态未通过的技能执行不应被记成"成功草稿"）
     */
    private JSONObject executePlanJson(JSONObject planJson, int display, boolean saveInputText,
                                       long totalTimeoutMs, boolean recordDraft) throws Exception {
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
            out = totalTimeoutMs > 0
                    ? agentRuntime.executePlan(plan, display, totalTimeoutMs)
                    : agentRuntime.executePlan(plan, display);
        } catch (Exception e) {
            throw new ToolFailure("计划执行异常：" + (e.getMessage() == null ? e.toString() : e.getMessage()));
        }
        // 成功的计划自动录制进轨迹库（source=recorded；input_text 原文默认不落库，仅替换为 {text}）
        if (recordDraft && "SUCCESS".equals(out.optString("final_status"))) {
            try {
                JSONObject rec = TrajectoryStore.get().recordRun(planJson, saveInputText);
                if (rec != null && rec.length() > 0) {
                    JSONObject brief = new JSONObject();
                    // APERT Runtime P5：轨迹录制摘要携带同一 trace_id，保证执行结果/Trace/Audit/Metrics/Trajectory 标识一致
                    String recTraceId = out.optString("trace_id", "");
                    if (!recTraceId.isEmpty()) {
                        brief.put("trace_id", recTraceId);
                        rec.put("trace_id", recTraceId);
                    }
                    brief.put("skill_id", rec.optString("skill_id", ""));
                    brief.put("saved", rec.optBoolean("saved", false));
                    brief.put("redacted", rec.optBoolean("redacted", true));
                    brief.put("save_input_text", rec.optBoolean("save_input_text", false));
                    brief.put("raw_text_authorized", rec.optBoolean("raw_text_authorized", false));
                    if (rec.has("params")) brief.put("params", rec.optJSONArray("params"));
                    if (rec.has("expires_ms")) brief.put("expires_ms", rec.optLong("expires_ms", 0));
                    if (rec.has("note")) brief.put("note", rec.optString("note"));
                    brief.put("review_state", "draft");
                    if (rec.has("error")) brief.put("error", rec.optString("error"));
                    out.put("recording", brief);
                    if (rec.optBoolean("saved", false)) {
                        String sid = rec.optString("skill_id", "");
                        out.put("draft_hint", "本次成功计划已自动录制为技能草稿 " + sid
                                + "（review_state=draft，7 天内可审阅）：请向用户展示其意图/步骤/参数并征得同意——"
                                + "收下用 agent_skill_adopt(draft_id=\"" + sid + "\", action=accept)（可带改写后的 intent_desc/skill_id），"
                                + "用户不要则用 agent_skill_adopt(draft_id=\"" + sid + "\", action=discard) 丢弃；未征得用户同意不要自动转正。");
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "recordRun failed", t);
            }
        }
        return out;
    }

    /** 技能执行：查库 → 前置校验（参数完整性/保留期/重放次数/熔断/页面条件/所属应用）→ 参数替换 → 公共执行路径 → 回写统计 */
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
        JSONObject params = args.optJSONObject("params");
        int display = displayIdFromArgs(args);

        // 0) 技能包（Skill 标准 v1）：带 input_schema 时按 Schema 校验参数并补默认值
        //    （未知参数 / 缺必填 / 类型或范围不符 / 枚举外 一律拒绝，不进入执行路径）
        JSONObject schemaJson = skill.optJSONObject("input_schema");
        if (schemaJson != null && schemaJson.length() > 0) {
            SkillInputSchema schema;
            try {
                schema = SkillInputSchema.parse(schemaJson);
            } catch (SkillValidationException e) {
                return skillRunFailure("SKILL_PRECONDITION_FAILED",
                        "技能 " + id + " 的 input_schema 不合法：" + e.getMessage(),
                        new JSONObject().put("skill_id", id).put("schema_error", e.getMessage()), null);
            }
            SkillInputSchema.Result vr = schema.validate(params == null ? new JSONObject() : params);
            if (!vr.ok()) {
                return skillRunFailure("SKILL_PRECONDITION_FAILED",
                        "技能 " + id + " 参数校验失败：" + vr.errors
                                + "（声明参数=" + schema.propertyNames()
                                + "，必填=" + schema.requiredNames() + "）",
                        new JSONObject().put("skill_id", id)
                                .put("param_errors", new JSONArray(vr.errors))
                                .put("declared_params", new JSONArray(schema.propertyNames()))
                                .put("required_params", schema.requiredNames()), null);
            }
            params = vr.params;
        }

        // 1) 参数完整性：技能声明的 params 必须齐全，缺参直接拒绝
        List<String> missing = TrajectoryStore.missingParams(skill, params);
        if (!missing.isEmpty()) {
            return skillRunFailure("SKILL_PRECONDITION_FAILED",
                    "技能 " + id + " 缺少必填参数：" + missing
                            + "（声明参数=" + skill.optJSONArray("params") + "）",
                    new JSONObject().put("skill_id", id)
                            .put("missing_params", new JSONArray(missing)), null);
        }
        // 2) 保留期
        long expires = skill.optLong("expires_ms", 0L);
        if (expires > 0 && System.currentTimeMillis() > expires) {
            return skillRunFailure("SKILL_EXPIRED",
                    "技能 " + id + " 已过保留期（expires_ms=" + expires + "），请重新录制或重新教入",
                    new JSONObject().put("skill_id", id).put("expires_ms", expires), null);
        }
        // 3) 重放次数上限
        int replayCount = skill.optInt("replay_count", 0);
        int maxReplays = skill.optInt("max_replays", 0) > 0
                ? skill.optInt("max_replays", 0) : TrajectoryStore.DEFAULT_MAX_REPLAYS;
        if (replayCount >= maxReplays) {
            return skillRunFailure("SKILL_REPLAY_LIMIT",
                    "技能 " + id + " 已达最大重放次数 " + maxReplays
                            + "（replay_count=" + replayCount + "）；如确需继续请重新教入新版本或调高 max_replays",
                    new JSONObject().put("skill_id", id).put("replay_count", replayCount)
                            .put("max_replays", maxReplays), null);
        }
        // 4) 连续失败熔断
        int failStreak = skill.optInt("fail_streak", 0);
        int maxFailStreak = skill.optInt("max_fail_streak", 0) > 0
                ? skill.optInt("max_fail_streak", 0) : TrajectoryStore.DEFAULT_MAX_FAIL_STREAK;
        if (failStreak >= maxFailStreak) {
            return skillRunFailure("SKILL_CIRCUIT_OPEN",
                    "技能 " + id + " 连续失败 " + failStreak + " 次（阈值 " + maxFailStreak
                            + "），已熔断停止重放；请排查页面/参数或重新教入新版本（会重置熔断计数）",
                    new JSONObject().put("skill_id", id).put("fail_streak", failStreak)
                            .put("max_fail_streak", maxFailStreak), null);
        }
        // 5) 页面条件与所属应用（重放前重新校验，不信任录制时状态）
        String appPkg = skill.optString("app_package", "").trim();
        boolean startsWithLaunch = false;
        JSONObject firstStep = steps.optJSONObject(0);
        if (firstStep != null && "launch_app".equals(firstStep.optString("type", ""))) {
            startsWithLaunch = true;
        }
        try {
            String preStr = skill.optString("precondition", "").trim();
            if (!preStr.isEmpty()) {
                JSONObject preObj;
                try {
                    preObj = new JSONObject(preStr);
                } catch (Exception pe) {
                    preObj = null;
                }
                if (preObj != null) {
                    AgentModels.Condition cond = AgentModels.parseCondition(preObj);
                    if (!cond.isEmpty()) {
                        Verifier.VerifyResult r = agentRuntime.verifier(display).verifyNow(cond);
                        if (!r.success) {
                            return skillRunFailure("SKILL_PRECONDITION_FAILED",
                                    "技能 " + id + " 页面前置条件不满足：" + r.detail,
                                    new JSONObject().put("skill_id", id)
                                            .put("precondition", preObj)
                                            .put("detail", r.detail == null ? "" : r.detail),
                                    safeSnapshot(display));
                        }
                    }
                }
            }
        } catch (AgentModels.ProtocolException pe) {
            return skillRunFailure("SKILL_PRECONDITION_FAILED",
                    "技能 " + id + " 的 precondition 不合法：" + pe.getMessage(),
                    new JSONObject().put("skill_id", id), safeSnapshot(display));
        }
        if (!appPkg.isEmpty() && !startsWithLaunch) {
            PerceptionProvider.Snapshot cur = safeSnapshot(display);
            String fg = cur == null || cur.foregroundPackage == null ? "" : cur.foregroundPackage;
            if (!appPkg.equals(fg)) {
                return skillRunFailure("SKILL_PRECONDITION_FAILED",
                        "技能 " + id + " 所属应用为 " + appPkg + "，当前前台为 "
                                + (fg.isEmpty() ? "未知" : fg) + "，页面前置不匹配，拒绝直接重放",
                        new JSONObject().put("skill_id", id)
                                .put("expected_package", appPkg)
                                .put("foreground_package", fg),
                        cur);
            }
        }

        // 6) 参数替换 + 组装计划（接受传入 task_id/plan_id 以支持确认后原样重发）
        JSONArray actions = TrajectoryStore.applyParams(steps, params);
        long ts = System.currentTimeMillis();
        String taskId = args.optString("task_id", "").trim();
        if (taskId.isEmpty()) {
            taskId = "skill-" + ts;
        }
        String planId = args.optString("plan_id", "").trim();
        if (planId.isEmpty()) {
            planId = id.replace('/', '_') + "-r" + (ts / 1000);
        }
        JSONObject planJson = new JSONObject()
                .put("protocol_version", "1.0")
                .put("task_id", taskId)
                .put("plan_id", planId)
                .put("goal", skill.optString("intent_desc", id))
                .put("actions", actions);
        // 新协议（Stage 4）：based_on_state_version 必填（取自 agent_get_state），缺失由设备端 INVALID_PLAN 拒绝
        if (args.has("based_on_state_version") && !args.isNull("based_on_state_version")) {
            planJson.put("based_on_state_version", args.opt("based_on_state_version"));
        }

        // 副作用技能保护：含发送/删除/支付/发布等动作的技能禁止冷启动自动重放
        boolean sideEffects = RiskPolicy.stepsContainSideEffects(steps, appPkg)
                || RiskPolicy.stepsContainSideEffects(steps, "");
        boolean autoResetRequested = skill.optBoolean("auto_reset_retry", false);
        boolean autoResetAllowed = autoResetRequested && !sideEffects && !appPkg.isEmpty();
        boolean autoResetDisabled = autoResetRequested && sideEffects;

        // 6.1) Skill Runtime：总超时预算（workflow.timeout_ms；覆盖计划执行 + 自动复位重试 + 终态校验）
        int totalTimeoutMs = Math.max(0, Math.min(180000, skill.optInt("total_timeout_ms", 0)));
        final long deadlineUptime = totalTimeoutMs > 0
                ? android.os.SystemClock.uptimeMillis() + totalTimeoutMs : 0L;
        // 6.2) Skill Runtime：verifier.json 终态校验（占位符用实际参数替换；配置非法则执行前拒绝，不产生动作）
        JSONObject verifyTemplate = skill.optJSONObject("verify");
        JSONObject verifyResolved = null;
        AgentModels.Condition verifyCond = null;
        if (verifyTemplate != null && verifyTemplate.length() > 0) {
            try {
                verifyResolved = SkillRuntimePolicy.resolveVerifier(verifyTemplate, params);
                if (verifyResolved.length() > 0) {
                    verifyCond = AgentModels.parseCondition(verifyResolved);
                }
            } catch (Exception ve) {
                return skillRunFailure("SKILL_PRECONDITION_FAILED",
                        "技能 " + id + " 的 verifier 不合法："
                                + (ve.getMessage() == null ? ve.toString() : ve.getMessage()),
                        new JSONObject().put("skill_id", id).put("verifier", verifyTemplate), null);
            }
        }
        // 6.3) Skill Runtime：fallback.on_failure（replan=失败后重新规划；abort=中止并禁用自动冷启动重试）
        String onFailure = SkillRuntimePolicy.normalizeOnFailure(
                skill.optString("fallback_on_failure", SkillRuntimePolicy.ON_FAILURE_REPLAN));
        boolean abortOnFailure = SkillRuntimePolicy.ON_FAILURE_ABORT.equals(onFailure);

        JSONObject out;
        long firstRemain = totalTimeoutMs > 0 ? deadlineUptime - android.os.SystemClock.uptimeMillis() : 0L;
        if (totalTimeoutMs > 0 && firstRemain <= 0) {
            out = new JSONObject()
                    .put("final_status", AgentRuntime.ST_TOTAL_TIMEOUT)
                    .put("timeout_kind", "total_timeout")
                    .put("total_timeout_ms", totalTimeoutMs)
                    .put("task_id", taskId).put("plan_id", planId)
                    .put("error", "超过技能总超时上限 " + totalTimeoutMs + "ms（执行前）");
        } else {
            out = totalTimeoutMs > 0
                    ? executePlanJson(planJson, display, false, firstRemain, false)
                    : executePlanJson(planJson, display, false, 0L, false);
        }
        String fs = out.optString("final_status", "");
        JSONArray resArr = out.optJSONArray("results");
        int doneSteps = resArr == null ? 0 : resArr.length();
        boolean preReject = "STALE_PLAN".equals(fs) || "DEVICE_BUSY".equals(fs)
                || "DUPLICATE_PLAN".equals(fs) || "INVALID_PLAN".equals(fs)
                || ("NEED_CONFIRMATION".equals(fs) && doneSteps == 0);
        boolean success = "SUCCESS".equals(fs);
        // 执行成功后做 verifier 终态校验：不通过改判 SKILL_VERIFIER_FAILED（或总超时 TOTAL_TIMEOUT）
        if (success && verifyCond != null && !verifyCond.isEmpty()) {
            success = applySkillVerifier(out, id, verifyResolved, verifyCond, display,
                    deadlineUptime, totalTimeoutMs);
        }

        // 失败自愈：仅无副作用技能、非前置拒绝且 fallback.on_failure≠abort 时，强杀目标应用冷启动后自动重跑一次
        boolean retried = false;
        if (!success && !preReject && autoResetAllowed && !abortOnFailure) {
            long retryRemain = totalTimeoutMs > 0 ? deadlineUptime - android.os.SystemClock.uptimeMillis() : 0L;
            if (totalTimeoutMs > 0 && retryRemain <= 0) {
                out.put("auto_reset_retry_error", "超过技能总超时上限 " + totalTimeoutMs + "ms（自动复位重试前）");
            } else {
                JSONArray stepsRetry = new JSONArray(steps.toString());
                injectForceStop(stepsRetry, appPkg);
                JSONArray actions2 = TrajectoryStore.applyParams(stepsRetry, params);
                long ts2 = System.currentTimeMillis();
                JSONObject planJson2 = new JSONObject()
                        .put("protocol_version", "1.0")
                        .put("task_id", taskId + "-reset" + ts2)
                        .put("plan_id", planId + "-reset" + ts2)
                        .put("goal", skill.optString("intent_desc", id))
                        .put("actions", actions2);
                if (planJson.has("based_on_state_version")) {
                    planJson2.put("based_on_state_version", planJson.opt("based_on_state_version"));
                }
                JSONObject out2 = totalTimeoutMs > 0
                        ? executePlanJson(planJson2, display, false, retryRemain, false)
                        : executePlanJson(planJson2, display, false, 0L, false);
                boolean ok2 = "SUCCESS".equals(out2.optString("final_status"));
                if (ok2 && verifyCond != null && !verifyCond.isEmpty()) {
                    ok2 = applySkillVerifier(out2, id, verifyResolved, verifyCond, display,
                            deadlineUptime, totalTimeoutMs);
                }
                if (ok2) {
                    out = out2.put("auto_reset_retry", true);
                    success = true;
                    retried = true;
                } else {
                    out.put("auto_reset_retry_error", out2.optString("error", out2.optString("final_status", "")));
                }
            }
        }
        if (autoResetDisabled) {
            out.put("auto_reset_retry_disabled", "side_effect_skill");
        } else if (abortOnFailure && autoResetAllowed && !out.has("auto_reset_retry_disabled")) {
            out.put("auto_reset_retry_disabled", "fallback_abort");
        }
        // 失败恢复策略：非前置拒绝且执行失败时写入 fallback_on_failure / aborted / replan_required / replan_hint
        if (!success && !preReject) {
            SkillRuntimePolicy.applyFailureFallback(out, onFailure);
        }

        // 7) 回写统计（前置拒绝不计入重放次数/失败熔断）
        JSONObject stats = new JSONObject();
        if (!preReject) {
            stats = store.recordReplayResult(id, success);
            RuntimeMetrics.recordSkillReplay();
        }
        StringBuilder sb = new StringBuilder();
        sb.append("技能执行 ").append(id)
                .append("：final_status=").append(out.optString("final_status", "?"))
                .append(retried ? "（首次失败后已自动复位重试成功）" : "");
        if (preReject) {
            sb.append("（前置拒绝，未计入重放统计/失败熔断）");
        } else if (success) {
            sb.append("（统计：成功 +1，replay_count=").append(stats.optInt("replay_count", replayCount + 1))
                    .append("）");
        } else {
            sb.append("（统计：失败 +1，fail_streak=").append(stats.optInt("fail_streak", failStreak + 1))
                    .append('/').append(maxFailStreak).append("）");
        }
        if (autoResetDisabled) {
            sb.append("\nauto_reset_retry 已忽略：技能包含发送/删除/支付/发布等副作用动作，禁止冷启动自动重放；副作用动作需逐动作确认。");
        } else if ("fallback_abort".equals(out.optString("auto_reset_retry_disabled", ""))) {
            sb.append("\nauto_reset_retry 已忽略：技能 fallback.on_failure=abort，本次失败已中止，不再自动冷启动重试。");
        }
        if (totalTimeoutMs > 0) {
            sb.append("\n总超时上限：").append(totalTimeoutMs).append("ms");
            if (out.has("timeout_kind")) {
                sb.append("（已触发总超时 timeout_kind=").append(out.optString("timeout_kind")).append("）");
            }
        }
        if (out.has("verifier_ok")) {
            sb.append("\n终态校验（verifier）：").append(out.optBoolean("verifier_ok", false) ? "通过" : "未通过");
            if (out.has("verifier_detail")) {
                sb.append("，detail=").append(out.optString("verifier_detail"));
            }
        }
        if (out.has("fallback_on_failure")) {
            sb.append("\n失败恢复策略 fallback.on_failure=").append(out.optString("fallback_on_failure"))
                    .append(out.optBoolean("aborted", false)
                            ? "：本次技能执行已中止（aborted=true），不再自动重新规划"
                            : "：请基于 current_state 重新观察并规划后续动作（replan_required=true）");
        }
        JSONObject content0 = new JSONObject();
        content0.put("skill_id", id)
                .put("task_id", out.optString("task_id", taskId))
                .put("plan_id", out.optString("plan_id", planId))
                .put("final_status", out.optString("final_status", "?"));
        if (!preReject) {
            content0.put("replay_count", stats.optInt("replay_count", replayCount + 1));
            content0.put("fail_streak", stats.optInt("fail_streak", success ? 0 : failStreak + 1));
        }
        if (autoResetDisabled) {
            content0.put("auto_reset_retry_disabled", "side_effect_skill");
        } else if ("fallback_abort".equals(out.optString("auto_reset_retry_disabled", ""))) {
            content0.put("auto_reset_retry_disabled", "fallback_abort");
        }
        if (retried) {
            content0.put("auto_reset_retry", true);
        }
        if (totalTimeoutMs > 0) {
            content0.put("total_timeout_ms", totalTimeoutMs);
        }
        if (out.has("timeout_kind")) {
            content0.put("timeout_kind", out.optString("timeout_kind"));
        }
        if (out.has("verifier_ok")) {
            content0.put("verifier_ok", out.optBoolean("verifier_ok", false));
        }
        if (out.has("fallback_on_failure")) {
            content0.put("fallback_on_failure", out.optString("fallback_on_failure"));
            content0.put("fallback_action", out.optString("fallback_action"));
            content0.put("replan_required", out.optBoolean("replan_required", false));
            if (out.optBoolean("aborted", false)) {
                content0.put("aborted", true);
            }
        }
        sb.append('\n').append(content0);
        JSONArray content = new JSONArray();
        content.put(textObject(sb.toString()));
        JSONArray more = formatPlanResult(out);
        for (int i = 0; i < more.length(); i++) {
            content.put(more.opt(i));
        }
        return content;
    }

    /**
     * Skill Runtime：verifier.json 终态校验（计划执行成功或自动复位重试成功后调用）。
     * 通过返回 true；不通过时改写 out.final_status（SKILL_VERIFIER_FAILED / TOTAL_TIMEOUT）并返回 false。
     */
    private boolean applySkillVerifier(JSONObject out, String skillId, JSONObject verifyResolved,
                                       AgentModels.Condition cond, int display,
                                       long deadlineUptime, int totalTimeoutMs) {
        long remain = deadlineUptime > 0
                ? deadlineUptime - android.os.SystemClock.uptimeMillis() : 5000L;
        try {
            if (deadlineUptime > 0 && remain <= 0) {
                out.put("final_status", AgentRuntime.ST_TOTAL_TIMEOUT);
                out.put("status", AgentRuntime.ST_TOTAL_TIMEOUT);
                out.put("timeout_kind", "total_timeout");
                out.put("total_timeout_ms", totalTimeoutMs);
                out.put("verifier_ok", false);
                if (verifyResolved != null) out.put("verifier_condition", verifyResolved);
                out.put("error", "动作已执行，但超过技能总超时上限 " + totalTimeoutMs + "ms（终态校验前）");
                return false;
            }
            int waitMs = (int) Math.min(5000L, Math.max(0L, remain));
            final long dl = deadlineUptime;
            java.util.function.BooleanSupplier timeoutCancel =
                    () -> dl > 0 && android.os.SystemClock.uptimeMillis() >= dl;
            Verifier.VerifyResult vr = agentRuntime.verifier(display).verifyWait(cond, waitMs, 300, timeoutCancel);
            boolean timedOut = dl > 0 && android.os.SystemClock.uptimeMillis() >= dl;
            out.put("verifier", vr.toJson());
            out.put("verifier_ok", vr.success);
            if (verifyResolved != null) out.put("verifier_condition", verifyResolved);
            if (vr.success) {
                return true;
            }
            String detail = vr.detail == null ? "" : vr.detail;
            out.put("verifier_detail", detail);
            if (timedOut) {
                out.put("final_status", AgentRuntime.ST_TOTAL_TIMEOUT);
                out.put("status", AgentRuntime.ST_TOTAL_TIMEOUT);
                out.put("timeout_kind", "total_timeout");
                out.put("total_timeout_ms", totalTimeoutMs);
                out.put("error", "动作已执行，但超过技能总超时上限 " + totalTimeoutMs + "ms（终态校验期间）");
            } else {
                out.put("final_status", "SKILL_VERIFIER_FAILED");
                out.put("status", "SKILL_VERIFIER_FAILED");
                out.put("error", "技能 " + skillId + " 终态校验（verifier）未通过：" + detail);
                out.put("replan_hint", "技能 verifier 终态条件未满足（detail=" + detail
                        + "）：动作已执行完毕但页面未达到目标状态，请依据 current_state 重新观察后再决定后续动作；"
                        + "若涉及副作用，请先向用户确认再继续，不要直接重放。");
                PerceptionProvider.Snapshot snap = safeSnapshot(display);
                if (snap != null) out.put("current_state", snap.toJson());
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private PerceptionProvider.Snapshot safeSnapshot(int display) {
        try {
            return agentRuntime.perception(display).snapshotLight();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 技能重放前置拒绝的统一输出（带错误码，便于调用方/测试识别） */
    private JSONArray skillRunFailure(String code, String message, JSONObject extra,
                                      PerceptionProvider.Snapshot snapshot) throws Exception {
        JSONObject out = new JSONObject();
        out.put("status", code);
        out.put("final_status", code);
        out.put("error", message);
        if (extra != null) {
            java.util.Iterator<String> it = extra.keys();
            while (it.hasNext()) {
                String k = it.next();
                out.put(k, extra.opt(k));
            }
        }
        if (snapshot != null) {
            out.put("current_state", snapshot.toJson());
        }
        out.put("replan_hint", "技能重放被拒绝：" + message
                + (snapshot == null ? "" : "（当前 state_version=" + snapshot.stateVersion
                + "，state_hash=" + snapshot.stateHash + "）")
                + "。请先依据 current_state 调整页面或参数，或重新教入技能。");
        return formatPlanResult(out);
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
            int maxR = s.optInt("max_replays", 0) > 0 ? s.optInt("max_replays", 0) : TrajectoryStore.DEFAULT_MAX_REPLAYS;
            int maxF = s.optInt("max_fail_streak", 0) > 0
                    ? s.optInt("max_fail_streak", 0) : TrajectoryStore.DEFAULT_MAX_FAIL_STREAK;
            sb.append(i + 1).append(". ").append(s.optString("skill_id"))
                    .append(" [").append(s.optString("source")).append("] v").append(s.optInt("version", 1))
                    .append(" 成功").append(s.optInt("success_count", 0))
                    .append("/失败").append(s.optInt("fail_count", 0))
                    .append(" 重放").append(s.optInt("replay_count", 0)).append('/').append(maxR)
                    .append(" 连败").append(s.optInt("fail_streak", 0)).append('/').append(maxF);
            if ("draft".equals(s.optString("review_state", ""))) {
                sb.append(" 草稿待审阅");
            }
            if (s.optBoolean("redacted", false)) {
                sb.append(" 已脱敏");
            }
            if ("package".equals(s.optString("source", ""))) {
                String pv = s.optString("package_version", "");
                if (!pv.isEmpty()) {
                    sb.append(" 技能包v").append(pv);
                }
                JSONArray perms = s.optJSONArray("permissions");
                if (perms != null && perms.length() > 0) {
                    sb.append(" 权限").append(perms);
                }
            }
            long exp = s.optLong("expires_ms", 0);
            if (exp > 0) {
                sb.append(" 过期=").append(exp);
            }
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
        sb.append("用 agent_skill_run 执行（需 params），agent_skill_save 教入/覆盖，agent_skill_delete 删除，");
        sb.append("agent_skill_cleanup 清理过期/超量的 recorded 轨迹。\n");
        sb.append("recorded 轨迹是技能草稿（review_state=draft，7 天后过期）：先向用户展示意图/步骤/参数并征得同意，");
        sb.append("再用 agent_skill_adopt(draft_id, action=accept) 收下转为长期 taught 技能（可带改写的 intent_desc/skill_id），或 action=discard 丢弃。");
        sb.append("\nsource=package 为 Skill 标准 v1 技能包：用 agent_skill_package_list 查看/agent_skill_package_install 安装/agent_skill_package_uninstall 卸载，同样用 agent_skill_run 执行。");
        content.put(textObject(sb.toString()));
        return content;
    }

    private JSONArray toolAgentSkillSave(JSONObject args) throws Exception {
        JSONObject skill = args == null ? null : args.optJSONObject("skill");
        if (skill == null) {
            throw new IllegalArgumentException("缺少 skill 对象（{skill_id, steps, ...}）");
        }
        TrajectoryStore store = TrajectoryStore.get();
        String sid = skill.optString("skill_id", "").trim();
        if (isInstalledPackageSkill(sid)) {
            throw new ToolFailure("skill_id「" + sid + "」已被已安装技能包占用（source=package，文件包为源）："
                    + "请换一个 skill_id，或先用 agent_skill_package_uninstall 卸载该技能包");
        }
        store.upsertSkill(skill);
        JSONObject saved = store.getSkill(sid);
        int maxR = saved == null || saved.optInt("max_replays", 0) <= 0
                ? TrajectoryStore.DEFAULT_MAX_REPLAYS : saved.optInt("max_replays", 0);
        int maxF = saved == null || saved.optInt("max_fail_streak", 0) <= 0
                ? TrajectoryStore.DEFAULT_MAX_FAIL_STREAK : saved.optInt("max_fail_streak", 0);
        StringBuilder sb = new StringBuilder();
        sb.append("技能已保存：").append(sid)
                .append("（").append(skill.optJSONArray("steps") == null ? 0 : skill.optJSONArray("steps").length())
                .append(" 步，参数 ").append(skill.optJSONArray("params") == null ? "[]" : skill.optJSONArray("params").toString())
                .append("，版本 v").append(saved == null ? 1 : saved.optInt("version", 1))
                .append("，重放上限 ").append(maxR)
                .append("，熔断阈值 ").append(maxF)
                .append("，失败恢复 ").append(saved == null ? "replan"
                        : saved.optString("fallback_on_failure", "replan"));
        if (saved != null && saved.optBoolean("redacted", false)) {
            sb.append("，已脱敏");
        }
        long exp = saved == null ? 0 : saved.optLong("expires_ms", 0);
        if (exp > 0) {
            sb.append("，过期时间=").append(exp);
        }
        sb.append("）。用 agent_skill_run 执行；覆盖会递增版本并重置重放计数/熔断；含副作用动作的技能不会自动冷启动重试。");
        return textContent(sb.toString());
    }

    private JSONArray toolAgentSkillDelete(JSONObject args) throws Exception {
        String id = args == null ? "" : args.optString("skill_id", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        if (isInstalledPackageSkill(id)) {
            throw new ToolFailure("「" + id + "」是已安装技能包（source=package，文件包为源），不能用 agent_skill_delete 删除；"
                    + "请使用 agent_skill_package_uninstall（可只卸某个版本或整包）");
        }
        boolean ok = TrajectoryStore.get().deleteSkill(id);
        JSONArray content = new JSONArray();
        content.put(textObject(ok ? "已删除技能：" + id : "技能不存在：" + id));
        return content;
    }

    // ------------------------------------------------------------ Skill 标准 v1 技能包（Skill Registry）

    /** 该 skill_id 是否属于 SkillRegistry 已安装技能包（文件包为源，不能用 save/delete 直接改 SQLite 镜像） */
    private static boolean isInstalledPackageSkill(String id) {
        if (id == null || id.isEmpty()) {
            return false;
        }
        try {
            return SkillRegistry.get().isInstalled(id);
        } catch (Throwable t) {
            return false;
        }
    }

    private static SkillRegistry skillRegistry() throws ToolFailure {
        try {
            return SkillRegistry.get();
        } catch (Throwable t) {
            throw new ToolFailure("技能仓库未初始化（SkillRegistry 不可用）");
        }
    }

    private static JSONObject requirePackageArg(JSONObject args) {
        JSONObject pkg = args == null ? null : args.optJSONObject("package");
        if (pkg == null) {
            throw new IllegalArgumentException("缺少 package 对象（标准技能包 {manifest, input_schema, workflow, verifier?, skill_md?}）");
        }
        return pkg;
    }

    /** 技能包 dry-run 校验：不落盘、不改索引，返回结构/权限/占位符/环境/升降级报告 */
    private JSONArray toolAgentSkillPackageValidate(JSONObject args) throws Exception {
        JSONObject bundle = requirePackageArg(args);
        SkillRegistry reg = skillRegistry();
        JSONObject report = reg.dryRun(bundle);
        boolean valid = report.optBoolean("valid", false);
        StringBuilder sb = new StringBuilder();
        sb.append(valid ? "技能包校验通过（可用 agent_skill_package_install 安装）" : "技能包校验未通过");
        JSONObject mf = report.optJSONObject("manifest");
        if (mf != null) {
            sb.append("\nid=").append(mf.optString("id"))
                    .append("  version=").append(mf.optString("version"))
                    .append("  name=").append(mf.optString("name"))
                    .append("  risk=").append(mf.optString("risk"))
                    .append("  steps=").append(mf.optInt("steps", 0));
            String desc = mf.optString("description", "");
            if (!desc.isEmpty()) {
                sb.append("\n说明：").append(desc);
            }
            String author = mf.optString("author", "");
            if (!author.isEmpty()) {
                sb.append("\n作者：").append(author);
            }
            sb.append("\n声明权限：").append(mf.optJSONArray("permissions"))
                    .append("\n工作流需要权限：").append(report.optJSONArray("required_permissions"))
                    .append("\n参数（必填）：").append(mf.optJSONArray("required_params"))
                    .append("  全部：").append(mf.optJSONArray("params"))
                    .append("\n所属应用：").append(mf.optString("app_package", ""))
                    .append("\n已安装该版本=").append(mf.optBoolean("already_installed", false))
                    .append("  会降级=").append(mf.optBoolean("would_downgrade", false))
                    .append("  已装版本=").append(mf.optJSONArray("installed_versions"));
        }
        JSONArray errs = report.optJSONArray("errors");
        if (errs != null && errs.length() > 0) {
            sb.append("\n错误：\n").append(errs.toString(2));
        }
        JSONArray warns = report.optJSONArray("warnings");
        if (warns != null && warns.length() > 0) {
            sb.append("\n提示：\n").append(warns.toString(2));
        }
        if (valid && mf != null) {
            sb.append("\n提醒：安装前请把权限/风险等级/步骤数展示给用户并征得同意；manifest.permissions 只是能力声明，执行时仍由设备端 RiskPolicy 逐动作判定与确认。");
        }
        sb.append("\n完整结果 JSON：\n").append(report.toString(2));
        return textContent(sb.toString());
    }

    /** 安装技能包：完整校验 → 原子写入版本目录 → 更新索引 → 同步轨迹库镜像（当前生效版本时） */
    private JSONArray toolAgentSkillPackageInstall(JSONObject args) throws Exception {
        JSONObject bundle = requirePackageArg(args);
        boolean activate = args == null || args.optBoolean("activate", true);
        boolean allowDowngrade = args != null && args.optBoolean("allow_downgrade", false);
        SkillRegistry reg = skillRegistry();
        SkillPackage pkg;
        try {
            pkg = reg.install(bundle, activate, allowDowngrade);
        } catch (SkillValidationException e) {
            throw new ToolFailure("技能包安装失败（" + e.code + "）：" + e.getMessage());
        }
        SkillManifest m = pkg.manifest();
        String id = m.id;
        String ver = m.version;
        String current = reg.currentVersion(id);
        JSONArray versions = reg.versions(id);
        boolean isCurrent = ver.equals(current);
        boolean synced = false;
        if (isCurrent) {
            try {
                TrajectoryStore.get().upsertPackageSkill(pkg.toSkillRecord());
                synced = true;
            } catch (Throwable t) {
                Log.w(TAG, "skill package store sync failed", t);
            }
        }
        try {
            AuditLog.write("skill_package_install", new JSONObject()
                    .put("skill_id", id).put("version", ver).put("current", current)
                    .put("activate", activate).put("allow_downgrade", allowDowngrade)
                    .put("risk", m.risk).put("permissions", new JSONArray(m.permissions)));
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append("技能包已安装：").append(id).append('@').append(ver)
                .append("（name=").append(m.name)
                .append("，risk=").append(m.risk)
                .append("，权限=").append(m.permissions)
                .append("，步骤=").append(pkg.workflow().steps.length())
                .append("，参数=").append(pkg.schema().propertyNames())
                .append("，当前生效版本=").append(current)
                .append("，已装版本=").append(versions).append("）。");
        if (!isCurrent) {
            sb.append("\n注意：activate=false，本次安装的 ").append(ver)
                    .append(" 未生效（当前仍为 ").append(current)
                    .append("）；需要时可 agent_skill_package_activate(skill_id=").append(id)
                    .append(", version=").append(ver).append(") 切换。");
        }
        if (!pkg.warnings().isEmpty()) {
            sb.append("\n提示：").append(pkg.warnings());
        }
        sb.append("\n执行：agent_skill_run(skill_id=\"").append(id)
                .append("\", params={...}, based_on_state_version=...)（不传版本时使用当前生效版本）。");
        sb.append("\n说明：manifest.permissions 仅为该包所需能力声明，不构成动作授权；执行仍走公共计划路径，"
                + "逐动作 RiskPolicy、设备端确认、AppGuard、状态版本校验与副作用保护全部保留，技能包不具备 Shell/文件权限。");
        if (isCurrent && !synced) {
            sb.append("\n注意：轨迹库镜像同步失败，执行前请重启 App 以完成同步（否则 agent_skill_run 可能暂不可用）。");
        }
        return textContent(sb.toString());
    }

    /** 列出已安装技能包（含版本并存情况、权限、参数与执行统计） */
    private JSONArray toolAgentSkillPackageList(JSONObject args) throws Exception {
        SkillRegistry reg = skillRegistry();
        JSONArray list = reg.list();
        if (list.length() == 0) {
            return textContent("技能仓库为空（filesDir/skills）。标准技能包 = manifest.json + input.schema.json + workflow.json "
                    + "+ verifier.json + skill.md；先用 agent_skill_package_validate 校验，再 agent_skill_package_install 安装。");
        }
        StringBuilder sb = new StringBuilder();
        sb.append("技能仓库已安装 ").append(list.length()).append(" 个标准技能包（Skill 标准 v1）：\n");
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it == null) {
                continue;
            }
            sb.append(i + 1).append(". ").append(it.optString("skill_id"))
                    .append(" current=").append(it.optString("current"))
                    .append(" versions=").append(it.optJSONArray("versions"))
                    .append("  ").append(it.optString("name"))
                    .append(" risk=").append(it.optString("risk"))
                    .append(" steps=").append(it.optInt("steps", 0))
                    .append(" 权限=").append(it.optJSONArray("permissions"))
                    .append(" 参数=").append(it.optJSONArray("params"));
            if (it.has("error")) {
                sb.append(" 错误=").append(it.optString("error"));
            }
            JSONObject st = null;
            try {
                st = TrajectoryStore.get().getSkill(it.optString("skill_id"));
            } catch (Throwable ignored) {
            }
            if (st != null) {
                sb.append(" 成功").append(st.optInt("success_count", 0))
                        .append("/失败").append(st.optInt("fail_count", 0))
                        .append(" 重放").append(st.optInt("replay_count", 0));
            }
            String desc = it.optString("description", "");
            if (!desc.isEmpty()) {
                sb.append("  ").append(desc.length() > 40 ? desc.substring(0, 40) + "…" : desc);
            }
            sb.append('\n');
        }
        sb.append("执行用 agent_skill_run（不传版本 = current）；版本切换 agent_skill_package_activate；"
                + "导出 agent_skill_package_export；卸载 agent_skill_package_uninstall。\n");
        sb.append("完整结果 JSON：\n").append(list.toString(2));
        return textContent(sb.toString());
    }

    /** 切换当前生效版本（回退/灰度并存），并把该版本同步进轨迹库（重置重放计数与熔断） */
    private JSONArray toolAgentSkillPackageActivate(JSONObject args) throws Exception {
        String id = args == null ? "" : args.optString("skill_id", "").trim();
        String ver = args == null ? "" : args.optString("version", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        if (ver.isEmpty()) {
            throw new IllegalArgumentException("缺少 version（已安装的 semver 版本号，如 1.0.0）");
        }
        SkillRegistry reg = skillRegistry();
        SkillPackage pkg;
        try {
            pkg = reg.activate(id, ver);
        } catch (SkillValidationException e) {
            throw new ToolFailure("切换版本失败（" + e.code + "）：" + e.getMessage());
        }
        boolean synced = false;
        try {
            TrajectoryStore.get().upsertPackageSkill(pkg.toSkillRecord());
            synced = true;
        } catch (Throwable t) {
            Log.w(TAG, "skill package store sync failed", t);
        }
        try {
            AuditLog.write("skill_package_activate", new JSONObject()
                    .put("skill_id", id).put("version", ver));
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append("已切换当前生效版本：").append(id).append(" → ").append(ver)
                .append("（已装版本=").append(reg.versions(id)).append("）。");
        if (!synced) {
            sb.append("\n注意：轨迹库镜像同步失败，请重启 App 完成同步。");
        }
        sb.append("\n用 agent_skill_run(skill_id=\"").append(id)
                .append("\", params={...}, based_on_state_version=...) 执行。");
        return textContent(sb.toString());
    }

    /** 导出技能包标准 JSON（可再分发/归档/作为 install 入参） */
    private JSONArray toolAgentSkillPackageExport(JSONObject args) throws Exception {
        String id = args == null ? "" : args.optString("skill_id", "").trim();
        String ver = args == null ? "" : args.optString("version", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        SkillRegistry reg = skillRegistry();
        JSONObject bundle;
        try {
            bundle = reg.exportBundle(id, ver.isEmpty() ? null : ver);
        } catch (SkillValidationException e) {
            throw new ToolFailure("导出失败（" + e.code + "）：" + e.getMessage());
        }
        String used = ver.isEmpty() ? reg.currentVersion(id) : ver;
        return textContent("技能包 " + id + "@" + used + " 导出 JSON（{manifest, input_schema, workflow, verifier, skill_md}，"
                + "可直接作为 agent_skill_package_install 的 package 入参）：\n" + bundle.toString(2));
    }

    /** 卸载技能包（按版本或整包），并同步轨迹库镜像 */
    private JSONArray toolAgentSkillPackageUninstall(JSONObject args) throws Exception {
        String id = args == null ? "" : args.optString("skill_id", "").trim();
        String ver = args == null ? "" : args.optString("version", "").trim();
        if (id.isEmpty()) {
            throw new IllegalArgumentException("缺少 skill_id");
        }
        SkillRegistry reg = skillRegistry();
        JSONObject res;
        try {
            res = reg.uninstall(id, ver.isEmpty() ? null : ver);
        } catch (SkillValidationException e) {
            throw new ToolFailure("卸载失败（" + e.code + "）：" + e.getMessage());
        }
        try {
            TrajectoryStore store = TrajectoryStore.get();
            String cur = res.optString("current", "");
            if (cur.isEmpty()) {
                JSONObject existing = store.getSkill(id);
                if (existing != null && "package".equals(existing.optString("source", ""))) {
                    store.deleteSkill(id);
                }
            } else {
                try {
                    store.upsertPackageSkill(reg.get(id, cur).toSkillRecord());
                } catch (SkillValidationException ignored) {
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "skill package store sync failed", t);
        }
        try {
            AuditLog.write("skill_package_uninstall", new JSONObject()
                    .put("skill_id", id).put("version", ver).put("removed_all", res.optBoolean("removed_all", false)));
        } catch (Throwable ignored) {
        }
        StringBuilder sb = new StringBuilder();
        sb.append("技能包已卸载：").append(id)
                .append("（移除版本=").append(res.optJSONArray("removed_versions"))
                .append("，剩余版本=").append(res.optJSONArray("remaining_versions"))
                .append("，当前生效版本=").append(res.optString("current", ""))
                .append("，整包移除=").append(res.optBoolean("removed_all", false)).append("）。");
        sb.append("\n完整结果 JSON：\n").append(res.toString(2));
        return textContent(sb.toString());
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
        String fs = out.optString("final_status", out.optString("status", "?"));
        sb.append("计划执行结束：final_status=").append(fs);
        JSONArray results = out.optJSONArray("results");
        if (results != null) {
            sb.append("，动作结果 ").append(results.length()).append(" 条");
        }
        if (out.has("error")) {
            sb.append("\n失败原因：").append(out.optString("error"));
        }
        if (out.has("pending_confirmations")) {
            JSONArray pc = out.optJSONArray("pending_confirmations");
            sb.append("\n待确认动作（设备端 RiskPolicy 判定；需用户在手机确认卡片/通知上点『允许一次』，远程工具不能授权/放行）：\n")
                    .append(pc == null ? "[]" : pc.toString(2));
            String hint = out.optString("confirm_hint", "");
            if (!hint.isEmpty()) {
                sb.append('\n').append(hint);
            }
            if ("NEED_CONFIRMATION".equals(fs)) {
                sb.append("\n若为 agent_skill_run：确认后请用相同 skill_id、params 与本次返回的 task_id/plan_id 重新调用。");
            }
        }
        if (out.has("draft_hint")) {
            sb.append("\n技能草稿：").append(out.optString("draft_hint"));
        }
        if (out.has("needs_user")) {
            JSONArray nu = out.optJSONArray("needs_user");
            sb.append("\n需用户本人操作（应用级护栏 user_only，已停止且未执行这些动作；请把下面内容展示给用户由其在手机上完成，不要绕过）：\n")
                    .append(nu == null ? "[]" : nu.toString(2));
            String hh = out.optString("handoff_hint", "");
            if (!hh.isEmpty()) {
                sb.append('\n').append(hh);
            }
        }
        if (out.has("uncertain_actions")) {
            JSONArray ua = out.optJSONArray("uncertain_actions");
            sb.append("\n未核实生效的动作（effect_status=uncertain）：\n")
                    .append(ua == null ? "[]" : ua.toString(2));
            String vh = out.optString("verification_hint", "");
            if (!vh.isEmpty()) {
                sb.append('\n').append(vh);
            }
        }
        if (out.has("replan_hint")) {
            sb.append("\n").append(out.optString("replan_hint"));
            JSONObject cur = out.optJSONObject("current_state");
            if (cur != null) {
                sb.append("\n当前前台=").append(cur.optString("foreground_package", "?"))
                        .append(" state_version=").append(cur.optLong("state_version", -1));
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
        if (s.a11yEmpty) {
            sb.append("⚠ ").append(PerceptionProvider.Snapshot.a11yEmptyHint(s)).append('\n');
        }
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
        List<String> trustedPkgs = AgentPolicy.list(appContext);
        sb.append("\n信任应用白名单（agent_policy_whitelist 管理）：")
                .append(trustedPkgs.isEmpty() ? "（空，全部应用均按 RiskPolicy 逐动作确认）" : trustedPkgs.toString())
                .append("；白名单应用在前台时仅豁免中低风险动作的逐动作确认（trust_level=L1，原风险等级保留审计，高风险/有副作用动作永不豁免；仍保留 request_confirmation / STALE_PLAN / DEVICE_BUSY / 防重放）。");
        sb.append("\n应用级操作护栏（agent_app_guard 管理）：").append(AppGuard.describeSummary(appContext))
                .append("；user_only 应用不自动代操作（返回 NEEDS_USER 交还用户），confirm 应用的操作类动作强制逐动作确认（不受白名单/受信任令牌豁免）。");
        CallerContext.Caller curCaller = CallerContext.get();
        if (curCaller != null) {
            sb.append("\n当前调用方：").append(curCaller.name)
                    .append("（type=").append(curCaller.kind)
                    .append(curCaller.trusted ? "，已信任：跳过逐动作风险确认"
                            : (CallerContext.isTrusted(curCaller)
                            ? "，本次会话已记住信任（剩余 " + (CallerContext.remainingSessionTrust(curCaller) / 1000) + " 秒）：免逐动作确认"
                            : "，未信任：计划内非只读动作（含 tap/swipe/click_node/input_text 等中风险动作）都需逐动作确认，直接动作工具会弹手机确认卡片/通知并经用户确认后才执行"))
                    .append("）。");
        }
        sb.append("\n条件字段：visible_text / visible_text_contains / text_gone / text_equals / resource_id / ");
        sb.append("foreground_package / foreground_package_not / focused_edit / all / any\n");
        sb.append("建议：规划 5~8 步短计划，用 agent_execute_plan 提交，并把本次 state_version 原样填入计划 based_on_state_version");
        sb.append("（状态变化会返回 STALE_PLAN 且不执行任何动作）；高风险动作及未受信任调用方的中风险动作会返回 NEED_CONFIRMATION，同时设备端已在手机弹出确认卡片/通知：请让用户在手机上点『允许一次』后原样重发本计划；");
        sb.append("远程工具（agent_confirm_action 已废弃、agent_confirm_task 仅能取消）不能签发授权或放行，remember / remember_ms 参数也不能创建会话信任（信任只能在手机 App「设置」页配置）。");
        sb.append("执行失败会返回 current_state，基于它和新的 state_version 重新规划。\n");
        sb.append("补充：动作可设 optional=true（目标不存在/无法唯一确定时跳过继续，其余错误不跳过、确认照常）；");
        sb.append("动作结果带 effect_status（confirmed=观察到界面变化或输入回读一致；uncertain=返回成功但未核实生效）——");
        sb.append("uncertain 动作列在 uncertain_actions，必须先用 agent_get_state 核实是否已生效，不要直接重放；");
        sb.append("命中应用级护栏 user_only 会返回 NEEDS_USER（needs_user/handoff_hint），请交还用户手动完成。");
        content.put(textObject(sb.toString()));
        // APERT Runtime P5：登记状态服务时刻，供下一次 execute_plan 估算外部规划耗时（planning_latency_ms）
        try {
            RuntimeMetrics.noteStateServed();
        } catch (Throwable ignored) {
        }
        return content;
    }

    /**
     * 应答设备侧风险确认（第三轮改造 Stage 1 降权）：
     * 远程 MCP 工具不能放行任何确认（放行只能来自设备端用户在确认卡片/通知上的真实点击）；
     * grant=true → 明确拒绝并记审计；grant=false → 只能取消等待中的确认。
     */
    private JSONArray toolAgentConfirmTask(JSONObject args) throws Exception {
        String taskId = args.optString("task_id", "").trim();
        boolean grant = args.optBoolean("grant", false);
        String actionId = args.optString("action_id", "").trim();
        if (taskId.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 task_id");
        }
        if (grant) {
            AuditLog.write("agent_confirm_task_rejected", new JSONObject()
                    .put("task_id", taskId).put("action_id", actionId)
                    .put("reason", "remote_grant_forbidden"));
            return textContent("已拒绝：远程工具不能放行任何确认（grant=true 不再有效）。"
                    + "设备端确权必须由真实用户在手机确认卡片/通知上点击『允许一次/确认执行』完成；"
                    + "remember / remember_ms / ttl_ms 等参数不能创建或扩大信任。"
                    + "请让用户在手机上点击，或用 agent_cancel_confirmation 取消待确认项；"
                    + "可用 agent_get_pending_confirmation 查询待确认状态。");
        }
        String verdict = AgentConfirmation.cancelRemote(taskId, actionId.isEmpty() ? null : actionId);
        String msg;
        if ("denied".equals(verdict)) {
            msg = "已取消任务 " + taskId + (actionId.isEmpty() ? "" : " 动作 " + actionId)
                    + " 的等待中确认（按用户拒绝处理）";
        } else if ("already_resolved".equals(verdict)) {
            msg = "任务 " + taskId + " 的确认已被处理（可能已由用户在手机上点击或已超时）";
        } else {
            msg = "任务 " + taskId + " 当前没有等待中的确认请求";
        }
        return textContent(msg + "\n远程工具只能取消确认，不能放行；放行仅由设备端用户点击确认卡片/通知完成。");
    }

    /** 当前任务状态：全部活跃任务、display 占用、等待中的设备确认、有效动作授权；传 task_id 返回指定任务（含最近完成） */
    private JSONArray toolAgentTaskStatus(JSONObject args) throws Exception {
        String taskId = args == null ? "" : args.optString("task_id", "").trim();
        if (!taskId.isEmpty()) {
            JSONObject one = AgentRuntime.taskStatus(taskId);
            JSONObject out = new JSONObject();
            out.put("task_id", taskId);
            if (one == null) {
                out.put("found", false);
                out.put("message", "未找到任务 " + taskId + "（可能尚未执行或已超过最近记录保留范围）");
            } else {
                out.put("found", true);
                out.put("task", one);
            }
            return textContent(out.toString(2));
        }
        JSONArray running = AgentRuntime.runningTasks();
        JSONObject owners = AgentRuntime.displayOwners();
        JSONObject pending = AgentConfirmation.pendingList();
        JSONArray approvals = PlanApproval.pendingList();
        JSONArray grants = ActionGrants.activeGrants();
        JSONObject out = new JSONObject();
        out.put("running_tasks", running);
        out.put("display_owners", owners);
        out.put("pending_confirmations", pending);
        out.put("pending_approvals", approvals);
        out.put("device_approval_required", approvals.length() > 0);
        out.put("active_grants", grants);
        StringBuilder sb = new StringBuilder();
        if (running.length() == 0) {
            sb.append("当前没有正在执行的 Agent 任务。");
        } else {
            sb.append("正在执行 ").append(running.length()).append(" 个任务：");
            for (int i = 0; i < running.length(); i++) {
                JSONObject t = running.optJSONObject(i);
                if (t == null) continue;
                sb.append("\n- task_id=").append(t.optString("task_id"))
                        .append(" display=").append(t.optInt("display_id", 0))
                        .append(" 状态=").append(t.optString("status"))
                        .append(" 第 ").append(t.optInt("step_index", 0)).append('/')
                        .append(t.optInt("total_steps", 0)).append(" 步")
                        .append(" 当前动作=").append(t.optString("current_action_id", "-"))
                        .append(':').append(t.optString("current_type", "-"))
                        .append(" 开始于=").append(t.optLong("started_at", 0))
                        .append(" 可取消=").append(t.optBoolean("cancellable", false));
            }
        }
        if (owners.length() > 0) {
            sb.append("\n屏幕占用（display→task_id）：").append(owners.toString());
        }
        if (pending.length() > 0) {
            sb.append("\n等待设备侧风险确认（request_confirmation / 未受信任直接动作）：\n").append(pending.toString(2))
                    .append("\n放行只能由用户在手机确认卡片/通知上点按钮；远程工具（agent_confirm_task / agent_confirm_action）不能放行，")
                    .append("只能用 agent_cancel_confirmation 取消。");
        }
        if (approvals.length() > 0) {
            sb.append("\n待用户在手机确认的动作（设备端 RiskPolicy 判定，等待卡片/通知点击『允许一次』）：\n")
                    .append(approvals.toString(2))
                    .append("\n确认后原样重发计划即可执行该动作；远程工具不能签发授权（agent_confirm_action 已废弃）。");
        }
        if (grants.length() > 0) {
            sb.append("\n有效动作授权（仅由设备端用户确认签发，绑定任务实例/计划指纹/动作位置/动作摘要，单次消费）：\n").append(grants.toString(2));
        }
        sb.append("\n").append(out.toString(2));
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

    /** 取消任务：不持工具锁，可在计划执行中被调用；可传 display 校验任务所属屏幕 */
    private JSONArray toolAgentCancelTask(JSONObject args) throws Exception {
        String taskId = args.optString("task_id", "").trim();
        if (taskId.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 task_id");
        }
        Integer displayCheck = null;
        if (args.has("display") && !args.isNull("display")) {
            displayCheck = displayIdFromArgs(args);
        }
        JSONObject r = agentRuntime.requestCancel(taskId, displayCheck);
        boolean ok = r.optBoolean("ok", false);
        if (ok) {
            return textContent(r.optString("message", "已请求取消任务 " + taskId) + "\n" + r.toString(2));
        }
        return textContent("取消失败：" + r.optString("error", "未知原因") + "\n" + r.toString(2));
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

    /**
     * 【已废弃】登记动作级确认授权：第三轮改造 Stage 1 起，远程 MCP 不能签发任何 Grant。
     * 动作级授权只能由设备端用户在确认卡片/通知点击「允许一次」后，由设备端本地确认流程
     * （PlanApproval.respondLocal → ActionGrants.grant）签发；此处一律拒绝并记审计。
     */
    private JSONArray toolAgentConfirmAction(JSONObject args) throws Exception {
        String taskId = args.optString("task_id", "").trim();
        String planId = args.optString("plan_id", "").trim();
        String actionId = args.optString("action_id", "").trim();
        AuditLog.write("agent_confirm_action_rejected", new JSONObject()
                .put("task_id", taskId).put("plan_id", planId).put("action_id", actionId)
                .put("has_ttl", args.has("ttl_ms")).put("has_remember", args.has("remember")));
        return textContent("已废弃且不会生效：agent_confirm_action 不能再签发动作授权（设备端已移除远程签发能力）。"
                + "需要确认的动作在 NEED_CONFIRMATION 时已由设备端弹出手机确认卡片/通知："
                + "请让用户在手机上点『允许一次』，设备端会在本地绑定 task_instance_id + plan_fingerprint + action_index + action_digest（及 task_id / plan_id / action_id）并签发单次授权（不能跨任务实例/动作位置/参数复用）"
                + "（默认 120 秒有效），随后原样重发同一计划即可执行该动作。"
                + "可用 agent_get_pending_confirmation 查看待确认项与状态，agent_cancel_confirmation 取消。"
                + "ttl_ms / note / remember / remember_ms 参数均已失效，不能创建或扩大信任。");
    }

    /** 查询设备端待确认项：计划动作确认（PlanApproval）+ 等待中的确认门（AgentConfirmation）；只读、不返回 nonce */
    private JSONArray toolAgentGetPendingConfirmation(JSONObject args) throws Exception {
        String taskId = args == null ? "" : args.optString("task_id", "").trim();
        JSONArray approvals = PlanApproval.pendingList();
        JSONArray scoped = taskId.isEmpty() ? approvals : PlanApproval.pendingForTask(taskId);
        JSONObject waiting = AgentConfirmation.pendingList();
        JSONObject out = new JSONObject();
        out.put("pending_approvals", scoped);
        out.put("pending_confirmations", waiting);
        out.put("device_approval_required", approvals.length() > 0);
        out.put("note", "待确认项只能在手机确认卡片/通知上由用户点击『允许一次/确认执行』放行；"
                + "远程工具只能查询或取消（agent_confirm_task / agent_confirm_action 已不能放行或签发授权）。");
        return textContent(out.toString(2));
    }

    /** 取消设备端待确认项（远程只能取消，不能放行）；可传 action_id 只取消单个动作 */
    private JSONArray toolAgentCancelConfirmation(JSONObject args) throws Exception {
        String taskId = args == null ? "" : args.optString("task_id", "").trim();
        String actionId = args == null ? "" : args.optString("action_id", "").trim();
        if (taskId.isEmpty()) {
            throw new IllegalArgumentException("缺少参数 task_id");
        }
        int cancelledApprovals;
        String confirmVerdict;
        if (actionId.isEmpty()) {
            cancelledApprovals = PlanApproval.pendingForTask(taskId).length();
            PlanApproval.revokeTask(taskId);
            AgentConfirmation.cancelAllForTask(taskId);
            confirmVerdict = "cancelled";
        } else {
            cancelledApprovals = PlanApproval.revokeAction(taskId, actionId);
            confirmVerdict = AgentConfirmation.cancelRemote(taskId, actionId);
        }
        AuditLog.write("confirmation_remote_cancel", new JSONObject()
                .put("task_id", taskId).put("action_id", actionId)
                .put("cancelled_approvals", cancelledApprovals)
                .put("confirm_verdict", confirmVerdict == null ? "" : confirmVerdict));
        return textContent("已取消任务 " + taskId + (actionId.isEmpty() ? " 的全部待确认动作" : " 动作 " + actionId)
                + "：待确认动作 " + cancelledApprovals + " 条已撤销，确认门结果=" + confirmVerdict
                + "。远程只能取消，不能放行；放行仅由设备端用户点击确认卡片/通知完成。");
    }

    /** 端到端运行指标：任务成功率、耗时 P50/P95、MCP 往返、截图/验证/等待、DEVICE_BUSY/STALE_PLAN/确认等 */
    private JSONArray toolAgentMetrics(JSONObject args) throws Exception {
        String action = args == null ? "" : args.optString("action", "snapshot").trim().toLowerCase(Locale.US);
        if ("reset".equals(action)) {
            RuntimeMetrics.reset();
            return textContent("端到端指标已重置。\n" + RuntimeMetrics.snapshot().toString(2));
        }
        return textContent("端到端运行指标：\n" + RuntimeMetrics.snapshot().toString(2));
    }

    /** 设备端信任应用白名单：仅本机配置，白名单应用前台操作时跳过逐动作风险确认 */
    private JSONArray toolAgentPolicyWhitelist(JSONObject args) throws Exception {
        String action = args == null ? "" : args.optString("action", "list").trim().toLowerCase(Locale.US);
        List<String> packages = parsePackageList(args == null ? null : args.opt("packages"));
        StringBuilder sb = new StringBuilder();
        List<String> added = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        // 防止未受信任调用方通过修改白名单给自己提权：仅主令牌 / 受信任调用方 / 未启用鉴权模式可改
        if (!action.isEmpty() && !"list".equals(action)) {
            CallerContext.Caller c = CallerContext.get();
            boolean allowed = c != null && ("main".equals(c.kind) || "anonymous".equals(c.kind) || c.trusted);
            if (!allowed) {
                String who = c == null ? "未知调用方" : c.name;
                throw new IllegalArgumentException("权限不足：调用方「" + who
                        + "」的令牌未受信任，只能 list 查看信任应用白名单；add / remove / clear 仅允许主访问令牌或受信任调用方令牌执行"
                        + "（如需调整请在手机 App「设置」页的调用方令牌中开启信任，或使用主访问令牌）。");
            }
        }
        if (action.isEmpty() || "list".equals(action)) {
            // 仅查询
        } else if ("add".equals(action)) {
            if (packages.isEmpty()) {
                throw new IllegalArgumentException("缺少参数 packages：请传要加入白名单的应用包名数组或逗号分隔字符串，例如 [\"com.android.settings\"]");
            }
            List<String> invalid = new ArrayList<>();
            for (String p : packages) {
                if (!AgentPolicy.isValidPackage(p)) {
                    invalid.add(p);
                }
            }
            added = AgentPolicy.add(appContext, packages);
            sb.append("已加入信任白名单 ").append(added.size()).append(" 个应用");
            if (!invalid.isEmpty()) {
                sb.append("（忽略无效包名：").append(invalid).append("）");
            }
            sb.append("。\n");
            AuditLog.write("policy_whitelist_change", new JSONObject()
                    .put("action", "add")
                    .put("added", new JSONArray(added))
                    .put("invalid", new JSONArray(invalid))
                    .put("trusted_packages", new JSONArray(AgentPolicy.list(appContext))));
        } else if ("remove".equals(action)) {
            if (packages.isEmpty()) {
                throw new IllegalArgumentException("缺少参数 packages：请传要移出白名单的应用包名数组或逗号分隔字符串");
            }
            removed = AgentPolicy.remove(appContext, packages);
            sb.append("已移出信任白名单 ").append(removed.size()).append(" 个应用。\n");
            AuditLog.write("policy_whitelist_change", new JSONObject()
                    .put("action", "remove")
                    .put("removed", new JSONArray(removed))
                    .put("trusted_packages", new JSONArray(AgentPolicy.list(appContext))));
        } else if ("clear".equals(action)) {
            removed = AgentPolicy.list(appContext);
            AgentPolicy.clear(appContext);
            sb.append("已清空信任白名单（原有 ").append(removed.size()).append(" 个应用）。\n");
            AuditLog.write("policy_whitelist_change", new JSONObject()
                    .put("action", "clear")
                    .put("removed", new JSONArray(removed)));
        } else {
            throw new IllegalArgumentException("未知 action：" + action + "（支持 list / add / remove / clear）");
        }
        List<String> current = AgentPolicy.list(appContext);
        sb.append("当前信任白名单（").append(current.size()).append(" 个）：").append(current).append("\n")
                .append("说明：白名单按应用包名生效，仅当该应用处于前台时由设备端 RiskPolicy 跳过逐动作风险确认；")
                .append("原风险等级仍保留并在动作结果/审计中标记 whitelisted=true。\n")
                .append("不受白名单影响：request_confirmation 确认门、STALE_PLAN、DEVICE_BUSY、防重放（DUPLICATE_PLAN）、技能重放安全校验与轨迹脱敏。\n")
                .append("白名单只能通过本工具在本机配置（计划/模型不能自声明），改动已写入审计日志 policy_whitelist_change。");
        return textContent(sb.toString());
    }

    /** 应用级操作护栏：按前台应用配置 allow / confirm / user_only（仅本机配置，系统设置/权限/支付金融默认 user_only） */
    private JSONArray toolAgentAppGuard(JSONObject args) throws Exception {
        String action = args == null ? "" : args.optString("action", "list").trim().toLowerCase(Locale.US);
        if (action.isEmpty()) {
            action = "list";
        }
        List<String> packages = parsePackageList(args == null ? null : args.opt("packages"));
        // 与信任白名单同一权限门：修改护栏只允许主令牌 / 受信任调用方 / 未启用鉴权模式
        if (!"list".equals(action)) {
            CallerContext.Caller c = CallerContext.get();
            boolean allowed = c != null && ("main".equals(c.kind) || "anonymous".equals(c.kind) || c.trusted);
            if (!allowed) {
                String who = c == null ? "未知调用方" : c.name;
                throw new IllegalArgumentException("权限不足：调用方「" + who
                        + "」的令牌未受信任，只能 list 查看应用级护栏；set / clear 仅允许主访问令牌或受信任调用方令牌执行"
                        + "（如需调整请在手机 App「设置」页的调用方令牌中开启信任，或使用主访问令牌）。");
            }
        }
        StringBuilder sb = new StringBuilder();
        if ("list".equals(action)) {
            sb.append("应用级操作护栏（AppGuard）当前配置：\n");
        } else if ("set".equals(action)) {
            if (packages.isEmpty()) {
                throw new IllegalArgumentException("缺少参数 packages：请传要设置规则的应用包名数组或逗号分隔字符串，例如 [\"com.android.settings\"]");
            }
            String rawRule = args.optString("rule", "");
            String rule = AppGuard.normalizeRule(rawRule);
            if (rule == null) {
                throw new IllegalArgumentException("缺少或非法参数 rule：" + rawRule
                        + "（支持 allow / confirm / user_only；confirm=每步确认，user_only=交还用户）");
            }
            List<String> valid = new ArrayList<>();
            List<String> invalid = new ArrayList<>();
            for (String p : packages) {
                if (AgentPolicy.isValidPackage(p)) {
                    valid.add(p);
                } else {
                    invalid.add(p);
                }
            }
            if (valid.isEmpty()) {
                throw new IllegalArgumentException("packages 中没有合法的应用包名（忽略无效包名：" + invalid + "）");
            }
            List<String> changed = AppGuard.setRule(appContext, valid, rule);
            sb.append("已设置应用级护栏规则 ").append(rule).append("：有效包名 ").append(valid.size())
                    .append(" 个，实际生效变化 ").append(changed.size()).append(" 个");
            if (!changed.isEmpty()) {
                sb.append(" ").append(changed);
            }
            if (!invalid.isEmpty()) {
                sb.append("（忽略无效包名：").append(invalid).append("）");
            }
            sb.append("。\n");
            AuditLog.write("app_guard_change", new JSONObject()
                    .put("action", "set")
                    .put("rule", rule)
                    .put("changed", new JSONArray(changed))
                    .put("invalid", new JSONArray(invalid))
                    .put("overrides", AppGuard.describe(appContext).optJSONObject("overrides")));
        } else if ("clear".equals(action)) {
            List<String> removed = AppGuard.clearOverride(appContext, packages);
            sb.append("已清除应用级护栏的显式覆盖 ").append(removed.size()).append(" 个");
            if (!removed.isEmpty()) {
                sb.append("：").append(removed);
            }
            sb.append("（回到内置默认规则）。\n");
            AuditLog.write("app_guard_change", new JSONObject()
                    .put("action", "clear")
                    .put("removed", new JSONArray(removed))
                    .put("overrides", AppGuard.describe(appContext).optJSONObject("overrides")));
        } else {
            throw new IllegalArgumentException("未知 action：" + action + "（支持 list / set / clear）");
        }
        sb.append("当前显式覆盖：").append(AppGuard.overrides(appContext)).append("\n")
                .append("默认规则：系统设置/权限管理与支付金融类应用为 user_only（需用户本人操作）；其余应用为 allow。\n")
                .append("三档含义：allow=由 RiskPolicy 正常判定；confirm=该应用前台时操作类动作（点击/长按/输入/滚动/坐标点按/滑动）强制逐动作确认，")
                .append("不受信任白名单与受信任调用方令牌豁免；user_only=设备端不自动代操作，计划预检与执行时直接返回 NEEDS_USER 交还用户。\n")
                .append("命中 user_only 时应把 needs_user / handoff_hint 展示给用户、由用户在手机上手动完成，不要绕过（如改用坐标 tap/swipe 点同一应用）；")
                .append("只读观察（agent_get_state / agent_find_node / 截图 / 条件校验）不受护栏限制。\n")
                .append("规则只能通过本工具在本机配置（计划/模型不能自声明），改动已写入审计日志 app_guard_change。\n")
                .append(AppGuard.describe(appContext).toString(2));
        return textContent(sb.toString());
    }

    /** 轨迹草稿审阅：把 recorded 草稿转正为长期 taught 技能（accept）或丢弃（discard） */
    private JSONArray toolAgentSkillAdopt(JSONObject args) throws Exception {
        String draftId = args == null ? "" : args.optString("draft_id", "").trim();
        if (draftId.isEmpty() && args != null) {
            draftId = args.optString("skill_id", "").trim();
        }
        if (draftId.isEmpty()) {
            throw new IllegalArgumentException("缺少 draft_id：请传要审阅的 recorded 草稿的 skill_id"
                    + "（可用 agent_skill_list 查看 review_state=draft 的条目）");
        }
        String action = args == null ? "" : args.optString("action", "").trim().toLowerCase(Locale.US);
        if (!"accept".equals(action) && !"discard".equals(action)) {
            throw new IllegalArgumentException("缺少或非法参数 action：" + action + "（支持 accept / discard）");
        }
        TrajectoryStore store = TrajectoryStore.get();
        JSONObject draft = store.getSkill(draftId);
        if (draft == null) {
            throw new IllegalArgumentException("草稿不存在：" + draftId + "（用 agent_skill_list 查看现有技能与草稿）");
        }
        String source = draft.optString("source", "");
        if (!"recorded".equals(source)) {
            throw new IllegalArgumentException("技能 " + draftId + " 的 source=" + source
                    + "，不是 recorded 草稿，无需审阅：可直接用 agent_skill_run 执行，或 agent_skill_delete 删除。");
        }
        StringBuilder sb = new StringBuilder();
        if ("discard".equals(action)) {
            store.deleteSkill(draftId);
            sb.append("已丢弃轨迹草稿：").append(draftId).append("（不再保留，也不再出现在 agent_skill_list 中）。");
            AuditLog.write("skill_draft_review", new JSONObject()
                    .put("action", "discard").put("skill_id", draftId));
        } else {
            String newId = args.optString("skill_id", "").trim();
            String intent = args.has("intent_desc") ? args.optString("intent_desc", "") : null;
            boolean autoReset = args.optBoolean("auto_reset_retry", false);
            JSONObject adopted = store.adoptRecorded(draftId, newId, intent, autoReset);
            String finalId = adopted.optString("skill_id", newId.isEmpty() ? draftId : newId);
            sb.append("草稿已收下并转为长期技能：").append(finalId)
                    .append("（source=taught，review_state=adopted，v").append(adopted.optInt("version", 1));
            if (!newId.isEmpty() && !newId.equals(draftId)) {
                sb.append("，由草稿 ").append(draftId).append(" 改名而来");
            }
            sb.append("）。\n")
                    .append("后续可直接用 agent_skill_run(skill_id, params, task_id, plan_id) 重放；不再受 7 天保留期与 recorded 超量清理影响")
                    .append(autoReset
                            ? "；已允许无副作用技能失败后自动冷启动重跑（含副作用动作的技能仍不会自动重跑）。"
                            : "；失败后不会自动冷启动重跑（如需开启可重新保存技能并设置 auto_reset_retry）。");
            AuditLog.write("skill_draft_review", new JSONObject()
                    .put("action", "accept")
                    .put("draft_id", draftId)
                    .put("skill_id", finalId)
                    .put("version", adopted.optInt("version", 1))
                    .put("auto_reset_retry", autoReset));
        }
        return textContent(sb.toString());
    }

    /** 解析 packages 参数：支持 JSON 数组或逗号/空白/分号分隔字符串 */
    private static List<String> parsePackageList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw == null || raw == JSONObject.NULL) {
            return out;
        }
        if (raw instanceof JSONArray) {
            JSONArray arr = (JSONArray) raw;
            for (int i = 0; i < arr.length(); i++) {
                String p = arr.optString(i, "").trim();
                if (!p.isEmpty()) {
                    out.add(p);
                }
            }
            return out;
        }
        String s = String.valueOf(raw);
        for (String p : s.split("[,;\\s]+")) {
            String t = p.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    /** 清理过期/超量的 recorded 轨迹；taught 技能不受影响 */
    private JSONArray toolAgentSkillCleanup(JSONObject args) throws Exception {
        TrajectoryStore store = TrajectoryStore.get();
        int defaultRemoved = store.cleanupExpired();
        int keepDays = args == null ? 0 : args.optInt("keep_days", 0);
        int byKeepDays = 0;
        if (keepDays > 0) {
            long cutoff = System.currentTimeMillis() - keepDays * 24L * 3600L * 1000L;
            byKeepDays = store.cleanupRecordedOlderThan(cutoff);
        }
        JSONArray remain = store.listSkills(null);
        StringBuilder sb = new StringBuilder();
        sb.append("轨迹库清理完成：删除过期/超量 recorded ").append(defaultRemoved).append(" 条");
        if (keepDays > 0) {
            sb.append("，按 keep_days=").append(keepDays).append(" 额外删除 ").append(byKeepDays).append(" 条");
        }
        sb.append("，剩余 ").append(remain.length()).append(" 条（taught 技能不受影响）。");
        sb.append("\n当前技能：\n");
        for (int i = 0; i < remain.length(); i++) {
            JSONObject x = remain.optJSONObject(i);
            if (x == null) continue;
            sb.append("- ").append(x.optString("skill_id")).append(" [").append(x.optString("source")).append("]\n");
        }
        return textContent(sb.toString());
    }

    // ------------------------------------------------------------ 无障碍控件树（ui_dump / find_element 核心）

    /** 深度遍历无障碍控件树，返回摘要文本；树不可用时返回 null。 */
    private String accessibilityDump(int maxNodes, int[] nodeCountOut) {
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
        if (nodeCountOut != null) {
            nodeCountOut[0] = count[0];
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
                    + "「AutoShizuku · 界面读取」，或在 App「设置」页查看引导。");
        }
        StringBuilder sb = new StringBuilder();
        int[] count = {0};
        int[][] first = {null};
        int totalNodes = 0;
        try {
            totalNodes = countTreeNodes(root, 0, 600);
            dumpNode(root, 0, sb, count, maxResults, pattern, first, true);
        } finally {
            root.recycle();
        }
        if (count[0] == 0) {
            if (totalNodes <= 1) {
                // 微信等屏蔽无障碍的应用：控件树只有空节点。自动改用屏幕 OCR 查找，避免模型就此放弃
                ScreenOcr.Result r = ScreenOcr.read(appContext, shell(), 0);
                if (!r.ok()) {
                    throw new ToolFailure("当前页面控件树为空（应用屏蔽了无障碍，如微信），页面并非空白；"
                            + "屏幕 OCR 也不可用：" + r.error
                            + "。可用 screenshot 查看画面后按坐标 tap，不要仅因控件树为空而停止任务。");
                }
                StringBuilder hits = new StringBuilder();
                int n = 0;
                int[] firstXy = {-1, -1};
                for (ScreenOcr.Item it : r.items) {
                    if (n >= maxResults) break;
                    boolean ok;
                    try {
                        ok = pattern.matcher(it.text).find();
                    } catch (Throwable t) {
                        ok = it.text.contains(text);
                    }
                    if (!ok) continue;
                    n++;
                    if (firstXy[0] < 0) {
                        firstXy[0] = it.centerX;
                        firstXy[1] = it.centerY;
                    }
                    if (hits.length() > 0) hits.append('\n');
                    hits.append("  (").append(it.centerX).append(", ").append(it.centerY)
                            .append(") \"").append(clip(it.text, 60)).append('"');
                }
                if (n > 0) {
                    return textContent("当前页面控件树为空（应用屏蔽了无障碍，如微信），已自动改用屏幕 OCR 定位：找到 "
                            + n + " 个匹配（中心 " + firstXy[0] + "," + firstXy[1] + "）：\n" + hits
                            + "\n建议直接 tap (" + firstXy[0] + ", " + firstXy[1]
                            + ")，或 ocr_find(text=\"" + text + "\", click=true)");
                }
                throw new ToolFailure("当前页面控件树为空（应用屏蔽了无障碍，如微信），页面并非空白；"
                        + "屏幕 OCR 也未找到匹配「" + text + "」的文字。当前屏幕 OCR 识别到 "
                        + r.items.size() + " 行文字：\n" + r.formatLines(15)
                        + "\n请从上面选择目标文案用 ocr_find(text=..., click=true) 或 tap 其坐标；不要就此停止任务。");
            }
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

    /** 统计控件树节点数（区分「页面没有该元素」与「控件树为空被应用屏蔽」） */
    private static int countTreeNodes(android.view.accessibility.AccessibilityNodeInfo node,
                                      int depth, int budget) {
        if (node == null || depth > 50 || budget <= 0) {
            return 0;
        }
        int n = 1;
        int children = node.getChildCount();
        for (int i = 0; i < children && n < budget; i++) {
            try {
                n += countTreeNodes(node.getChild(i), depth + 1, budget - n);
            } catch (Throwable ignored) {
            }
        }
        return n;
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
        content.put(textObject(sb.toString()));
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
                    VoiceInputSwitcher.Result sw = VoiceInputSwitcher.ensureKeyboardMode(appContext, shell(), stepDisplay);
                    if (sw.detected && !sw.switched) {
                        throw new ToolFailure(sw.message);
                    }
                    runCommand(in + " text " + shellQuote(text.replace(" ", "%s")), 15);
                    if (submit) {
                        runCommand(in + " keyevent 66", 10);
                    }
                    log.append("text_input(").append(text.length() > 20 ? text.substring(0, 20) + "…" : text).append(")");
                    if (sw.message != null && !sw.message.isEmpty()) {
                        log.append("〔").append(sw.message).append("〕");
                    }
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
