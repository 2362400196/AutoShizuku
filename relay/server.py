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
  GET  /admin?key=<RELAY_TOKEN>   设备管理面板（在线设备 / 调用统计 / 踢下线）
  *    /health            中继健康检查
  其余请求                原样转发给手机（如 GET / 信息页）

环境变量：
  RELAY_TOKEN  手机注册中继所需的共享密钥（必配，同时用于管理面板鉴权）
  PORT         监听端口，默认 8765
"""

import asyncio
import json
import os
import time
import uuid

from aiohttp import web, WSMsgType

RELAY_TOKEN = os.environ.get("RELAY_TOKEN", "change-me")
PORT = int(os.environ.get("PORT", "8765"))

# device_id -> WebSocket
devices = {}
# (device_id, req_id) -> asyncio.Future
pending = {}
# device_id -> {"firstSeen": ts, "connectedAt": ts, "last": ts, "count": int}
device_meta = {}
# device_id -> set(asyncio.Queue)  H.264 实时流观看者（平台 WS 代理）
viewers = {}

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
    meta = device_meta.setdefault(device_id, {"firstSeen": time.time(), "count": 0})
    meta["connectedAt"] = time.time()
    meta["last"] = time.time()
    if "kicked" in meta:
        meta.pop("kicked", None)
    print(f"[relay] device '{device_id}' connected ({request.remote})", flush=True)

    try:
        async for msg in ws:
            if msg.type == WSMsgType.BINARY:
                # 二进制推流帧
                b = msg.data
                meta = device_meta.setdefault(device_id, {"firstSeen": time.time(), "count": 0})
                meta["last"] = time.time()
                if len(b) > 13 and b[0] == 1:
                    # 旧版 JPEG 帧：[0x01][ts 8B][w 2B][h 2B][JPEG]，缓存最新一帧
                    meta["frame"] = {
                        "raw": b[13:],
                        "ts": int.from_bytes(b[1:9], "big"),
                        "w": int.from_bytes(b[9:11], "big"),
                        "h": int.from_bytes(b[11:13], "big"),
                        "at": time.time(),
                    }
                elif len(b) > 14 and b[0] == 2:
                    # H.264 NAL 包（v1.10.0+）：[0x02][kind][pts 8B][len 4B][AnnexB 数据]
                    # kind: 1=config(SPS+PPS) 2=关键帧 3=增量
                    kind = b[1]
                    hb = meta.setdefault("h264", {"cfg": None, "buf": [], "bytes": 0})
                    if kind == 1:
                        hb["cfg"] = b
                    elif kind == 2:
                        # 新关键帧：丢弃旧缓冲（从该关键帧重新起播）
                        hb["buf"] = [b]
                        hb["bytes"] = len(b)
                    else:
                        hb["buf"].append(b)
                        hb["bytes"] += len(b)
                        # 缓冲超限只裁增量帧，保住最近关键帧
                        while hb["bytes"] > 6 * 1024 * 1024 and hb["buf"] and hb["buf"][0][1] == 3:
                            dropped = hb["buf"].pop(0)
                            hb["bytes"] -= len(dropped)
                    # 实时转发给所有观看者
                    for q in list(viewers.get(device_id, ())):
                        try:
                            q.put_nowait(b)
                        except asyncio.QueueFull:
                            pass
                continue
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except (ValueError, TypeError):
                    continue
                if data.get("type") == "video-meta":
                    # 画面元信息（编码帧尺寸/内容区域/真实分辨率）：缓存并转发观看者
                    meta = device_meta.setdefault(device_id, {"firstSeen": time.time(), "count": 0})
                    meta["vmeta"] = data
                    for q in list(viewers.get(device_id, ())):
                        try:
                            q.put_nowait(msg.data)
                        except asyncio.QueueFull:
                            pass
                    continue
                # 手机主动推送的实时视频帧（旧版 JPEG base64）：缓存最新一帧，不入请求/响应管道
                if data.get("type") == "frame":
                    meta = device_meta.setdefault(device_id, {"firstSeen": time.time(), "count": 0})
                    meta["frame"] = {
                        "b64": data.get("data", ""),
                        "ts": float(data.get("ts") or time.time()),
                        "w": int(data.get("w") or 0),
                        "h": int(data.get("h") or 0),
                        "at": time.time(),
                    }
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

    meta = device_meta.setdefault(device_id, {"firstSeen": time.time(), "count": 0})
    meta["count"] = int(meta.get("count", 0)) + 1
    meta["last"] = time.time()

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


# ---------------------------------------------------------------- 设备管理面板

def _fmt_ts(ts) -> str:
    if not ts:
        return "—"
    return time.strftime("%m-%d %H:%M:%S", time.localtime(float(ts)))


def _check_admin(request: web.Request) -> bool:
    return (request.query.get("key") == RELAY_TOKEN
            or request.headers.get("X-Admin-Token") == RELAY_TOKEN)


def _device_rows() -> list:
    now = time.time()
    ids = sorted(set(list(devices.keys()) + list(device_meta.keys())))
    rows = []
    for d in ids:
        ws = devices.get(d)
        online = ws is not None and not ws.closed
        meta = device_meta.get(d, {})
        rows.append({
            "id": d,
            "online": online,
            "firstSeen": _fmt_ts(meta.get("firstSeen")),
            "connectedAt": _fmt_ts(meta.get("connectedAt")) if online else "—",
            "last": _fmt_ts(meta.get("last")),
            "idleSec": int(now - meta["last"]) if meta.get("last") else None,
            "count": int(meta.get("count", 0)),
        })
    return rows


async def admin_api_devices(request: web.Request) -> web.Response:
    if not _check_admin(request):
        return web.json_response({"error": "unauthorized"}, status=401)
    return web.json_response({"devices": _device_rows()})


async def admin_kick(request: web.Request) -> web.Response:
    if not _check_admin(request):
        return web.json_response({"error": "unauthorized"}, status=401)
    device_id = request.match_info["device_id"]
    ws = devices.get(device_id)
    if ws is None or ws.closed:
        return web.json_response({"error": "device offline", "device": device_id}, status=404)
    try:
        await ws.close(code=4403, message=b"kicked by admin")
    except Exception:
        pass
    print(f"[relay] device '{device_id}' kicked by admin", flush=True)
    return web.json_response({"ok": True, "kicked": device_id})


FRAME_MAX_AGE = 5.0   # 超过该秒数的帧视为过期（推流已停止）


async def device_stream_ws(request: web.Request) -> web.WebSocketResponse:
    """H.264 实时流观看端点（平台服务端代理用，需管理密钥）。

    连接后：先回放元信息 + SPS/PPS + 最近关键帧以来的增量，再实时转发。
    多个观看者互不影响。"""
    if not _check_admin(request):
        raise web.HTTPUnauthorized(text="bad relay token")
    device_id = request.match_info["device_id"]
    ws = web.WebSocketResponse(heartbeat=20.0, max_msg_size=16 * 1024 * 1024)
    await ws.prepare(request)

    meta = device_meta.get(device_id) or {}
    q = asyncio.Queue(maxsize=512)
    viewers.setdefault(device_id, set()).add(q)

    async def _drain_incoming():
        async for _msg in ws:
            pass

    reader = asyncio.ensure_future(_drain_incoming())
    try:
        vm = meta.get("vmeta")
        if vm:
            await ws.send_json(vm)
        hb = meta.get("h264")
        if hb:
            if hb.get("cfg"):
                await ws.send_bytes(hb["cfg"])
            for pkt in hb.get("buf", []):
                await ws.send_bytes(pkt)
        # 手机未推流时通知观看者，前端进入降级模式
        if not hb:
            await ws.send_json({"type": "error",
                                "message": "设备未推流：需在手机「操控」页开启实时视频流"})
        while True:
            pkt = await q.get()
            if isinstance(pkt, str):
                await ws.send_str(pkt)
            else:
                await ws.send_bytes(pkt)
    except (asyncio.CancelledError, ConnectionResetError, RuntimeError):
        pass
    finally:
        reader.cancel()
        qs = viewers.get(device_id)
        if qs is not None:
            qs.discard(q)
            if not qs:
                viewers.pop(device_id, None)
    return ws


async def device_frame(request: web.Request) -> web.Response:
    """取设备最新实时帧（二进制 JPEG）；手机端 StreamService 推流时有效。"""
    if not _check_admin(request):
        return web.json_response({"error": "unauthorized"}, status=401)
    device_id = request.match_info["device_id"]
    meta = device_meta.get(device_id) or {}
    frame = meta.get("frame")
    if not frame or time.time() - frame.get("at", 0) > FRAME_MAX_AGE:
        return web.json_response(
            {"error": "no frame", "hint": "设备未推流或推流已停止（需 App v1.9.4+ 并开启实时流）"},
            status=404)
    raw = frame.get("raw")
    if not raw and frame.get("b64"):
        try:
            import base64 as _b64
            raw = _b64.b64decode(frame["b64"])
        except Exception:
            return web.json_response({"error": "bad frame"}, status=502)
    if not raw:
        return web.json_response({"error": "bad frame"}, status=502)
    resp = web.Response(body=raw, content_type="image/jpeg")
    resp.headers["X-Frame-Ts"] = str(frame.get("ts", 0))
    resp.headers["X-Frame-W"] = str(frame.get("w", 0))
    resp.headers["X-Frame-H"] = str(frame.get("h", 0))
    return resp


ADMIN_PAGE = """<!DOCTYPE html>
<html lang="zh"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>AutoShizuku 中继 · 设备管理</title>
<style>
  body{font-family:system-ui,-apple-system,"Segoe UI",Roboto,"PingFang SC","Microsoft YaHei",sans-serif;
       background:#101418;color:#e8eaed;margin:0;padding:32px 20px;}
  h1{font-size:20px;margin:0 0 4px;}
  .sub{color:#9aa0a6;font-size:13px;margin-bottom:24px;}
  table{border-collapse:collapse;width:100%;max-width:860px;background:#171b21;
        border-radius:10px;overflow:hidden;}
  th,td{padding:10px 14px;text-align:left;font-size:14px;border-bottom:1px solid #23282f;}
  th{color:#9aa0a6;font-weight:500;font-size:12px;text-transform:uppercase;}
  .dot{display:inline-block;width:8px;height:8px;border-radius:50%;margin-right:6px;}
  .on{background:#34a853;}.off{background:#5f6368;}
  .badge{font-size:12px;color:#9aa0a6;}
  .kick{background:#3c1d1d;color:#f28b82;border:1px solid #5f2120;border-radius:6px;
        padding:5px 12px;font-size:13px;cursor:pointer;}
  .kick:hover{background:#5f2120;}
  .empty{color:#9aa0a6;padding:24px;text-align:center;}
  #err{color:#f28b82;font-size:13px;margin-top:12px;display:none;}
</style></head><body>
<h1>AutoShizuku 中继 · 设备管理</h1>
<div class="sub">在线设备、调用统计与远程下线 · 每 5 秒自动刷新</div>
<table id="tbl"><thead><tr>
  <th>设备</th><th>状态</th><th>本次连接</th><th>最后调用</th><th>调用次数</th><th>操作</th>
</tr></thead><tbody id="rows"></tbody></table>
<div id="err"></div>
<script>
const key = new URLSearchParams(location.search).get('key') || '';
async function refresh() {
  try {
    const r = await fetch('/admin/api/devices?key=' + encodeURIComponent(key));
    if (r.status === 401) { showErr('密钥错误：URL 需带 ?key=<RELAY_TOKEN>'); return; }
    const data = await r.json();
    showErr('');
    render(data.devices || []);
  } catch (e) { showErr('加载失败：' + e.message); }
}
function render(list) {
  const tb = document.getElementById('rows');
  if (!list.length) { tb.innerHTML = '<tr><td colspan="6" class="empty">还没有设备连接过</td></tr>'; return; }
  tb.innerHTML = list.map(d => `
    <tr>
      <td><b>${esc(d.id)}</b></td>
      <td><span class="dot ${d.online ? 'on' : 'off'}"></span>${d.online ? '在线' : '离线'}
          <span class="badge">${d.online ? '' : '· 首次 ' + esc(d.firstSeen)}</span></td>
      <td>${esc(d.connectedAt)}</td>
      <td>${esc(d.last)}${d.idleSec != null ? ' <span class="badge">(' + d.idleSec + 's 前)</span>' : ''}</td>
      <td>${d.count}</td>
      <td>${d.online ? `<button class="kick" onclick="kick('${esc(d.id)}')">踢下线</button>` : '—'}</td>
    </tr>`).join('');
}
function esc(s) { return String(s ?? '').replace(/[&<>"']/g,
    c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c])); }
async function kick(id) {
  if (!confirm('确定把设备「' + id + '」踢下线？')) return;
  await fetch('/admin/kick/' + encodeURIComponent(id) + '?key=' + encodeURIComponent(key), {method: 'POST'});
  refresh();
}
function showErr(msg) { const e = document.getElementById('err');
  e.textContent = msg; e.style.display = msg ? 'block' : 'none'; }
refresh(); setInterval(refresh, 5000);
</script></body></html>"""


async def admin_page(request: web.Request) -> web.Response:
    if not _check_admin(request):
        return web.Response(
            text="<h1>401</h1><p>缺少或错误的密钥：请访问 /admin?key=&lt;RELAY_TOKEN&gt;</p>",
            content_type="text/html", status=401)
    return web.Response(text=ADMIN_PAGE, content_type="text/html")


def build_app() -> web.Application:
    app = web.Application(client_max_size=32 * 1024 * 1024)
    app.router.add_get("/ws", ws_register)
    app.router.add_route("*", "/health", health)
    app.router.add_get("/admin", admin_page)
    app.router.add_get("/admin/api/devices", admin_api_devices)
    app.router.add_post("/admin/kick/{device_id}", admin_kick)
    app.router.add_get("/frame/{device_id}", device_frame)
    app.router.add_get("/stream/{device_id}", device_stream_ws)
    app.router.add_route("*", "/{tail:.*}", forward)
    return app


if __name__ == "__main__":
    print(f"AutoShizuku relay listening on 0.0.0.0:{PORT}", flush=True)
    web.run_app(build_app(), host="0.0.0.0", port=PORT, print=None)
