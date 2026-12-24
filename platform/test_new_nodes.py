# -*- coding: utf-8 -*-
"""引擎集成测试：找图/等画面/变量/条件/终止/重试/失败继续 + 模板匹配 + API"""
import asyncio, base64, io, json, sys, types
sys.path.insert(0, ".")

import server
from PIL import Image

# ---------- 合成截图：1080x2400 带噪声蓝背景 + (200,300)~(320,400) 红色补丁 ----------
import random as _r
img = Image.new("RGB", (1080, 2400), (30, 60, 160))
for x in range(0, 1080, 2):
    for y in range(0, 2400, 2):
        j = _r.randint(-14, 14)
        img.putpixel((x, y), (max(0, min(255, 30 + j)), max(0, min(255, 60 + j)), max(0, min(255, 160 + j))))
for x in range(200, 320):
    for y in range(300, 400):
        img.putpixel((x, y), (220, 40, 40))
buf = io.BytesIO(); img.save(buf, format="JPEG", quality=90)
SCREEN_JPEG = buf.getvalue()

# 模板 = 红色补丁裁剪
tpl = img.crop((200, 300, 320, 400))
tb = io.BytesIO(); tpl.save(tb, format="JPEG", quality=92)
TPL_BYTES = tb.getvalue()

# 无补丁的带噪声纯背景屏（用于超时测试）
bg = Image.new("RGB", (1080, 2400), (30, 60, 160))
for x in range(0, 1080, 2):
    for y in range(0, 2400, 2):
        j = _r.randint(-14, 14)
        bg.putpixel((x, y), (max(0, min(255, 30 + j)), max(0, min(255, 60 + j)), max(0, min(255, 160 + j))))
buf2 = io.BytesIO(); bg.save(buf2, format="JPEG", quality=90)
BG_JPEG = buf2.getvalue()

# ---------- mock ----------
captured_taps = []
call_log = []

async def fake_mcp_call(session, device_id, mcp_token, tool, args, timeout=30):
    call_log.append((tool, args))
    if tool == "device_info":
        return [{"type": "text", "text": "Physical size: 1080x2400"}]
    if tool == "tap":
        captured_taps.append((args["x"], args["y"]))
    return [{"type": "text", "text": "ok"}]

screen_mode = {"val": "patch"}

async def fake_fetch_screen(session, device_id, mcp_token, quality=60, max_width=480):
    frame = {"bytes": SCREEN_JPEG if screen_mode["val"] == "patch" else BG_JPEG,
             "mime": "image/jpeg", "ts": 0}
    return frame, False

server.mcp_call = fake_mcp_call
server.fetch_screen = fake_fetch_screen

DEV = {"user_id": 1, "device_id": "testdev", "mcp_token": "t"}
CLIENT = None

async def run_flow(nodes, edges):
    flow = {"version": 2, "loops": 1, "nodes": nodes, "edges": edges}
    return await server.run_flow_graph(CLIENT, DEV, flow, llm_cfg={"baseUrl": "http://x", "model": "m", "apiKey": "k"})

def n(id_, type_, **kw):
    d = {"id": id_, "type": type_, "position": {"x": 0, "y": 0}}
    d.update(kw); return d

async def main():
    ok_count = 0
    # 0. 播种模板数据（引擎从 DB 读 kind='tpl'）
    tpl_b64 = base64.b64encode(TPL_BYTES).decode()
    conn = server.db()
    conn.execute("INSERT OR REPLACE INTO user_data(user_id, kind, scope, name, data, updated_at)"
                 " VALUES(?,?,?,?,?,?)",
                 (1, "tpl", "testdev", "红按钮",
                  json.dumps({"image": tpl_b64, "w": 120, "h": 100}), 0))
    conn.commit(); conn.close()

    # 1. 模板匹配单测
    r = server._match_template(SCREEN_JPEG, TPL_BYTES, 0.8)
    assert r is not None, "模板匹配失败（应命中）"
    cx, cy, score = r
    exp_cx, exp_cy = 260 / 1080, 350 / 2400
    assert abs(cx - exp_cx) < 0.02 and abs(cy - exp_cy) < 0.02, f"匹配中心偏差过大 {cx},{cy} vs {exp_cx},{exp_cy}"
    assert score > 0.9, f"相似度过低 {score}"
    r2 = server._match_template(BG_JPEG, TPL_BYTES, 0.8)
    assert r2 is None, "纯背景不应命中"
    print(f"[1] 模板匹配 PASS（score={score:.3f} 中心归一化 ({cx:.4f},{cy:.4f})）")
    ok_count += 1

    # 2. find_tap 命中 → 点击模板中心
    captured_taps.clear()
    ok, log = await run_flow(
        [n("a", "start"), n("b", "find_tap", tpl="红按钮", threshold=0.8)],
        [{"source": "a", "target": "b", "sourceHandle": "out"}])
    assert ok and any("找图" in s and "命中" in s for s in log), log
    assert captured_taps and abs(captured_taps[0][0] - 260) < 25 and abs(captured_taps[0][1] - 350) < 25, captured_taps
    print(f"[2] find_tap 命中点击 PASS（点击 {captured_taps[0]}）")
    ok_count += 1

    # 3. find_tap 未命中 → missed 出口
    screen_mode["val"] = "bg"
    ok, log = await run_flow(
        [n("a", "start"), n("b", "find_tap", tpl="红按钮"), n("c", "screenshot")],
        [{"source": "a", "target": "b", "sourceHandle": "out"},
         {"source": "b", "target": "c", "sourceHandle": "missed"}])
    assert ok and any("未命中" in s or "未找到" in s for s in log), log
    assert any("截图已保存" in s for s in log), "missed 出口应走到 screenshot"
    print("[3] find_tap 未命中走 missed PASS")
    ok_count += 1

    # 4. wait_image 出现
    screen_mode["val"] = "patch"
    ok, log = await run_flow(
        [n("a", "start"), n("b", "wait_image", tpl="红按钮", timeoutSec=5, intervalMs=400)],
        [{"source": "a", "target": "b", "sourceHandle": "out"}])
    assert ok and any("出现" in s and "走" in s for s in log), log
    print("[4] wait_image 出现 PASS")
    ok_count += 1

    # 5. wait_image 超时
    screen_mode["val"] = "bg"
    ok, log = await run_flow(
        [n("a", "start"), n("b", "wait_image", tpl="红按钮", timeoutSec=3, intervalMs=500)],
        [{"source": "a", "target": "b", "sourceHandle": "out"}])
    assert ok and any("未出现" in s for s in log), log
    print("[5] wait_image 超时 PASS")
    ok_count += 1

    # 6. var 累加 + if_var 条件 + stop 终止
    ok, log = await run_flow(
        [n("a", "start"), n("b", "var", name="局数", mode="set", value=1),
         n("c", "var", name="局数", mode="add", value=2),
         n("d", "if_var", name="局数", op="eq", value=3),
         n("e", "stop", message="打满收工")],
        [{"source": "a", "target": "b", "sourceHandle": "out"},
         {"source": "b", "target": "c", "sourceHandle": "out"},
         {"source": "c", "target": "d", "sourceHandle": "out"},
         {"source": "d", "target": "e", "sourceHandle": "yes"}])
    assert ok and any("终止" in s and "打满收工" in s for s in log), log
    assert any("设为 1" in s for s in log) and any("累加" in s for s in log), log
    print("[6] var/if_var/stop PASS")
    ok_count += 1

    # 7. 通用失败重试：第一次 tap 抛错，第二次成功
    state = {"fail_first": True}
    async def flaky_mcp_call(session, device_id, mcp_token, tool, args, timeout=30):
        if tool == "device_info":
            return [{"type": "text", "text": "Physical size: 1080x2400"}]
        if tool == "tap" and state["fail_first"]:
            state["fail_first"] = False
            raise RuntimeError("device offline moment")
        return [{"type": "text", "text": "ok"}]
    server.mcp_call = flaky_mcp_call
    ok, log = await run_flow(
        [n("a", "start"), n("b", "tap", x=0.5, y=0.5, retries=2, failAction="stop")],
        [{"source": "a", "target": "b", "sourceHandle": "out"}])
    assert ok and any("重试 1/2" in s for s in log), log
    print("[7] 失败重试 PASS")
    ok_count += 1

    # 8. failAction=continue：错误节点跳过继续
    ok, log = await run_flow(
        [n("a", "start"), n("b", "open_app", retries=0, failAction="continue"), n("c", "screenshot")],
        [{"source": "a", "target": "b", "sourceHandle": "out"},
         {"source": "b", "target": "c", "sourceHandle": "out"}])
    assert ok and any("跳过，继续" in s or "跳过" in s for s in log) and any("截图已保存" in s for s in log), log
    print("[8] failAction=continue PASS")
    ok_count += 1

    server.mcp_call = fake_mcp_call

    # 9. 模板 API：保存/查询/删除（直接调用函数，mock request）
    class FakeReq:
        def __init__(self, body, q=None, match=None): self._b = body; self._q = q or {}; self._m = match or {}
        async def json(self): return self._b
        @property
        def query(self): return self._q
        @property
        def match_info(self): return self._m
    class FakeUser(dict):
        pass
    user = {"id": 1, "username": "tester"}
    server.require_user = lambda req: user
    img_b64 = base64.b64encode(TPL_BYTES).decode()
    resp = await server.api_template_save(FakeReq({"device": "testdev", "name": "红按钮", "image": "data:image/jpeg;base64," + img_b64}))
    body = json.loads(resp.body)
    assert body.get("ok"), body
    resp = await server.api_templates(FakeReq(None, q={"device": "testdev"}))
    tpls = json.loads(resp.body)["templates"]
    assert len(tpls) == 1 and tpls[0]["name"] == "红按钮" and tpls[0]["w"] == 120, tpls
    resp = await server.api_template_delete(FakeReq(None, q={"device": "testdev"}, match={"tpl_name": "红按钮"}))
    assert json.loads(resp.body).get("ok")
    print("[9] 模板 API 保存/查询/删除 PASS")
    ok_count += 1

    # 10. history / screens API
    server.log_op(1, "testdev", "flow:测试流程", "；".join(["x" * 10]), ok=True)
    resp = await server.api_history(FakeReq(None))
    hb = json.loads(resp.body)
    assert any(f["action"] == "flow:测试流程" for f in hb["flows"])
    resp = await server.api_screens(FakeReq(None))
    sb = json.loads(resp.body)
    assert isinstance(sb["screens"], list)
    print(f"[10] history/screens API PASS（截图 {len(sb['screens'])} 张）")
    ok_count += 1

    print(f"\n=== 全部 {ok_count}/10 项测试通过 ===")

asyncio.run(main())
