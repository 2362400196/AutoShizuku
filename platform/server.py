# -*- coding: utf-8 -*-
"""
AutoShizuku 手机自动化平台服务端
================================

重服务端 / 轻客户端：手机端 AutoShizuku 不做任何改动（继续通过云端中继暴露 MCP），
本服务端承担全部平台逻辑：

  - 用户注册 / 登录（PBKDF2 密码哈希 + HMAC 签名 Token，Cookie 会话）
  - 设备绑定（设备经云端中继注册，平台录入 device_id + 该设备的 MCP 令牌）
  - 实时监控代理（轮询手机截图，按帧率下发给浏览器，带单设备并发保护与缓存）
  - 远程控制代理（点击 / 滑动 / 按键 / 文本 / 打开应用 / 录制回放，全部走 MCP）
  - 定时任务调度（间隔 / 每天定点，执行录制回放或动作序列，记录运行历史）
  - 操作日志审计

依赖链：浏览器 ──▶ 平台服务端 ──▶ 云端中继(aiohttp) ──WebSocket──▶ 手机 AutoShizuku

环境变量：
  RELAY_URL    云端中继地址，默认 http://127.0.0.1:8765
  RELAY_TOKEN  中继共享密钥（用于管理接口发现设备；与手机端注册用的是同一个）
  PORT         监听端口，默认 8787
  DATA_DIR     数据目录（SQLite 与密钥文件），默认 ./data
"""

import asyncio
import base64
import hashlib
import hmac
import json
import os
import secrets
import sqlite3
import time

from aiohttp import web, ClientSession, ClientTimeout, WSMsgType

PORT = int(os.environ.get("PORT", "8787"))
RELAY_URL = os.environ.get("RELAY_URL", "http://127.0.0.1:8765").rstrip("/")
RELAY_TOKEN = os.environ.get("RELAY_TOKEN", "change-me")
DATA_DIR = os.environ.get("DATA_DIR", os.path.join(os.path.dirname(os.path.abspath(__file__)), "data"))
DB_PATH = os.path.join(DATA_DIR, "platform.db")
SECRET_PATH = os.path.join(DATA_DIR, "secret.key")
STATIC_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "static")

TOKEN_TTL = 30 * 24 * 3600          # 登录态 30 天
PBKDF2_ITERS = 120_000
SCREEN_CACHE_TTL = 3.0              # 截图缓存有效期（秒）

# ---------------------------------------------------------------- 密钥

def load_secret() -> bytes:
    os.makedirs(DATA_DIR, exist_ok=True)
    if os.path.exists(SECRET_PATH):
        with open(SECRET_PATH, "rb") as f:
            return f.read()
    key = secrets.token_hex(32).encode()
    with open(SECRET_PATH, "wb") as f:
        f.write(key)
    return key

SECRET = load_secret()

# ---------------------------------------------------------------- 数据库

def db() -> sqlite3.Connection:
    conn = sqlite3.connect(DB_PATH, timeout=10)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL")
    conn.execute("PRAGMA foreign_keys=ON")
    return conn

def init_db():
    os.makedirs(DATA_DIR, exist_ok=True)
    conn = db()
    conn.executescript("""
    CREATE TABLE IF NOT EXISTS users(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        username TEXT UNIQUE NOT NULL,
        pass_hash TEXT NOT NULL,
        salt TEXT NOT NULL,
        created_at REAL NOT NULL
    );
    CREATE TABLE IF NOT EXISTS devices(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id INTEGER NOT NULL REFERENCES users(id),
        device_id TEXT NOT NULL,
        mcp_token TEXT NOT NULL,
        name TEXT NOT NULL DEFAULT '',
        created_at REAL NOT NULL,
        UNIQUE(user_id, device_id)
    );
    CREATE TABLE IF NOT EXISTS tasks(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id INTEGER NOT NULL REFERENCES users(id),
        device_row_id INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
        name TEXT NOT NULL,
        kind TEXT NOT NULL,               -- recording | actions
        payload TEXT NOT NULL,            -- recording: 名称；actions: JSON 步骤
        schedule TEXT NOT NULL,           -- every:<分钟> | daily:HH:MM
        enabled INTEGER NOT NULL DEFAULT 1,
        last_run REAL,
        next_run REAL,
        created_at REAL NOT NULL
    );
    CREATE TABLE IF NOT EXISTS task_runs(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        task_id INTEGER NOT NULL REFERENCES tasks(id) ON DELETE CASCADE,
        started REAL NOT NULL,
        finished REAL,
        status TEXT NOT NULL,             -- running | ok | failed
        detail TEXT
    );
    CREATE TABLE IF NOT EXISTS op_logs(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id INTEGER,
        device_id TEXT,
        action TEXT NOT NULL,
        detail TEXT,
        ok INTEGER NOT NULL DEFAULT 1,
        ts REAL NOT NULL
    );
    """)
    conn.commit()
    conn.close()

def log_op(user_id, device_id, action, detail="", ok=True):
    conn = db()
    conn.execute("INSERT INTO op_logs(user_id, device_id, action, detail, ok, ts) VALUES(?,?,?,?,?,?)",
                 (user_id, device_id, action, detail[:2000], 1 if ok else 0, time.time()))
    conn.commit()
    conn.close()

# ---------------------------------------------------------------- 认证

def hash_password(password: str, salt: str) -> str:
    return hashlib.pbkdf2_hmac("sha256", password.encode(), salt.encode(), PBKDF2_ITERS).hex()

def sign(data: bytes) -> str:
    return hmac.new(SECRET, data, hashlib.sha256).hexdigest()

def make_token(uid: int, username: str) -> str:
    payload = json.dumps({"uid": uid, "uname": username, "exp": time.time() + TOKEN_TTL},
                         separators=(",", ":")).encode()
    b64 = base64.urlsafe_b64encode(payload).decode().rstrip("=")
    return f"{b64}.{sign(b64.encode())}"

def parse_token(token: str):
    try:
        b64, sig = token.rsplit(".", 1)
        if not hmac.compare_digest(sig, sign(b64.encode())):
            return None
        pad = "=" * (-len(b64) % 4)
        payload = json.loads(base64.urlsafe_b64decode(b64 + pad))
        if payload.get("exp", 0) < time.time():
            return None
        return payload
    except Exception:
        return None

def current_user(request: web.Request):
    token = request.cookies.get("as_token")
    if not token:
        auth = request.headers.get("Authorization", "")
        if auth.startswith("Bearer "):
            token = auth[7:]
    if not token:
        return None
    payload = parse_token(token)
    if not payload:
        return None
    conn = db()
    row = conn.execute("SELECT id, username FROM users WHERE id=?", (payload["uid"],)).fetchone()
    conn.close()
    return dict(row) if row else None

def require_user(request: web.Request):
    user = current_user(request)
    if not user:
        raise web.HTTPUnauthorized(text=json.dumps({"error": "未登录或登录已过期"}),
                                   content_type="application/json")
    return user

def json_ok(data=None, **extra):
    out = {"ok": True}
    if data is not None:
        out.update(data if isinstance(data, dict) else {"data": data})
    out.update(extra)
    return web.json_response(out)

def json_err(msg, status=400):
    return web.json_response({"ok": False, "error": msg}, status=status)

# ---------------------------------------------------------------- 中继调用

async def mcp_call(session: ClientSession, device_id: str, mcp_token: str,
                   tool: str, args: dict = None, timeout: int = 90):
    """经中继调用手机 MCP 工具，返回 content 数组。失败抛 RuntimeError。"""
    body = {"jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": tool, "arguments": args or {}}}
    try:
        async with session.post(
                f"{RELAY_URL}/d/{device_id}/mcp", json=body,
                headers={"Authorization": f"Bearer {mcp_token}"},
                timeout=ClientTimeout(total=timeout)) as resp:
            data = await resp.json(content_type=None)
    except asyncio.TimeoutError:
        raise RuntimeError("设备响应超时")
    except Exception as e:
        raise RuntimeError(f"中继连接失败：{e}")
    if resp.status == 503:
        raise RuntimeError("设备离线（中继无连接）")
    if resp.status != 200:
        raise RuntimeError(f"中继返回 {resp.status}：{str(data)[:200]}")
    if "error" in data:
        raise RuntimeError(f"MCP 错误：{data['error'].get('message', data['error'])}")
    result = data.get("result") or {}
    if result.get("isError"):
        texts = [c.get("text", "") for c in result.get("content", []) if c.get("type") == "text"]
        raise RuntimeError("；".join(t for t in texts) or "工具执行失败")
    return result.get("content", [])

def content_text(content) -> str:
    return "\n".join(c.get("text", "") for c in content or [] if c.get("type") == "text")

def content_image(content):
    for c in content or []:
        if c.get("type") == "image":
            return c
    return None

async def relay_device_list(session: ClientSession):
    """经中继管理接口拿全部设备（含在线状态）。"""
    try:
        async with session.get(f"{RELAY_URL}/admin/api/devices",
                               headers={"X-Admin-Token": RELAY_TOKEN},
                               timeout=ClientTimeout(total=8)) as resp:
            if resp.status != 200:
                return []
            data = await resp.json(content_type=None)
            return data.get("devices", [])
    except Exception:
        return []

# ---------------------------------------------------------------- 截图缓存 / 并发保护

screen_cache = {}       # device_id -> {"bytes":…, "mime":…, "ts":…}
screen_locks = {}       # device_id -> asyncio.Lock

def _lock_for(device_id: str) -> asyncio.Lock:
    if device_id not in screen_locks:
        screen_locks[device_id] = asyncio.Lock()
    return screen_locks[device_id]

async def fetch_screen(session: ClientSession, device_id: str, mcp_token: str,
                       quality: int = 60, max_width: int = 480):
    """抓一帧截图；同一设备并发请求直接回上一帧缓存。"""
    now = time.time()
    cached = screen_cache.get(device_id)
    lock = _lock_for(device_id)
    if lock.locked() and cached and now - cached["ts"] < 2.0:
        return cached, True
    async with lock:
        cached = screen_cache.get(device_id)
        if cached and time.time() - cached["ts"] < 0.4:
            return cached, True
        content = await mcp_call(session, device_id, mcp_token, "screenshot",
                                 {"format": "jpeg", "quality": quality, "maxWidth": max_width},
                                 timeout=30)
        img = content_image(content)
        if not img:
            raise RuntimeError("截图返回中没有图像数据")
        raw = base64.b64decode(img["data"])
        frame = {"bytes": raw, "mime": img.get("mimeType", "image/jpeg"), "ts": time.time()}
        screen_cache[device_id] = frame
        return frame, False

# ---------------------------------------------------------------- 定时任务调度

def parse_schedule(schedule: str, now: float) -> float:
    """计算下一次运行时间戳。every:<分钟> | daily:HH:MM"""
    if schedule.startswith("every:"):
        minutes = max(1, int(schedule.split(":", 1)[1]))
        return now + minutes * 60
    if schedule.startswith("daily:"):
        hh, mm = schedule.split(":", 1)[1].split(":")
        import datetime
        d = datetime.datetime.fromtimestamp(now)
        target = d.replace(hour=int(hh) % 24, minute=int(mm) % 60, second=0, microsecond=0)
        if target.timestamp() <= now:
            target += datetime.timedelta(days=1)
        return target.timestamp()
    return now + 3600

async def run_task_once(session: ClientSession, task) -> tuple:
    """执行一次任务，返回 (ok, detail)。"""
    conn = db()
    dev = conn.execute("SELECT * FROM devices WHERE id=?", (task["device_row_id"],)).fetchone()
    conn.close()
    if dev is None:
        return False, "设备已被删除"
    try:
        if task["kind"] == "recording":
            content = await mcp_call(session, dev["device_id"], dev["mcp_token"], "recording_play",
                                     {"name": task["payload"], "screenshot": True}, timeout=150)
            detail = content_text(content)[:1500]
        elif task["kind"] == "actions":
            actions = json.loads(task["payload"])
            content = await mcp_call(session, dev["device_id"], dev["mcp_token"], "actions",
                                     {"actions": actions}, timeout=150)
            detail = content_text(content)[:1500]
        else:
            return False, f"未知任务类型 {task['kind']}"
        return True, detail
    except Exception as e:
        return False, str(e)[:1500]

async def scheduler_loop(app: web.Application):
    session: ClientSession = app["client"]
    print("[platform] scheduler started", flush=True)
    while True:
        try:
            now = time.time()
            conn = db()
            due = conn.execute("SELECT * FROM tasks WHERE enabled=1 AND next_run<=?", (now,)).fetchall()
            for task in due:
                conn.execute("UPDATE tasks SET last_run=?, next_run=NULL WHERE id=?",
                             (now, task["id"]))
                cur = conn.execute("INSERT INTO task_runs(task_id, started, status) VALUES(?,?,?)",
                                   (task["id"], now, "running"))
                run_id = cur.lastrowid
                conn.commit()
                conn.close()
                ok, detail = await run_task_once(session, task)
                conn = db()
                finished = time.time()
                conn.execute("UPDATE task_runs SET finished=?, status=?, detail=? WHERE id=?",
                             (finished, "ok" if ok else "failed", detail, run_id))
                conn.execute("UPDATE tasks SET next_run=? WHERE id=?",
                             (parse_schedule(task["schedule"], finished), task["id"]))
                conn.commit()
                conn.close()
                print(f"[scheduler] task #{task['id']} '{task['name']}' -> "
                      f"{'ok' if ok else 'failed'}", flush=True)
                continue
            conn.close()
        except Exception as e:
            print("[scheduler] error:", e, flush=True)
        await asyncio.sleep(15)

# ---------------------------------------------------------------- 认证接口

async def api_register(request: web.Request):
    body = await request.json()
    username = str(body.get("username", "")).strip()
    password = str(body.get("password", ""))
    if not (2 <= len(username) <= 32):
        return json_err("用户名需 2-32 个字符")
    if not all(c.isalnum() or c in "_-@" for c in username):
        return json_err("用户名只能包含字母、数字、_-@")
    if len(password) < 6:
        return json_err("密码至少 6 位")
    salt = secrets.token_hex(16)
    conn = db()
    try:
        conn.execute("INSERT INTO users(username, pass_hash, salt, created_at) VALUES(?,?,?,?)",
                     (username, hash_password(password, salt), salt, time.time()))
        conn.commit()
    except sqlite3.IntegrityError:
        conn.close()
        return json_err("用户名已存在")
    row = conn.execute("SELECT id FROM users WHERE username=?", (username,)).fetchone()
    conn.close()
    resp = json_ok({"username": username}, message="注册成功")
    resp.set_cookie("as_token", make_token(row["id"], username),
                    max_age=TOKEN_TTL, httponly=True, samesite="Lax")
    return resp

async def api_login(request: web.Request):
    body = await request.json()
    username = str(body.get("username", "")).strip()
    password = str(body.get("password", ""))
    conn = db()
    row = conn.execute("SELECT * FROM users WHERE username=?", (username,)).fetchone()
    conn.close()
    if row is None or hash_password(password, row["salt"]) != row["pass_hash"]:
        return json_err("用户名或密码错误", 401)
    resp = json_ok({"username": row["username"]}, message="登录成功")
    resp.set_cookie("as_token", make_token(row["id"], row["username"]),
                    max_age=TOKEN_TTL, httponly=True, samesite="Lax")
    return resp

async def api_logout(request: web.Request):
    resp = json_ok(message="已退出")
    resp.del_cookie("as_token")
    return resp

async def api_me(request: web.Request):
    user = current_user(request)
    if not user:
        return json_err("未登录", 401)
    return json_ok(user)

# ---------------------------------------------------------------- 设备接口

async def api_relay_devices(request: web.Request):
    """中继侧全部设备（绑定设备时下拉用）。"""
    require_user(request)
    async with request.app["client"].get(f"{RELAY_URL}/health") as resp:
        health = await resp.json(content_type=None)
    devices = await relay_device_list(request.app["client"])
    return json_ok({"relay": health.get("status") == "ok", "devices": devices})

async def api_devices(request: web.Request):
    user = require_user(request)
    conn = db()
    rows = conn.execute("SELECT id, device_id, name, created_at FROM devices WHERE user_id=?",
                        (user["id"],)).fetchall()
    conn.close()
    online_ids = {d["id"] for d in await relay_device_list(request.app["client"]) if d.get("online")}
    return json_ok({"devices": [
        {"id": r["id"], "deviceId": r["device_id"], "name": r["name"],
         "online": r["device_id"] in online_ids} for r in rows]})

async def api_device_bind(request: web.Request):
    user = require_user(request)
    body = await request.json()
    device_id = str(body.get("deviceId", "")).strip()
    token = str(body.get("token", "")).strip()
    name = str(body.get("name", "")).strip() or device_id
    if not device_id or not token:
        return json_err("需要 deviceId 和 token")
    # 验证：调一次 device_info
    try:
        content = await mcp_call(request.app["client"], device_id, token, "device_info", {}, timeout=25)
        info = content_text(content)
    except Exception as e:
        return json_err(f"设备验证失败：{e}")
    conn = db()
    try:
        conn.execute("INSERT INTO devices(user_id, device_id, mcp_token, name, created_at) VALUES(?,?,?,?,?)",
                     (user["id"], device_id, token, name, time.time()))
        conn.commit()
    except sqlite3.IntegrityError:
        conn.execute("UPDATE devices SET mcp_token=?, name=? WHERE user_id=? AND device_id=?",
                     (token, name, user["id"], device_id))
        conn.commit()
    conn.close()
    log_op(user["id"], device_id, "bind", info[:300])
    return json_ok(message="设备绑定成功")

async def api_device_unbind(request: web.Request):
    user = require_user(request)
    row_id = int(request.match_info["row_id"])
    conn = db()
    cur = conn.execute("DELETE FROM devices WHERE id=? AND user_id=?", (row_id, user["id"]))
    conn.commit()
    n = cur.rowcount
    conn.close()
    return json_ok() if n else json_err("设备不存在", 404)

def _owned_device(user, row_id):
    conn = db()
    row = conn.execute("SELECT * FROM devices WHERE id=? AND user_id=?", (row_id, user["id"])).fetchone()
    conn.close()
    if row is None:
        raise web.HTTPNotFound(text=json.dumps({"error": "设备不存在"}), content_type="application/json")
    return row

async def api_device_info(request: web.Request):
    user = require_user(request)
    dev = _owned_device(user, int(request.match_info["row_id"]))
    try:
        content = await mcp_call(request.app["client"], dev["device_id"], dev["mcp_token"],
                                 "device_info", {}, timeout=25)
        return json_ok({"info": content_text(content)})
    except Exception as e:
        return json_err(str(e))

async def api_device_screen(request: web.Request):
    user = require_user(request)
    dev = _owned_device(user, int(request.match_info["row_id"]))
    quality = min(90, max(30, int(request.query.get("q", "60"))))
    max_width = min(1080, max(240, int(request.query.get("w", "480"))))
    try:
        frame, from_cache = await fetch_screen(request.app["client"], dev["device_id"],
                                               dev["mcp_token"], quality, max_width)
    except Exception as e:
        return json_err(str(e), 502)
    resp = web.Response(body=frame["bytes"], content_type=frame["mime"])
    resp.headers["X-Frame-Ts"] = str(frame["ts"])
    resp.headers["X-Frame-Cache"] = "1" if from_cache else "0"
    return resp

async def api_device_live(request: web.Request):
    """实时视频帧代理：手机推流到中继，浏览器 30fps 轮询本端点。"""
    user = require_user(request)
    dev = _owned_device(user, int(request.match_info["row_id"]))
    try:
        async with request.app["client"].get(
                f"{RELAY_URL}/frame/{dev['device_id']}",
                headers={"X-Admin-Token": RELAY_TOKEN},
                timeout=ClientTimeout(total=5)) as resp:
            if resp.status == 404:
                return web.json_response(
                    {"ok": False,
                     "error": "no-frame",
                     "hint": "设备未推流：需手机升级 App v1.9.4+ 并在「操控」页开启实时视频流"},
                    status=404)
            if resp.status != 200:
                return web.json_response({"ok": False, "error": f"relay {resp.status}"}, status=502)
            raw = await resp.read()
    except Exception as e:
        return json_err(f"中继连接失败：{e}", 502)
    out = web.Response(body=raw, content_type="image/jpeg")
    out.headers["X-Frame-Ts"] = resp.headers.get("X-Frame-Ts", "0")
    out.headers["X-Frame-W"] = resp.headers.get("X-Frame-W", "0")
    out.headers["X-Frame-H"] = resp.headers.get("X-Frame-H", "0")
    return out

async def api_device_stream(request: web.Request):
    """MJPEG 常驻流：一条连接内连续推帧，消除浏览器逐帧请求的往返延迟。"""
    user = require_user(request)
    dev = _owned_device(user, int(request.match_info["row_id"]))
    resp = web.StreamResponse()
    resp.content_type = "multipart/x-mixed-replace; boundary=frame"
    await resp.prepare(request)
    last_ts = 0
    client = request.app["client"]
    try:
        while True:
            try:
                async with client.get(
                        f"{RELAY_URL}/frame/{dev['device_id']}",
                        headers={"X-Admin-Token": RELAY_TOKEN},
                        timeout=ClientTimeout(total=5)) as r:
                    if r.status != 200:
                        # 未推流/离线：节流等待，保持连接等手机恢复
                        await asyncio.sleep(1.0)
                        continue
                    ts = r.headers.get("X-Frame-Ts", "0")
                    raw = await r.read()
            except Exception:
                await asyncio.sleep(1.0)
                continue
            if ts != last_ts and raw:
                last_ts = ts
                await resp.write(b"--frame\r\nContent-Type: image/jpeg\r\n"
                                 b"Content-Length: " + str(len(raw)).encode() + b"\r\n\r\n" + raw + b"\r\n")
            else:
                await asyncio.sleep(0.01)
    except (ConnectionResetError, asyncio.CancelledError, RuntimeError):
        pass  # 浏览器断开/停止监控
    return resp


async def api_device_video(request: web.Request):
    """H.264 实时视频 WebSocket 代理（浏览器 ↔ 平台 ↔ 中继）。

    浏览器经 Cookie 鉴权接入本端点，平台以中继密钥连中继 /stream/<device>，
    双向转发（浏览器→中继方向目前仅保活）。"""
    user = require_user(request)
    dev = _owned_device(user, int(request.match_info["row_id"]))
    ws_b = web.WebSocketResponse(heartbeat=20.0, max_msg_size=16 * 1024 * 1024)
    await ws_b.prepare(request)

    session = request.app["client"]
    try:
        ws_r = await session.ws_connect(
            f"{RELAY_URL}/stream/{dev['device_id']}?key={RELAY_TOKEN}",
            heartbeat=20.0, max_msg_size=16 * 1024 * 1024,
            # total 超时会限制整个 WS 会话寿命（15 秒后必断），只留连接建立超时
            timeout=ClientTimeout(total=None, sock_connect=10, sock_read=None))
    except Exception as e:
        try:
            await ws_b.send_json({"type": "error", "message": f"中继连接失败：{e}"})
            await ws_b.close(code=4500)
        except Exception:
            pass
        return ws_b

    async def relay_to_browser():
        try:
            async for msg in ws_r:
                if msg.type == WSMsgType.BINARY:
                    await ws_b.send_bytes(msg.data)
                elif msg.type == WSMsgType.TEXT:
                    await ws_b.send_str(msg.data)
                elif msg.type in (WSMsgType.ERROR, WSMsgType.CLOSE, WSMsgType.CLOSING):
                    break
        except Exception:
            pass
        if not ws_b.closed:
            try:
                await ws_b.send_json({"type": "error", "message": "实时流连接断开"})
            except Exception:
                pass
            try:
                await ws_b.close(code=4501)
            except Exception:
                pass

    async def browser_to_relay():
        try:
            async for msg in ws_b:
                if msg.type == WSMsgType.TEXT:
                    await ws_r.send_str(msg.data)
                elif msg.type == WSMsgType.BINARY:
                    await ws_r.send_bytes(msg.data)
                else:
                    break
        except Exception:
            pass

    t1 = asyncio.create_task(relay_to_browser())
    t2 = asyncio.create_task(browser_to_relay())
    try:
        await t1
        t2.cancel()
    finally:
        try:
            await ws_r.close()
        except Exception:
            pass
        if not ws_b.closed:
            try:
                await ws_b.close()
            except Exception:
                pass
    return ws_b


async def api_device_control(request: web.Request):
    """统一控制端点：body = {tool, args}，仅放行白名单工具。"""
    user = require_user(request)
    dev = _owned_device(user, int(request.match_info["row_id"]))
    body = await request.json()
    tool = str(body.get("tool", ""))
    allowed = {"tap", "swipe", "long_press", "key", "text_input", "open_app",
               "actions", "recording_list", "recording_play", "recording_get",
               "recording_delete", "ui_dump", "find_element", "device_info"}
    if tool not in allowed:
        return json_err(f"工具 {tool} 不在允许列表")
    args = body.get("args") or {}
    try:
        content = await mcp_call(request.app["client"], dev["device_id"], dev["mcp_token"],
                                 tool, args, timeout=int(body.get("timeout", 90)))
    except Exception as e:
        log_op(user["id"], dev["device_id"], tool, str(e), ok=False)
        return json_err(str(e), 502)
    out = {"text": content_text(content), "image": None}
    img = content_image(content)
    if img:
        out["image"] = img.get("data")
    log_op(user["id"], dev["device_id"], tool, json.dumps(args, ensure_ascii=False)[:800])
    return json_ok(out)

# ---------------------------------------------------------------- 任务接口

def _task_row(r) -> dict:
    return {"id": r["id"], "name": r["name"], "kind": r["kind"], "payload": r["payload"],
            "schedule": r["schedule"], "enabled": bool(r["enabled"]),
            "lastRun": r["last_run"], "nextRun": r["next_run"], "deviceId": r["device_row_id"]}

async def api_tasks(request: web.Request):
    user = require_user(request)
    conn = db()
    rows = conn.execute("""
        SELECT t.*, d.name AS dev_name, d.device_id AS dev_did
        FROM tasks t JOIN devices d ON d.id = t.device_row_id
        WHERE t.user_id=? ORDER BY t.id DESC""", (user["id"],)).fetchall()
    conn.close()
    return json_ok({"tasks": [dict(_task_row(r), deviceName=r["dev_name"],
                                   deviceDId=r["dev_did"]) for r in rows]})

async def api_task_create(request: web.Request):
    user = require_user(request)
    body = await request.json()
    name = str(body.get("name", "")).strip()
    kind = str(body.get("kind", ""))
    schedule = str(body.get("schedule", "")).strip()
    device_row_id = int(body.get("deviceId", 0))
    payload = body.get("payload", "")
    if not name:
        return json_err("任务名不能为空")
    if kind not in ("recording", "actions"):
        return json_err("kind 必须是 recording 或 actions")
    if kind == "recording" and not str(payload).strip():
        return json_err("录制回放任务需要录制名称")
    if kind == "actions":
        try:
            acts = payload if isinstance(payload, list) else json.loads(payload)
            if not isinstance(acts, list) or not acts:
                raise ValueError
            payload = json.dumps(acts, ensure_ascii=False)
        except Exception:
            return json_err("动作序列必须是合法的 JSON 步骤数组")
    if not (schedule.startswith("every:") or schedule.startswith("daily:")):
        return json_err("schedule 必须是 every:<分钟> 或 daily:HH:MM")
    _owned_device(user, device_row_id)
    next_run = parse_schedule(schedule, time.time())
    conn = db()
    cur = conn.execute(
        "INSERT INTO tasks(user_id, device_row_id, name, kind, payload, schedule, enabled, next_run, created_at)"
        " VALUES(?,?,?,?,?,?,1,?,?)",
        (user["id"], device_row_id, name, kind, str(payload), schedule, next_run, time.time()))
    conn.commit()
    conn.close()
    return json_ok(message="任务已创建")

async def api_task_update(request: web.Request):
    user = require_user(request)
    task_id = int(request.match_info["task_id"])
    body = await request.json()
    conn = db()
    row = conn.execute("SELECT * FROM tasks WHERE id=? AND user_id=?", (task_id, user["id"])).fetchone()
    if row is None:
        conn.close()
        return json_err("任务不存在", 404)
    if "enabled" in body:
        enabled = 1 if body["enabled"] else 0
        next_run = parse_schedule(row["schedule"], time.time()) if enabled else None
        conn.execute("UPDATE tasks SET enabled=?, next_run=? WHERE id=?", (enabled, next_run, task_id))
    conn.commit()
    conn.close()
    return json_ok()

async def api_task_delete(request: web.Request):
    user = require_user(request)
    task_id = int(request.match_info["task_id"])
    conn = db()
    cur = conn.execute("DELETE FROM tasks WHERE id=? AND user_id=?", (task_id, user["id"]))
    conn.commit()
    n = cur.rowcount
    conn.close()
    return json_ok() if n else json_err("任务不存在", 404)

async def api_task_run(request: web.Request):
    user = require_user(request)
    task_id = int(request.match_info["task_id"])
    conn = db()
    task = conn.execute("SELECT * FROM tasks WHERE id=? AND user_id=?", (task_id, user["id"])).fetchone()
    conn.close()
    if task is None:
        return json_err("任务不存在", 404)
    ok, detail = await run_task_once(request.app["client"], task)
    conn = db()
    now = time.time()
    conn.execute("INSERT INTO task_runs(task_id, started, finished, status, detail) VALUES(?,?,?,?,?)",
                 (task_id, now, time.time(), "ok" if ok else "failed", detail))
    conn.execute("UPDATE tasks SET last_run=?, next_run=? WHERE id=?",
                 (now, parse_schedule(task["schedule"], now), task_id))
    conn.commit()
    conn.close()
    return json_ok({"success": ok, "detail": detail})

async def api_task_runs(request: web.Request):
    user = require_user(request)
    task_id = int(request.match_info["task_id"])
    conn = db()
    row = conn.execute("SELECT id FROM tasks WHERE id=? AND user_id=?", (task_id, user["id"])).fetchone()
    if row is None:
        conn.close()
        return json_err("任务不存在", 404)
    runs = conn.execute("SELECT * FROM task_runs WHERE task_id=? ORDER BY id DESC LIMIT 30",
                        (task_id,)).fetchall()
    conn.close()
    return json_ok({"runs": [dict(r) for r in runs]})

async def api_logs(request: web.Request):
    user = require_user(request)
    conn = db()
    rows = conn.execute("SELECT action, device_id, detail, ok, ts FROM op_logs"
                        " WHERE user_id=? ORDER BY id DESC LIMIT 100", (user["id"],)).fetchall()
    conn.close()
    return json_ok({"logs": [dict(r) for r in rows]})

# ---------------------------------------------------------------- 页面

async def index_page(request: web.Request):
    with open(os.path.join(STATIC_DIR, "index.html"), encoding="utf-8") as f:
        return web.Response(text=f.read(), content_type="text/html")

async def health(request: web.Request):
    return web.json_response({"status": "ok", "service": "autoshizuku-platform",
                              "relay": RELAY_URL})

def build_app() -> web.Application:
    init_db()
    app = web.Application(client_max_size=32 * 1024 * 1024)

    # 认证
    app.router.add_post("/api/register", api_register)
    app.router.add_post("/api/login", api_login)
    app.router.add_post("/api/logout", api_logout)
    app.router.add_get("/api/me", api_me)
    # 设备
    app.router.add_get("/api/relay/devices", api_relay_devices)
    app.router.add_get("/api/devices", api_devices)
    app.router.add_post("/api/devices", api_device_bind)
    app.router.add_delete("/api/devices/{row_id}", api_device_unbind)
    app.router.add_get("/api/devices/{row_id}/info", api_device_info)
    app.router.add_get("/api/devices/{row_id}/screen", api_device_screen)
    app.router.add_get("/api/devices/{row_id}/live", api_device_live)
    app.router.add_get("/api/devices/{row_id}/stream", api_device_stream)
    app.router.add_get("/api/devices/{row_id}/video", api_device_video)
    app.router.add_post("/api/devices/{row_id}/control", api_device_control)
    # 任务
    app.router.add_get("/api/tasks", api_tasks)
    app.router.add_post("/api/tasks", api_task_create)
    app.router.add_patch("/api/tasks/{task_id}", api_task_update)
    app.router.add_delete("/api/tasks/{task_id}", api_task_delete)
    app.router.add_post("/api/tasks/{task_id}/run", api_task_run)
    app.router.add_get("/api/tasks/{task_id}/runs", api_task_runs)
    app.router.add_get("/api/logs", api_logs)
    # 静态与健康
    app.router.add_get("/health", health)
    app.router.add_static("/static/", STATIC_DIR)
    app.router.add_get("/", index_page)

    @web.middleware
    async def no_cache_static(request, handler):
        """静态资源禁缓存：前端迭代频繁，浏览器缓存会造成旧 JS 继续执行的假故障。"""
        resp = await handler(request)
        if request.path.startswith("/static/") or request.path == "/":
            resp.headers["Cache-Control"] = "no-cache, no-store, must-revalidate"
        return resp

    app.middlewares.append(no_cache_static)

    async def on_start(app):
        app["client"] = ClientSession()
        app["scheduler"] = asyncio.create_task(scheduler_loop(app))

    async def on_stop(app):
        app["scheduler"].cancel()
        await app["client"].close()

    app.on_startup.append(on_start)
    app.on_cleanup.append(on_stop)
    return app

if __name__ == "__main__":
    print(f"AutoShizuku platform on 0.0.0.0:{PORT}  relay={RELAY_URL}", flush=True)
    web.run_app(build_app(), host="0.0.0.0", port=PORT, print=None)
