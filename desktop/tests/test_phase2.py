"""Offline integration tests. Use the same POCKET_TEST_CP as test_library for real JCA."""
import asyncio
from datetime import datetime, timezone, timedelta
from http.client import HTTPConnection
import json
import os
from pathlib import Path
import subprocess
import tempfile
import threading
import time
import unittest
from unittest.mock import AsyncMock, Mock, patch

from bili_danmaku.bili_api import BiliApiClient, RoomStatus, parse_play_info
from bili_danmaku.config import load_config
from bili_danmaku.danmaku_tools import load_session, find_ffmpeg
from bili_danmaku.desktop_engine import DesktopEngine, DEFAULTS
from bili_danmaku.hub import Hub, HubServer
from bili_danmaku.relay import Pairing
from bili_danmaku.sync_crypto import SyncRequest
from bili_danmaku.video_recorder import LiveVideoRecorder, DiskFull
from bili_danmaku.xml_writer import XmlSessionWriter


class CryptoTest(unittest.TestCase):
    @unittest.skipUnless(os.getenv("POCKET_TEST_CP"), "Android classes not configured")
    def test_jca_cross_platform(self):
        salt = "a" * 64
        for tamper in ("", "id", "nonce", "salt"):
            r = SyncRequest("pc", True, True)
            proc = subprocess.run([str(Path(os.environ["JAVA_HOME"])/"bin/java"), "-Dfile.encoding=UTF-8",
                "-cp", os.environ["POCKET_TEST_CP"], "com.mumaomeme.bilidanmaku.core.SyncInterop"],
                input=json.dumps(dict(r.body,salt=salt)), encoding="utf-8", stdout=subprocess.PIPE,
                check=True, timeout=15)
            bundle = json.loads(proc.stdout)
            self.assertNotIn("fixture", proc.stdout)
            if tamper:
                if tamper == "id":
                    r.id += "x"
                if tamper == "nonce":
                    bundle["nonce"] = "A"*16
                with self.assertRaises(ValueError):
                    r.decrypt("b"*64 if tamper=="salt" else salt, bundle)
            else:
                self.assertEqual(r.decrypt(salt,bundle)["name"], "跨端")
            with self.assertRaises(ValueError):
                r.decrypt(salt,bundle)


    @unittest.skipUnless(os.getenv("POCKET_TEST_CP"), "Android classes not configured")
    def test_real_relay(self):
        with tempfile.TemporaryDirectory() as folder:
            listener = Pairing("127.0.0.1",test_loopback=True)
            self.addCleanup(listener.close)
            with subprocess.Popen([str(Path(os.environ["JAVA_HOME"])/"bin/java"), "-cp",
                os.environ["POCKET_TEST_CP"], "com.mumaomeme.bilidanmaku.core.SyncBridge", folder],
                stdin=subprocess.PIPE, text=True) as proc:
                proc.stdin.write(listener.link+"\n")
                proc.stdin.flush()
                self.assertTrue(listener.closed.wait(8))
                peer = listener.client
                try:
                    request = peer.request_sync(True,False)
                    self.assertEqual(42,peer.poll_sync(request)["payload"]["rooms"][0]["room_id"])
                    self.assertEqual("expired",peer.poll_sync(request)["state"])
                    self.assertEqual("denied",peer.poll_sync(peer.request_sync(False,True))["state"])
                    self.assertTrue(peer.handoff(42)["stopped"])
                    self.assertFalse(peer.handoff(21)["stopped"])
                finally:
                    peer.disconnect()
                self.assertEqual(0,proc.wait(5))


class APITest(unittest.IsolatedAsyncioTestCase):
    async def test_following(self):
        api = BiliApiClient({"SESSDATA":"fixture"})
        api._request_json = AsyncMock(side_effect=[
            dict(code=0,data=dict(isLogin=True,uname="fixture",mid=1,vipType=2)),
            dict(code=0,data=dict(list=[dict(roomid=1,uid=5),dict(room_id=2,live_status=1)])),
            dict(code=0,data=dict(list=[dict(room_id=3),dict(roomid=1)],has_more=0))])
        result = await api.fetch_following_live_rooms()
        self.assertEqual([2,1,3],[r["room_id"] for r in result])
        self.assertEqual(3,api._request_json.await_count)
        with self.assertRaisesRegex(ValueError,"登录"):
            await BiliApiClient().fetch_following_live_rooms()

    async def test_play_info(self):
        codec = dict(codec_name="avc",base_url="/live",current_qn=400,accept_qn=[400],
                     url_info=[dict(host="https://cdn.invalid",extra="?a=b")])
        data = dict(playurl_info=dict(playurl=dict(stream=[dict(protocol_name="http_stream",
            format=[dict(format_name="flv",codec=[dict(codec,codec_name="hevc"),codec])])])))
        self.assertEqual("avc",parse_play_info(data)["codec_name"])
        api = BiliApiClient()
        api.ensure_wbi = AsyncMock(return_value="fixture")
        api._request_json = AsyncMock(side_effect=[dict(code=0,data={}),dict(code=0,data=data)])
        self.assertEqual(400,(await api.get_room_play_info(12))["current_qn"])
        self.assertIn("w_rid=",api._request_json.await_args.args[1])


class TempTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)


class VideoTest(TempTest):
    def setUp(self):
        super().setUp()
        self.writer = XmlSessionWriter.open_or_resume(self.root,room_id=1,uid=2,user_name="QA",
            room_title="QA",area="",parent_area="",live_start_utc=datetime.now(timezone.utc)-timedelta(seconds=10))
        self.addCleanup(lambda: None if self.writer._closed else self.writer.finalize())
        self.v = LiveVideoRecorder(self.writer,None,DEFAULTS)
        self.addCleanup(self.v.close_segment)

    def test_manual_size_reconnect_and_session(self):
        v = self.v
        for kind,data in [(9,b"\x17\0video"),(8,b"\xaf\0audio"),(9,b"\x27\1skip")]:
            v.feed(kind,data,100)
        self.assertFalse(v.file)
        v.feed(9,b"\x17\1start",1000,v.start+.5)
        v.split_now()
        v.feed(9,b"\x27\1delta",1900)
        self.assertEqual(1,len(v.meta.segments))
        v.feed(9,b"\x17\1second",2000)
        v.limit = 10
        v.feed(8,b"\xaf\1audio",2600)
        v.feed(9,b"\x17\1third",3000)
        v.close_segment()
        v.feed(9,b"\x17\1fourth",200,v.start+6)
        v.close_segment()
        session = load_session(self.writer.finalize().with_suffix(".session.json"))
        self.assertEqual(2,session.data["schema_version"])
        self.assertEqual(4,len(session.data["segments"]))
        self.assertEqual(2,len(session.data["gaps"]))
        self.assertAlmostEqual(6,session.data["gaps"][-1]["video_end_sec"],places=3)
        self.assertAlmostEqual(1,session.data["segments"][0]["video_duration_sec"])
        for part in session.data["segments"]:
            b = (self.root/part["video_file"]).read_bytes()
            self.assertTrue(b.startswith(b"FLV"))
            self.assertIn(b"\x17\0video",b)
            self.assertIn(b"\xaf\0audio",b)
            self.assertNotIn(b"skip",b)

    def test_disk_guard(self):
        with patch("bili_danmaku.video_recorder.shutil.disk_usage",return_value=Mock(free=1)):
            with self.assertRaises(DiskFull):
                self.v._guard()

    @unittest.skipUnless(find_ffmpeg(),"FFmpeg not available")
    def test_real_avc_aac_and_remux(self):
        ff = find_ffmpeg()
        flv = subprocess.check_output([ff,"-v","error","-f","lavfi","-i","testsrc2=s=160x90:r=10",
            "-f","lavfi","-i","sine=frequency=660","-t","3","-c:v","libx264","-g","10","-c:a","aac","-f","flv","pipe:1"])
        async def run():
            reader = asyncio.StreamReader()
            reader.feed_data(flv)
            reader.feed_eof()
            self.v.prefs = dict(DEFAULTS,video_format="mp4")
            self.v.limit = 1
            with self.assertRaises(asyncio.IncompleteReadError):
                await self.v.consume(reader)
            await self.v.finish()
        asyncio.run(run())
        self.assertEqual(3,len(self.v.closed))
        for part in self.v.closed:
            path = self.root / part["video_file"]
            self.assertEqual(".mp4",path.suffix)
            subprocess.run([ff,"-v","error","-xerror","-i",str(path),"-f","null","-"],check=True)


class EngineTest(TempTest):
    def setUp(self):
        super().setUp()
        self.engine = DesktopEngine(self.root/"config.json")
        self.addCleanup(self.engine.close)

    def test_desktop_recovery(self):
        from bili_danmaku.desktop_engine import session_lock, scan_sessions
        folder = self.engine.cfg.output_dir / "桌面_42_1234"
        with session_lock(folder):
            writer = XmlSessionWriter.open_or_resume(folder,room_id=42,uid=2,user_name="QA",
                room_title="QA",area="",parent_area="",live_start_utc=datetime.now(timezone.utc))
            writer.meta.bookmarks.append(dict(time_sec=5,start_sec=0,end_sec=10,title="saved"))
            writer.flush_meta()
            writer._fp.close()
            self.assertEqual([],scan_sessions(folder.parent))
        self.engine.initialize()
        session = load_session(next(iter(self.engine.recent.values())))
        self.assertEqual("saved",session.clips[0].title)

    def test_crud_sync(self):
        e = self.engine
        e.add_room("https://live.bilibili.com/1?foo","原名")
        e.add_rooms_batch([dict(room_id=2,alias="B")])
        e.toggle_room(1,False)
        r = SyncRequest("pc",True,False)
        data = dict(rooms=[dict(room_id=1,alias="新名"),dict(room_id=3)],cookie="ignored",
                    record_prefs=dict(video_format="mp4",record_video=True,output_dir="ignored"))
        self.assertEqual(3,e.import_sync(data,r,"merge")["rooms_total"])
        self.assertEqual("原名",e.rooms[1].alias)
        self.assertFalse(e.rooms[1].enabled)
        self.assertEqual(2,e.import_sync(data,r,"overwrite")["rooms_total"])
        self.assertEqual("新名",e.rooms[1].alias)
        self.assertEqual("mp4",e.prefs["video_format"])
        self.assertEqual(self.root/"output",e.cfg.output_dir)
        self.assertFalse((self.root/"cookie.txt").exists())
        e.import_sync(dict(rooms=[],rooms_included=False),r,"overwrite")
        self.assertEqual(2,len(e.rooms))
        e.remove_room(1)
        self.assertEqual(3,load_config(e.path).rooms[0].room_id)
        with self.assertRaises(ValueError):
            e.add_room("https://bad.invalid/123")

    def test_stop_during_handoff(self):
        e = self.engine
        e.add_room(42)
        waiting = threading.Event()
        errors = []
        async def video(v):
            waiting.set()
            await asyncio.Event().wait()
        async def xml(worker, *args):
            await worker.stop_event.wait()
        def takeover():
            try:
                e.takeover(42)
            except ValueError as exc:
                errors.append(str(exc))
        status = RoomStatus(42,123,"QA","live","","",1,datetime.now(timezone.utc))
        with patch.object(BiliApiClient,"get_room_status",AsyncMock(return_value=status)), \
                patch.object(LiveVideoRecorder,"run",video), \
                patch("bili_danmaku.desktop_engine.RoomWorker._run_session_loop",xml):
            thread = threading.Thread(target=takeover)
            thread.start()
            self.assertTrue(waiting.wait(3))
            start = time.monotonic()
            e.stop_all()
            thread.join(2)
            self.assertLess(time.monotonic()-start, 3)
            self.assertEqual(["电脑录制已停止，手机继续录制"],errors)

    def test_active_bookmark_and_split(self):
        async def fake(v):
            v.feed(9,b"\x17\0video",0)
            v.feed(9,b"\x17\1start",0)
            await asyncio.Event().wait()
        e = self.engine
        e.add_room(42)
        e.update_prefs(record_video=True, record_danmaku=False,video_split_mb=3)
        status = RoomStatus(42,123,"QA","live","","",1,datetime.now(timezone.utc))
        with patch.object(BiliApiClient,"get_room_status",AsyncMock(return_value=status)),patch.object(LiveVideoRecorder,"run",fake):
            e.start_all()
            e.takeover(42)
            e.bookmark_now(42,"hello")
            e.split_now(42)
            self.assertTrue(e.active[42].video.split)
            self.assertTrue(e.snapshot()["rooms"][0]["recording_video"])
            e.stop_all()
        self.assertFalse(e.snapshot()["running"])
        session = load_session(next(iter(e.recent.values())))
        self.assertEqual("hello",session.clips[0].title)
        self.assertEqual(1,len(session.data["segments"]))


class HubTest(TempTest):
    def setUp(self):
        super().setUp()
        self.hub = Hub(self.root,config_path=self.root/"config.json")
        self.addCleanup(self.hub.close)
        self.srv = HubServer(self.hub)
        self.addCleanup(self.srv.server_close)
        self.addCleanup(self.srv.shutdown)
        threading.Thread(target=self.srv.serve_forever,args=(.02,),daemon=True).start()

    def call(self,path,data=None,auth=True,code=200,origin=None):
        headers = {"Origin":origin or self.srv.origin}
        if auth:
            headers["X-Hub-Token"] = self.srv.token
        client = HTTPConnection(*self.srv.server_address,timeout=4)
        try:
            client.request("GET" if data is None else "POST","/api/"+path,
                           json.dumps(data) if data is not None else None,headers)
            resp = client.getresponse()
            raw = resp.read()
            self.assertEqual(code,resp.status)
            self.assertNotIn(b"fixture_secret",raw)
            self.assertNotIn(b"SESSDATA",raw)
            self.assertNotIn(b"bili_jct",raw)
            return json.loads(raw or b"{}")
        finally:
            client.close()

    def test_security(self):
        for endpoint,data in [("recorder/status",None),("sync/start",{}),("sync/state",None),
                              ("phone/handoff",{}),("recorder/cookie/set",{})]:
            self.call(endpoint,data,False,403)
            self.call(endpoint,data,True,403,"https://example.invalid")
        self.call("recorder/rooms/add",dict(room_id=12))
        self.assertEqual(12,self.call("recorder/status")["rooms"][0]["room_id"])
        self.call("recorder/cookie/set",dict(cookie="fixture_secret"),code=400)

    def test_handoff_after_local_video_ready(self):
        phone = self.hub.phone = Mock()
        phone.status.return_value = dict(full_library=True,recording_rooms=[dict(room_id=22,alias="Room")])
        e = self.hub.recording.engine
        async def video(v):
            v.feed(9,b"\x17\0config",0)
            v.feed(9,b"\x17\1frame",0)
            await asyncio.Event().wait()
        async def xml(worker,*args):
            await worker.stop_event.wait()
        def handoff(rid):
            self.assertTrue(e.snapshot()["rooms"][0]["recording_video"])
            return dict(ok=True,stopped=True)
        phone.handoff.side_effect = handoff
        status = RoomStatus(22,123,"Room","live","","",1,datetime.now(timezone.utc))
        with patch.object(BiliApiClient,"get_room_status",AsyncMock(return_value=status)), \
                patch.object(LiveVideoRecorder,"run",video), \
                patch("bili_danmaku.desktop_engine.RoomWorker._run_session_loop",xml):
            self.hub.detail = dict(recording_rooms=[dict(room_id=22,live=True),dict(room_id=23,live=True)])
            self.assertTrue(self.call("phone/handoff",dict(room_id=22))["stopped"])
            self.assertEqual([23], [r["room_id"] for r in self.call("recorder/status")["rooms"] if r["phone_recording"]])
            self.call("recorder/stop",{})
        self.assertFalse(e.prefs["record_video"])
        self.assertGreater(e.snapshot()["total_video_bytes"],0)

    def test_private_sync(self):
        phone = self.hub.phone = Mock()
        phone.request_sync.return_value = SyncRequest("pc",True,True)
        secret = "SESSDATA=fixture_secret; bili_jct=fixture_secret"
        phone.poll_sync.side_effect = [dict(state="pending"),dict(state="approved",
            payload=dict(cookie=secret,rooms=[dict(room_id=42)])),dict(state="denied"),dict(state="expired")]
        with patch.object(BiliApiClient,"get_nav_user",AsyncMock(return_value=dict(logged_in=True,uid=7,uname="QA",vip_type=0))):
            self.call("sync/start",dict(want_cookie=True))
            self.assertEqual("pending",self.call("sync/state")["state"])
            result = self.call("sync/state")
            self.assertEqual(result,self.call("sync/state"))
            self.assertEqual(2,phone.poll_sync.call_count)
            self.assertEqual("QA",result["uname"])
            self.assertTrue(result["cookie_synced"])
            self.assertEqual(secret,(self.root/"cookie.txt").read_text())
            self.call("recorder/status")
            self.call("recorder/cookie/status")
            self.call("recorder/cookie/clear",{})
            self.assertEqual("",(self.root/"cookie.txt").read_text())
            for state in ("denied","expired"):
                self.call("sync/start",{})
                self.assertEqual(state,self.call("sync/state")["state"])
            self.assertNotIn("fixture_secret",(self.root/"config.json").read_text())
