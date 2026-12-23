#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
mcp_bridge.py —— 把仅支持 stdio 的 MCP 客户端桥接到 AutoShizuku 的 HTTP MCP 服务。

用法：
    python mcp_bridge.py --url http://192.168.1.5:8765/mcp --token <访问令牌>

客户端通过 stdin/stdout 收发换行分隔的 JSON-RPC 消息，本脚本把它们转发到
手机上的 Streamable HTTP 端点（POST /mcp），并把响应写回 stdout。
只依赖 Python 3 标准库。
"""

import argparse
import json
import sys
import urllib.error
import urllib.request


def main():
    parser = argparse.ArgumentParser(description="Shizuku Toolbox MCP stdio bridge")
    parser.add_argument("--url", required=True, help="HTTP MCP 地址，例如 http://192.168.1.5:8765/mcp")
    parser.add_argument("--token", default="", help="访问令牌（对应的 Bearer Token）")
    parser.add_argument("--timeout", type=float, default=90.0, help="单次请求超时秒数（默认 90）")
    args = parser.parse_args()

    try:
        sys.stdin.reconfigure(encoding="utf-8")
        sys.stdout.reconfigure(encoding="utf-8", newline="\n")
    except Exception:
        pass

    state = {"session_id": None, "protocol_version": None}

    def emit(message):
        sys.stdout.write(json.dumps(message, ensure_ascii=False, separators=(",", ":")) + "\n")
        sys.stdout.flush()

    def forward(payload):
        headers = {
            "Content-Type": "application/json",
            "Accept": "application/json, text/event-stream",
        }
        if args.token:
            headers["Authorization"] = "Bearer " + args.token
        if state["session_id"]:
            headers["Mcp-Session-Id"] = state["session_id"]
        if state["protocol_version"]:
            headers["MCP-Protocol-Version"] = state["protocol_version"]
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(args.url, data=data, headers=headers, method="POST")

        ctype = ""
        raw = ""
        try:
            with urllib.request.urlopen(req, timeout=args.timeout) as resp:
                sid = resp.headers.get("Mcp-Session-Id")
                if sid:
                    state["session_id"] = sid
                ctype = (resp.headers.get("Content-Type") or "").lower()
                raw = resp.read().decode("utf-8", errors="replace")
        except urllib.error.HTTPError as e:
            if e.headers:
                sid = e.headers.get("Mcp-Session-Id")
                if sid:
                    state["session_id"] = sid
                ctype = (e.headers.get("Content-Type") or "").lower()
            raw = e.read().decode("utf-8", errors="replace")
            if e.code == 404:
                # 会话失效：清空，客户端下次 initialize 会重新建立
                state["session_id"] = None
            if not raw.strip():
                raise RuntimeError("HTTP %s %s" % (e.code, e.reason))

        responses = []
        if "text/event-stream" in ctype:
            for line in raw.splitlines():
                if line.startswith("data:"):
                    chunk = line[5:].strip()
                    if chunk:
                        try:
                            responses.append(json.loads(chunk))
                        except Exception:
                            pass
        else:
            text = raw.strip()
            if text:
                obj = json.loads(text)
                if isinstance(obj, list):
                    responses.extend(obj)
                else:
                    responses.append(obj)
        return responses

    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            message = json.loads(line)
        except Exception as e:
            emit({
                "jsonrpc": "2.0",
                "id": None,
                "error": {"code": -32700, "message": "桥接脚本无法解析客户端输入: %s" % e},
            })
            continue

        is_request = (
            isinstance(message, dict)
            and "id" in message
            and message.get("id") is not None
        )
        try:
            responses = forward(message)
            for resp in responses:
                if isinstance(resp, dict):
                    result = resp.get("result")
                    if isinstance(result, dict) and result.get("protocolVersion"):
                        state["protocol_version"] = result["protocolVersion"]
                    emit(resp)
        except Exception as e:
            print("[mcp-bridge] 请求失败: %s" % e, file=sys.stderr)
            if is_request:
                emit({
                    "jsonrpc": "2.0",
                    "id": message.get("id"),
                    "error": {"code": -32000, "message": "无法连接手机 MCP 服务: %s" % e},
                })


if __name__ == "__main__":
    main()
