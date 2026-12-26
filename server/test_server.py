"""python -m unittest discover -s server"""

import asyncio
import base64
import json
import sys
import tempfile
import unittest
from pathlib import Path

from aiohttp import WSServerHandshakeError
from aiohttp.test_utils import TestClient, TestServer

sys.path.insert(0, str(Path(__file__).parent))
import skyphone_server as srv  # noqa: E402

PHONE, API = {"Authorization": "Bearer phone"}, {"Authorization": "Bearer api"}


class ServerTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        async def handshake(sdp):
            if sdp == "bad":
                raise srv.Refused(502, "model_refused", "no")
            return "v=0 answer to " + sdp

        self.hub = srv.Hub(handshake)
        self.http = TestClient(TestServer(srv.make_app(self.hub, "phone", "api")))
        await self.http.start_server()
        self.addAsyncCleanup(self.http.close)

    async def phone(self, **hello):
        ws = await self.http.ws_connect("/v1/phone", headers=PHONE)
        await ws.send_json({"type": "hello", "device": "Pixel", **hello})
        for _ in range(100):
            if self.hub.phone is not None and self.hub.phone is not getattr(self, "last", None):
                break
            await asyncio.sleep(0.01)
        self.last = self.hub.phone
        return ws

    async def post(self, path, body=None):
        r = await self.http.post(path, json=body, headers=API)
        return r.status, await r.json()

    async def get(self, path):
        return await (await self.http.get(path, headers=API)).json()

    async def test_tokens_are_not_interchangeable(self):
        self.assertEqual((await self.http.get("/v1/status")).status, 401)
        self.assertEqual((await self.http.get("/v1/status", headers=PHONE)).status, 401)
        with self.assertRaises(WSServerHandshakeError):
            await self.http.ws_connect("/v1/phone", headers=API)

    async def test_task_runs_to_the_end(self):
        ws = await self.phone()
        status, task = await self.post("/v1/tasks", {"text": " 打开设置 "})
        self.assertEqual((status, task["status"]), (202, "running"))
        sent = await ws.receive_json()
        self.assertEqual((sent["type"], sent["text"], sent["max_steps"]), ("task", "打开设置", 40))
        self.assertEqual((await self.post("/v1/tasks", {"text": "x"}))[1]["error"]["code"], "busy")

        await ws.send_json({"type": "offer", "id": task["id"], "ref": "1", "sdp": "o"})
        self.assertEqual(await ws.receive_json(), {"type": "answer", "ref": "1", "sdp": "v=0 answer to o"})
        await ws.send_json({"type": "offer", "id": task["id"], "ref": "2", "sdp": "bad"})
        self.assertEqual((await ws.receive_json())["error"], "no")
        await ws.send_json({"type": "offer", "id": "other", "ref": "3", "sdp": "o"})
        self.assertIn("error", await ws.receive_json())

        waiting = asyncio.create_task(self.get(f"/v1/tasks/{task['id']}?wait=5"))
        await ws.send_json({"type": "step", "id": task["id"], "n": 1, "action": "tap", "note": "设置"})
        await ws.send_json({"type": "done", "id": task["id"], "status": "succeeded", "answer": "好了"})
        self.assertEqual(await ws.receive_json(), {"type": "ack", "id": task["id"]})
        done = await asyncio.wait_for(waiting, 2)
        self.assertEqual((done["status"], done["answer"], done["steps"][0]["action"]), ("succeeded", "好了", "tap"))
        self.assertEqual((await self.post("/v1/tasks", {"text": "下一个"}))[0], 202)

    async def test_offline_and_bad_requests(self):
        self.assertEqual((await self.post("/v1/tasks", {"text": "x"}))[1]["error"]["code"], "phone_offline")
        for body in ({}, {"text": " "}, {"text": 3}, {"text": "x", "timeout": 1}, {"text": "x" * 5000}, []):
            self.assertEqual((await self.post("/v1/tasks", body))[0], 400, body)
        self.assertEqual((await self.get("/v1/tasks/nope"))["error"]["code"], "not_found")

    async def test_cancel(self):
        ws = await self.phone()
        _, task = await self.post("/v1/tasks", {"text": "x"})
        await ws.receive_json()
        self.assertEqual((await self.post(f"/v1/tasks/{task['id']}/cancel"))[0], 202)
        self.assertEqual(await ws.receive_json(), {"type": "cancel", "id": task["id"]})

    async def test_reconnect_keeps_the_task_and_delivers_a_late_result(self):
        ws = await self.phone()
        _, task = await self.post("/v1/tasks", {"text": "x"})
        await ws.close()
        ws = await self.phone(running=task["id"])
        self.assertEqual((await self.get(f"/v1/tasks/{task['id']}"))["status"], "running")
        await ws.close()
        await self.phone(finished=[{"id": task["id"], "status": "succeeded", "answer": "ok"}])
        self.assertEqual((await self.get(f"/v1/tasks/{task['id']}?wait=2"))["status"], "succeeded")

    async def test_restarted_phone_fails_the_task_instead_of_repeating_it(self):
        await self.phone()
        _, task = await self.post("/v1/tasks", {"text": "x"})
        ws = await self.phone()
        got = await self.get(f"/v1/tasks/{task['id']}?wait=2")
        self.assertEqual((got["status"], got["error"]), ("failed", "interrupted"))
        with self.assertRaises(asyncio.TimeoutError):
            await ws.receive_json(timeout=0.1)

    async def test_silent_phone_does_not_block_forever(self):
        self.hub.grace = -9.9
        await self.phone()
        _, task = await self.post("/v1/tasks", {"text": "x", "timeout": 10})
        self.assertEqual((await self.get(f"/v1/tasks/{task['id']}?wait=2"))["error"], "no_result_from_phone")
        self.assertIsNone(self.hub.current)

    async def test_garbage_from_the_phone_only_drops_the_connection(self):
        ws = await self.phone()
        await ws.send_str("not json")
        await ws.receive()
        await self.phone()
        self.assertTrue((await self.get("/v1/status"))["phone_online"])


class ConfigTest(unittest.TestCase):
    def test_secrets_are_private_and_stable(self):
        with tempfile.TemporaryDirectory() as d:
            home = Path(d) / "h"
            a = srv.Config(home)
            a.ensure_cert("203.0.113.7")
            b = srv.Config(home)
            self.assertEqual((a.phone_token, a.api_token), (b.phone_token, b.api_token))
            self.assertNotEqual(a.phone_token, a.api_token)
            for f in ("tokens.json", "key.pem"):
                self.assertEqual((home / f).stat().st_mode & 0o077, 0)
            code = srv.pairing_code("wss://203.0.113.7:8443/v1/phone", a.phone_token, a.pin())
            body = code.removeprefix("skyphone1.")
            data = json.loads(base64.urlsafe_b64decode(body + "=" * (-len(body) % 4)))
            self.assertEqual(data["u"], "wss://203.0.113.7:8443/v1/phone")
            self.assertEqual(len(data["p"]), 64)


if __name__ == "__main__":
    unittest.main()
