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
import re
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

# 大模型（OpenAI 兼容接口）：画布「AI 图片理解」节点用。
# 密钥读取顺序：环境变量 LLM_API_KEY → platform/llm_key.txt（已 gitignore）→ 未配置
LLM_BASE_URL = os.environ.get("LLM_BASE_URL", "https://ark.cn-beijing.volces.com/api/v3").rstrip("/")
LLM_MODEL = os.environ.get("LLM_MODEL", "glm-5-3-flash-260828")
LLM_API_KEY = os.environ.get("LLM_API_KEY", "")
if not LLM_API_KEY:
    _key_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "llm_key.txt")
    if os.path.exists(_key_file):
        try:
            with open(_key_file, encoding="utf-8") as f:
                LLM_API_KEY = f.read().strip()
        except Exception:
            pass

def _llm_config(user_id: int) -> dict:
    """用户的网页端大模型配置（设置页保存）；未配置的字段回退到服务端全局配置。"""
    cfg = {"baseUrl": LLM_BASE_URL, "model": LLM_MODEL, "apiKey": LLM_API_KEY, "source": "server"}
    conn = db()
    row = conn.execute("SELECT data FROM user_data WHERE user_id=? AND kind='llm' AND scope='' AND name='__config__'",
                       (user_id,)).fetchone()
    conn.close()
    if row:
        try:
            saved = json.loads(row["data"])
            if isinstance(saved, dict):
                if saved.get("baseUrl"):
                    cfg["baseUrl"] = str(saved["baseUrl"]).rstrip("/")
                    cfg["source"] = "user"
                if saved.get("model"):
                    cfg["model"] = str(saved["model"])
                    cfg["source"] = "user"
                if saved.get("apiKey"):
                    cfg["apiKey"] = str(saved["apiKey"])
                    cfg["source"] = "user"
        except Exception:
            pass
    return cfg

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
    CREATE TABLE IF NOT EXISTS flows(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id INTEGER NOT NULL REFERENCES users(id),
        name TEXT NOT NULL,
        flow TEXT NOT NULL,               -- v2 画布对象 { version:2, loops, nodes, edges }
        updated_at REAL NOT NULL
    );
    CREATE TABLE IF NOT EXISTS user_data(
        user_id INTEGER NOT NULL REFERENCES users(id),
        kind TEXT NOT NULL,               -- point | area | folders
        scope TEXT NOT NULL,              -- 设备 ID（取点工具按设备隔离）
        name TEXT NOT NULL,               -- 点位/区域名；folders 固定 __list__
        data TEXT NOT NULL,               -- JSON
        updated_at REAL NOT NULL,
        PRIMARY KEY(user_id, kind, scope, name)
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
    CREATE TABLE IF NOT EXISTS market_items(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        user_id INTEGER NOT NULL REFERENCES users(id),
        author TEXT NOT NULL,
        kind TEXT NOT NULL,               -- flow | record
        title TEXT NOT NULL,
        description TEXT NOT NULL DEFAULT '',
        tags TEXT NOT NULL DEFAULT '',    -- 逗号分隔
        payload TEXT NOT NULL,            -- 流程 v2 JSON 或网页录制 { screen, steps }
        downloads INTEGER NOT NULL DEFAULT 0,
        created_at REAL NOT NULL
    );
    CREATE TABLE IF NOT EXISTS device_control_codes(
        device_row_id INTEGER PRIMARY KEY REFERENCES devices(id) ON DELETE CASCADE,
        code TEXT NOT NULL UNIQUE,
        created_at REAL NOT NULL,
        updated_at REAL NOT NULL
    );
    CREATE TABLE IF NOT EXISTS device_shares(
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        device_row_id INTEGER NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
        grantee_id INTEGER NOT NULL REFERENCES users(id),
        created_at REAL NOT NULL,
        UNIQUE(device_row_id, grantee_id)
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
    allowed = dev is not None and (dev["user_id"] == task["user_id"] or conn.execute(
        "SELECT 1 FROM device_shares WHERE device_row_id=? AND grantee_id=?",
        (dev["id"], task["user_id"])).fetchone() is not None)
    conn.close()
    if dev is None:
        return False, "设备已被删除"
    if not allowed:
        return False, "共享权限已失效（设备所有者已移除授权）"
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
        elif task["kind"] == "record":
            doc = _load_record(task["user_id"], dev["device_id"], task["payload"])
            if doc is None:
                return False, f"网页录制「{task['payload']}」不存在（请确认录制保存时的设备）"
            content = await mcp_call(session, dev["device_id"], dev["mcp_token"], "actions",
                                     {"actions": doc.get("steps", [])}, timeout=150)
            detail = content_text(content)[:1500]
        elif task["kind"] == "flow":
            conn = db()
            row = conn.execute("SELECT flow FROM flows WHERE id=? AND user_id=?",
                               (int(task["payload"]), task["user_id"])).fetchone()
            conn.close()
            if row is None:
                return False, f"流程 #{task['payload']} 不存在"
            ok, log = await run_flow_graph(session, dev, json.loads(row["flow"]),
                                           llm_cfg=_llm_config(task["user_id"]),
                                           lib_user_id=task["user_id"])
            return ok, "；".join(log)[:1500]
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
    rows = conn.execute("SELECT id, device_id, name, created_at FROM devices WHERE user_id=? ORDER BY id",
                        (user["id"],)).fetchall()
    shared = conn.execute(
        "SELECT d.id, d.device_id, d.name, d.created_at, u.username AS owner"
        " FROM device_shares s JOIN devices d ON d.id=s.device_row_id JOIN users u ON u.id=d.user_id"
        " WHERE s.grantee_id=? ORDER BY s.id DESC", (user["id"],)).fetchall()
    code_ids = {r["device_row_id"] for r in conn.execute(
        "SELECT device_row_id FROM device_control_codes WHERE device_row_id IN"
        " (SELECT id FROM devices WHERE user_id=?)", (user["id"],)).fetchall()}
    conn.close()
    online_ids = {d["id"] for d in await relay_device_list(request.app["client"]) if d.get("online")}
    devices = []
    for r in rows:
        d = _device_public(r, None, False, r["id"] in code_ids)
        d["online"] = r["device_id"] in online_ids
        devices.append(d)
    for r in shared:
        d = _device_public(r, r["owner"], True, False)
        d["online"] = r["device_id"] in online_ids
        devices.append(d)
    return json_ok({"devices": devices})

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
    own = conn.execute("SELECT id FROM devices WHERE id=? AND user_id=?", (row_id, user["id"])).fetchone()
    if own:
        conn.execute("DELETE FROM devices WHERE id=? AND user_id=?", (row_id, user["id"]))
        conn.commit()
        conn.close()
        return json_ok(message="已解绑")
    cur = conn.execute("DELETE FROM device_shares WHERE device_row_id=? AND grantee_id=?", (row_id, user["id"]))
    conn.commit()
    n = cur.rowcount
    conn.close()
    return json_ok(message="已移除共享设备") if n else json_err("设备不存在", 404)

# ---------------------------------------------------------------- 控制码接口

async def api_control_code_get(request: web.Request):
    user = require_user(request)
    dev = _owner_device(user, int(request.match_info["row_id"]))
    conn = db()
    st = _control_state(conn, dev["id"])
    conn.close()
    return json_ok(st)

async def api_control_code_create(request: web.Request):
    user = require_user(request)
    dev = _owner_device(user, int(request.match_info["row_id"]))
    now = time.time()
    conn = db()
    old = conn.execute("SELECT code FROM device_control_codes WHERE device_row_id=?", (dev["id"],)).fetchone()
    code = None
    for _ in range(20):
        cand = _gen_control_code()
        if conn.execute("SELECT 1 FROM device_control_codes WHERE code=?", (cand,)).fetchone():
            continue
        code = cand
        break
    if code is None:
        conn.close()
        return json_err("控制码生成失败，请重试", 500)
    conn.execute(
        "INSERT INTO device_control_codes(device_row_id, code, created_at, updated_at) VALUES(?,?,?,?)"
        " ON CONFLICT(device_row_id) DO UPDATE SET code=excluded.code, updated_at=excluded.updated_at",
        (dev["id"], code, now, now))
    conn.commit()
    st = _control_state(conn, dev["id"])
    conn.close()
    log_op(user["id"], dev["device_id"], "share:code", "重置控制码" if old else "生成控制码")
    return json_ok(st, message="控制码已重置" if old else "控制码已生成")

async def api_control_code_delete(request: web.Request):
    user = require_user(request)
    dev = _owner_device(user, int(request.match_info["row_id"]))
    conn = db()
    conn.execute("DELETE FROM device_control_codes WHERE device_row_id=?", (dev["id"],))
    conn.execute("DELETE FROM device_shares WHERE device_row_id=?", (dev["id"],))
    conn.commit()
    conn.close()
    log_op(user["id"], dev["device_id"], "share:code", "关闭控制码并移除所有共享好友")
    return json_ok({"code": None, "shares": []}, message="已关闭控制码并移除共享好友")

async def api_device_share_delete(request: web.Request):
    user = require_user(request)
    dev = _owner_device(user, int(request.match_info["row_id"]))
    grantee_id = int(request.match_info["grantee_id"])
    conn = db()
    cur = conn.execute("DELETE FROM device_shares WHERE device_row_id=? AND grantee_id=?",
                       (dev["id"], grantee_id))
    conn.commit()
    if cur.rowcount == 0:
        conn.close()
        return json_err("该好友不在共享列表中", 404)
    st = _control_state(conn, dev["id"])
    conn.close()
    log_op(user["id"], dev["device_id"], "share:remove", f"移除共享好友 #{grantee_id}")
    return json_ok(st, message="已移除该好友的控制权限")

async def api_control_code_redeem(request: web.Request):
    user = require_user(request)
    body = await request.json()
    if _cc_rate_blocked(user["id"]):
        return web.json_response({"ok": False, "error": "尝试次数过多，请 10 分钟后再试"}, status=429)
    norm = _norm_control_code(body.get("code"))
    if len(norm) != 8:
        _cc_rate_fail(user["id"])
        return json_err("请输入 8 位控制码（例如 ABCD-EFGH）")
    conn = db()
    row = conn.execute(
        "SELECT c.code, d.id AS device_row_id, d.user_id AS owner_id, d.device_id, d.name,"
        " u.username AS owner"
        " FROM device_control_codes c JOIN devices d ON d.id=c.device_row_id"
        " JOIN users u ON u.id=d.user_id WHERE c.code=?", (norm,)).fetchone()
    if row is None:
        _cc_rate_fail(user["id"])
        conn.close()
        return json_err("控制码无效或已失效")
    _CC_FAILS.pop(user["id"], None)
    if row["owner_id"] == user["id"]:
        conn.close()
        return json_err("这是你自己的设备，无需用控制码添加")
    dev_pub = {"id": row["device_row_id"], "deviceId": row["device_id"], "name": row["name"],
               "owner": row["owner"], "shared": True}
    exists = conn.execute("SELECT 1 FROM device_shares WHERE device_row_id=? AND grantee_id=?",
                          (row["device_row_id"], user["id"])).fetchone()
    if exists:
        conn.close()
        return json_ok({"device": dev_pub, "already": True}, message="该设备已在你的设备列表中")
    conn.execute("INSERT INTO device_shares(device_row_id, grantee_id, created_at) VALUES(?,?,?)",
                 (row["device_row_id"], user["id"], time.time()))
    conn.commit()
    conn.close()
    log_op(user["id"], row["device_id"], "share:redeem", f"用控制码添加设备「{row['name']}」")
    log_op(row["owner_id"], row["device_id"], "share:added", f"{user['username']} 通过控制码添加了设备")
    return json_ok({"device": dev_pub}, message=f"已添加好友的设备「{row['name']}」")

def _owned_device(user, row_id):
    """可操作的设备：自己绑定的设备，或好友通过控制码共享给自己的设备。"""
    conn = db()
    row = conn.execute("SELECT * FROM devices WHERE id=? AND user_id=?", (row_id, user["id"])).fetchone()
    if row is None:
        row = conn.execute(
            "SELECT d.* FROM devices d JOIN device_shares s ON s.device_row_id=d.id"
            " WHERE d.id=? AND s.grantee_id=?", (row_id, user["id"])).fetchone()
    conn.close()
    if row is None:
        raise web.HTTPNotFound(text=json.dumps({"error": "设备不存在"}), content_type="application/json")
    return row

def _owner_device(user, row_id):
    """仅设备所有者可管理（控制码生成/重置/关闭、移除共享好友）。"""
    conn = db()
    row = conn.execute("SELECT * FROM devices WHERE id=? AND user_id=?", (row_id, user["id"])).fetchone()
    conn.close()
    if row is None:
        raise web.HTTPNotFound(text=json.dumps({"error": "设备不存在"}), content_type="application/json")
    return row

# ---------------------------------------------------------------- 控制码（跨账号共享设备）

CC_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
CC_FAIL_LIMIT = 8
CC_FAIL_WINDOW = 600
_CC_FAILS = {}

def _gen_control_code():
    return "".join(secrets.choice(CC_ALPHABET) for _ in range(8))

def _fmt_control_code(code):
    c = str(code or "")
    return f"{c[:4]}-{c[4:]}" if len(c) == 8 else c

def _norm_control_code(code):
    return re.sub(r"[^A-Z0-9]", "", str(code or "").upper())

def _cc_rate_blocked(uid):
    now = time.time()
    lst = [t for t in _CC_FAILS.get(uid, []) if now - t < CC_FAIL_WINDOW]
    _CC_FAILS[uid] = lst
    return len(lst) >= CC_FAIL_LIMIT

def _cc_rate_fail(uid):
    _CC_FAILS.setdefault(uid, []).append(time.time())

def _control_state(conn, device_row_id):
    code_row = conn.execute("SELECT code, created_at, updated_at FROM device_control_codes WHERE device_row_id=?",
                            (device_row_id,)).fetchone()
    shares = conn.execute(
        "SELECT s.grantee_id AS user_id, u.username AS username, s.created_at AS created_at"
        " FROM device_shares s JOIN users u ON u.id=s.grantee_id"
        " WHERE s.device_row_id=? ORDER BY s.id DESC", (device_row_id,)).fetchall()
    return {
        "code": _fmt_control_code(code_row["code"]) if code_row else None,
        "createdAt": code_row["created_at"] if code_row else None,
        "shares": [{"userId": r["user_id"], "username": r["username"], "createdAt": r["created_at"]} for r in shares],
    }

def _device_public(r, owner=None, shared=False, control_code=False):
    return {"id": r["id"], "deviceId": r["device_id"], "name": r["name"],
            "shared": shared, "owner": owner, "controlCode": control_code}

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
               "recording_delete", "ui_dump", "find_element", "ocr_find", "device_info",
               "virtual_display", "screenshot"}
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
    if kind not in ("recording", "actions", "flow", "record"):
        return json_err("kind 必须是 recording、actions、flow 或 record")
    if kind == "recording" and not str(payload).strip():
        return json_err("录制回放任务需要录制名称")
    if kind == "record" and not str(payload).strip():
        return json_err("网页录制任务需要录制名称")
    if kind == "flow":
        try:
            int(payload)
        except (TypeError, ValueError):
            return json_err("流程任务需要流程 ID（在流程编排页保存后获得）")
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

# ---------------------------------------------------------------- 流程画布执行引擎

import re as _re

def _screen_size_str(text: str):
    """从 device_info 文本解析当前坐标系分辨率，返回 (w, h) 或 None。
    优先取 app 端上报的 cur_display=WxH（随旋转变化，input tap 用此坐标系）；
    缺失时回退 wm size 的 Physical size（恒为竖屏物理口径，横屏会错位）。"""
    text = str(text)
    m = _re.search(r"cur_display=(\d+)\s*[x×]\s*(\d+)", text)
    if not m:
        m = _re.search(r"(\d+)\s*[x×]\s*(\d+)", text)
    if not m:
        return None
    w, h = int(m.group(1)), int(m.group(2))
    return (w, h) if w > 0 and h > 0 else None

def _flow_exit_edges(flow, node_id, handle="out"):
    out = []
    for e in flow.get("edges") or []:
        if str(e.get("source")) == str(node_id) and (e.get("sourceHandle") or "out") == handle:
            out.append(e)
    return out

def _norm(node, key, default=0.5):
    try:
        v = float(node.get(key, default))
    except (TypeError, ValueError):
        v = default
    return min(1.0, max(0.0, v))

def _resolve_pt(node, coord_keys, name_keys, W, H, points_map, log, areas_map=None):
    """节点坐标解析：优先点位/区域引用（归一化；区域取中心），否则自带归一化坐标。
    返回像素 (x, y)。name_keys 依次查点位名、区域名字段。"""
    missing = []
    for nk in name_keys:
        name = str(node.get(nk) or "").strip()
        if not name:
            continue
        if name in points_map:
            p = points_map[name]
            log.append(f"点位「{name}」→ ({p.get('x')}, {p.get('y')})")
            return round(_norm(p, "x") * W), round(_norm(p, "y") * H)
        if areas_map and name in areas_map:
            a = areas_map[name]
            cx = _norm(a, "x") + _norm(a, "w") / 2
            cy = _norm(a, "y") + _norm(a, "h") / 2
            log.append(f"区域「{name}」中心 ({cx:.4f}, {cy:.4f})")
            return round(cx * W), round(cy * H)
        missing.append(name)
    nx, ny = _norm(node, coord_keys[0]), _norm(node, coord_keys[1])
    if missing:
        # 引用的点位/区域在当前运行设备的库里不存在（常见于换设备运行）→ 退回节点自身坐标并提示
        log.append(f"注意：{'、'.join(missing)} 在当前设备的点位/区域库中不存在，已按节点自身坐标 ({nx:.4f}, {ny:.4f}) 执行")
    return round(nx * W), round(ny * H)

def _crop_jpeg(jpeg_bytes: bytes, x: float, y: float, w: float, h: float) -> bytes:
    """按归一化区域（0~1）裁剪 JPEG 截图，返回裁剪后的 JPEG 字节。失败返回原图。"""
    try:
        import io
        from PIL import Image
        img = Image.open(io.BytesIO(jpeg_bytes))
        W, H = img.size
        left = max(0, min(W - 1, round(x * W)))
        top = max(0, min(H - 1, round(y * H)))
        right = max(left + 1, min(W, round((x + w) * W)))
        bottom = max(top + 1, min(H, round((y + h) * H)))
        img.crop((left, top, right, bottom)).save(buf := io.BytesIO(), format="JPEG", quality=90)
        return buf.getvalue()
    except Exception:
        return jpeg_bytes


def _match_template(screen_jpeg: bytes, tpl_bytes: bytes, threshold: float = 0.8):
    """OpenCV 模板匹配：在整屏截图里找模板小图。
    返回 (cx, cy, score) 归一化中心坐标（0~1）与相似度；未达阈值返回 None。"""
    try:
        import io
        import cv2
        import numpy as np
        from PIL import Image
        scr = np.asarray(Image.open(io.BytesIO(screen_jpeg)).convert("RGB"))
        tpl = np.asarray(Image.open(io.BytesIO(tpl_bytes)).convert("RGB"))
        th, tw = tpl.shape[:2]
        if th > scr.shape[0] or tw > scr.shape[1] or th < 4 or tw < 4:
            return None
        # 平坦度按通道算（纯色块跨通道方差天然很大，整体 std 会误判）
        if tpl.ndim == 3:
            tpl_std = float(tpl.reshape(-1, tpl.shape[2]).std(axis=0).max())
        else:
            tpl_std = float(tpl.std())
        if tpl_std < 2.0:
            # 纯色模板方差为 0，TM_CCOEFF_NORMED 会退化 → 用颜色距离（SQDIFF_NORMED）
            res = cv2.matchTemplate(scr, tpl, cv2.TM_SQDIFF_NORMED)
            mn, _, loc, _ = cv2.minMaxLoc(res)   # SQDIFF 取最小值 → minLoc 在第 3 位
            score = 1.0 - float(mn)
        else:
            res = cv2.matchTemplate(scr, tpl, cv2.TM_CCOEFF_NORMED)
            _, score, _, loc = cv2.minMaxLoc(res)
        if score < threshold:
            return None
        cx = (loc[0] + tw / 2) / scr.shape[1]
        cy = (loc[1] + th / 2) / scr.shape[0]
        return (cx, cy, float(score))
    except Exception:
        return None


def _parse_number(text) -> "int | None":
    """从大模型回答里解析数字，支持「50万」「1.2亿」「1,234,567」等写法。失败返回 None。"""
    import re
    t = str(text).replace(",", "").replace("，", "").replace(" ", "").strip()
    m = re.search(r"(\d+(?:\.\d+)?)亿", t)
    if m:
        return int(float(m.group(1)) * 100000000)
    m = re.search(r"(\d+(?:\.\d+)?)万", t)
    if m:
        return int(float(m.group(1)) * 10000)
    m = re.search(r"\d+(?:\.\d+)?", t)
    if m:
        return int(float(m.group()))
    return None

async def _llm_post_json(session: ClientSession, cfg: dict, body: dict, timeout_s: int = 90):
    """POST OpenAI 兼容 chat/completions，返回 (status_code, data)。
    流程工具节点（AI 图片理解 / 大模型理解 / 数字判断）不走思考模式：
    请求里显式带 thinking={"type":"disabled"}；个别兼容上游不认识该参数报 400/422 时，
    去掉该参数重试一次，保证换其他模型也能用。"""
    payload = dict(body)
    payload["thinking"] = {"type": "disabled"}
    url = f"{cfg['baseUrl']}/chat/completions"
    headers = {"Authorization": f"Bearer {cfg['apiKey']}"}

    async def _once(b):
        async with session.post(url, json=b, headers=headers,
                                timeout=ClientTimeout(total=timeout_s)) as resp:
            raw = await resp.text()
            try:
                data = json.loads(raw)
            except Exception:
                data = raw
            return resp.status, data

    status, data = await _once(payload)
    if status in (400, 422):
        low = str(data or "").lower()
        if any(k in low for k in ("thinking", "reasoning", "unknown", "unrecognized", "extra", "unsupported")):
            payload.pop("thinking", None)
            status, data = await _once(payload)
    return status, data

async def llm_vision_judge(session: ClientSession, prompt: str, jpeg_b64: str,
                           mime: str = "image/jpeg", cfg: dict = None,
                           require_yes_no: bool = True) -> tuple:
    """大模型图片理解：返回 (ok, answer_text)。走 OpenAI 兼容 chat/completions。
    cfg 为用户网页端配置（_llm_config 产出），缺省用服务端全局配置。
    require_yes_no=False 时不追加「只回答是/否」约束（配合期望内容匹配用）。"""
    cfg = cfg or {"baseUrl": LLM_BASE_URL, "model": LLM_MODEL, "apiKey": LLM_API_KEY}
    if not cfg.get("apiKey"):
        return False, "未配置大模型密钥：请到平台「设置」页填写 API Key"
    text = prompt + ("\n\n请只回答「是」或「否」，不要输出其他内容。" if require_yes_no else "")
    body = {
        "model": cfg["model"],
        "messages": [{"role": "user", "content": [
            {"type": "image_url", "image_url": {"url": f"data:{mime};base64,{jpeg_b64}"}},
            {"type": "text", "text": text},
        ]}],
    }
    try:
        status, data = await _llm_post_json(session, cfg, body, timeout_s=60)
    except Exception as e:
        return False, f"大模型请求失败：{e}"
    if status != 200:
        return False, f"大模型返回 {status}：{str(data)[:200]}"
    try:
        answer = str(data["choices"][0]["message"]["content"]).strip()
    except Exception:
        return False, f"大模型响应格式异常：{str(data)[:200]}"
    return True, answer

async def llm_text_call(session: ClientSession, messages: list, cfg: dict = None,
                        timeout_s: int = 90) -> tuple:
    """纯文本大模型对话：返回 (ok, answer_text)。cfg 同 llm_vision_judge。"""
    cfg = cfg or {"baseUrl": LLM_BASE_URL, "model": LLM_MODEL, "apiKey": LLM_API_KEY}
    if not cfg.get("apiKey"):
        return False, "未配置大模型密钥：请到平台「设置」页填写 API Key"
    body = {"model": cfg["model"], "messages": messages}
    try:
        status, data = await _llm_post_json(session, cfg, body, timeout_s=timeout_s)
    except Exception as e:
        return False, f"大模型请求失败：{e}"
    if status != 200:
        return False, f"大模型返回 {status}：{str(data)[:200]}"
    try:
        answer = str(data["choices"][0]["message"]["content"]).strip()
    except Exception:
        return False, f"大模型响应格式异常：{str(data)[:200]}"
    return True, answer

# ---------------- AI 画布编排助手 ----------------

ALLOWED_NODE_TYPES = {"start", "tap", "long_press", "swipe", "delay", "input_text", "screenshot",
                      "flow", "text", "ai", "ai_region", "ai_number", "loop", "key", "open_app",
                      "find_tap", "wait_image", "var", "if_var", "stop"}

FLOW_NODE_CATALOG = """可添加的节点类型与参数（坐标一律 0~1 归一化相对屏幕比例；时间单位毫秒）：
- tap 点击：x,y；可选 times(连击次数默认1), intervalMs(连击间隔默认300), jitter(随机偏移px防检测), point(引用点位名)
- long_press 长按：x,y；duration(默认800), jitter
- swipe 滑动：x,y 起点；endX,endY 终点；duration(默认400)
- delay 等待：ms(毫秒)；ms2 可选，填了则每轮随机 ms~ms2
- input_text 输入文字：text；submit(是否追加回车)
- key 按键：key(back/home/menu/volume_up/volume_down/power)
- open_app 打开应用：app(包名)
- screenshot 截图存档：无参数
- text 等待屏幕出现文字：keyword；retryTimes(默认15), intervalMs(默认2000)
- ai 整屏AI图片理解判断：prompt
- ai_region 区域大模型理解：area(区域名), prompt, expected(期望内容,留空则只要是否回答)
- ai_number 区域数字判断：area, prompt, op(gte/lte/eq), target
- loop 循环：times(次数)
- find_tap 找图点击：template(模板名), threshold(默认0.8), jitter
- wait_image 等待画面出现：template(模板名), timeoutMs(默认10000), intervalMs
- var 变量：name, action(set/add), value(数字或文本)
- if_var 条件判断：name, op(gte/lte/eq/neq), value
- stop 终止流程：无参数
- flow 调用子流程：flowNames(子流程名字符串数组，运行时随机调用其一)"""

FLOW_AI_SYSTEM = """你是安卓自动化流程画布的编排助手。用户用自然语言指挥你修改画布。
回答分两部分，不要使用 emoji 表情、不要使用 Markdown 标题：
1) 先用简洁自然的中文回复用户（1~3 句）：说明你做了什么、哪些参数需要用户自己补（如截屏取点）；
2) 然后另起一行输出一个 ```json 代码块，里面只放操作序列 JSON：
```json
{"ops":[
  {"op":"add","tempId":"a1","type":"tap","name":"节点名","params":{"x":0.5,"y":0.5}},
  {"op":"connect","from":"start","to":"a1","handle":"out"},
  {"op":"set","id":"n3","params":{"ms":3000}},
  {"op":"delete","id":"n5"}
],"note":"一句话说明你做了什么，以及哪些参数需要用户自己补"}
```
示例回答：
已帮你加好「点击 → 等待 3 秒 → 向上滑动」三个节点并依次连好，点击坐标先用了默认值，记得点开「点击」节点截屏取点。
```json
{"ops":[{"op":"add","tempId":"a1","type":"tap","name":"点击","params":{"x":0.5,"y":0.5}},{"op":"add","tempId":"a2","type":"delay","params":{"ms":3000}},{"op":"add","tempId":"a3","type":"swipe","params":{"x":0.5,"y":0.7,"endX":0.5,"endY":0.3,"duration":400}},{"op":"connect","from":"start","to":"a1"},{"op":"connect","from":"a1","to":"a2"},{"op":"connect","from":"a2","to":"a3"}],"note":"已添加 3 个节点并连线，点击/滑动坐标待取点"}
```

规则：
1. add 用 tempId=a1/a2/a3… 引用；params 只填有意义的字段；start 节点已存在不要重复添加。
2. 用户没给坐标时用合理默认值（点击 0.5,0.5；滑动 0.5,0.7 → 0.5,0.3），并在回复里提醒用户到节点里截屏取点。
3. 按用户说的步骤顺序用 connect 串成一条链；第一个新节点从 start 连出（用户指定从某节点开始则从那连）。
4. 双出口节点的 handle：判断类（text/ai/ai_region/ai_number/if_var）是 yes/no；find_tap 是 found/missed；wait_image 是 found/timeout；loop 是 loop(循环体出口)/done(完成后出口)。用户说"不满足就重来"之类时用否出口连回相应节点。
5. loop 循环体末尾要用 connect 把最后一个体内节点连回 loop 节点的 loop 出口。
6. 用户提到已有节点时用画布里给出的节点 id 操作（set 改参数、delete 删除）。

""" + FLOW_NODE_CATALOG

def _flow_graph_summary(graph) -> str:
    """画布现状摘要（紧凑，省 token）。"""
    nodes = graph.get("nodes") or []
    edges = graph.get("edges") or []
    lines = []
    for n in nodes:
        brief = str(n.get("brief") or "").strip()
        lines.append(f"id={n.get('id')} 类型={n.get('type')}" + (f" 名称={n.get('name')}" if n.get("name") else "")
                     + (f" 参数摘要={brief}" if brief else ""))
    conn_lines = [f"{e.get('source')}->{e.get('target')}" for e in edges]
    return "（空画布，只有 start 或什么都没有）" if not nodes else "\n".join(lines) + \
        ("\n连线：" + " ".join(conn_lines) if conn_lines else "\n（暂无连线）")

def _ai_flow_visible(full: str) -> str:
    """从流式输出里切出面向用户的自然语言部分（隐藏末尾的 ```json 机器指令块）。"""
    idx = full.find("```")
    s = full[:idx] if idx >= 0 else full
    if idx < 0:
        if s.lstrip().startswith("{"):
            return ""              # 模型直接吐裸 JSON：聊天区不展示
        m = _re.search(r"\n\s*\{\s*\"(?:ops|note)\"", s)
        if m:
            s = s[:m.start()]
    return s.rstrip().rstrip("`").rstrip()

def _ai_flow_filter_ops(ops) -> list:
    """基本校验：只放行已知类型与已知 op。"""
    valid = []
    for op in ops or []:
        if not isinstance(op, dict) or op.get("op") not in ("add", "connect", "set", "delete"):
            continue
        if op.get("op") == "add" and op.get("type") not in ALLOWED_NODE_TYPES:
            continue
        valid.append(op)
    return valid

def _extract_json(text: str):
    """从模型回答中提取 JSON 对象（容忍代码围栏与前后杂讯）。"""
    t = text.strip()
    m = _re.search(r"```(?:json)?\s*(\{.*\})\s*```", t, _re.S)
    if m:
        t = m.group(1)
    else:
        s, e = t.find("{"), t.rfind("}")
        if s >= 0 and e > s:
            t = t[s:e + 1]
    return json.loads(t)

async def api_ai_flow_edit(request: web.Request):
    """AI 画布编排：自然语言指令 + 画布现状 → 大模型输出操作序列（不落库，前端应用后由用户保存）。"""
    user = require_user(request)
    body = await request.json()
    instruction = str(body.get("prompt") or "").strip()
    graph = body.get("graph") or {}
    if not instruction:
        return json_err("请输入指令")
    canvas = _flow_graph_summary(graph)
    cfg = _llm_config(user["id"])
    ok, answer = await llm_text_call(request.app["client"], [
        {"role": "system", "content": FLOW_AI_SYSTEM},
        {"role": "user", "content": f"【画布现状】\n{canvas}\n\n【用户指令】\n{instruction}"},
    ], cfg)
    if not ok:
        return json_err(answer)
    try:
        data = _extract_json(answer)
        ops = data.get("ops")
        assert isinstance(ops, list)
    except Exception:
        return json_err(f"大模型输出无法解析为操作序列：{answer[:300]}")
    return json_ok({"ops": _ai_flow_filter_ops(ops), "note": str(data.get("note") or "")[:200]})


async def api_ai_flow_edit_stream(request: web.Request):
    """AI 画布编排（SSE 流式）：边生成边把中文说明打字机式推给前端，结束时给出操作序列。
    事件格式（每行 data: {json}\\n\\n）：
      {"delta":"文本"} 表示新增的说明文字；{"done":true,"ops":[...],"note":"..","reply":".."} 结束；
      {"error":"..."} 出错。"""
    user = require_user(request)
    body = await request.json()
    instruction = str(body.get("prompt") or "").strip()
    graph = body.get("graph") or {}
    if not instruction:
        return json_err("请输入指令")
    cfg = _llm_config(user["id"])
    if not cfg.get("apiKey"):
        return json_err("未配置大模型密钥：请到平台「设置」页填写 API Key")
    canvas = _flow_graph_summary(graph)
    resp = web.StreamResponse(status=200, headers={
        "Content-Type": "text/event-stream; charset=utf-8",
        "Cache-Control": "no-cache, no-transform",
        "X-Accel-Buffering": "no",
    })
    await resp.prepare(request)

    async def send(obj):
        await resp.write(("data: " + json.dumps(obj, ensure_ascii=False) + "\n\n").encode("utf-8"))

    full = ""
    sent_len = 0
    think = bool(body.get("thinking"))      # 思考模式开关，默认关闭
    try:
        upstream_body = {
            "model": cfg["model"],
            "messages": [
                {"role": "system", "content": FLOW_AI_SYSTEM},
                {"role": "user", "content": f"【画布现状】\n{canvas}\n\n【用户指令】\n{instruction}"},
            ],
            "stream": True,
        }
        # 默认关闭思考：显式让模型跳过思考过程，直接给编排结果，响应更快
        if not think:
            upstream_body["thinking"] = {"type": "disabled"}
        up_url = f"{cfg['baseUrl']}/chat/completions"
        up_headers = {"Authorization": f"Bearer {cfg['apiKey']}"}
        up_timeout = ClientTimeout(total=180, sock_connect=15, sock_read=120)
        up = await request.app["client"].post(up_url, json=upstream_body, headers=up_headers, timeout=up_timeout)
        if up.status in (400, 422) and "thinking" in upstream_body:
            # 个别 OpenAI 兼容上游不认识 thinking 参数：去掉后重试一次
            try_raw = await up.text()
            up.release()
            low = try_raw.lower()
            if any(k in low for k in ("thinking", "reasoning", "unknown", "unrecognized", "extra")):
                upstream_body.pop("thinking", None)
                up = await request.app["client"].post(up_url, json=upstream_body, headers=up_headers, timeout=up_timeout)
            else:
                await send({"error": f"大模型返回 {up.status}：{try_raw[:200]}"})
                await resp.write_eof()
                return resp
        try:
            if up.status != 200:
                raw = await up.text()
                await send({"error": f"大模型返回 {up.status}：{raw[:200]}"})
                await resp.write_eof()
                return resp
            ctype = (up.headers.get("Content-Type") or "").lower()
            if "event-stream" not in ctype:
                # 上游不支持流式：整包取回后一次下发，前端仍逐字打字机显示
                data = await up.json(content_type=None)
                try:
                    full = str(data["choices"][0]["message"]["content"] or "")
                except Exception:
                    full = ""
                vis = _ai_flow_visible(full)
                if vis:
                    await send({"delta": vis})
                    sent_len = len(vis)
            else:
                async for raw_line in up.content:
                    line = raw_line.decode("utf-8", "ignore").strip()
                    if not line.startswith("data:"):
                        continue
                    chunk = line[5:].strip()
                    if not chunk:
                        continue
                    if chunk == "[DONE]":
                        break
                    try:
                        obj = json.loads(chunk)
                    except Exception:
                        continue
                    choices = obj.get("choices") or []
                    if not choices:
                        continue
                    delta = (choices[0].get("delta") or {}).get("content") or ""
                    if not delta:
                        continue
                    full += delta
                    vis = _ai_flow_visible(full)
                    if len(vis) > sent_len:
                        await send({"delta": vis[sent_len:]})
                        sent_len = len(vis)
        finally:
            up.release()
        reply = _ai_flow_visible(full)
        try:
            data = _extract_json(full)
            raw_ops = data.get("ops")
            assert isinstance(raw_ops, list)
        except Exception:
            await send({"error": "大模型输出无法解析为操作序列：" + (full[:300] or "（空回答）"),
                        "partial": bool(reply)})
            await resp.write_eof()
            return resp
        note = str(data.get("note") or "")[:200]
        if not reply:
            reply = note
        await send({"done": True, "ops": _ai_flow_filter_ops(raw_ops), "note": note, "reply": reply})
    except (ConnectionResetError, asyncio.CancelledError):
        pass
    except Exception as e:
        try:
            await send({"error": f"请求失败：{e}"})
        except Exception:
            pass
    try:
        await resp.write_eof()
    except Exception:
        pass
    return resp

async def run_flow_graph(session: ClientSession, dev, flow: dict, llm_cfg: dict = None,
                         _depth: int = 0, lib_user_id: int = None) -> tuple:
    """执行 v2 流程画布：从「开始」节点沿边走，判断节点走 是/否 出口。
    llm_cfg 为当前用户的网页端大模型配置。返回 (ok, log_list)。
    _depth 为子流程嵌套深度（flow 节点递归调用时 +1，最深 3 层）。
    lib_user_id 为使用哪个账号的点位/区域/模板/子流程/截图库（共享设备时取执行者）。"""
    lib_uid = lib_user_id if lib_user_id is not None else dev["user_id"]
    nodes = {str(n.get("id")): n for n in (flow.get("nodes") or []) if n.get("id")}
    loops = max(1, min(999, int(flow.get("loops") or 1)))
    start_id = next((nid for nid, n in nodes.items() if n.get("type") == "start"), None)
    if not start_id:
        return False, ["流程缺少「开始」节点"]

    # 屏幕分辨率（执行坐标换算）
    info = ""
    try:
        content = await mcp_call(session, dev["device_id"], dev["mcp_token"], "device_info", {}, timeout=25)
        info = content_text(content)
    except Exception as e:
        return False, [f"获取设备信息失败：{e}"]
    size = _screen_size_str(info)
    if not size:
        return False, [f"无法从设备信息解析分辨率：{info[:200]}"]
    W, H = size
    landscape_swapped = False
    if "cur_display=" not in info and W < H:
        # 旧版 app 只报物理尺寸（恒为竖屏口径）。取一张低清截屏看方向：
        # 截图是横的而解析出来是竖的 → 当前在横屏，交换宽高（input tap 用旋转后坐标系）。
        try:
            frame, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                          quality=40, max_width=320)
            import io as _io2
            from PIL import Image as _Image2
            iw, ih = _Image2.open(_io2.BytesIO(frame["bytes"])).size
            if iw > ih:
                W, H = H, W
                landscape_swapped = True
        except Exception:
            pass  # 截屏失败则保持物理尺寸口径

    # 点位库 / 区域库 / 模板图库（当前设备）
    points_map, areas_map, tpl_map = {}, {}, {}
    conn = db()
    rows = conn.execute("SELECT kind, name, data FROM user_data WHERE user_id=? AND scope=? AND kind IN ('point','area','tpl')",
                        (lib_uid, dev["device_id"])).fetchall()
    conn.close()
    for r in rows:
        try:
            data = json.loads(r["data"])
        except Exception:
            data = None
        if r["kind"] == "point":
            points_map[r["name"]] = data
        elif r["kind"] == "area":
            areas_map[r["name"]] = data
        elif r["kind"] == "tpl":
            try:
                tpl_map[r["name"]] = base64.b64decode((data or {}).get("image") or "")
            except Exception:
                pass

    log = [f"设备分辨率 {W}×{H}，整图循环 {loops} 次，点位 {len(points_map)} 个 / 区域 {len(areas_map)} 个 / 模板 {len(tpl_map)} 个"]
    if "cur_display=" not in info and landscape_swapped:
        log.append("检测到横屏运行（截图方向），坐标系已按 90° 旋转换算")

    # 流程级变量（var / if_var 节点用，整个 run 期间共享；子流程各自独立）
    vars = {}

    # 循环节点状态：node_id -> 已执行圈数
    loop_state = {}
    _loop_body_cache = {}

    def loop_body_set(loop_id: str) -> set:
        """循环体节点集合：从「循环」出口可达、且不经过循环节点本身的所有节点。"""
        if loop_id in _loop_body_cache:
            return _loop_body_cache[loop_id]
        seen = set()
        stack = [str(e.get("target")) for e in _flow_exit_edges(flow, loop_id, "loop")]
        while stack:
            x = str(stack.pop())
            if not x or x == str(loop_id) or x in seen or x not in nodes:
                continue
            seen.add(x)
            for e in (flow.get("edges") or []):
                if str(e.get("source")) == x:
                    stack.append(str(e.get("target")))
        _loop_body_cache[loop_id] = seen
        return seen

    async def exec_node(n, prev_id=None):
        """执行单个节点，返回 ('next', handle) | ('abort', msg) | ('error', msg)。"""
        t = n.get("type")
        if t == "start":
            return ("next", "out")
        if t == "loop":
            nid = str(n.get("id"))
            times = max(1, min(9999, int(n.get("times") or 3)))
            body = loop_body_set(nid)
            if not body:
                return ("error", "循环节点「循环」出口未连接循环体")
            prev_in_body = prev_id is not None and str(prev_id) in body
            if prev_in_body:
                cnt = loop_state.get(nid, 1) + 1
                if cnt > times:
                    loop_state.pop(nid, None)
                    log.append(f"循环「{n.get('name') or nid}」已执行 {times} 次 → 走「完成」")
                    return ("next", "done")
                loop_state[nid] = cnt
                log.append(f"—— 循环第 {cnt}/{times} 次 ——")
                return ("next", "loop")
            loop_state[nid] = 1
            log.append(f"开始循环「{n.get('name') or nid}」（共 {times} 次）")
            return ("next", "loop")
        if t == "tap":
            x, y = _resolve_pt(n, ("x", "y"), ("point", "area"), W, H, points_map, log, areas_map)
            jit = max(0, min(200, int(n.get("jitter") or 0)))
            if jit:
                import random as _rnd
                x = max(0, min(W - 1, x + _rnd.randint(-jit, jit)))
                y = max(0, min(H - 1, y + _rnd.randint(-jit, jit)))
            times = max(1, min(50, int(n.get("times") or 1)))
            itv = max(50, min(60000, int(n.get("intervalMs") or 300))) / 1000
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "tap",
                           {"x": x, "y": y}, timeout=30)
            if times > 1:
                for _i in range(1, times):
                    await asyncio.sleep(itv)
                    await mcp_call(session, dev["device_id"], dev["mcp_token"], "tap",
                                   {"x": x, "y": y}, timeout=30)
            log.append(f"点击 ({x}, {y})"
                       + (f" × {times} 次（间隔 {int(itv * 1000)}ms）" if times > 1 else "")
                       + (f"（随机偏移 ±{jit}px）" if jit else ""))
            return ("next", "out")
        if t == "long_press":
            x, y = _resolve_pt(n, ("x", "y"), ("point", "area"), W, H, points_map, log, areas_map)
            dur = max(100, min(60000, int(n.get("duration") or 800)))
            jit = max(0, min(200, int(n.get("jitter") or 0)))
            if jit:
                import random as _rnd
                x = max(0, min(W - 1, x + _rnd.randint(-jit, jit)))
                y = max(0, min(H - 1, y + _rnd.randint(-jit, jit)))
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "long_press",
                           {"x": x, "y": y, "duration": dur}, timeout=30)
            log.append(f"长按 ({x}, {y}) {dur}ms" + (f"（随机偏移 ±{jit}px）" if jit else ""))
            return ("next", "out")
        if t == "swipe":
            x1, y1 = _resolve_pt(n, ("x", "y"), ("point", "area"), W, H, points_map, log, areas_map)
            x2, y2 = _resolve_pt(n, ("endX", "endY"), ("endPoint", "endArea"), W, H, points_map, log, areas_map)
            dur = max(50, min(10000, int(n.get("duration") or 400)))
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "swipe",
                           {"x1": x1, "y1": y1, "x2": x2, "y2": y2, "duration": dur}, timeout=30)
            log.append(f"滑动 ({x1},{y1}) → ({x2},{y2}) {dur}ms")
            return ("next", "out")
        if t == "delay":
            _ms = n.get("ms")
            ms = max(0, min(600000, int(_ms if _ms is not None else 1000)))
            _ms2 = n.get("ms2")
            ms2 = max(0, min(600000, int(_ms2))) if _ms2 is not None else 0
            if ms2 > ms:
                import random as _rnd
                ms = _rnd.randint(ms, ms2)
                log.append(f"延时 {n.get('ms')}~{ms2}ms 随机 → 实际 {ms}ms")
            else:
                ms2 = 0
                if ms:
                    await asyncio.sleep(ms / 1000)
                log.append(f"延时 {ms}ms")
                ms = 0
            if ms:
                await asyncio.sleep(ms / 1000)
            return ("next", "out")
        if t == "key":
            key = str(n.get("key") or "back")
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "key", {"key": key}, timeout=30)
            log.append(f"按键 {key}")
            return ("next", "out")
        if t == "open_app":
            args = {}
            if n.get("app"):
                args["app"] = str(n["app"])
            elif n.get("package"):
                args["package"] = str(n["package"])
            else:
                return ("error", "打开应用节点未填写应用名")
            args["screenshot"] = False
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "open_app", args, timeout=60)
            log.append(f"打开应用 {args.get('app') or args.get('package')}")
            return ("next", "out")
        if t == "input_text":
            text = str(n.get("text") or "")
            if not text:
                return ("error", "文字输入节点未填写内容")
            submit = bool(n.get("submit"))
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "text_input",
                           {"text": text, "submit": submit}, timeout=30)
            log.append(f"输入文字「{text[:20]}」" + ("并回车" if submit else ""))
            return ("next", "out")
        if t == "screenshot":
            shot, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                         quality=90, max_width=1080)
            sdir = os.path.join(DATA_DIR, "screenshots", str(lib_uid), str(dev["device_id"]))
            os.makedirs(sdir, exist_ok=True)
            fname = time.strftime("%Y%m%d_%H%M%S") + f"_{int(time.time() * 1000) % 1000:03d}.jpg"
            fpath = os.path.join(sdir, fname)
            with open(fpath, "wb") as f:
                f.write(shot["bytes"])
            log.append(f"截图已保存 {fpath}（{len(shot['bytes']) // 1024}KB）")
            return ("next", "out")
        if t == "flow":
            if _depth >= 3:
                return ("error", "子流程嵌套超过 3 层，已中止")
            # 支持随机多选：flowNames 列表非空时随机挑一个；兼容旧的单选 flowName
            names = [str(x).strip() for x in (n.get("flowNames") or []) if str(x).strip()]
            if not names:
                _f1 = str(n.get("flowName") or "").strip()
                if _f1:
                    names = [_f1]
            if not names:
                return ("error", "子流程节点未选择流程")
            if len(names) == 1:
                fname = names[0]
            else:
                import random as _rnd
                fname = _rnd.choice(names)
                log.append(f"随机子流程（{len(names)} 选 1：{'/'.join(names)}）→ 选中「{fname}」")
            c2 = db()
            row2 = c2.execute("SELECT flow FROM flows WHERE user_id=? AND name=?",
                              (lib_uid, fname)).fetchone()
            c2.close()
            if row2 is None:
                return ("error", f"子流程「{fname}」不存在（当前账号的流程库）")
            try:
                sub = json.loads(row2["flow"])
            except Exception as e:
                return ("error", f"子流程「{fname}」数据损坏：{e}")
            log.append(f"—— 进入子流程「{fname}」——")
            ok2, sublog = await run_flow_graph(session, dev, sub, llm_cfg=llm_cfg, _depth=_depth + 1,
                                               lib_user_id=lib_uid)
            log.extend(sublog)
            if not ok2:
                return ("error", f"子流程「{fname}」执行失败")
            log.append(f"—— 子流程「{fname}」执行完成 ——")
            return ("next", "out")
        if t == "ai":
            prompt = str(n.get("prompt") or "").strip()
            if not prompt:
                return ("error", "AI 图片理解节点未填写提示词")
            retry = max(1, min(50, int(n.get("retryTimes") or 1)))
            interval = max(500, min(60000, int(n.get("intervalMs") or 2000))) / 1000
            yes = False
            for i in range(retry):
                try:
                    shot, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                                 quality=60, max_width=720)
                except Exception as e:
                    return ("error", f"AI 判断取截图失败：{e}")
                import base64 as _b64
                ok, answer = await llm_vision_judge(session, prompt, _b64.b64encode(shot["bytes"]).decode(),
                                                    cfg=llm_cfg)
                if not ok:
                    return ("error", f"AI 判断失败：{answer}")
                yes = answer.startswith(("是", "yes", "Yes", "YES", "对"))
                log.append(f"AI 判断第 {i + 1} 次：「{prompt[:40]}」→ {answer[:60]}")
                if yes:
                    break
                if i < retry - 1:
                    await asyncio.sleep(interval)
            return ("next", "yes" if yes else "no")
        if t == "ai_region":
            # 大模型理解：截屏 → 裁剪指定区域 → 发给大模型识别。
            # 填了 expected：回答里包含期望内容 → 是出口；没填：要求模型只回答是/否。
            prompt = str(n.get("prompt") or "").strip()
            if not prompt:
                return ("error", "大模型理解节点未填写提示词")
            area_name = str(n.get("area") or "").strip()
            if not area_name:
                return ("error", "大模型理解节点未选择区域（先到取点工具框选区域）")
            if area_name not in areas_map:
                return ("error", f"大模型理解节点引用的区域「{area_name}」不存在（当前设备区域库）")
            a = areas_map[area_name]
            ax, ay, aw, ah = _norm(a, "x"), _norm(a, "y"), _norm(a, "w"), _norm(a, "h")
            if aw <= 0 or ah <= 0:
                return ("error", f"区域「{area_name}」尺寸无效")
            expected = str(n.get("expected") or "").strip()
            retry = max(1, min(50, int(n.get("retryTimes") or 1)))
            interval = max(500, min(60000, int(n.get("intervalMs") or 2000))) / 1000
            yes = False
            for i in range(retry):
                try:
                    shot, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                                 quality=85, max_width=1080)
                except Exception as e:
                    return ("error", f"大模型理解取截图失败：{e}")
                import base64 as _b64
                crop = _crop_jpeg(shot["bytes"], ax, ay, aw, ah)
                ok, answer = await llm_vision_judge(session, prompt, _b64.b64encode(crop).decode(),
                                                    cfg=llm_cfg, require_yes_no=not expected)
                if not ok:
                    return ("error", f"大模型理解失败：{answer}")
                yes = expected in answer if expected else answer.startswith(("是", "yes", "Yes", "YES", "对"))
                log.append(f"大模型理解 区域「{area_name}」第 {i + 1} 次：{answer[:80]}"
                           + (f" → {'命中' if yes else '未命中'}期望「{expected}」" if expected
                              else (" → 是" if yes else " → 否")))
                if yes:
                    break
                if i < retry - 1:
                    await asyncio.sleep(interval)
            return ("next", "yes" if yes else "no")
        if t == "ai_number":
            # 大模型数字判断：截取区域 → 让模型读数字 → 与目标值比较（≥/≤/=）。
            # 部落冲突搜资源这类场景：金币 ≥ 50万 才开打，否则继续搜对手。
            area_name = str(n.get("area") or "").strip()
            if not area_name:
                return ("error", "数字判断节点未选择区域（先到取点工具框选）")
            if area_name not in areas_map:
                return ("error", f"数字判断节点引用的区域「{area_name}」不存在（当前设备区域库）")
            a = areas_map[area_name]
            ax, ay, aw, ah = _norm(a, "x"), _norm(a, "y"), _norm(a, "w"), _norm(a, "h")
            if aw <= 0 or ah <= 0:
                return ("error", f"区域「{area_name}」尺寸无效")
            try:
                target = float(n.get("target"))
            except (TypeError, ValueError):
                return ("error", "数字判断节点目标数值无效")
            op = str(n.get("op") or "gte")
            if op not in ("gte", "lte", "eq"):
                op = "gte"
            _opfn = {"gte": lambda v: v >= target, "lte": lambda v: v <= target, "eq": lambda v: v == target}[op]
            op_word = {"gte": "≥", "lte": "≤", "eq": "="}[op]
            user_prompt = str(n.get("prompt") or "").strip() or "请识别图中显示的数字"
            retry = max(1, min(50, int(n.get("retryTimes") or 1)))
            interval = max(500, min(60000, int(n.get("intervalMs") or 2000))) / 1000
            yes = False
            for i in range(retry):
                try:
                    shot, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                                 quality=85, max_width=1080)
                except Exception as e:
                    return ("error", f"数字判断取截图失败：{e}")
                import base64 as _b64
                crop = _crop_jpeg(shot["bytes"], ax, ay, aw, ah)
                ok, answer = await llm_vision_judge(
                    session, user_prompt + "\n\n请只回答图中的数字本身，不要输出任何其他文字。",
                    _b64.b64encode(crop).decode(), cfg=llm_cfg, require_yes_no=False)
                if not ok:
                    return ("error", f"数字判断失败：{answer}")
                num = _parse_number(answer)
                yes = num is not None and _opfn(num)
                log.append(f"数字判断 区域「{area_name}」第 {i + 1} 次：模型读数 {num if num is not None else '未识别（' + answer[:40] + '）'}"
                           f" → 目标 {op_word}{int(target) if target == int(target) else target}"
                           f" → {'满足' if yes else '不满足'}")
                if yes:
                    break
                if i < retry - 1:
                    await asyncio.sleep(interval)
            return ("next", "yes" if yes else "no")
        if t == "find_tap":
            # 找图点击：整屏找模板小图，命中点其中心。传统模板匹配，不依赖大模型，快且免费。
            tpl_name = str(n.get("tpl") or "").strip()
            if not tpl_name:
                return ("error", "找图节点未选择模板图（先在节点里截取模板）")
            if tpl_name not in tpl_map:
                return ("error", f"模板「{tpl_name}」不存在（当前设备的模板库）")
            try:
                threshold = min(0.99, max(0.3, float(n.get("threshold") or 0.8)))
            except (TypeError, ValueError):
                threshold = 0.8
            retry = max(1, min(50, int(n.get("retryTimes") or 1)))
            interval = max(300, min(60000, int(n.get("intervalMs") or 1500))) / 1000
            jit = max(0, min(200, int(n.get("jitter") or 0)))
            hit = None
            for i in range(retry):
                try:
                    shot, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                                 quality=85, max_width=1080)
                except Exception as e:
                    return ("error", f"找图取截图失败：{e}")
                hit = _match_template(shot["bytes"], tpl_map[tpl_name], threshold)
                if hit:
                    break
                if i < retry - 1:
                    await asyncio.sleep(interval)
            if not hit:
                log.append(f"找图「{tpl_name}」阈值 {threshold:.2f}，尝试 {retry} 次未命中 → 走「未找到」")
                return ("next", "missed")
            cx, cy, score = hit
            x, y = round(cx * W), round(cy * H)
            if jit:
                import random as _rnd
                x = max(0, min(W - 1, x + _rnd.randint(-jit, jit)))
                y = max(0, min(H - 1, y + _rnd.randint(-jit, jit)))
            await mcp_call(session, dev["device_id"], dev["mcp_token"], "tap", {"x": x, "y": y}, timeout=30)
            log.append(f"找图「{tpl_name}」命中（相似度 {score:.2f}）→ 点击 ({x}, {y})"
                       + (f"（随机偏移 ±{jit}px）" if jit else ""))
            return ("next", "found")
        if t == "wait_image":
            # 等待画面出现：轮询找模板图直到出现或超时。出现 → 出口；超时 → 超时出口。
            tpl_name = str(n.get("tpl") or "").strip()
            if not tpl_name:
                return ("error", "等待画面节点未选择模板图（先在节点里截取模板）")
            if tpl_name not in tpl_map:
                return ("error", f"模板「{tpl_name}」不存在（当前设备的模板库）")
            try:
                threshold = min(0.99, max(0.3, float(n.get("threshold") or 0.8)))
            except (TypeError, ValueError):
                threshold = 0.8
            timeout = max(2, min(600, int(n.get("timeoutSec") or 30)))
            interval = max(300, min(10000, int(n.get("intervalMs") or 1500))) / 1000
            deadline = time.time() + timeout
            hit, i = None, 0
            while True:
                i += 1
                try:
                    shot, _ = await fetch_screen(session, dev["device_id"], dev["mcp_token"],
                                                 quality=85, max_width=1080)
                except Exception as e:
                    return ("error", f"等待画面取截图失败：{e}")
                hit = _match_template(shot["bytes"], tpl_map[tpl_name], threshold)
                if hit or time.time() >= deadline:
                    break
                await asyncio.sleep(interval)
            if hit:
                log.append(f"等画面「{tpl_name}」出现（第 {i} 次，相似度 {hit[2]:.2f}，{timeout}s 内）→ 走「出现」")
                return ("next", "found")
            log.append(f"等画面「{tpl_name}」{timeout} 秒未出现 → 走「超时」")
            return ("next", "timeout")
        if t == "var":
            # 变量节点：设置(set)或累加(add)一个流程级变量
            name = str(n.get("name") or "").strip()
            if not name:
                return ("error", "变量节点未填写变量名")
            mode = str(n.get("mode") or "set")
            try:
                val = float(n.get("value") or 0)
            except (TypeError, ValueError):
                val = 0
            if mode == "add":
                vars[name] = vars.get(name, 0) + val
            else:
                vars[name] = val
            log.append(f"变量「{name}」{'累加 ' + str(val) + ' → ' if mode == 'add' else '设为 '}{vars[name]}")
            return ("next", "out")
        if t == "if_var":
            # 变量条件判断：比较流程级变量与目标值 → 是/否 出口。打完 N 局就停、连续失败 N 次重来。
            name = str(n.get("name") or "").strip()
            if not name:
                return ("error", "条件判断节点未填写变量名")
            op = str(n.get("op") or "gte")
            if op not in ("gte", "lte", "eq", "ne"):
                op = "gte"
            try:
                target = float(n.get("value") or 0)
            except (TypeError, ValueError):
                target = 0
            cur = vars.get(name, 0)
            _opfn = {"gte": lambda v: v >= target, "lte": lambda v: v <= target,
                     "eq": lambda v: v == target, "ne": lambda v: v != target}[op]
            op_word = {"gte": "≥", "lte": "≤", "eq": "=", "ne": "≠"}[op]
            yes = _opfn(cur)
            log.append(f"条件判断 变量「{name}」当前 {cur} {op_word} {target:g} → {'满足' if yes else '不满足'}")
            return ("next", "yes" if yes else "no")
        if t == "stop":
            # 终止流程：立刻结束整个流程（视为正常结束）
            msg = str(n.get("message") or "流程已终止").strip() or "流程已终止"
            return ("stop", f"「终止」节点触发：{msg}")
        if t == "text":
            keyword = str(n.get("keyword") or "").strip()
            if not keyword:
                return ("error", "文字判断节点未填写等待文字")
            retry = max(1, min(200, int(n.get("retryTimes") or 15)))
            interval = max(200, min(60000, int(n.get("intervalMs") or 2000))) / 1000
            found = False
            found_via = ""
            ocr_dead = False   # OCR 插件未安装/被管控时置位，后续轮次不再试 OCR
            note = ""
            for i in range(retry):
                # ① 无障碍优先：控件树可读的应用毫秒级命中
                a11y_miss = False
                try:
                    await mcp_call(session, dev["device_id"], dev["mcp_token"], "find_element",
                                   {"text": keyword}, timeout=30)
                    found, found_via = True, "无障碍"
                    break
                except RuntimeError as e:
                    if "未找到匹配" not in str(e):
                        note = str(e)  # 设备离线/超时等：记录但不急于判负，仍试 OCR
                    else:
                        a11y_miss = True
                # ② OCR 兜底：无控件树应用（微信/自绘引擎）a11y 永远查不到，靠截图识别
                if not ocr_dead:
                    try:
                        content = await mcp_call(session, dev["device_id"], dev["mcp_token"],
                                                 "ocr_find", {"text": keyword}, timeout=60)
                        if "未找到匹配" not in content_text(content):
                            found, found_via = True, "OCR"
                            break
                    except RuntimeError as e:
                        msg = str(e)
                        if "OCR 插件" in msg:
                            ocr_dead = True
                            note = msg  # 插件没装/被自启动管控拦截：本轮起只用无障碍
                if i < retry - 1:
                    await asyncio.sleep(interval)
            if found:
                log.append(f"等文字「{keyword}」出现（第 {i + 1} 次命中 · {found_via}）→ 走「是」"
                           + (f"（备注：{note}）" if note else ""))
                return ("next", "yes")
            tail = f"；{note}" if note else ""
            log.append(f"等文字「{keyword}」{retry} 次未出现 → 走「否」{tail}")
            return ("next", "no")
        return ("error", f"未知节点类型 {t}")

    steps = 0
    _exit_words = {"yes": "满足", "no": "不满足", "loop": "循环", "done": "完成",
                   "found": "命中", "missed": "未找到", "timeout": "超时"}
    for lap in range(1, loops + 1):
        if loops > 1:
            log.append(f"—— 第 {lap}/{loops} 轮 ——")
        cur, handle, prev = start_id, "out", None
        while cur:
            steps += 1
            if steps > 1000:
                return False, log + ["步骤数超过 1000，已中止"]
            n = nodes.get(cur)
            if n is None:
                return False, log + [f"边指向不存在的节点 {cur}，已中止"]
            # 通用失败重试：retries 次数 + failAction（stop=停止 / continue=跳过继续）
            retries = max(0, min(5, int(n.get("retries") or 0)))
            fail_action = str(n.get("failAction") or "stop")
            attempt = 0
            while True:
                try:
                    kind, extra = await exec_node(n, prev_id=prev)
                except Exception as e:
                    # 设备调用抛异常（离线/超时等）转成可重试的错误结果
                    kind, extra = "error", str(e)
                if kind == "error" and attempt < retries:
                    attempt += 1
                    log.append(f"节点「{n.get('name') or n.get('type')}」失败（{str(extra)[:80]}）"
                               f"→ 重试 {attempt}/{retries}")
                    await asyncio.sleep(1)
                    continue
                break
            if kind == "error":
                if fail_action == "continue":
                    log.append(f"节点「{n.get('name') or n.get('type')}」执行失败：{extra}（按配置跳过，继续执行）")
                    kind, extra = "next", "out"
                else:
                    return False, log + [f"节点「{n.get('name') or n.get('type')}」执行失败：{extra}"]
            if kind == "stop":
                return True, log + [extra]
            if kind == "abort":
                return True, log + [f"「{n.get('name') or n.get('type')}」不满足，流程中止"]
            nxt = _flow_exit_edges(flow, cur, extra)
            if not nxt:
                if extra in _exit_words:
                    word = _exit_words[extra]
                    if extra == "loop":
                        return False, log + [f"循环节点「{n.get('name') or n.get('type')}」的「循环」出口未连线，已中止"]
                    return True, log + [f"「{n.get('name') or n.get('type')}」{word}且该出口未连线，流程中止"]
                break  # 普通节点无出边 = 本轮结束，继续下一轮循环
            prev = cur
            cur = str(nxt[0]["target"])
    return True, log + [f"全部 {loops} 轮执行完成"]

# ---------------------------------------------------------------- 取点工具接口

async def api_points_get(request: web.Request):
    user = require_user(request)
    scope = request.query.get("device", "")
    conn = db()
    rows = conn.execute("SELECT kind, name, data FROM user_data WHERE user_id=? AND scope=? AND kind IN ('point','area','folders')",
                        (user["id"], scope)).fetchall()
    conn.close()
    points, areas, folders = {}, {}, []
    for r in rows:
        try:
            data = json.loads(r["data"])
        except Exception:
            continue
        if r["kind"] == "point":
            points[r["name"]] = data
        elif r["kind"] == "area":
            areas[r["name"]] = data
        elif r["kind"] == "folders" and r["name"] == "__list__":
            folders = data if isinstance(data, list) else []
    return json_ok({"points": points, "areas": areas, "folders": folders})

async def api_points_save(request: web.Request):
    user = require_user(request)
    body = await request.json()
    scope = str(body.get("device", "")).strip()
    if not scope:
        return json_err("缺少设备标识")
    now = time.time()
    conn = db()
    conn.execute("DELETE FROM user_data WHERE user_id=? AND scope=? AND kind IN ('point','area','folders')",
                 (user["id"], scope))
    for name, p in (body.get("points") or {}).items():
        conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)",
                     (user["id"], "point", scope, str(name), json.dumps(p, ensure_ascii=False), now))
    for name, a in (body.get("areas") or {}).items():
        conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)",
                     (user["id"], "area", scope, str(name), json.dumps(a, ensure_ascii=False), now))
    folders = body.get("folders")
    if isinstance(folders, list):
        conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)",
                     (user["id"], "folders", scope, "__list__", json.dumps(folders, ensure_ascii=False), now))
    conn.commit()
    conn.close()
    return json_ok(message="已保存")

# ---------------------------------------------------------------- 流程接口

def _flow_row(r) -> dict:
    try:
        flow = json.loads(r["flow"])
    except Exception:
        flow = None
    return {"id": r["id"], "name": r["name"], "flow": flow, "updatedAt": r["updated_at"]}

async def api_flows(request: web.Request):
    user = require_user(request)
    conn = db()
    rows = conn.execute("SELECT * FROM flows WHERE user_id=? ORDER BY id DESC", (user["id"],)).fetchall()
    conn.close()
    return json_ok({"flows": [_flow_row(r) for r in rows]})

async def api_flow_save(request: web.Request):
    user = require_user(request)
    body = await request.json()
    name = str(body.get("name", "")).strip()
    flow = body.get("flow")
    if not name:
        return json_err("流程名不能为空")
    if not isinstance(flow, dict) or int(flow.get("version") or 0) != 2 \
            or not isinstance(flow.get("nodes"), list) or not isinstance(flow.get("edges"), list):
        return json_err("流程数据格式不合法（需要 v2 画布对象）")
    now = time.time()
    conn = db()
    fid = body.get("id")
    if fid:
        cur = conn.execute("UPDATE flows SET name=?, flow=?, updated_at=? WHERE id=? AND user_id=?",
                           (name, json.dumps(flow, ensure_ascii=False), now, int(fid), user["id"]))
        if cur.rowcount == 0:
            conn.close()
            return json_err("流程不存在", 404)
    else:
        cur = conn.execute("INSERT INTO flows(user_id, name, flow, updated_at) VALUES(?,?,?,?)",
                           (user["id"], name, json.dumps(flow, ensure_ascii=False), now))
        fid = cur.lastrowid
    conn.commit()
    conn.close()
    return json_ok({"id": fid}, message="流程已保存")

async def api_flow_delete(request: web.Request):
    user = require_user(request)
    fid = int(request.match_info["flow_id"])
    conn = db()
    cur = conn.execute("DELETE FROM flows WHERE id=? AND user_id=?", (fid, user["id"]))
    conn.commit()
    conn.close()
    return json_ok() if cur.rowcount else json_err("流程不存在", 404)

async def api_flow_run(request: web.Request):
    user = require_user(request)
    fid = int(request.match_info["flow_id"])
    body = await request.json()
    conn = db()
    row = conn.execute("SELECT * FROM flows WHERE id=? AND user_id=?", (fid, user["id"])).fetchone()
    conn.close()
    if row is None:
        return json_err("流程不存在", 404)
    dev = _owned_device(user, int(body.get("deviceId", 0)))
    try:
        flow = json.loads(row["flow"])
        ok, log = await run_flow_graph(request.app["client"], dev, flow,
                                       llm_cfg=_llm_config(user["id"]), lib_user_id=user["id"])
    except Exception as e:
        return json_ok({"success": False, "log": [f"执行异常：{e}"]})
    log_op(user["id"], dev["device_id"], f"flow:{row['name']}",
           "；".join(log)[:1500], ok=ok)
    return json_ok({"success": ok, "log": log})

# ---------------------------------------------------------------- 工具库（画布可调用的节点组合）

def _tools_list(user_id):
    conn = db()
    rows = conn.execute("SELECT name, data, updated_at FROM user_data WHERE user_id=? AND kind='tool' AND scope=''"
                        " ORDER BY updated_at DESC", (user_id,)).fetchall()
    conn.close()
    tools = []
    for r in rows:
        try:
            frag = json.loads(r["data"])
        except Exception:
            continue
        tools.append({"name": r["name"], "fragment": frag, "updatedAt": r["updated_at"]})
    return tools

async def api_tools(request: web.Request):
    user = require_user(request)
    return json_ok({"tools": _tools_list(user["id"])})

async def api_tool_save(request: web.Request):
    user = require_user(request)
    body = await request.json()
    name = str(body.get("name", "")).strip()
    frag = body.get("fragment")
    if not name:
        return json_err("工具名不能为空")
    if not isinstance(frag, dict) or not isinstance(frag.get("nodes"), list) or not frag["nodes"]:
        return json_err("工具内容必须是包含 nodes 的片段")
    conn = db()
    conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)"
                 " ON CONFLICT(user_id, kind, scope, name) DO UPDATE SET data=excluded.data, updated_at=excluded.updated_at",
                 (user["id"], "tool", "", name, json.dumps(frag, ensure_ascii=False), time.time()))
    conn.commit()
    conn.close()
    return json_ok({"tools": _tools_list(user["id"])}, message="工具已保存")

async def api_tool_rename(request: web.Request):
    user = require_user(request)
    body = await request.json()
    old, new = str(body.get("name", "")).strip(), str(body.get("newName", "")).strip()
    if not old or not new:
        return json_err("需要原名称与新名称")
    conn = db()
    conn.execute("UPDATE user_data SET name=?, updated_at=? WHERE user_id=? AND kind='tool' AND scope='' AND name=?",
                 (new, time.time(), user["id"], old))
    conn.commit()
    conn.close()
    return json_ok({"tools": _tools_list(user["id"])}, message="已重命名")

async def api_tool_delete(request: web.Request):
    user = require_user(request)
    name = str(request.match_info["name"])
    conn = db()
    cur = conn.execute("DELETE FROM user_data WHERE user_id=? AND kind='tool' AND scope='' AND name=?",
                       (user["id"], name))
    conn.commit()
    conn.close()
    return json_ok({"tools": _tools_list(user["id"])}) if cur.rowcount else json_err("工具不存在", 404)

# ---------------------------------------------------------------- 网页录制库（监控页录制的步骤序列）

def _load_record(user_id, device_id, name):
    conn = db()
    row = conn.execute("SELECT data FROM user_data WHERE user_id=? AND kind='record' AND scope=? AND name=?",
                       (user_id, device_id, name)).fetchone()
    conn.close()
    if row is None:
        return None
    try:
        return json.loads(row["data"])
    except Exception:
        return None

def _records_list(user_id, device_id):
    conn = db()
    rows = conn.execute("SELECT name, data, updated_at FROM user_data WHERE user_id=? AND kind='record' AND scope=?"
                        " ORDER BY updated_at DESC", (user_id, device_id)).fetchall()
    conn.close()
    out = []
    for r in rows:
        try:
            doc = json.loads(r["data"])
        except Exception:
            continue
        out.append({"name": r["name"], "screen": doc.get("screen"),
                    "stepsCount": len(doc.get("steps") or []), "updatedAt": r["updated_at"]})
    return out

async def api_records(request: web.Request):
    user = require_user(request)
    device_id = request.query.get("device", "").strip()
    name = request.query.get("name", "").strip()
    if name:
        doc = _load_record(user["id"], device_id, name)
        if doc is None:
            return json_err("录制不存在", 404)
        return json_ok({"name": name, "screen": doc.get("screen"), "steps": doc.get("steps") or []})
    return json_ok({"records": _records_list(user["id"], device_id)})

async def api_record_save(request: web.Request):
    user = require_user(request)
    body = await request.json()
    name = str(body.get("name", "")).strip()
    device_id = str(body.get("device", "")).strip()
    doc = body.get("doc")
    if not name or not device_id:
        return json_err("需要录制名称与设备标识")
    if not isinstance(doc, dict) or not isinstance(doc.get("steps"), list) or not doc["steps"]:
        return json_err("录制内容必须包含非空 steps 数组")
    conn = db()
    conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)"
                 " ON CONFLICT(user_id, kind, scope, name) DO UPDATE SET data=excluded.data, updated_at=excluded.updated_at",
                 (user["id"], "record", device_id, name, json.dumps(doc, ensure_ascii=False), time.time()))
    conn.commit()
    conn.close()
    return json_ok({"records": _records_list(user["id"], device_id)}, message="录制已保存")

async def api_record_delete(request: web.Request):
    user = require_user(request)
    device_id = str(request.match_info["device"])
    name = str(request.match_info["name"])
    conn = db()
    cur = conn.execute("DELETE FROM user_data WHERE user_id=? AND kind='record' AND scope=? AND name=?",
                       (user["id"], device_id, name))
    conn.commit()
    conn.close()
    return json_ok({"records": _records_list(user["id"], device_id)}) if cur.rowcount else json_err("录制不存在", 404)

async def api_record_run(request: web.Request):
    """立即回放一条网页录制：把保存的步骤原样交给手机 actions 工具执行。"""
    user = require_user(request)
    body = await request.json()
    dev = _owned_device(user, int(body.get("deviceId", 0)))
    name = str(body.get("name", "")).strip()
    loops = max(1, min(50, int(body.get("loops") or 1)))
    doc = _load_record(user["id"], dev["device_id"], name)
    if doc is None:
        return json_err("录制不存在", 404)
    steps = doc.get("steps") or []
    if not steps:
        return json_err("录制没有任何步骤")
    actions = (steps * loops) if loops > 1 else steps
    try:
        content = await mcp_call(request.app["client"], dev["device_id"], dev["mcp_token"],
                                 "actions", {"actions": actions}, timeout=150)
        detail = content_text(content)[:1500]
    except Exception as e:
        return json_ok({"success": False, "log": [f"执行失败：{e}"]})
    log_op(user["id"], dev["device_id"], f"record:{name}", detail, ok=True)
    return json_ok({"success": True, "log": [detail]})

# ---------------------------------------------------------------- 脚本市场（开源流程画布 / 网页录制）

MARKET_NODE_LABELS = {
    "start": "开始", "tap": "点击", "long_press": "长按", "swipe": "滑动", "delay": "延时",
    "input_text": "文字输入", "screenshot": "截图存档", "flow": "子流程", "text": "文字识别",
    "ai": "AI图片理解", "ai_region": "大模型理解", "ai_number": "数字判断", "find_tap": "找图点击",
    "wait_image": "等待画面", "var": "变量", "if_var": "条件判断", "stop": "终止", "loop": "循环",
    "key": "按键", "open_app": "打开应用",
}

def _mk_num(v):
    try:
        return float(v if v is not None else 0)
    except Exception:
        return 0.0

def _mk_flow_node_brief(n):
    """把画布节点压缩成一行可读文案，供市场列表/详情预览。"""
    if not isinstance(n, dict):
        return "节点"
    t = str(n.get("type") or n.get("nodeType") or "")
    label = MARKET_NODE_LABELS.get(t, t or "节点")
    name = str(n.get("name") or "").strip()
    bits = []
    if t == "delay":
        bits.append(f"{int(_mk_num(n.get('ms')))}ms")
    elif t in ("tap", "long_press"):
        bits.append(f"({round(_mk_num(n.get('x')), 3)}, {round(_mk_num(n.get('y')), 3)})")
        if t == "long_press":
            bits.append(f"{int(_mk_num(n.get('duration') or 800))}ms")
    elif t == "swipe":
        bits.append(f"({round(_mk_num(n.get('x')), 3)},{round(_mk_num(n.get('y')), 3)})→({round(_mk_num(n.get('endX')), 3)},{round(_mk_num(n.get('endY')), 3)})")
        bits.append(f"{int(_mk_num(n.get('duration') or 400))}ms")
    elif t == "key":
        bits.append(str(n.get("key") or ""))
    elif t == "input_text":
        bits.append(str(n.get("text") or "")[:18])
    elif t == "text":
        bits.append("关键词:" + str(n.get("keyword") or "")[:16])
    elif t in ("ai", "ai_region", "ai_number"):
        bits.append("提示词:" + (str(n.get("prompt") or "")[:18] or "（空）"))
        if t == "ai_number":
            bits.append(f"{n.get('op') or '>='} {n.get('target') or ''}".strip())
    elif t == "open_app":
        bits.append(str(n.get("app") or "")[:18])
    elif t == "loop":
        bits.append(f"{int(_mk_num(n.get('times') or 3))} 次")
    elif t == "flow":
        fnames = n.get("flowNames") if isinstance(n.get("flowNames"), list) else []
        bits.append(("、".join(str(x) for x in fnames) or str(n.get("flowName") or ""))[:18])
    elif t in ("find_tap", "wait_image"):
        bits.append("模板:" + (str(n.get("tpl") or "")[:16] or "（未选）"))
    elif t in ("var", "if_var"):
        bits.append(str(n.get("name") or ""))
    if n.get("point"):
        bits.append("点位:" + str(n.get("point"))[:14])
    if n.get("area"):
        bits.append("区域:" + str(n.get("area"))[:14])
    if name:
        bits.insert(0, name)
    body = " · ".join([b for b in bits if b])
    return f"{label}（{body}）" if body else label

def _mk_record_step_brief(st):
    if not isinstance(st, dict):
        return "步骤"
    t = st.get("type")
    if t == "wait":
        return f"等待 {int(_mk_num(st.get('ms')))}ms"
    if t == "key":
        return f"按键 {st.get('key') or ''}"
    if t == "long_press":
        return f"长按 ({st.get('x')}, {st.get('y')}) · {int(_mk_num(st.get('duration') or 0))}ms"
    if t == "swipe":
        return f"滑动 ({st.get('x1')},{st.get('y1')}) → ({st.get('x2')},{st.get('y2')}) · {int(_mk_num(st.get('duration') or 0))}ms"
    return f"点击 ({st.get('x')}, {st.get('y')})"

def _mk_parse_payload(row):
    try:
        payload = json.loads(row["payload"])
    except Exception:
        payload = {}
    return payload if isinstance(payload, dict) else {}

def _mk_item_dict(row, viewer_id):
    payload = _mk_parse_payload(row)
    kind = row["kind"]
    if kind == "flow":
        nodes = payload.get("nodes") if isinstance(payload.get("nodes"), list) else []
        preview = [_mk_flow_node_brief(n) for n in nodes]
        node_count, step_count = len(nodes), 0
    else:
        steps = payload.get("steps") if isinstance(payload.get("steps"), list) else []
        preview = [_mk_record_step_brief(x) for x in steps]
        node_count, step_count = 0, len(steps)
    tags = [t for t in re.split(r"[,，\s]+", row["tags"] or "") if t][:8]
    return {
        "id": row["id"], "kind": kind, "title": row["title"], "description": row["description"] or "",
        "tags": tags, "author": row["author"], "downloads": row["downloads"], "createdAt": row["created_at"],
        "isMine": row["user_id"] == viewer_id,
        "nodeCount": node_count, "stepCount": step_count,
        "preview": preview[:60], "previewTotal": len(preview),
    }

def _mk_sanitize_flow(flow):
    """清洗前端提交的画布对象：只保留必要字段、去掉 _ 私有字段，限制尺寸。"""
    nodes = []
    for n in (flow.get("nodes") or []):
        if not isinstance(n, dict):
            continue
        nn = {k: v for k, v in n.items() if not str(k).startswith("_")}
        pos = nn.get("position")
        if isinstance(pos, dict):
            nn["position"] = {"x": int(_mk_num(pos.get("x"))), "y": int(_mk_num(pos.get("y")))}
        else:
            nn["position"] = {"x": 0, "y": 0}
        nodes.append(nn)
    edges = []
    for e in (flow.get("edges") or []):
        if not isinstance(e, dict):
            continue
        if not e.get("source") or not e.get("target"):
            continue
        edges.append({"source": str(e.get("source")), "target": str(e.get("target")),
                      "sourceHandle": str(e.get("sourceHandle") or "out")})
    try:
        loops = max(1, min(999, int(flow.get("loops") or 1)))
    except Exception:
        loops = 1
    return {"version": 2, "loops": loops, "nodes": nodes, "edges": edges}

def _mk_record_to_flow(payload):
    """把网页录制步骤转换成可独立运行的流程画布（屏幕物理坐标 → 归一化比例）。"""
    steps = payload.get("steps") if isinstance(payload, dict) else None
    if not isinstance(steps, list) or not steps:
        return None
    screen = payload.get("screen")
    sw = sh = 0.0
    if isinstance(screen, (list, tuple)) and len(screen) >= 2:
        sw, sh = _mk_num(screen[0]), _mk_num(screen[1])
        if sw <= 0 or sh <= 0:
            sw = sh = 0.0
    def nx(v):
        return round(_mk_num(v) / sw, 4) if sw > 0 else round(_mk_num(v), 4)
    def ny(v):
        return round(_mk_num(v) / sh, 4) if sh > 0 else round(_mk_num(v), 4)
    nodes = [{"id": "start", "type": "start", "position": {"x": 0, "y": 0}}]
    edges = []
    prev = "start"
    px, py, idx = 0, 140, 0
    def push(ntype, params):
        nonlocal prev, px, py, idx
        nid = f"rec{idx}"
        idx += 1
        nodes.append({"id": nid, "type": ntype, "position": {"x": px, "y": py}, **params})
        edges.append({"source": prev, "target": nid, "sourceHandle": "out"})
        prev = nid
        py += 110
        if idx % 5 == 0:
            py, px = 140, px + 260
    for st in steps:
        if not isinstance(st, dict):
            continue
        t = st.get("type")
        if t == "wait":
            ms = int(_mk_num(st.get("ms")))
            if ms >= 200:
                push("delay", {"ms": min(ms, 60000)})
        elif t == "tap":
            push("tap", {"x": nx(st.get("x")), "y": ny(st.get("y")), "point": "", "area": "",
                         "times": 1, "intervalMs": 300, "jitter": 0})
        elif t == "long_press":
            dur = min(max(int(_mk_num(st.get("duration") or 800)), 100), 60000)
            push("long_press", {"x": nx(st.get("x")), "y": ny(st.get("y")), "point": "", "area": "",
                                "duration": dur, "jitter": 0})
        elif t == "swipe":
            dur = min(max(int(_mk_num(st.get("duration") or 400)), 50), 10000)
            push("swipe", {"x": nx(st.get("x1")), "y": ny(st.get("y1")), "endX": nx(st.get("x2")),
                           "endY": ny(st.get("y2")), "duration": dur,
                           "point": "", "area": "", "endPoint": "", "endArea": ""})
        elif t == "key":
            push("key", {"key": str(st.get("key") or "back")})
    if len(nodes) <= 1:
        return None
    return {"version": 2, "loops": 1, "nodes": nodes, "edges": edges}

async def api_market_list(request: web.Request):
    user = require_user(request)
    q = str(request.query.get("q") or "").strip().lower()
    kind = str(request.query.get("type") or "all").strip()
    sort = str(request.query.get("sort") or "latest").strip()
    mine = str(request.query.get("mine") or "") in ("1", "true")
    conn = db()
    rows = conn.execute("SELECT * FROM market_items ORDER BY id DESC LIMIT 500").fetchall()
    conn.close()
    items = []
    for r in rows:
        if mine and r["user_id"] != user["id"]:
            continue
        if kind in ("flow", "record") and r["kind"] != kind:
            continue
        d = _mk_item_dict(r, user["id"])
        if q:
            hay = " ".join([d["title"], d["description"], d["author"], " ".join(d["tags"])]).lower()
            if q not in hay:
                continue
        items.append(d)
    if sort == "downloads":
        items.sort(key=lambda x: (-x["downloads"], -x["createdAt"]))
    else:
        items.sort(key=lambda x: -x["createdAt"])
    return json_ok({"items": items})

async def api_market_item(request: web.Request):
    user = require_user(request)
    item_id = int(request.match_info["item_id"])
    conn = db()
    row = conn.execute("SELECT * FROM market_items WHERE id=?", (item_id,)).fetchone()
    conn.close()
    if row is None:
        return json_err("脚本不存在", 404)
    return json_ok({"item": _mk_item_dict(row, user["id"])})

async def api_market_publish(request: web.Request):
    user = require_user(request)
    body = await request.json()
    kind = str(body.get("kind") or "").strip()
    title = str(body.get("title") or "").strip()
    desc = str(body.get("description") or "").strip()
    tags_raw = body.get("tags")
    payload = body.get("payload")
    if kind not in ("flow", "record"):
        return json_err("类型必须是 flow 或 record")
    if not title:
        return json_err("标题不能为空")
    if len(title) > 60:
        return json_err("标题最多 60 个字")
    if len(desc) > 500:
        return json_err("简介最多 500 个字")
    if not isinstance(payload, dict):
        return json_err("脚本内容格式不正确")
    if isinstance(tags_raw, list):
        tag_items = [str(t) for t in tags_raw]
    else:
        tag_items = re.split(r"[,，\s]+", str(tags_raw or ""))
    tags = []
    for t in tag_items:
        t = t.strip().lstrip("#")[:16]
        if t and t not in tags:
            tags.append(t)
    tags = tags[:5]
    if kind == "flow":
        if not isinstance(payload.get("nodes"), list) or not isinstance(payload.get("edges"), list):
            return json_err("流程数据格式不合法（需要 v2 画布对象）")
        if len(payload["nodes"]) > 300 or len(payload["edges"]) > 600:
            return json_err("流程节点过多（最多 300 个节点、600 条连线）")
        clean_payload = _mk_sanitize_flow(payload)
        if not clean_payload["nodes"]:
            return json_err("流程没有任何节点，无法开源")
    else:
        steps = payload.get("steps")
        if not isinstance(steps, list) or not steps:
            return json_err("录制没有任何步骤，无法开源")
        if len(steps) > 2000:
            return json_err("录制步骤过多（最多 2000 步）")
        clean_steps = []
        for st in steps:
            if not isinstance(st, dict):
                continue
            t = str(st.get("type") or "")
            if t not in ("wait", "tap", "long_press", "swipe", "key"):
                continue
            item = {"type": t}
            for k in ("x", "y", "ms", "duration", "x1", "y1", "x2", "y2", "key"):
                if k in st:
                    item[k] = st[k]
            clean_steps.append(item)
        if not clean_steps:
            return json_err("录制里没有可开源的步骤")
        screen = payload.get("screen")
        scr = None
        if isinstance(screen, (list, tuple)) and len(screen) >= 2:
            sw, sh = int(_mk_num(screen[0])), int(_mk_num(screen[1]))
            if sw > 0 and sh > 0:
                scr = [sw, sh]
        clean_payload = {"screen": scr, "steps": clean_steps}
    payload_text = json.dumps(clean_payload, ensure_ascii=False)
    if len(payload_text) > 200_000:
        return json_err("脚本数据过大（最多 200KB）")
    now = time.time()
    conn = db()
    cur = conn.execute("INSERT INTO market_items(user_id, author, kind, title, description, tags, payload, downloads, created_at)"
                       " VALUES(?,?,?,?,?,?,?,0,?)",
                       (user["id"], user["username"], kind, title, desc, ",".join(tags), payload_text, now))
    item_id = cur.lastrowid
    conn.commit()
    row = conn.execute("SELECT * FROM market_items WHERE id=?", (item_id,)).fetchone()
    conn.close()
    log_op(user["id"], "", "market:publish", f"开源{kind}「{title}」到脚本市场")
    return json_ok({"item": _mk_item_dict(row, user["id"])}, message="已开源到脚本市场")

async def api_market_download(request: web.Request):
    user = require_user(request)
    item_id = int(request.match_info["item_id"])
    conn = db()
    row = conn.execute("SELECT * FROM market_items WHERE id=?", (item_id,)).fetchone()
    if row is None:
        conn.close()
        return json_err("脚本不存在", 404)
    try:
        payload = json.loads(row["payload"])
    except Exception:
        conn.close()
        return json_err("脚本数据损坏", 500)
    if row["kind"] == "flow":
        if not isinstance(payload, dict) or not isinstance(payload.get("nodes"), list) or not isinstance(payload.get("edges"), list):
            conn.close()
            return json_err("脚本数据损坏", 500)
        flow = payload
    else:
        flow = _mk_record_to_flow(payload)
        if flow is None:
            conn.close()
            return json_err("该录制没有可转换的步骤", 400)
    base = (row["title"] or "市场脚本").strip()[:40]
    existing = {r["name"] for r in conn.execute("SELECT name FROM flows WHERE user_id=?", (user["id"],)).fetchall()}
    name = base
    if name in existing:
        i = 2
        while f"{base}（{i}）" in existing:
            i += 1
        name = f"{base}（{i}）"
    cur = conn.execute("INSERT INTO flows(user_id, name, flow, updated_at) VALUES(?,?,?,?)",
                       (user["id"], name, json.dumps(flow, ensure_ascii=False), time.time()))
    flow_id = cur.lastrowid
    conn.execute("UPDATE market_items SET downloads=downloads+1 WHERE id=?", (item_id,))
    conn.commit()
    conn.close()
    log_op(user["id"], "", f"market:download:{item_id}", f"下载市场脚本「{row['title']}」→ 流程「{name}」")
    return json_ok({"flowId": flow_id, "flowName": name, "kind": row["kind"]}, message=f"已下载到我的流程「{name}」")

async def api_market_delete(request: web.Request):
    user = require_user(request)
    item_id = int(request.match_info["item_id"])
    conn = db()
    cur = conn.execute("DELETE FROM market_items WHERE id=? AND user_id=?", (item_id, user["id"]))
    conn.commit()
    conn.close()
    return json_ok(message="已下架") if cur.rowcount else json_err("脚本不存在或无权下架", 404)


# ---------------------------------------------------------------- 网页端设置（每个用户的大模型配置）

def _mask_key(key: str) -> str:
    if not key:
        return ""
    if len(key) <= 10:
        return key[:2] + "…" + key[-2:]
    return key[:6] + "…" + key[-4:]

async def api_settings_llm_get(request: web.Request):
    user = require_user(request)
    cfg = _llm_config(user["id"])
    return json_ok({"baseUrl": cfg["baseUrl"], "model": cfg["model"],
                    "hasKey": bool(cfg["apiKey"]), "keyMasked": _mask_key(cfg["apiKey"]),
                    "source": cfg["source"]})

async def api_settings_llm_save(request: web.Request):
    user = require_user(request)
    body = await request.json()
    base = str(body.get("baseUrl") or "").strip().rstrip("/")
    model = str(body.get("model") or "").strip()
    key = str(body.get("apiKey") or "").strip()
    clear_key = bool(body.get("clearKey"))
    if base and not base.startswith(("http://", "https://")):
        return json_err("接口地址必须以 http:// 或 https:// 开头")
    if not base and not model and not key and not clear_key:
        return json_err("没有需要保存的内容")
    conn = db()
    row = conn.execute("SELECT data FROM user_data WHERE user_id=? AND kind='llm' AND scope='' AND name='__config__'",
                       (user["id"],)).fetchone()
    saved = {}
    if row:
        try:
            saved = json.loads(row["data"])
        except Exception:
            saved = {}
    if base:
        saved["baseUrl"] = base
    if model:
        saved["model"] = model
    if key:
        saved["apiKey"] = key
    if clear_key:
        saved.pop("apiKey", None)
    conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)"
                 " ON CONFLICT(user_id, kind, scope, name) DO UPDATE SET data=excluded.data, updated_at=excluded.updated_at",
                 (user["id"], "llm", "", "__config__", json.dumps(saved, ensure_ascii=False), time.time()))
    conn.commit()
    conn.close()
    log_op(user["id"], "", "settings:llm",
           f"更新大模型配置（模型={saved.get('model') or '默认'}，Key={'已设置' if saved.get('apiKey') else '未设置'}）")
    return json_ok(message="大模型配置已保存")

async def api_settings_llm_test(request: web.Request):
    """测试连接：优先用表单里正在填写的值，留空则用已保存/默认配置。"""
    user = require_user(request)
    body = await request.json()
    cfg = _llm_config(user["id"])
    base = str(body.get("baseUrl") or "").strip().rstrip("/") or cfg["baseUrl"]
    model = str(body.get("model") or "").strip() or cfg["model"]
    key = str(body.get("apiKey") or "").strip() or cfg["apiKey"]
    if not base.startswith(("http://", "https://")):
        return json_ok({"success": False, "message": "接口地址必须以 http:// 或 https:// 开头"})
    if not key:
        return json_ok({"success": False, "message": "未填写 API Key"})
    req = {"model": model, "messages": [{"role": "user", "content": "请只回复两个字母：OK"}]}
    try:
        async with request.app["client"].post(f"{base}/chat/completions", json=req,
                headers={"Authorization": f"Bearer {key}"},
                timeout=ClientTimeout(total=30)) as resp:
            data = await resp.json(content_type=None)
    except Exception as e:
        return json_ok({"success": False, "message": f"连接失败：{e}"})
    if resp.status != 200:
        # 优先提取可读的错误说明（如 401 AuthenticationError: The API key format is incorrect）
        brief = ""
        if isinstance(data, dict):
            err = data.get("error")
            if isinstance(err, dict):
                brief = str(err.get("message") or err.get("code") or "")
            elif err:
                brief = str(err)
            brief = brief or str(data.get("message") or "")
        return json_ok({"success": False, "message": f"接口返回 {resp.status}：{(brief or str(data))[:180]}"})
    try:
        answer = str(data["choices"][0]["message"]["content"]).strip()
    except Exception:
        return json_ok({"success": False, "message": f"响应格式异常：{str(data)[:150]}"})
    return json_ok({"success": True, "message": f"连接成功，模型 {model} 回复：{answer[:60]}"})

async def api_ai_region_test(request: web.Request):
    """大模型理解节点测试：即时截屏 → 裁剪所选区域 → 发给大模型，返回回答与裁剪图预览。"""
    user = require_user(request)
    body = await request.json()
    dev = _owned_device(user, int(body.get("deviceId", 0)))
    area_name = str(body.get("area") or "").strip()
    prompt = str(body.get("prompt") or "").strip()
    if not area_name:
        return json_err("请先选择识别区域")
    if not prompt:
        return json_err("请先填写提示词")
    conn = db()
    row = conn.execute("SELECT data FROM user_data WHERE user_id=? AND kind='area' AND scope=? AND name=?",
                       (user["id"], dev["device_id"], area_name)).fetchone()
    conn.close()
    if row is None:
        return json_err(f"区域「{area_name}」不存在（当前设备的区域库）")
    try:
        a = json.loads(row["data"])
    except Exception:
        return json_err(f"区域「{area_name}」数据损坏")
    ax, ay, aw, ah = _norm(a, "x"), _norm(a, "y"), _norm(a, "w"), _norm(a, "h")
    if aw <= 0 or ah <= 0:
        return json_err(f"区域「{area_name}」尺寸无效")
    try:
        shot, _ = await fetch_screen(request.app["client"], dev["device_id"], dev["mcp_token"],
                                     quality=85, max_width=1080)
    except Exception as e:
        return json_ok({"success": False, "message": f"取截图失败：{e}"})
    crop = _crop_jpeg(shot["bytes"], ax, ay, aw, ah)
    import base64 as _b64
    crop_b64 = _b64.b64encode(crop).decode()
    cfg = _llm_config(user["id"])
    ok, answer = await llm_vision_judge(request.app["client"], prompt, crop_b64,
                                        cfg=cfg, require_yes_no=False)
    log_op(user["id"], dev["device_id"], "ai_region:test",
           f"区域「{area_name}」{prompt[:60]} → {answer[:120]}", ok=ok)
    if not ok:
        return json_ok({"success": False, "message": answer})
    return json_ok({"success": True, "answer": answer, "model": cfg["model"],
                    "image": f"data:image/jpeg;base64,{crop_b64}",
                    "cropSize": None})

# ---------------------------------------------------------------- 模板图库 / 执行记录 / 截图存档

async def api_templates(request: web.Request):
    user = require_user(request)
    scope = request.query.get("device", "")
    conn = db()
    rows = conn.execute("SELECT name, data, updated_at FROM user_data WHERE user_id=? AND kind='tpl' AND scope=?"
                        " ORDER BY updated_at DESC", (user["id"], scope)).fetchall()
    conn.close()
    tpls = []
    for r in rows:
        try:
            d = json.loads(r["data"])
        except Exception:
            continue
        tpls.append({"name": r["name"], "image": d.get("image") or "",
                     "w": d.get("w"), "h": d.get("h"), "updatedAt": r["updated_at"]})
    return json_ok({"templates": tpls})

async def api_template_save(request: web.Request):
    user = require_user(request)
    body = await request.json()
    scope = str(body.get("device") or "").strip()
    name = str(body.get("name") or "").strip()
    img = str(body.get("image") or "").strip()
    if not scope:
        return json_err("缺少设备标识")
    if not name:
        return json_err("缺少模板名称")
    if img.startswith("data:"):
        img = img.split(",", 1)[1] if "," in img else ""
    if not img:
        return json_err("模板图像数据为空")
    try:
        import io
        from PIL import Image
        raw = base64.b64decode(img)
        im = Image.open(io.BytesIO(raw))
        w, h = im.size
        if w < 8 or h < 8:
            return json_err("模板图太小（至少 8×8 像素），框选大一点")
        im = im.convert("RGB")
        im.save(buf := io.BytesIO(), format="JPEG", quality=92)
        raw = buf.getvalue()
    except Exception as e:
        return json_err(f"模板图像无效：{e}")
    conn = db()
    conn.execute("INSERT INTO user_data(user_id, kind, scope, name, data, updated_at) VALUES(?,?,?,?,?,?)"
                 " ON CONFLICT(user_id, kind, scope, name) DO UPDATE SET data=excluded.data, updated_at=excluded.updated_at",
                 (user["id"], "tpl", scope, name,
                  json.dumps({"image": base64.b64encode(raw).decode(), "w": w, "h": h}, ensure_ascii=False),
                  time.time()))
    conn.commit()
    conn.close()
    log_op(user["id"], scope, "template:save", f"模板「{name}」{w}×{h}")
    return json_ok(message=f"模板「{name}」已保存（{w}×{h}）")

async def api_template_delete(request: web.Request):
    user = require_user(request)
    name = request.match_info["tpl_name"]
    scope = request.query.get("device", "")
    conn = db()
    cur = conn.execute("DELETE FROM user_data WHERE user_id=? AND kind='tpl' AND scope=? AND name=?",
                       (user["id"], scope, name))
    conn.commit()
    conn.close()
    return json_ok() if cur.rowcount else json_err("模板不存在", 404)

async def api_history(request: web.Request):
    """执行记录：流程运行通知（op_logs 里的 flow:*）+ 定时任务运行历史"""
    user = require_user(request)
    conn = db()
    frows = conn.execute("SELECT action, device_id, detail, ok, ts FROM op_logs"
                         " WHERE user_id=? AND action LIKE 'flow:%' ORDER BY ts DESC LIMIT 80",
                         (user["id"],)).fetchall()
    trows = conn.execute("SELECT t.name AS task_name, r.started, r.finished, r.status, r.detail"
                         " FROM task_runs r JOIN tasks t ON t.id=r.task_id"
                         " WHERE t.user_id=? ORDER BY r.started DESC LIMIT 80", (user["id"],)).fetchall()
    conn.close()
    return json_ok({
        "flows": [{"action": r["action"], "device": r["device_id"], "detail": r["detail"],
                   "ok": bool(r["ok"]), "ts": r["ts"]} for r in frows],
        "tasks": [{"task": r["task_name"], "started": r["started"], "finished": r["finished"],
                   "status": r["status"], "detail": r["detail"]} for r in trows],
    })

async def api_screens(request: web.Request):
    user = require_user(request)
    base = os.path.join(DATA_DIR, "screenshots", str(user["id"]))
    out = []
    if os.path.isdir(base):
        for d in sorted(os.listdir(base)):
            dp = os.path.join(base, d)
            if not os.path.isdir(dp):
                continue
            for fn in sorted(os.listdir(dp)):
                if not fn.lower().endswith(".jpg"):
                    continue
                fp = os.path.join(dp, fn)
                try:
                    st = os.stat(fp)
                except FileNotFoundError:
                    continue
                out.append({"device": d, "name": fn, "ts": st.st_mtime, "size": st.st_size})
    out.sort(key=lambda x: -x["ts"])
    return json_ok({"screens": out[:300]})

async def api_screen_view(request: web.Request):
    user = require_user(request)
    device = request.query.get("device", "")
    name = request.query.get("name", "")
    import re as _re
    if not _re.fullmatch(r"[A-Za-z0-9_.\-]+", device) or not _re.fullmatch(r"[A-Za-z0-9_.\-]+\.jpg", name):
        return json_err("参数不合法")
    fp = os.path.join(DATA_DIR, "screenshots", str(user["id"]), device, name)
    if not os.path.isfile(fp):
        return json_err("截图不存在", 404)
    with open(fp, "rb") as f:
        return web.Response(body=f.read(), content_type="image/jpeg")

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
    app.router.add_get("/api/devices/{row_id}/control-code", api_control_code_get)
    app.router.add_post("/api/devices/{row_id}/control-code", api_control_code_create)
    app.router.add_delete("/api/devices/{row_id}/control-code", api_control_code_delete)
    app.router.add_delete("/api/devices/{row_id}/shares/{grantee_id}", api_device_share_delete)
    app.router.add_post("/api/control-codes/redeem", api_control_code_redeem)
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
    # 取点工具
    app.router.add_get("/api/points", api_points_get)
    app.router.add_post("/api/points/save", api_points_save)
    app.router.add_get("/api/records", api_records)
    app.router.add_post("/api/records/save", api_record_save)
    app.router.add_delete("/api/records/{device}/{name}", api_record_delete)
    app.router.add_post("/api/records/run", api_record_run)
    # 流程画布
    app.router.add_get("/api/flows", api_flows)
    app.router.add_post("/api/flows", api_flow_save)
    app.router.add_delete("/api/flows/{flow_id}", api_flow_delete)
    app.router.add_post("/api/flows/{flow_id}/run", api_flow_run)
    # 工具库
    app.router.add_get("/api/tools", api_tools)
    app.router.add_post("/api/tools", api_tool_save)
    app.router.add_post("/api/tools/rename", api_tool_rename)
    app.router.add_delete("/api/tools/{name}", api_tool_delete)
    # 脚本市场
    app.router.add_get("/api/market", api_market_list)
    app.router.add_post("/api/market/publish", api_market_publish)
    app.router.add_get("/api/market/{item_id}", api_market_item)
    app.router.add_post("/api/market/{item_id}/download", api_market_download)
    app.router.add_delete("/api/market/{item_id}", api_market_delete)
    # 网页端设置
    app.router.add_get("/api/settings/llm", api_settings_llm_get)
    app.router.add_post("/api/settings/llm", api_settings_llm_save)
    app.router.add_post("/api/settings/llm/test", api_settings_llm_test)
    app.router.add_post("/api/ai-region/test", api_ai_region_test)
    app.router.add_post("/api/ai/flow-edit", api_ai_flow_edit)
    app.router.add_post("/api/ai/flow-edit/stream", api_ai_flow_edit_stream)
    app.router.add_get("/api/logs", api_logs)
    # 模板图库 / 执行记录 / 截图存档
    app.router.add_get("/api/templates", api_templates)
    app.router.add_post("/api/templates/save", api_template_save)
    app.router.add_delete("/api/templates/{tpl_name}", api_template_delete)
    app.router.add_get("/api/history", api_history)
    app.router.add_get("/api/screens", api_screens)
    app.router.add_get("/api/screens/view", api_screen_view)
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
