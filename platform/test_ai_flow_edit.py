# -*- coding: utf-8 -*-
"""AI 画布编排端点测试：真实调用用户 LLM 配置，验证自然语言 → 节点操作序列。"""
import asyncio, json, sys, types
sys.path.insert(0, ".")
import server

class FakeReq:
    def __init__(self, body):
        self._b = body
        self.app = {"client": SESSION}
    async def json(self): return self._b

async def main():
    global SESSION
    import aiohttp
    SESSION = aiohttp.ClientSession()
    server.require_user = lambda req: {"id": 1, "username": "tester"}

    # ---- 用例 1：空画布加「点击 → 等3秒 → 上滑」 ----
    req = FakeReq({"prompt": "帮我加一个点击屏幕中间，然后等待3秒，再向上滑动一下",
                   "graph": {"nodes": [], "edges": []}})
    resp = await server.api_ai_flow_edit(req)
    body = json.loads(resp.body)
    assert body.get("ok"), body
    ops, note = body["ops"], body.get("note", "")
    adds = [o for o in ops if o["op"] == "add"]
    conns = [o for o in ops if o["op"] == "connect"]
    types_added = [o["type"] for o in adds]
    assert "tap" in types_added and "delay" in types_added and "swipe" in types_added, types_added
    # delay 应为 3000ms 左右
    delay_op = next(o for o in adds if o["type"] == "delay")
    ms = int(delay_op.get("params", {}).get("ms") or 0)
    assert 2000 <= ms <= 5000, f"delay ms 异常: {ms}"
    # 链式连线：start → tap → delay → swipe
    def resolve(ref, idmap):
        return "start" if ref == "start" else idmap.get(ref, ref)
    idmap = {o["tempId"]: f"real:{o['tempId']}" for o in adds if o.get("tempId")}
    chain = {(resolve(c.get("from"), idmap), resolve(c.get("to"), idmap)): c.get("handle", "out") for c in conns}
    assert ("start", "real:" + next(o["tempId"] for o in adds if o["type"] == "tap")) in chain or \
           any(f == "start" for f, t in chain), chain
    taps = [o for o in adds if o["type"] == "tap"]
    swipe = next(o for o in adds if o["type"] == "swipe")
    assert (swipe.get("params", {}).get("endY") or 0) < (swipe.get("params", {}).get("y") or 1), "上滑应 endY < y"
    print(f"[1] 点击→等3秒→上滑 PASS  ({len(adds)} 节点/{len(conns)} 连线)  note: {note}")

    # ---- 用例 2：已有画布上追加节点并改参数 ----
    req = FakeReq({"prompt": "在滑动后面再加一个打开应用节点的后面加一个截图，另外把等待改成10秒",
                   "graph": {"nodes": [
                       {"id": "start", "type": "start", "brief": ""},
                       {"id": "n1", "type": "tap", "name": "", "brief": "点击·(540, 1200)"},
                       {"id": "n2", "type": "delay", "name": "", "brief": "延时 3000ms"},
                       {"id": "n3", "type": "swipe", "name": "", "brief": "滑动"}],
                       "edges": [{"source": "start", "target": "n1"},
                                 {"source": "n1", "target": "n2"},
                                 {"source": "n2", "target": "n3"}]}})
    resp = await server.api_ai_flow_edit(req)
    body = json.loads(resp.body)
    assert body.get("ok"), body
    adds = [o for o in body["ops"] if o["op"] == "add"]
    sets = [o for o in body["ops"] if o["op"] == "set"]
    assert any(o["type"] == "screenshot" for o in adds), adds
    # set 应该针对 n2（delay 节点）改 ms
    assert sets and all(int((o.get("params") or {}).get("ms") or 0) == 10000 for o in sets if "ms" in (o.get("params") or {})), sets
    assert any(o.get("id") == "n2" for o in sets), sets
    print(f"[2] 追加节点+改已有参数 PASS  ({len(adds)} 新增/{len(sets)} 修改)  note: {body.get('note','')}")

    # ---- 用例 3：循环 + 条件语义（部落冲突式指令） ----
    req = FakeReq({"prompt": "加一个循环10次的循环节点，循环体里先点击屏幕中间再等2秒，循环体最后连回循环节点",
                   "graph": {"nodes": [], "edges": []}})
    resp = await server.api_ai_flow_edit(req)
    body = json.loads(resp.body)
    assert body.get("ok"), body
    adds = [o for o in body["ops"] if o["op"] == "add"]
    conns = [o for o in body["ops"] if o["op"] == "connect"]
    loop = next((o for o in adds if o["type"] == "loop"), None)
    assert loop and int(loop.get("params", {}).get("times") or 0) == 10, adds
    back = [c for c in conns if c.get("handle") == "loop"]
    assert back, f"缺回连(loop 出口)连线: {conns}"
    print(f"[3] 循环+回连 PASS  note: {body.get('note','')}")

    await SESSION.close()
    print(f"\nAI 编排测试全部通过")

asyncio.run(main())
