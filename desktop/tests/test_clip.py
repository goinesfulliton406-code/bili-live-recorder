"""Exercise the same authenticated routes as the WebView, without phone credentials."""
from http.client import HTTPConnection
import json
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

from bili_danmaku.danmaku_tools import find_ffmpeg, probe_video_duration
from bili_danmaku.hub import Hub, HubServer
from bili_danmaku.relay import destination


class ClipApi(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name).resolve()
        self.folder = self.root / "output" / "直播"
        self.folder.mkdir(parents=True)
        self.xml = self.folder / "live.xml"
        self.xml.write_text('<i><metadata><room_title>演唱会</room_title></metadata>'
                            '<d p="0.3" user="A">开场</d><sc ts="1" price="10" user="B">安可</sc>'
                            '<d p="1.2">好听</d><d p="200">散场</d></i>', encoding="utf8")
        self.video = self.xml.with_suffix(".mp4")
        self.video.touch()
        self.manifest = self.folder / "live.session.json"
        self.manifest.write_text(json.dumps(dict(schema_version=2, xml_file=self.xml.name,
            video_file=self.video.name, chapters=[dict(time_sec=1, title="点歌")],
            bookmarks=[dict(time_sec=1, start_sec=0, end_sec=2, title="打点")],
            gaps=[dict(start_sec=12, end_sec=16)])), encoding="utf8")
        self.hub = Hub(self.root, self.manifest, self.root / "config.json")
        self.addCleanup(self.hub.close)
        self.srv = HubServer(self.hub)
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        threading.Thread(target=self.srv.serve_forever, args=(.02,), daemon=True).start()

    def request(self, name, body=None, expected=200, auth=True, origin=None):
        client = HTTPConnection(*self.srv.server_address, timeout=15)
        headers = {"Origin": origin or self.srv.origin}
        if auth:
            headers["X-Hub-Token"] = self.srv.token
        try:
            client.request("GET" if body is None else "POST", "/api/clip/" + name,
                           json.dumps(body) if body is not None else None, headers)
            response = client.getresponse()
            content = response.read()
            self.assertEqual(response.status, expected, (name, content[:250]))
            if content and response.getheader("Content-Type") == "application/json":
                return json.loads(content)
            return content
        finally:
            client.close()

    def test_auth(self):
        for name in ("load","search","recap","save-recap","export-ass","export-edl","burn",
                     "burn-cancel","burn-status","recap-preview","open-dir","timeline"):
            body = None if name in ("burn-status","recap-preview") else {}
            self.request(name, body, 403, auth=False)
            self.request(name, body, 403, origin="https://invalid.example")

    def test_sources(self):
        for path in (self.xml, self.video, self.manifest):
            m = self.request("load", dict(path=str(path), preset="singing"))
            self.assertEqual(m["title"], "演唱会")
            self.assertEqual(sum(m["bins"]), 3)
            self.assertEqual(m["sc"][0]["time_sec"], 1)
            self.assertEqual(m["chapters"][0]["title"], "点歌")
            self.assertEqual(m["gaps"][0]["end_sec"], 16)
            self.assertEqual(m["bookmarks"][0]["title"], "打点")
            self.assertTrue(0 < len(m["highlights"]) <= 5)
            self.assertEqual(m["video"], str(self.video))
        with patch("bili_danmaku.hub.pick", return_value=str(self.xml)):
            self.assertTrue(self.request("load", dict(pick=True))["loaded"])
        with patch("bili_danmaku.hub.pick", return_value=""):
            self.assertFalse(self.request("load", dict(pick=True))["loaded"])
        self.request("load", dict(path=str(self.xml), preset="other"), 400)
        self.request("load", dict(path=str(self.folder)), 400)

    def phone_xml(self):
        item = dict(group_title="音乐", group_key="a"*24, kind="xml", name="手机.xml",
                    id="b"*24, size=self.xml.stat().st_size)
        self.hub.items[item["id"]] = item
        path = destination(self.root, item)[0]
        path.parent.mkdir()
        path.write_bytes(self.xml.read_bytes())
        path.with_suffix(".flv").touch()
        return item

    def test_handoffs(self):
        item = self.phone_xml()
        self.assertTrue(self.request("load", dict(id=item["id"]))["video"].endswith(".flv"))
        self.hub.recording.engine.remember(self.manifest)
        key = next(iter(self.hub.recording.engine.recent))
        self.assertEqual(self.request("load", dict(key=key))["xml"], str(self.xml))
        self.request("load", dict(key="not-listed"), 400)
        self.request("load", dict(id="not-listed"), 400)
        with patch("bili_danmaku.hub.open_tk") as launch:
            self.request("open-tk", dict(current=True))
            launch.assert_called_once_with(self.manifest)

    def test_search_cross_session(self):
        self.phone_xml()
        self.request("load", dict(key="input"))
        one = self.request("search", dict(query="安可", scope="current"))["results"]
        self.assertEqual(len(one), 1)
        self.assertTrue(one[0]["sc"] and one[0]["before"] and one[0]["after"])
        both = self.request("search", dict(query="散场", scope="all"))["results"]
        self.assertEqual(len(both), 2)
        self.assertEqual((both[1]["start_sec"], both[1]["end_sec"]), (155, 215))
        path = self.request("export-edl", dict(clips=both))["path"]
        self.assertIn("手机.flv", Path(path).read_text(encoding="utf-8-sig"))
        self.request("search", dict(query="  "), 400)

    def test_exports(self):
        m = self.request("load", dict(key="input"))
        result = self.request("export-ass", dict(font_size=44, lanes=5, emotes=False, sc=False,
                                                  hide_pure=True, start_sec=0, end_sec=1, offset=.5))
        ass = Path(result["path"]).read_text(encoding="utf-8-sig")
        self.assertIn("Microsoft YaHei,44", ass)
        self.assertIn("好听", ass)
        for text in ("开场", "安可", "散场"):
            self.assertNotIn(text, ass)
        whole = self.request("export-ass", {})
        self.assertNotEqual(result["path"], whole["path"])
        self.assertIn("散场", Path(whole["path"]).read_text(encoding="utf-8-sig"))
        rows = dict(clips=m["bookmarks"], fps=60)
        edl = Path(self.request("export-edl", rows)["path"]).read_text(encoding="utf-8-sig")
        self.assertIn("FCM: NON-DROP FRAME", edl)
        self.assertIn("live.mp4", edl)
        self.assertIn("点歌", self.request("timeline", rows)["text"])
        self.request("export-edl", dict(clips=[]), 400)
        self.request("export-ass", dict(uid="stale"), 400)

    def test_recap(self):
        self.request("recap-preview", expected=404)
        self.request("load", dict(key="input"))
        self.request("recap", {})
        png = self.request("recap-preview")
        self.assertTrue(png.startswith(b"\x89PNG"))
        self.assertEqual(png, Path(self.request("save-recap", {})["path"]).read_bytes())
        self.request("load", dict(key="input"))
        self.request("recap-preview", expected=404)

    def test_burn_validation_and_cancel(self):
        self.request("burn", {}, 400)
        self.request("load", dict(key="input"))
        for body in ({}, dict(clips=[]), dict(start_sec=1, end_sec=0), dict(start_sec=10, end_sec=20),
                     dict(start_sec=0, end_sec=1, lanes=0), dict(clips=[dict(source="untrusted",end_sec=1)])):
            self.request("burn", body, 400)

        def mock_job(*args, **kw):
            kw["progress_cb"](.4, "测试")
            kw["cancel_event"].wait(4)
            raise RuntimeError("取消")
        with patch("bili_danmaku.danmaku_tools.batch_burn", mock_job), \
                patch("bili_danmaku.danmaku_tools.find_ffmpeg", return_value="ffmpeg"):
            job = dict(start_sec=0, end_sec=2)
            self.request("burn", job)
            self.request("burn", job, 400)
            self.assertEqual(self.request("burn-status")["progress"], .4)
            self.request("burn-cancel", {})
            self.assertEqual(self.finish()["state"], "cancelled")

    def finish(self):
        for _ in range(200):
            status = self.request("burn-status")
            if status["state"] != "running":
                return status
            time.sleep(.05)
        self.fail("burn timeout")

    @unittest.skipUnless(find_ffmpeg(), "FFmpeg not available")
    def test_real_single_and_batch(self):
        subprocess.run([find_ffmpeg(), "-loglevel", "error", "-y", "-f", "lavfi", "-i",
                        "color=size=320x180:rate=12:duration=3", "-c:v", "libx264", str(self.video)], check=True)
        self.request("load", dict(key="input"))
        row = dict(start_sec=0, end_sec=2)
        for data, count in ((row,1), (dict(clips=[row,row]),2)):
            self.request("burn", data)
            done = self.finish()
            self.assertEqual(done["state"], "complete", done)
            self.assertEqual(len(done["paths"]), count)
            for p in done["paths"]:
                self.assertAlmostEqual(probe_video_duration(Path(p)), 2, delta=.25)
            with patch("os.startfile", create=True) as open_folder:
                self.request("open-dir", dict(burn=True))
                open_folder.assert_called_once_with(done["folder"])

