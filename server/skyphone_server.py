"""Reference backend for Skyphone remote tasks.

The phone dials out to this server over a WebSocket, so it needs no public address. Your own programs
send tasks through the HTTP API. This server also performs the WebRTC handshake with Alibaba Cloud Model
Studio, so the DashScope key never leaves it. Screen video goes straight from the phone to the model.

    python skyphone_server.py --public-host 203.0.113.7      # start
    python skyphone_server.py --public-host 203.0.113.7 --pair   # print the pairing code only

One phone, one task at a time. Tasks are kept in memory only.
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import hashlib
import hmac
import ipaddress
import json
import logging
import os
import secrets
import ssl
import subprocess
import time
import uuid
from pathlib import Path

from aiohttp import ClientError, ClientSession, ClientTimeout, WSMsgType, web

LOG = logging.getLogger("skyphone")
MODEL = "qwen3.8-omni-flash-realtime"
KEEP_TASKS = 200
MAX_TEXT = 4000
FINAL = {"succeeded", "failed", "cancelled"}


def env_file(path: Path) -> dict[str, str]:
    if not path.exists():
        return {}
    pairs = (line.strip().removeprefix("export ").split("=", 1) for line in path.read_text().splitlines()
             if "=" in line and not line.lstrip().startswith("#"))
    return {k.strip(): v.strip().strip("\"'") for k, v in pairs}


class Config:
    """Tokens and the self-signed certificate, created once and kept in a private directory."""

    def __init__(self, home: Path):
        home.mkdir(parents=True, exist_ok=True, mode=0o700)
        self.cert, self.key, path = home / "cert.pem", home / "key.pem", home / "tokens.json"
        if not path.exists():
            with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as f:
                json.dump({"phone": secrets.token_urlsafe(32), "api": secrets.token_urlsafe(32)}, f)
        tokens = json.loads(path.read_text())
        self.phone_token, self.api_token = tokens["phone"], tokens["api"]

    def ensure_cert(self, host: str) -> None:
        if self.cert.exists() and self.key.exists():
            return
        try:
            name = f"IP:{ipaddress.ip_address(host)}"
        except ValueError:
            name = f"DNS:{host}"
        old = os.umask(0o077)
        try:
            subprocess.run(["openssl", "req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:prime256v1",
                            "-nodes", "-days", "3650", "-subj", "/CN=skyphone", "-addext",
                            f"subjectAltName={name},DNS:localhost,IP:127.0.0.1", "-keyout", self.key, "-out", self.cert],
                           check=True, capture_output=True)
        finally:
            os.umask(old)

    def pin(self) -> str:
        return hashlib.sha256(ssl.PEM_cert_to_DER_cert(self.cert.read_text())).hexdigest()


def pairing_code(url: str, token: str, pin: str | None) -> str:
    data = {"u": url, "t": token} | ({"p": pin} if pin else {})
    return "skyphone1." + base64.urlsafe_b64encode(json.dumps(data, separators=(",", ":")).encode()).decode().rstrip("=")


class Refused(Exception):
    def __init__(self, status: int, code: str, message: str):
        super().__init__(message)
        self.status, self.code = status, code


class Hub:
    """The one phone, the one running task, and the history."""

    def __init__(self, handshake, grace: float = 90.0):
        self.handshake, self.grace = handshake, grace
        self.phone: web.WebSocketResponse | None = None
        self.device = None
        self.tasks: dict[str, dict] = {}
        self.current: str | None = None
        self.changed = asyncio.Condition()
        self.watchdog: asyncio.Task | None = None
        self.offers: set[asyncio.Task] = set()

    async def _notify(self) -> None:
        async with self.changed:
            self.changed.notify_all()

    async def submit(self, text: str, max_steps: int, timeout: int) -> dict:
        if self.current:
            raise Refused(409, "busy", f"task {self.current} is still running")
        if self.phone is None:
            raise Refused(503, "phone_offline", "the phone is not connected")
        task = {"id": uuid.uuid4().hex, "text": text, "status": "running", "answer": None, "error": None,
                "steps": [], "created_at": time.time(), "finished_at": None}
        self.tasks[task["id"]] = task
        self.current = task["id"]
        while len(self.tasks) > KEEP_TASKS:
            del self.tasks[next(iter(self.tasks))]
        self.watchdog = asyncio.create_task(self._expire(task["id"], timeout + self.grace))
        try:
            await self.phone.send_json({"type": "task", "id": task["id"], "text": text,
                                        "max_steps": max_steps, "timeout": timeout})
        except (ConnectionError, RuntimeError):
            # It may or may not have arrived. The phone says which when it reconnects.
            LOG.warning("connection dropped while sending task %s", task["id"])
        return task

    async def _expire(self, task_id: str, seconds: float) -> None:
        await asyncio.sleep(seconds)
        self.watchdog = None
        await self.finish(task_id, "failed", None, "no_result_from_phone")

    async def finish(self, task_id: str, status: str, answer, error) -> None:
        task = self.tasks.get(task_id)
        if not task or task["status"] in FINAL:
            return
        task.update(status=status, answer=answer, error=error, finished_at=time.time())
        if self.current == task_id:
            self.current = None
            if self.watchdog:
                self.watchdog.cancel()
                self.watchdog = None
        LOG.info("task %s %s %s", task_id, status, error or "")
        await self._notify()

    async def cancel(self, task_id: str) -> dict:
        task = self.tasks[task_id]
        if task["status"] not in FINAL:
            if self.phone is None:
                raise Refused(503, "phone_offline", "the phone is not connected, so it cannot be told to stop")
            try:
                await self.phone.send_json({"type": "cancel", "id": task_id})
            except (ConnectionError, RuntimeError):
                raise Refused(503, "phone_offline", "the phone just disconnected; try again") from None
        return task

    async def wait(self, task_id: str, seconds: float) -> dict:
        task = self.tasks[task_id]

        async def finished() -> None:
            async with self.changed:
                await self.changed.wait_for(lambda: task["status"] in FINAL)

        try:
            await asyncio.wait_for(finished(), seconds)
        except asyncio.TimeoutError:  # not the built-in one before Python 3.11
            pass
        return task

    async def attach(self, ws: web.WebSocketResponse) -> None:
        old, self.phone = self.phone, None
        if old is not None:
            await old.close(code=4000, message=b"replaced by a newer connection")
        hello = await ws.receive_json(timeout=15)
        if hello.get("type") != "hello":
            raise ValueError("expected hello")
        self.phone, self.device = ws, str(hello.get("device", ""))[:80]
        LOG.info("phone connected: %s", self.device)
        for result in hello.get("finished") or []:
            await self.on_message(ws, {**result, "type": "done"})
        if self.current and hello.get("running") != self.current:
            # The phone does not know this task: it never arrived, or the app was restarted. Not sent again,
            # because half of it may already have been done.
            await self.finish(self.current, "failed", None, "interrupted")

    def detach(self, ws: web.WebSocketResponse) -> None:
        if self.phone is ws:
            self.phone = None
            LOG.info("phone disconnected")

    async def on_message(self, ws: web.WebSocketResponse, m: dict) -> None:
        kind, task_id = m.get("type"), m.get("id")
        if kind == "step" and task_id == self.current:
            self.tasks[task_id]["steps"].append({k: m.get(k) for k in ("n", "action", "note")} | {"at": time.time()})
        elif kind == "done":
            status = m.get("status") if m.get("status") in FINAL else "failed"
            await self.finish(str(task_id), status, m.get("answer"), m.get("error"))
            await ws.send_json({"type": "ack", "id": task_id})
        elif kind == "offer":
            # In the background: the model service can take a while, and pings and results must still get through.
            job = asyncio.create_task(self._offer(ws, task_id, m))
            self.offers.add(job)
            job.add_done_callback(self.offers.discard)

    async def _offer(self, ws: web.WebSocketResponse, task_id, m: dict) -> None:
        reply = {"type": "answer", "ref": m.get("ref")}
        if task_id != self.current:
            reply["error"] = "no such task"
        else:
            try:
                reply["sdp"] = await self.handshake(str(m.get("sdp", "")))
            except Refused as e:
                LOG.warning("model handshake failed: %s", e)
                reply["error"] = str(e)
        try:
            await ws.send_json(reply)
        except (ConnectionError, RuntimeError):
            LOG.warning("phone left before the handshake finished")


def qwen_handshake(key: str, workspace: str, region: str):
    url = f"https://{workspace}.{region}.maas.aliyuncs.com/api/v1/webrtc/realtime"

    async def handshake(sdp: str) -> str:
        try:
            async with ClientSession(timeout=ClientTimeout(total=20)) as http:
                async with http.post(url, params={"model": MODEL}, data=sdp.encode(), headers={
                        "Content-Type": "application/sdp", "Authorization": f"Bearer {key}"}) as r:
                    body = await r.text()
        except (ClientError, asyncio.TimeoutError) as e:
            raise Refused(502, "model_unreachable", f"cannot reach the model service ({type(e).__name__})") from None
        if r.status >= 300 or not body.startswith("v=0"):
            detail = body[:200].replace(key, "***").replace(workspace, "***")
            raise Refused(502, "model_refused", f"model service answered HTTP {r.status}: {detail}")
        return body

    return handshake


def bearer(request: web.Request, token: str) -> bool:
    given = request.headers.get("Authorization", "").encode()
    return hmac.compare_digest(given, f"Bearer {token}".encode())


def make_app(hub: Hub, phone_token: str, api_token: str) -> web.Application:
    routes = web.RouteTableDef()

    @web.middleware
    async def guard(request: web.Request, handler):
        expected = phone_token if request.path == "/v1/phone" else api_token
        try:
            if not bearer(request, expected):
                raise Refused(401, "unauthorized", "missing or wrong token")
            return await handler(request)
        except Refused as e:
            return web.json_response({"error": {"code": e.code, "message": str(e)}}, status=e.status)
        except KeyError:
            return web.json_response({"error": {"code": "not_found", "message": "no such task"}}, status=404)

    @routes.get("/v1/phone")
    async def phone(request: web.Request):
        ws = web.WebSocketResponse(heartbeat=20, max_msg_size=512 * 1024)
        await ws.prepare(request)
        try:
            await hub.attach(ws)
            async for msg in ws:
                if msg.type == WSMsgType.TEXT:
                    await hub.on_message(ws, json.loads(msg.data))
        except (ValueError, TypeError, AttributeError, asyncio.TimeoutError, ConnectionError) as e:
            LOG.warning("phone connection closed: %s", type(e).__name__)
        finally:
            hub.detach(ws)
            await ws.close()
        return ws

    @routes.get("/v1/status")
    async def status(_):
        return web.json_response({"phone_online": hub.phone is not None, "device": hub.device, "running": hub.current})

    @routes.post("/v1/tasks")
    async def create(request: web.Request):
        try:
            body = await request.json()
            text = body["text"].strip()
            steps, timeout = int(body.get("max_steps", 40)), int(body.get("timeout", 300))
        except (ValueError, KeyError, TypeError, AttributeError):
            raise Refused(400, "bad_request", 'send JSON such as {"text": "打开设置"}') from None
        if not 0 < len(text) <= MAX_TEXT or not 1 <= steps <= 200 or not 10 <= timeout <= 1800:
            raise Refused(400, "bad_request", f"text: 1-{MAX_TEXT} characters, max_steps: 1-200, timeout: 10-1800 s")
        return web.json_response(await hub.submit(text, steps, timeout), status=202)

    @routes.get("/v1/tasks/{id}")
    async def read(request: web.Request):
        try:
            wait = min(max(float(request.query.get("wait", 0)), 0), 120)
        except ValueError:
            raise Refused(400, "bad_request", "wait must be a number of seconds") from None
        return web.json_response(await hub.wait(request.match_info["id"], wait))

    @routes.post("/v1/tasks/{id}/cancel")
    async def cancel(request: web.Request):
        return web.json_response(await hub.cancel(request.match_info["id"]), status=202)

    app = web.Application(middlewares=[guard], client_max_size=64 * 1024)
    app.add_routes(routes)
    return app


def main() -> None:
    p = argparse.ArgumentParser(description="Skyphone remote task backend")
    p.add_argument("--public-host", required=True, help="IP or domain that the phone uses to reach this server")
    p.add_argument("--port", type=int, default=8443)
    p.add_argument("--home", type=Path, default=Path.home() / ".skyphone-server")
    p.add_argument("--region", default=os.environ.get("DASHSCOPE_REGION", "cn-beijing"))
    p.add_argument("--behind-proxy", action="store_true",
                   help="listen on 127.0.0.1 without TLS; a reverse proxy with a real certificate is in front")
    p.add_argument("--pair", action="store_true", help="print the pairing code and exit")
    args = p.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")

    config, tls = Config(args.home), None
    if not args.behind_proxy:
        config.ensure_cert(args.public_host)
        tls = ssl.create_default_context(ssl.Purpose.CLIENT_AUTH)
        tls.load_cert_chain(config.cert, config.key)
    if args.pair:
        host = f"[{args.public_host}]" if ":" in args.public_host else args.public_host
        port = "" if args.behind_proxy else f":{args.port}"
        print(pairing_code(f"wss://{host}{port}/v1/phone", config.phone_token, config.pin() if tls else None))
        return

    env = env_file(Path.home() / ".dashscope.env") | os.environ
    key, workspace = env.get("DASHSCOPE_API_KEY"), env.get("DASHSCOPE_WORKSPACE_ID")
    if not key or not workspace:
        p.error("set DASHSCOPE_API_KEY and DASHSCOPE_WORKSPACE_ID (in the environment or in ~/.dashscope.env)")

    async def app() -> web.Application:
        return make_app(Hub(qwen_handshake(key, workspace, args.region)), config.phone_token, config.api_token)

    web.run_app(app(), host="127.0.0.1" if args.behind_proxy else None, port=args.port, ssl_context=tls,
                access_log=None, print=lambda *_: LOG.info("listening on port %d", args.port))


if __name__ == "__main__":
    main()
