"""LAN v2 integration. Set POCKET_TEST_CP to the compiled Android test classpath."""
import json
import os
from pathlib import Path
import socket
import subprocess
import threading
import tempfile
import time
import unittest
import urllib.error
import urllib.request
from unittest.mock import patch

from bili_danmaku.relay import (Pairing, destination, selection, validate, addresses,
                                qr_image, friendly_error, OFFLINE, INTERRUPTED)
from bili_danmaku.danmaku_tools import load_session


class Library(unittest.TestCase):
    @patch("bili_danmaku.relay._windows_adapters", return_value=[
        ("172.22.64.1","vEthernet WSL"),("10.0.0.3","Clash VPN"),("192.168.1.8","WLAN"),
        ("198.18.0.1","mihomo"),("169.254.0.1","local"),("10.0.1.2","Ethernet")])
    @patch("bili_danmaku.relay.os.name","nt")
    def test_addresses(self, _):
        self.assertEqual(["192.168.1.8","10.0.1.2"],addresses())

    def test_refused(self):
        err = urllib.error.URLError(ConnectionRefusedError("[WinError 10061]"))
        self.assertEqual(OFFLINE,friendly_error(err))
        self.assertEqual(INTERRUPTED,friendly_error(err,True))

    def test_untrusted_names(self):
        item = dict(group_key="a"*24,id="2"*24,kind="video",group_title="test",size=1,modified_ms=2)
        for name in ("..\\foo.flv","a/../b.mp4","CON.mp4","f.exe","C:stream.flv","file.mp4."):
            with self.assertRaises(ValueError):
                validate([dict(item,name=name)])

    def test_handshake_rejects_wrong_pin_and_spoofed_peer(self):
        listener = Pairing("127.0.0.1",test_loopback=True)
        self.addCleanup(listener.close)
        payload = dict(device="test",port=51234,token="1"*64,ip="127.0.0.1",code=listener.code)
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        for changes in [dict(code="999999" if listener.code!="999999" else "000000"),
                        dict(ip="192.168.1.8"),dict(token="bad"),dict(port=8011)]:
            with self.assertRaises(urllib.error.HTTPError) as context:
                opener.open("http://"+listener.address+"/handshake",json.dumps(payload|changes).encode(),timeout=3)
            self.assertEqual(403,context.exception.code)
            context.exception.close()
            self.assertIsNone(listener.client)

    @unittest.skipUnless(os.getenv("POCKET_TEST_CP"), "Android test classes not configured")
    def test_kotlin_qr_library(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            out,video = root/"output",root/"video"
            out.mkdir()
            video.mkdir()
            for stem in ("first","second"):
                (out/(stem+".xml")).write_text('<i><metadata/><d p="1,1,25,1,0,0,,-1">hello</d></i>',encoding="utf8")
                for n in (1,2):
                    (video/f"{stem}_p0{n}.flv").write_bytes(os.urandom(755432))
            listener = Pairing("127.0.0.1",test_loopback=True)
            self.addCleanup(listener.close)
            (root/"scan.y").write_bytes(qr_image(listener.link,381).convert("L").tobytes())
            start = time.monotonic()
            proc = subprocess.Popen([str(Path(os.environ["JAVA_HOME"])/"bin/java"),"-cp",os.environ["POCKET_TEST_CP"],
                "com.mumaomeme.bilidanmaku.core.LibraryBridge",td,"381"])
            try:
                for _ in range(250):
                    if listener.closed.wait(.02) or proc.poll() is not None:
                        break
                phone = listener.client
                self.assertIsNotNone(phone)
                files = phone.manifest()
                print(f"JVM launch + QR + pair + library: {(time.monotonic()-start)*1000:.0f} ms")
                self.assertEqual(8,len(files))
                with self.assertRaises(OSError):
                    socket.create_connection(listener.server.server_address,.3).close()
                keys = selection(files,next(f for f in files if f["kind"]=="session" and f["group_title"]=="first"))
                single = next(f for f in files if f["name"]=="second_p02.flv")
                keys |= selection(files,single)
                self.assertEqual(5,len(keys))
                target,part = destination(root,single)
                part.parent.mkdir()
                data = (video/single["name"]).read_bytes()
                part.write_bytes(data[:123456])
                with patch.object(phone,"get",wraps=phone.get) as request:
                    saved = phone.receive(root,[f for f in files if f["id"] in keys])
                    request.assert_any_call("/file/"+single["id"],Range="bytes=123456-")
                self.assertEqual(data,target.read_bytes())
                self.assertFalse(part.exists())
                session = load_session(next(f for f in saved if f.name=="session.json"))
                self.assertEqual("first.xml",session.xml.name)
                self.assertFalse((out/"first.session.json").exists())
                # Trigger a pause during an actual transfer and restart using the same receiver.
                paused = threading.Event()
                extra = next(f for f in files if f["name"]=="second_p01.flv")
                extra_target,partial = destination(root,extra)
                def pause(done, total, name, speed):
                    if 0 < done < total:
                        paused.set()
                with patch("bili_danmaku.relay.time.monotonic",side_effect=range(1000)):
                    with self.assertRaisesRegex(ValueError,"保留断点"):
                        phone.receive(root,[extra],pause,paused)
                self.assertEqual(256*1024,partial.stat().st_size)
                self.assertFalse(extra_target.exists())
                paused.clear()
                phone.receive(root,[extra],cancel=paused)
                self.assertEqual((video/extra["name"]).read_bytes(),extra_target.read_bytes())
                for f in saved:
                    if f.suffix==".flv":
                        self.assertEqual((video/f.name).read_bytes(),f.read_bytes())
                phone.disconnect()
                self.assertEqual(0,proc.wait(5))
                with self.assertRaisesRegex(ValueError,"手机连接已断开"):
                    phone.manifest()
            finally:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()
