# MCP Server 使用说明

AutoShizuku 内置了一个局域网可访问的 **MCP（Model Context Protocol）服务器**。启动后，任何 MCP 客户端（Claude Desktop、Cursor、Cline、Cherry Studio 等）都可以调用手机上的截屏、点击、滑动、按键、文本输入、控件树等能力，让 AI 直接操控手机完成 UI 自动化。

## 1. 快速开始

1. 安装最新 APK（v1.2.0），先在「概览」页完成 Shizuku 授权。
2. 打开底栏 **「MCP」** 页面，点击 **「启动服务」**。
3. 页面会显示连接地址（如 `http://192.168.1.5:8765/mcp`）和访问令牌（首次启动自动生成）。
4. 确保手机与运行 MCP 客户端的电脑处于同一局域网（或使用下方 adb forward）。
5. 复制页面里的「客户端配置」到客户端即可。

服务由前台服务保活，通知栏常驻「MCP 服务运行中」，可直接在通知里停止服务。

## 2. 传输与端点

服务器监听 `0.0.0.0:8765`（端口可在「MCP」页修改），同时支持两种 MCP 传输：

| 端点 | 说明 |
|---|---|
| `POST /mcp` | **Streamable HTTP**（MCP 2025-03-26 / 2025-06-18，推荐）。JSON-RPC 请求/响应，`initialize` 响应会返回 `Mcp-Session-Id` 请求头，后续请求原样带回。`GET /mcp` 返回 405，`DELETE /mcp` 结束会话。 |
| `GET /sse` + `POST /messages?sessionId=...` | 旧版 HTTP+SSE（MCP 2024-11-05）。SSE 流先推送 `endpoint` 事件，客户端向该地址 POST 消息，响应经 SSE 推送。 |
| `GET /health` | 健康检查，返回服务名、版本、端口、鉴权方式。 |
| `GET /` | 浏览器可读的信息页。 |

### 鉴权

除 `OPTIONS` 外的所有请求都会校验令牌（令牌为空时关闭鉴权）。支持三种传递方式：

- `Authorization: Bearer <token>`
- `X-Mcp-Token: <token>`
- URL 查询参数 `?token=<token>`（方便 EventSource 等无法自定义请求头的旧客户端）

令牌错误返回 `HTTP 401`。

## 3. 可用工具

| 工具 | 参数 | 说明 |
|---|---|---|
| `screenshot` | `format`（`jpeg` 默认 / `png`）、`quality`（1–100，默认 80）、`maxWidth`（可选缩放） | 截取当前屏幕，返回 MCP ImageContent（base64）+ 尺寸说明。坐标与屏幕像素一致。 |
| `tap` | `x`, `y`、`highlight`（默认 false） | 点击坐标。`highlight=true` 时点击前在目标处闪红色高亮圈，便于肉眼确认点对了位置。 |
| `pick_element` | `timeout`（默认 30 秒，5–60） | **【需要悬浮球】** 手机屏幕出现提示条，请用户直接点按目标控件；返回点选坐标和该处控件信息（文本/desc/类名/边界，走无障碍）。适合"用户手动指出目标，AI 再精准点击"的协作场景。 |
| `swipe` | `x1`, `y1`, `x2`, `y2`, `duration`（默认 300ms） | 滑动 / 滚动 / 拖拽。 |
| `long_press` | `x`, `y`, `duration`（默认 800ms）、`highlight`（默认 false） | 长按。`highlight=true` 时长按前闪红色高亮圈。 |
| `key` | `key` | 按键名（`back`、`home`、`recents`、`enter`、`delete`、`menu`、`power`、`volume_up`、`volume_down`、`wakeup`、`dpad_up/down/left/right`、`center`、`tab`、`escape`、`search`）或数字 keycode。 |
| `text_input` | `text`, `submit`（默认 false） | 向焦点输入框键入文本，支持中文（非 ASCII 通过剪贴板+粘贴键注入，输入框需已聚焦），可选回车提交。 |
| `find_element` | `text`（必填）、`regex`（默认 false，按正则匹配）、`limit`（默认 8，最多返回数） | **【需要无障碍服务】** 按文本 / content-desc 在控件树中查找元素并返回中心坐标，找到后可直接 tap 该坐标。走无障碍直读，无需等待界面空闲。 |
| `ui_dump` | `raw`（默认 false） | 导出控件树；默认返回精简列表（坐标范围、文本、`resource-id`、`content-desc`、`clickable` 等），`raw=true` 返回原始 XML。开启无障碍服务后直读更快（可选）。 |
| `device_info` | 无 | 屏幕分辨率、密度、当前前台窗口/应用。 |
| `recording_list` | 无 | 列出已保存的触摸录制（悬浮球面板「录制」按钮产生），含名称、步骤数、创建时间。 |
| `recording_play` | `name`（必填）、`screenshot`（默认 true） | 回放指定录制：按顺序执行其中的手势动作，结束截屏。适合复现用户手动演示的流程。 |
| `recording_get` | `name` | 读取录制的完整步骤 JSON（`actions` 格式），可修改后用 `actions` 执行。 |
| `recording_delete` | `name` | 删除指定录制。 |

所有工具由 Shizuku 提供的 shell（或 root）身份执行，底层对应 `screencap -p`、`input tap/swipe/keyevent/text`、`wm size`、`dumpsys window`、`uiautomator dump`。工具调用在服务端串行执行；失败时返回 `isError: true` 和错误说明。

### 触摸录制（人手录制 → AI 回放）

悬浮球面板点 **「录制」** 后正常操作手机，App 通过 `getevent` 被动监听输入事件流（不拦截、不影响操作），把手势和系统按键还原成 `tap / swipe / long_press / wait / key` 步骤序列；停止后在弹窗里命名保存。录制只捕获**真人手指触摸和实体导航键**，`input` 命令注入的事件不会进入录制。

- 手机本地：「操控」页「录制回放」卡片可回放 / 删除；悬浮球面板「回放」可直接列表回放
- MCP 客户端：`recording_list` 查看 → `recording_play` 回放 → `recording_get` 导出 JSON 二次加工
- 支持录制的按键：返回、主页、最近任务、音量加减（单指手势与按键不会同时录制）
- **手势导航**（全面屏手势）的「返回」是屏幕边缘横滑、不产生按键事件：录制器自动识别「距左右边缘 60px 内、横向主导的快速滑动」并记录为 `返回` 键步骤，回放走 `keyevent BACK`，比原样回放滑动更稳定；「回到桌面」（底部上滑）会按原样录成滑动步骤，回放同样有效
- 限制：最多 120 步；多指同时按下的手势无法还原（丢弃）；中文输入属输入法层面不在录制范围

> **无障碍服务**：只有 `find_element` 需要开启无障碍服务（设置 → 无障碍 → 已下载的应用 → AutoShizuku）。`ui_dump` 在无障碍开启时直读更快、未开启时自动回退 `uiautomator`，其余工具均不依赖无障碍。

## 4. 客户端配置

### 4.1 支持远程 MCP（Streamable HTTP）的客户端

Cursor、Cherry Studio、VS Code 等：

```json
{
  "mcpServers": {
    "autoshizuku": {
      "url": "http://192.168.1.5:8765/mcp",
      "headers": { "Authorization": "Bearer <访问令牌>" }
    }
  }
}
```

### 4.2 只支持 stdio 的客户端（如 Claude Desktop）

使用项目根目录的 `mcp_bridge.py`（纯 Python 3 标准库）把 stdio 桥接到手机 HTTP 服务：

```json
{
  "mcpServers": {
    "autoshizuku": {
      "command": "python",
      "args": [
        "C:/path/to/Shizuku-app/mcp_bridge.py",
        "--url", "http://192.168.1.5:8765/mcp",
        "--token", "<访问令牌>"
      ]
    }
  }
}
```

桥接脚本在 stdin/stdout 上收发换行分隔的 JSON-RPC，内部维护 `Mcp-Session-Id` 与 `MCP-Protocol-Version`，兼容返回 JSON 或 SSE 两种响应格式。

### 4.3 旧版 SSE 客户端

- SSE 地址：`http://192.168.1.5:8765/sse?token=<访问令牌>`
- 或在客户端配置中把 `sse` 地址指向该 URL。

## 5. 没有 Wi-Fi / 局域网时：adb forward

手机与电脑在同一局域网即可直连；如果没有局域网，可以用 USB 调试把端口转发到电脑：

```bash
adb forward tcp:8765 tcp:8765
```

然后客户端连接 `http://127.0.0.1:8765/mcp`（令牌不变）。这种方式只在本机电脑可用，适合 Cursor、Claude Desktop 等运行在同一台电脑上的客户端。

### 5.1 云端中继：通过你的服务器公网访问

手机在路由器后面没有公网 IP 时，可以让 AutoShizuku **主动出站**连接你自己的服务器（VPS），服务器把公网请求转发回手机。手机不需要端口映射，换 Wi-Fi / 流量都能自动重连。

```
MCP 客户端（任何地方） ──HTTP──▶ 服务器(公网) ──WebSocket──▶ 手机 AutoShizuku
```

**服务器端**（Docker 一分钟部署，代码在本仓库 `relay/` 目录）：

```bash
docker build -t autoshizuku-relay relay/
docker run -d --name autoshizuku-relay --restart unless-stopped \
  -p 8765:8765 -e RELAY_TOKEN='你的中继密钥' autoshizuku-relay
```

**手机端**：MCP 页 → 「云端中继」卡片 → 填服务器地址（如 `http://1.2.3.4:8765`）和中继密钥 → 「保存并连接中继」。启动 MCP 服务后自动连接，卡片会显示连接状态。

**客户端**：把 URL 换成 `http://服务器IP:8765/mcp`，**令牌仍然用手机上显示的访问令牌**（服务器只做转发，鉴权在手机端完成）。多台手机可各配不同「设备 ID」，用 `http://服务器IP:8765/d/<设备ID>/mcp` 分别访问。

**设备管理面板**：浏览器打开 `http://服务器IP:8765/admin?key=<RELAY_TOKEN>`——查看所有设备（在线状态、首次接入时间、最后调用时间、调用次数），并可一键把设备踢下线。密钥错误返回 401；面板每 5 秒自动刷新。

安全提示：公网暴露意味着任何拿到令牌的人都能操控手机——务必使用长随机令牌；生产环境建议在服务器上加 HTTPS（nginx/caddy 反代 + 域名）。

## 6. 手动验证（curl）

```bash
TOKEN="页面显示的令牌"
URL="http://127.0.0.1:8765/mcp"

# 1) initialize（记下响应头里的 Mcp-Session-Id）
curl -i -s "$URL" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"curl","version":"1.0"}}}'

# 2) tools/list
curl -s "$URL" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Mcp-Session-Id: <上一步返回的会话ID>" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# 3) 调用 tap
curl -s "$URL" \
  -H "Content-Type: application/json" \
  -H "Accept: application/json, text/event-stream" \
  -H "Authorization: Bearer $TOKEN" \
  -H "Mcp-Session-Id: <上一步返回的会话ID>" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"tap","arguments":{"x":540,"y":1200}}}'
```

## 7. 安全与注意事项

- **令牌泄露等于手机被操控**：默认自动生成随机令牌；仅在可信局域网使用，不要把端口暴露到公网。令牌留空会关闭鉴权。
- 服务仅在应用进程存活且前台服务运行时可用；手机关机、应用被强行停止后需重新打开应用启动服务。
- 手机必须先完成 Shizuku 授权；Shizuku 未运行或未授权时，工具会返回明确的错误提示。
- 在 Android 17 + Shizuku 13.6 上，应用会自动使用「Shizuku 远程进程」作为执行通道（UserService 在该环境不可用），不影响 MCP 工具功能。
- 若开启了「跨应用悬浮操控」悬浮球，截屏结果里可能会包含悬浮球；可先关闭悬浮球再自动化。
- `text_input` 非 ASCII 文本（如中文）通过剪贴板+粘贴键注入，输入框必须已获得焦点。
- 修改端口/令牌后点击「保存并重启服务」生效，运行中的客户端需要重新连接。
