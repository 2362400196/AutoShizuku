# -*- coding: utf-8 -*-
"""部署 AutoShizuku 平台服务端到服务器 Docker（密码与中继密钥由环境变量传入）。

用法：
  SSH_PASSWORD=xxx RELAY_TOKEN=xxx python deploy.py
环境变量：
  SSH_PASSWORD   服务器 root 密码
  RELAY_TOKEN    云端中继共享密钥（平台用它访问中继管理接口）
  HOST / PORT    可选，覆盖默认服务器与平台端口
"""
import os
import sys
import time

import paramiko

HOST = os.environ.get("HOST", "64.90.1.52")
USER = "root"
PASSWORD = os.environ.get("SSH_PASSWORD", "")
RELAY_TOKEN = os.environ.get("RELAY_TOKEN", "")
PLATFORM_PORT = os.environ.get("PLATFORM_PORT", "8787")
REMOTE_DIR = "/opt/autoshizuku-platform"
CONTAINER = "autoshizuku-platform"


def run(ssh, cmd, timeout=600):
    print(f"\n$ {cmd}")
    stdin, stdout, stderr = ssh.exec_command(cmd, timeout=timeout)
    out = stdout.read().decode("utf-8", "replace")
    err = stderr.read().decode("utf-8", "replace")
    code = stdout.channel.recv_exit_status()
    if out.strip():
        print(out.strip()[-2000:])
    if err.strip():
        print("[stderr]", err.strip()[-1000:])
    return code, out, err


def main():
    if not PASSWORD or not RELAY_TOKEN:
        print("需要 SSH_PASSWORD 和 RELAY_TOKEN 环境变量")
        sys.exit(1)

    ssh = paramiko.SSHClient()
    ssh.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    ssh.connect(HOST, username=USER, password=PASSWORD, timeout=20)
    print("SSH connected")

    # 中继容器必须在跑，平台经 host 网络访问 127.0.0.1:8765
    code, out, _ = run(ssh, "docker ps --filter name=autoshizuku-relay --format '{{.Names}} {{.Status}}'")
    if "autoshizuku-relay" not in out:
        print("警告：中继容器未在运行，平台将无法连接设备")

    sftp = ssh.open_sftp()
    run(ssh, f"mkdir -p {REMOTE_DIR}/static")
    local_dir = os.path.dirname(os.path.abspath(__file__))
    for name in ("server.py", "Dockerfile"):
        sftp.put(os.path.join(local_dir, name), f"{REMOTE_DIR}/{name}")
        print(f"uploaded {name}")
    for name in ("index.html", "style.css", "ui.js", "app.js", "devices3d.js", "flow.js"):
        sftp.put(os.path.join(local_dir, "static", name), f"{REMOTE_DIR}/static/{name}")
        print(f"uploaded static/{name}")
    sftp.close()

    run(ssh, f"cd {REMOTE_DIR} && docker build -t autoshizuku-platform .", timeout=900)
    run(ssh, f"docker rm -f {CONTAINER} 2>/dev/null; true")
    # --network host：平台直连本机 8765 上的中继，数据卷持久化 SQLite
    run(ssh,
        f"docker run -d --name {CONTAINER} --restart unless-stopped --network host "
        f"-e RELAY_URL=http://127.0.0.1:8765 -e RELAY_TOKEN='{RELAY_TOKEN}' "
        f"-e PORT={PLATFORM_PORT} -v /opt/autoshizuku-platform/data:/app/data autoshizuku-platform")
    time.sleep(3)
    run(ssh, f"docker ps --filter name={CONTAINER} && docker logs {CONTAINER} --tail 5")
    run(ssh, f"curl -s http://127.0.0.1:{PLATFORM_PORT}/health")
    print(f"\nDONE · 平台地址 http://{HOST}:{PLATFORM_PORT}/")
    ssh.close()


if __name__ == "__main__":
    main()
