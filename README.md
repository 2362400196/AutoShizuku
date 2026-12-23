# AutoShizuku

基于 [Shizuku](https://shizuku.rikka.app/) 的安卓手机自动化工具箱：把截屏、点按、滑动、按键、中文输入、控件查找等能力封装成 **MCP（Model Context Protocol）服务器**，让 Claude Desktop、Cursor、Cline、Cherry Studio 等任意 MCP 客户端通过局域网直接操控你的手机，完成 UI 自动化。

> 本应用基于开源项目 Shizuku 构建，与 Shizuku 官方无隶属关系。

## 功能

- **Shizuku shell 工具箱**：以 shell 身份执行命令、截屏、读写系统属性
- **UI 自动化**：tap / swipe / long_press / key / text_input（支持中文，剪贴板注入）
- **MCP 服务器**：Streamable HTTP + 旧版 SSE 双传输，Bearer 令牌鉴权，端口/令牌可配
- **无障碍找元素**：`find_element` 按文字/描述定位控件坐标，无需等待界面空闲（需开启无障碍服务）
- **跨应用悬浮球**：截屏点按、手势拾取、返回/主页，随手操控
- **应用管理**：查看全部应用（含系统应用）、强制停止、停用/启用、授予/撤销权限

## MCP 工具一览

| 工具 | 说明 |
|---|---|
| `screenshot` | 截屏，返回图片（JPEG/PNG） |
| `tap` / `swipe` / `long_press` | 坐标级触控注入 |
| `key` | 系统按键（back/home/recents/数字 keycode 等） |
| `text_input` | 输入文本（支持中文），可回车提交 |
| `find_element` | 【需要无障碍】按文字/描述查找控件并返回中心坐标 |
| `ui_dump` | 导出控件树（无障碍开启时毫秒级直读） |
| `device_info` | 分辨率、密度、前台应用 |
| `actions` | 一次调用批量执行多步操作并附带截图 |
| `open_app` | 按应用名/包名直接打开应用 |

## 快速开始

1. 安装 [Shizuku](https://shizuku.rikka.app/download/) 并启动（无线调试或 root）
2. 安装 AutoShizuku，在「概览」页完成 Shizuku 授权
3. 打开「MCP」页，点击「启动服务」，页面会显示局域网地址和访问令牌
4. 在 MCP 客户端中添加配置：

```json
{
  "mcpServers": {
    "autoshizuku": {
      "url": "http://<手机IP>:8765/mcp",
      "headers": { "Authorization": "Bearer <访问令牌>" }
    }
  }
}
```

只支持 stdio 的客户端（如 Claude Desktop）可使用仓库根目录的 `mcp_bridge.py` 桥接。

详细说明见 [MCP.md](MCP.md)。

## 建议

- 使用 `find_element` 前先在系统设置中开启「AutoShizuku · 界面读取」无障碍服务（同时提供后台保活）
- 在可信局域网内使用，不要把服务端口暴露到公网

## 构建

```bash
./gradlew assembleDebug
```

要求：Android Studio / JDK 17，compileSdk 33，minSdk 26。

## License

MIT
