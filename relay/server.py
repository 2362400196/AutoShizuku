"""
AutoShizuku 云端中继服务
========================

架构：手机上的 AutoShizuku 主动通过 WebSocket 连到本服务（出站连接，手机无需公网 IP），
MCP 客户端从任何地方向本服务发 HTTP 请求，本服务把请求包成信封推给手机，
手机在本地执行后把响应推回来，本服务再作为 HTTP 响应返回给客户端。

    MCP 客户端 ──HTTP──▶ 中继(公网服务器) ──WebSocket──▶ 手机 AutoShizuku

端点：
  GET  /ws                手机 WebSocket 注册端点（需 X-Relay-Token 与 X-Device-Id 头）
  POST /mcp               转发到默认设备（X-Device-Id 为 default 的手机）
  POST /d/<id>/mcp        转发到指定设备
  *    /health            中继健康检查
  其余请求                原样转发给手机（如 GET / 信息页）

环境变量：
  RELAY_TOKEN  手机注册中继所需的共享密钥（必配）
  PORT         监听端口，默认 8765
"""

import asyncio
import json
import os
import uuid

from aiohttp import web, WSMsgType

RELAY_TOKEN = os.environ.get("RELAY_TOKEN", "change-me")
PORT = int(os.environ.get("PORT", "8765"))

# device_id -> WebSocket
devices = {}
# (device_id, req_id) -> asyncio.Future
pending = {}

# 转发给手机时允许透传的请求头
PASSTHROUGH_HEADERS = {
    "authorization", "content-type", "accept", "x-mcp-token",
    "mcp-session-id", "mcp-protocol-version",
}


async def ws_register(request: web.Request) -> web.WebSocketResponse:
    """手机端的 WebSocket 注册端点。"""
    if request.headers.get("X-Relay-Token") != RELAY_TOKEN:
        raise web.HTTPUnauthorized(text="bad relay token")

    ws = web.WebSocketResponse(heartbeat=25.0)
    await ws.prepare(request)

    device_id = request.headers.get("X-Device-Id", "default")
    old = devices.get(device_id)
    if old is not None and not old.closed:
        try:
            await old.close(code=4409, message=b"replaced by a new connection")
        except Exception:
            pass
    devices[device_id] = ws
    print(f"[relay] device '{device_id}' connected ({request.remote})", flush=True)

    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except (ValueError, TypeError):
                    continue
                fut = pending.pop((device_id, data.get("reqId")), None)
                if fut is not None and not fut.done():
                    fut.set_result(data)
            elif msg.type in (WSMsgType.ERROR, WSMsgType.CLOSE, WSMsgType.CLOSING):
                break
    finally:
        if devices.get(device_id) is ws:
            devices.pop(device_id, None)
        for key in [k for k in list(pending) if k[0] == device_id]:
            fut = pending.pop(key)
            if not fut.done():
                fut.set_result(None)
        print(f"[relay] device '{device_id}' disconnected", flush=True)
    return ws


async def forward(request: web.Request) -> web.Response:
    """把 HTTP 请求转发给在线的手机。"""
    path = request.path
    device_id = "default"
    if path.startswith("/d/"):
        parts = path.split("/", 3)          # ['', 'd', '<id>', 'mcp']
        device_id = parts[2]
        path = "/" + (parts[3] if len(parts) > 3 else "")

    ws = devices.get(device_id)
    if ws is None or ws.closed:
        return web.json_response(
            {"error": "device offline", "device": device_id,
             "hint": "手机上的云端中继未连接到本服务器"},
            status=503)

    req_id = uuid.uuid4().hex
    body = await request.read()
    headers = {k: v for k, v in request.headers.items()
               if k.lower() in PASSTHROUGH_HEADERS}
    payload = {
        "reqId": req_id,
        "method": request.method,
        "path": path,
        "headers": headers,
        "body": body.decode("utf-8", "replace"),
    }

    loop = asyncio.get_running_loop()
    fut = loop.create_future()
    pending[(device_id, req_id)] = fut
    try:
        await ws.send_json(payload)
    except Exception as e:
        pending.pop((device_id, req_id), None)
        return web.json_response({"error": f"send to device failed: {e}"}, status=502)

    try:
        # 工具调用（如截图、批量动作）可能耗时较长，给足 180 秒
        resp = await asyncio.wait_for(fut, timeout=180)
    except asyncio.TimeoutError:
        pending.pop((device_id, req_id), None)
        return web.json_response({"error": "device response timeout"}, status=504)

    if resp is None:
        return web.json_response({"error": "device disconnected mid-request"}, status=503)

    status = int(resp.get("status", 200))
    rbody = resp.get("body", "")
    headers_out = {}
    extra = resp.get("headers") or {}
    for k in ("Mcp-Session-Id", "mcp-session-id"):
        if k in extra:
            headers_out["Mcp-Session-Id"] = extra[k]
    return web.Response(text=rbody, status=status,
                        content_type="application/json", headers=headers_out)


async def health(request: web.Request) -> web.Response:
    online = [d for d, ws in devices.items() if not ws.closed]
    return web.json_response({
        "status": "ok",
        "service": "autoshizuku-relay",
        "onlineDevices": online,
    })


def build_app() -> web.Application:
    app = web.Application(client_max_size=32 * 1024 * 1024)
    app.router.add_get("/ws", ws_register)
    app.router.add_route("*", "/health", health)
    app.router.add_route("*", "/{tail:.*}", forward)
    return app


if __name__ == "__main__":
    print(f"AutoShizuku relay listening on 0.0.0.0:{PORT}", flush=True)
    web.run_app(build_app(), host="0.0.0.0", port=PORT, print=None)
