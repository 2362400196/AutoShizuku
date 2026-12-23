# -*- coding: utf-8 -*-
"""部署 AutoShizuku 中继到服务器 Docker（一次性部署脚本，不含密码，密码由环境变量传入）。"""
import os
import sys
import time

import paramiko

HOST = "64.90.1.52"
USER = "root"
PASSWORD = os.environ.get("SSH_PASSWORD", "")
RELAY_TOKEN = os.environ.get("RELAY_TOKEN", "")

LOCAL_DIR = os.path.dirname(os.path.abspath(__file__))
REMOTE_DIR = "/opt/autoshizuku-relay"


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
    if code != 0:
        print(f"[exit {code}]")
    return code, out, err


def main():
    if not PASSWORD or not RELAY_TOKEN:
        print("需要 SSH_PASSWORD 和 RELAY_TOKEN 环境变量")
        sys.exit(1)

    ssh = paramiko.SSHClient()
    ssh.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    ssh.connect(HOST, username=USER, password=PASSWORD, timeout=20)
    print("SSH connected")

    # 1. 检查 docker
    code, _, _ = run(ssh, "docker --version")
    if code != 0:
        print("Docker 未安装，开始安装…")
        code, _, _ = run(ssh,
                         "curl -fsSL https://get.docker.com | sh && docker --version",
                         timeout=900)
        if code != 0:
            print("Docker 安装失败")
            sys.exit(1)

    # 2. 上传文件
    sftp = ssh.open_sftp()
    run(ssh, f"mkdir -p {REMOTE_DIR}")
    for name in ("server.py", "Dockerfile"):
        sftp.put(os.path.join(LOCAL_DIR, name), f"{REMOTE_DIR}/{name}")
        print(f"uploaded {name}")
    sftp.close()

    # 3. 构建并运行
    run(ssh, f"cd {REMOTE_DIR} && docker build -t autoshizuku-relay .", timeout=900)
    run(ssh, f"docker rm -f autoshizuku-relay 2>/dev/null; true")
    code, _, err = run(ssh,
                       f"docker run -d --name autoshizuku-relay --restart unless-stopped "
                       f"-p 8765:8765 -e RELAY_TOKEN='{RELAY_TOKEN}' "
                       f"-e PORT=8765 autoshizuku-relay")
    time.sleep(3)
    run(ssh, "docker ps --filter name=autoshizuku-relay && docker logs autoshizuku-relay --tail 5")

    ssh.close()
    print("\nDONE")


if __name__ == "__main__":
    main()
