import hashlib
import json
import tempfile
import threading
import unittest
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

from bili_danmaku.danmaku_tools import (Clip, analyze_highlights, batch_burn, cmx_edl, load_session,
    parse_danmaku_xml_text, route_clip, search_xml, timeline)
from bili_danmaku.relay import Relay, destination
from bili_danmaku.xml_writer import XmlSessionWriter


def row(time, user, text):
    return f'<d p="{time},1,25,1,0,0,,-1" uid="{user}" user="观众{user}">{text}</d>'


class Upgrade(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.xml = self.root/"live.xml"
        self.xml.write_text("<i>"+row(2,1,"起因")+row(15,2,"哈哈哈")+
            '<sc ts="16" user="星星" price="30">加油</sc></i>',encoding="utf-8")

    def test_presets(self):
        doc = parse_danmaku_xml_text("<i>"+row(10,1,"中奖")*100+row(10,2,"中奖")*100+
            "".join(row(70,i,"哈哈哈") for i in range(50))+"</i>")
        for preset in ["standard","singing"]:
            report = analyze_highlights(doc,preset=preset)
            self.assertEqual(len(report.moments),1)
            self.assertGreater(report.moments[0].peak_xml_sec,60)
        doc = parse_danmaku_xml_text("<i>"+row(3,3,"好听")+"</i>")
        self.assertGreater(analyze_highlights(doc,preset="singing").moments[0].score,analyze_highlights(doc).moments[0].score)

    def test_context(self):
        (self.root/"two.xml").write_bytes(self.xml.read_bytes())
        for query,field in [("哈哈","text"),("观众2","user"),("星星","sc")]:
            hits = search_xml(self.root.glob("*.xml"),query,field)
            self.assertEqual(len(hits),2)
            if field!="sc":
                self.assertIn("起因",hits[0].before[0])
                self.assertIn("SC",hits[0].after[0])
            self.assertIs(hits[0].clip().source,hits[0].session)

    def test_writer_chapters(self):
        w = XmlSessionWriter.open_or_resume(self.root,room_id=1,uid=1,user_name="测试",
            room_title="开场",area="音乐",parent_area="",live_start_utc=datetime.now(timezone.utc))
        for title in ("歌回","歌回"):
            w.update_metadata(room_title=title,chapter=True)
        self.assertEqual(len(json.loads(w.meta_path.read_text(encoding="utf-8"))["chapters"]),1)
        doc = load_session(w.finalize().with_suffix(".session.json"))
        self.assertEqual(doc.data["schema_version"],2)
        self.assertIn("【章节】歌回",timeline([],doc.data))

    def session(self):
        for name in ("a","b"):
            (self.root/(name+".mp4")).touch()
        path = self.root/"session.json"
        data = dict(schema_version=2,xml_file=self.xml.name,record_offset_sec=10,
            segments=[dict(index=i,video_file=name+".mp4",xml_start_sec=a,xml_end_sec=a+10,
                           record_offset_sec=a,video_duration_sec=10) for i,(name,a) in enumerate([("a",10),("b",23)],1)],
            gaps=[dict(start_sec=20,end_sec=23,video_start_sec=10,video_end_sec=13,reason="重连")],
            chapters=[dict(time_sec=15,title="第二章",area="游戏")],
            bookmarks=[dict(time_sec=t,start_sec=t-1,end_sec=t+1,title="精彩") for t in [3,15]])
        path.write_text(json.dumps(data),encoding="utf-8")
        return load_session(path)

    def test_segment_routing(self):
        s = self.session()
        calls = []
        def burn(file,xml,target,**kw):
            calls.append((file.name,kw["start_sec"],kw["end_sec"],kw["time_offset_sec"]))
            target.write_bytes(b"ok")
        with patch("bili_danmaku.danmaku_tools.burn_danmaku_video",side_effect=burn), \
                patch("bili_danmaku.danmaku_tools.probe_video_duration",return_value=10):
            batch_burn(s,self.root)
        self.assertEqual(calls,[("a.mp4",2,4,10),("b.mp4",1,3,23)])
        edl = cmx_edl(s.clips,s.video,30,s)
        self.assertIn("b.mp4",edl)
        self.assertIn("PURPLE 章节 第二章",edl)
        self.assertIn("00:00:01:00 00:00:03:00",edl)

    def test_gap_and_missing(self):
        s = self.session()
        self.assertFalse(route_clip(s,Clip(9,8,10,"")).warning)
        self.assertIn("跨缺口",route_clip(s,Clip(11,9,14,"")).warning)
        (self.root/"b.mp4").unlink()
        with self.assertRaisesRegex(ValueError,"缺画面"):
            batch_burn(s,self.root)

    def test_loopback_transfer(self):
        token = "a"*64
        body = self.xml.read_bytes()
        sha = hashlib.sha256(body).hexdigest()
        item = dict(name="one.xml",size=len(body),id="1"*24,kind="xml",group_key="2"*24,group_title="one",modified_ms=1)
        ranges = []
        class Phone(BaseHTTPRequestHandler):
            def log_message(self,*args):
                pass
            def do_GET(self):
                if self.headers.get("Authorization") != "Bearer "+token:
                    self.send_error(403)
                    return
                part = self.headers.get("Range")
                self.send_response(206 if part else 200)
                if self.path.startswith("/hash/"):
                    data = json.dumps(dict(sha256=item.get("sha256",sha))).encode()
                elif self.path=="/library":
                    data = json.dumps(dict(files=[item])).encode()
                else:
                    data = body
                    if part:
                        ranges.append(part)
                        data = body[11:]
                        self.send_header("Content-Range",f"bytes 11-{len(body)-1}/{len(body)}")
                self.send_header("Content-Length",str(len(data)))
                self.end_headers()
                self.wfile.write(data)
        with ThreadingHTTPServer(("127.0.0.1",0),Phone) as server:
            thread = threading.Thread(target=server.serve_forever,daemon=True)
            thread.start()
            try:
                client = Relay("127.0.0.1",server.server_port,token,"phone","127.0.0.1",True)
                target,part = destination(self.root,item)
                target.parent.mkdir()
                pause = threading.Event()
                pause.set()
                with self.assertRaisesRegex(ValueError,"保留断点"):
                    client.receive(self.root,client.manifest(),cancel=pause)
                self.assertFalse(target.exists())
                part.write_bytes(body[:11])
                client.receive(self.root,client.manifest())
                self.assertEqual(ranges,["bytes=11-"])
                self.assertEqual(target.read_bytes(),body)
                item.update(name="bad.xml",sha256="0"*64)
                with self.assertRaisesRegex(ValueError,"SHA-256"):
                    client.receive(self.root,client.manifest())
                self.assertFalse((target.parent/"bad.xml").exists())
                item.update(name="../bad.xml")
                with self.assertRaises(ValueError):
                    client.manifest()
            finally:
                server.shutdown()
                thread.join()
