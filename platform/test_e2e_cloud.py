# -*- coding: utf-8 -*-
"""云端 K40 真机找图端到端测试"""
import base64, io, json, requests

BASE = "https://auto.zlovey.top"
s = requests.Session()
r = s.post(f"{BASE}/api/login", json={"username": "2975138746", "password": "autoshizuku2026"})
assert r.json()["ok"], r.text

# 1. 截当前屏（1080 宽）
r = s.get(f"{BASE}/api/devices/2/screen?q=85&w=1080")
shot = r.content
open("k40_screen.jpg", "wb").write(shot)
from PIL import Image
img = Image.open(io.BytesIO(shot))
W, H = img.size
print(f"[1] 截图 {W}x{H}")

# 2. 裁一块模板：取屏幕中上部一块 140x120 区域（有内容的地方）
cx, cy = W // 2, H // 5
tpl = img.crop((cx - 70, cy - 60, cx + 70, cy + 60))
tb = io.BytesIO(); tpl.save(tb, format="JPEG", quality=92)
tpl_b64 = base64.b64encode(tb.getvalue()).decode()
exp_x, exp_y = cx, cy   # 期望点击中心（相对 1080 宽截图）
print(f"[2] 模板裁自 ({cx},{cy})，期望点击中心 ({exp_x},{exp_y})")

# 3. 上传模板
r = s.post(f"{BASE}/api/templates/save", json={"device": "k40", "name": "e2e目标", "image": "data:image/jpeg;base64," + tpl_b64})
print("[3] 模板上传:", r.json().get("message") or r.json())
assert r.json().get("ok")

# 4. 建测试流程
flow = {"version": 2, "loops": 1, "nodes": [
    {"id": "start", "type": "start", "position": {"x": 0, "y": 0}},
    {"id": "f", "type": "find_tap", "tpl": "e2e目标", "threshold": 0.8, "retryTimes": 2,
     "intervalMs": 1500, "jitter": 0, "position": {"x": 100, "y": 0}},
    {"id": "sc", "type": "screenshot", "position": {"x": 200, "y": 0}},
], "edges": [
    {"source": "start", "target": "f", "sourceHandle": "out"},
    {"source": "f", "target": "sc", "sourceHandle": "found"},
]}
r = s.post(f"{BASE}/api/flows", json={"name": "__e2e_find_tap__", "flow": flow})
fid = r.json()["id"]
print(f"[4] 流程 #{fid} 已创建")

# 5. 运行
r = s.post(f"{BASE}/api/flows/{fid}/run", json={"deviceId": 2}, timeout=180)
res = r.json()
print("[5] 运行结果:")
for line in res["log"]:
    print("   ", line)

ok = res["success"] and any("找图" in x and "命中" in x for x in res["log"])
# 校验点击坐标：日志里 (x, y) 应约等于期望中心（设备物理分辨率 1080x2400 → x 一致；y 需按比例换算）
tap_line = next((x for x in res["log"] if "点击 (" in x), "")
import re
m = re.search(r"点击 \((\d+), (\d+)\)", tap_line)
if m:
    tx, ty = int(m.group(1)), int(m.group(2))
    exp_dev_x, exp_dev_y = exp_x, round(exp_y * 2400 / H)
    print(f"[6] 点击坐标 ({tx},{ty})，期望 ≈({exp_dev_x},{exp_dev_y})，偏差 dx={abs(tx-exp_dev_x)} dy={abs(ty-exp_dev_y)}")
    ok = ok and abs(tx - exp_dev_x) < 30 and abs(ty - exp_dev_y) < 30

# 6. 清理
s.delete(f"{BASE}/api/flows/{fid}")
s.delete(f"{BASE}/api/templates/e2e%E7%9B%AE%E6%A0%87?device=k40")
print("[6] 已清理测试流程与模板")
print("\n=== 端到端", "PASS ✅" if ok else "FAIL ❌", "===")
