# -*- coding: utf-8 -*-
"""保存技能 v3 并完整重放测试"""
import json, time, urllib.request

URL = "http://127.0.0.1:18765/mcp"
HDR = {"Authorization": "Bearer 36178a2229ebb721", "Content-Type": "application/json"}

def call(name, args, timeout=180):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                       "params": {"name": name, "arguments": args}}).encode("utf-8")
    req = urllib.request.Request(URL, data=body, headers=HDR)
    resp = json.load(urllib.request.urlopen(req, timeout=timeout))
    c = resp["result"]["content"][0]
    return c.get("text", "(image)")

skill = {
    "skill_id": "douyin.search_profile",
    "app_package": "com.ss.android.ugc.aweme",
    "intent_desc": "抖音搜索指定用户并进入其主页（v3：设备端跑到用户列表，最后一跳y由云端视觉识别传入）",
    "params": ["keyword", "user_row_y"],
    "steps": [
        {"id": "s1", "type": "launch_app",
         "args": {"package": "com.ss.android.ugc.aweme", "wait_ms": 4000}},
        {"id": "s2", "type": "wait_until",
         "args": {"condition": {"visible_text_contains": "点赞"}, "timeout_ms": 12000}},
        {"id": "s3", "type": "click_node",
         "selector": {"content_description": "搜索", "index": 0}},
        {"id": "s4", "type": "input_text",
         "args": {"text": "{keyword}", "submit": True}},
        {"id": "s5", "type": "wait_until",
         "args": {"condition": {"visible_text": "用户"}, "timeout_ms": 10000}},
        {"id": "s6", "type": "click_node",
         "selector": {"text": "用户", "index": 0}},
        {"id": "s7", "type": "wait_until",
         "args": {"condition": {"visible_text_contains": "关注按钮"}, "timeout_ms": 10000}},
        {"id": "s8", "type": "tap",
         "args": {"x": 300, "y": "{user_row_y}"}},
        {"id": "s9", "type": "wait_until",
         "args": {"condition": {"visible_text_contains": "抖音号"}, "timeout_ms": 8000}}
    ],
    "verify": {"visible_text_contains": "抖音号"},
    "notes": ("v3 教训固化：①列表行用户名/抖音号/粉丝指数均不进a11y树，设备端无法自定位目标行，"
              "最后一跳 tap(300,{user_row_y}) 的 y 必须由云端从截图/识别结果传入 params；"
              "②列表加载完成的可靠特征是关注按钮desc(含「关注按钮」)，行文本不可用；"
              "③搜索tab顺序动态重排(综合/用户/视频…顺序不定)，用click_node(text=用户)动态定位"
              "（clickable=false时自动坐标兜底）；④同名账号靠抖音号区分，云端视觉核对抖音号后传y。")
}

# 1. 保存 v3
out = call("agent_skill_save", {"skill": skill})
print("=== skill_save ===")
print(out[:300])

# 2. 完整重放
print("\n=== skill_run（计时） ===")
t0 = time.time()
out = call("agent_skill_run", {
    "skill_id": "douyin.search_profile",
    "confirmed": True,
    "params": {"keyword": "羊小乐", "user_row_y": 857}
})
dt = time.time() - t0
print(f"总耗时: {dt:.1f}s")
print(out[:1500])
