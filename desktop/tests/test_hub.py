"""Exercise the real loopback Hub and a bearer-protected phone fixture."""
from hashlib import sha256
from http.client import HTTPConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

import burn_tool
from bili_danmaku.hub import Hub, HubServer
from bili_danmaku.hub.transfers import downloaded
from bili_danmaku.relay import Relay, destination


class BindTest(unittest.TestCase):
    def test_bind_without_reverse_dns(self):
        from bili_danmaku.relay import Pairing
        with patch("socket.getfqdn", side_effect=AssertionError("unexpected PTR lookup")):
            pair = Pairing("127.0.0.1", test_loopback=True)
            self.addCleanup(pair.close)
            with HubServer(None) as server:
                for listener in (pair.server, server):
                    self.assertEqual(listener.server_address, (listener.server_name, listener.server_port))


class HubTest(unittest.TestCase):
    def serve(self, server):
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        threading.Thread(target=server.serve_forever, args=(.025,), daemon=True).start()
        return server

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name).resolve()
        self.hub = Hub(self.root)
        self.app = self.serve(HubServer(self.hub))
        self.headers = {"X-Hub-Token": self.app.token}
        self.rev = 3
        self.ranges = []
        self.data = {"a"*24: b"abcdefgh" * 524288, "b"*24: b"<i/>", "c"*24: b"{}"}
        self.files = [
            dict(id=key, group_key=group*24, group_title="音乐", kind=kind, name=name,
                 modified_ms=1, size=0 if kind=="session" else len(self.data[key]))
            for key, group, kind, name in zip(self.data, "aab", ("video", "xml", "session"),
                                              ("a.mp4", "b.xml", "session.json"))]
        self.png = b"\x89PNG\r\n\x1a\n"
        fixture = self

        class Phone(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

            def do_GET(self):
                if self.headers.get("Authorization") != "Bearer "+"a"*64:
                    self.send_error(403)
                    return
                key = self.path.rsplit("/", 1)[-1]
                start = 0
                mime = "application/json"
                if self.path == "/library" or fixture.rev == 3 and self.path == "/index":
                    data = json.dumps(dict(files=fixture.files)).encode()
                elif self.path == "/status" and fixture.rev == 3:
                    data = json.dumps(dict(protocol_version=3, has_cookie=True, cookie="never expose")).encode()
                elif self.path.startswith("/thumb/") and fixture.rev == 3:
                    if key != "b"*24:
                        self.send_response(204)
                        self.end_headers()
                        return
                    data, mime = fixture.png, "image/png"
                elif self.path.startswith("/file/"):
                    data = fixture.data[key]
                    if "Range" in self.headers:
                        start = int(self.headers["Range"][6:-1])
                        fixture.ranges.append(start)
                elif self.path.startswith("/hash/"):
                    data = json.dumps(dict(sha256=sha256(fixture.data[key]).hexdigest())).encode()
                else:
                    self.send_error(404)
                    return
                self.send_response(206 if start else 200)
                if start:
                    self.send_header("Content-Range", f"bytes {start}-{len(data)-1}/{len(data)}")
                self.send_header("Content-Type", mime)
                self.send_header("Content-Length", str(len(data)-start))
                self.end_headers()
                try:
                    for offset in range(start, len(data), 65536):
                        self.wfile.write(data[offset:offset+65536])
                        if len(data) > 100000:
                            time.sleep(.008)
                except OSError:
                    pass

        phone = self.serve(ThreadingHTTPServer(("127.0.0.1", 0), Phone))
        self.hub.phone = Relay("127.0.0.1", phone.server_port, "a"*64, "手机", "127.0.0.1", True)

    def request(self, path, expected=200, headers=None, body=None):
        client = HTTPConnection(*self.app.server_address, timeout=5)
        try:
            client.request("POST" if body is not None else "GET", path,
                           None if body is None else json.dumps(body),
                           self.headers if headers is None else headers)
            response = client.getresponse()
            self.assertEqual(expected, response.status, path)
            data = response.read()
            if response.status == 303:
                return response.getheader("Set-Cookie")
            return json.loads(data) if data and response.getheader("Content-Type") == "application/json" else data
        finally:
            client.close()

    def test_security(self):
        self.assertEqual("127.0.0.1", self.app.server_address[0])
        self.assertRegex(self.app.token, "^[a-f0-9]{64}$")
        path = "/api/phone/status"
        for invalid in [{}, {"X-Hub-Token":"no"}, self.headers | {"Origin":"null"},
                        self.headers | {"Origin":"http://foreign.invalid"}, self.headers | {"Host":"foreign.invalid"}]:
            self.request(path, 403, invalid)
        self.request("/api/system/pick-dir", 403, {}, {})
        self.request("/api/clip/open-tk", 403, self.headers | {"Origin":"http://foreign.invalid"}, {})
        self.request("/?token=wrong", 403, {})
        self.request("/api/phone/thumb/"+"a"*24, 403, {})
        cookie = self.request("/?token="+self.app.token, 303, {})
        self.assertIn("HttpOnly", cookie)
        self.assertIn("SameSite=Strict", cookie)
        auth = {"Cookie":cookie.split(";")[0], "Origin":self.app.origin}
        self.assertTrue(self.request(path, headers=auth)["connected"])
        self.assertIn(b"app.js", self.request("/", headers=auth))
        self.assertTrue(self.request("/favicon.ico", headers=auth).startswith(bytes([0,0,1,0])))
        self.request("/../cookie.txt", 404)

    def test_rejected_post_body_does_not_reset_connection(self):
        for headers in ({}, self.headers | {"Origin":"null"}):
            self.request("/api/clip/load", 403, headers, {"path":"x"*65536})

    def test_phone(self):
        status = self.request("/api/phone/status")["status"]
        self.assertEqual(3, status["protocol_version"])
        self.assertTrue(status["has_cookie"])
        self.assertNotIn("cookie", status)
        self.assertEqual(3, len(self.request("/api/phone/index")))
        self.assertEqual(self.png, self.request("/api/phone/thumb/"+"b"*24))
        self.request("/api/phone/thumb/"+"a"*24, 204)
        self.request("/api/phone/thumb/"+"f"*24, 404)

    def test_old_phone(self):
        self.rev = 2
        status = self.request("/api/phone/status")["status"]
        self.assertEqual("手机",status["device"])
        self.assertEqual(2,status["protocol_version"])
        self.assertEqual(3,len(self.request("/api/phone/index")))
        self.request("/api/phone/thumb/"+"b"*24,204)

    def test_pause_resume_verified_queue(self):
        self.request("/api/phone/index")
        self.request("/api/transfer/start", body={"ids":list(self.data)})
        queue = self.hub.queue
        for _ in range(300):
            snap = queue.snapshot()
            if snap["done"]:
                break
            time.sleep(.01)
        self.assertGreater(snap["speed"],0)
        self.assertLess(snap["file_done"],snap["file_total"])
        self.request("/api/transfer/pause", body={})
        self.assertEqual("paused",queue.snapshot()["state"])
        self.request("/api/transfer/resume", body={})
        queue.worker.join(6)
        snap = self.request("/api/transfer")
        self.assertEqual("complete", snap["state"], snap)
        self.assertEqual(sum(map(len,self.data.values())),snap["done"])
        self.assertEqual(snap["total"],snap["done"])
        self.assertTrue(self.ranges)
        self.assertEqual(3,len(snap["history"]))
        for item in self.files:
            self.assertTrue(downloaded(self.root, item))
            target, part = destination(self.root, item)
            self.assertEqual(self.data[item["id"]],target.read_bytes())
            self.assertFalse(part.exists())
        self.assertTrue(all(row["downloaded"] for row in self.request("/api/phone/index")))
        with patch("bili_danmaku.hub.open_tk") as launch:
            self.request("/api/clip/open-tk", body={"id":"b"*24})
            launch.assert_called_once_with(destination(self.root,self.files[1])[0])

    def test_cancel_and_legacy_gui(self):
        queue = self.hub.queue
        queue.start(self.hub.phone,self.root,self.files)
        queue.control("cancel")
        queue.worker.join(3)
        self.assertEqual("cancelled",queue.snapshot()["state"])
        with patch("burn_tool.build_gui",return_value=(unittest.mock.Mock(),None)) as tk, \
                patch("bili_danmaku.hub.run",return_value=0) as hub:
            self.assertEqual(0,burn_tool.main(["--gui"]))
            hub.assert_called_once_with(None)
            self.assertEqual(0,burn_tool.main(["--tk","--input","abc.xml"]))
            tk.assert_called_once_with(initial_input="abc.xml")

    def test_picker_is_local_only(self):
        folder=self.root/"picked"
        folder.mkdir()
        with patch("bili_danmaku.hub.pick",return_value=str(folder)):
            result=self.request("/api/system/pick-dir",body={"path":"unexpected"})
        self.assertEqual(str(folder), result["folder"])
        self.request("/api/clip/open-tk",400,body={"key":"unlisted"})
