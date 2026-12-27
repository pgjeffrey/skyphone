#!/usr/bin/env python3
"""Send one task to the backend on this machine and wait for the result.

    skyphone-task "打开系统设置"
    skyphone-task --status
"""

import argparse
import json
import ssl
import sys
import urllib.error
import urllib.request
from pathlib import Path


def main() -> int:
    p = argparse.ArgumentParser(description="向手机发送一条文字任务并等待结果")
    p.add_argument("text", nargs="?", help="任务内容")
    p.add_argument("--status", action="store_true", help="只查看手机是否在线")
    p.add_argument("--home", type=Path, default=Path.home() / ".skyphone-server")
    p.add_argument("--port", type=int, default=8443)
    args = p.parse_args()
    if not args.status and not args.text:
        p.error("请写上任务内容")

    try:
        token = json.loads((args.home / "tokens.json").read_text())["api"]
        tls = ssl.create_default_context(cafile=str(args.home / "cert.pem"))
    except PermissionError:
        print("没有权限读取令牌，请在命令前加 sudo", file=sys.stderr)
        return 2

    def call(path: str, body=None) -> dict:
        request = urllib.request.Request(f"https://127.0.0.1:{args.port}{path}", headers={"Authorization": f"Bearer {token}"},
                                         data=json.dumps(body).encode() if body else None)
        with urllib.request.urlopen(request, context=tls, timeout=40) as answer:
            return json.load(answer)

    try:
        if args.status:
            now = call("/v1/status")
            print(f"手机在线：{now['device']}" if now["phone_online"] else "手机不在线")
            if now["running"]:
                print("正在执行任务", now["running"])
            return 0
        task, shown = call("/v1/tasks", {"text": args.text}), 0
        while True:
            for step in task["steps"][shown:]:
                print(f"  第 {step['n']} 步 {step['action']} {step['note']}", flush=True)
            shown = len(task["steps"])
            if task["status"] != "running":
                break
            task = call(f"/v1/tasks/{task['id']}?wait=3")
    except urllib.error.HTTPError as e:
        error = json.load(e)["error"]
        print({"phone_offline": "手机不在线", "busy": "上一个任务还没做完"}.get(error["code"], error["message"]), file=sys.stderr)
        return 1
    except urllib.error.URLError as e:
        print(f"连不上后台：{e.reason}", file=sys.stderr)
        return 1
    print({"succeeded": "完成", "cancelled": "已取消"}.get(task["status"], "没有完成"), task["answer"] or "", task["error"] or "")
    return 0 if task["status"] == "succeeded" else 1


if __name__ == "__main__":
    sys.exit(main())
