import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from PIL import Image
import burn_tool
from bili_danmaku.danmaku_tools import (
    Clip, batch_burn, cmx_edl, load_session, timeline, load_danmaku_xml, recap_card, convert_xml_to_ass
)


class PocketTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.path = self.root / "session.json"
        self.xml = self.root / "回放.xml"
        self.xml.write_text('<i><metadata><room_title>一场测试</room_title></metadata>'
                            '<d p="13.125,1,25,16777215,0,0,,-1">你好</d>'
                            '<d p="15,1,25,16777215,0,0,,-1">边界</d></i>',encoding="utf-8")
        self.data = dict(schema_version=1,xml_file=self.xml.name,video_file="回放.flv",record_offset_sec=10,
                         bookmarks=[dict(time_sec=4,start_sec=3,end_sec=5,title="哈哈 / 好")],
                         highlights=[dict(time_sec=5,start_sec=4,end_sec=6,title="高能")])
        self.write()

    def write(self):
        self.path.write_text(json.dumps(self.data),encoding="utf-8")

    def test_matching_and_offset(self):
        (self.root/"回放.mp4").touch()
        session = load_session(self.path)
        self.assertEqual(session.video.name, "回放.mp4")
        self.assertTrue(session.clips[0].manual)
        self.assertFalse(session.clips[1].manual)
        ass = convert_xml_to_ass(load_danmaku_xml(session.xml),time_offset_sec=session.offset,
                                 start_sec=3,end_sec=5,enable_emotes=False)
        self.assertEqual(ass.comment_count,1)
        self.assertIn("你好",ass.ass_content)
        self.assertNotIn("边界",ass.ass_content)

    def test_path_escape_and_invalid_data(self):
        for key,value in (("video_file","../outside.mp4"),("xml_file","C:\\outside.xml"),
                          ("schema_version",3),("record_offset_sec",float("inf"))):
            with self.subTest(key=key):
                self.path.write_text(json.dumps({**self.data,key:value}),encoding="utf-8")
                with self.assertRaises(ValueError):
                    load_session(self.path)
        with self.assertRaises(ValueError):
            Clip.from_row(dict(start_sec=30,end_sec=20),False)

    def test_edl_and_timeline(self):
        rows = load_session(self.path).clips
        edl = cmx_edl(rows,"回放.mp4",25)
        self.assertIn("01:00:02:00 01:00:04:00",edl)
        self.assertIn("00:00:03:00 00:00:05:00",edl)
        self.assertIn("* FROM CLIP NAME: 回放.mp4",edl)
        self.assertEqual(timeline(rows[::-1]),"00:00:04 哈哈 / 好\n00:00:05 高能\n")
        self.assertEqual(Clip.from_row(dict(time_sec=60),True).start_sec,15)
        with self.assertRaises(ValueError):
            cmx_edl(rows,None,0)

    def test_batch_uses_segment_ranges_without_overwriting(self):
        (self.root/"回放.mp4").touch()
        session = load_session(self.path)
        def burn(video,xml,target,**kw):
            self.assertEqual(kw["time_offset_sec"],10)
            target.write_bytes(b"result")
        with patch("bili_danmaku.danmaku_tools.burn_danmaku_video",side_effect=burn), \
                patch("bili_danmaku.danmaku_tools.probe_video_duration",return_value=10):
            a = batch_burn(session,self.root)
            b = batch_burn(session,self.root)
        self.assertEqual(len(a),2)
        self.assertNotEqual(a[0][0],b[0][0])
        self.assertEqual(a[0][0].parent,self.root)
        self.assertTrue(a[0][0].is_file())

    def test_cli_exports_and_long_text(self):
        png = self.root/"战报.png"
        rc = burn_tool.main(["--session",str(self.path),"--edl","--timeline","--select","1",
                             "--recap-card",str(png),"-o",str(self.root)])
        self.assertEqual(rc,0)
        self.assertEqual((self.root/"空降评论.txt").read_text(encoding="utf-8"),"00:00:04 哈哈 / 好\n")
        with Image.open(png) as im:
            self.assertEqual(im.width,1080)
            h = im.height
        self.xml.write_text("<i><metadata><room_title>"+"长标题"*30+"</room_title></metadata>"
                            '<sc ts="1" price="99" user="来宾">'+"完整留言"*100+"</sc></i>",encoding="utf-8")
        recap_card(load_danmaku_xml(self.xml),png)
        with Image.open(png) as im:
            self.assertGreater(im.height,h)
            self.assertEqual(im.getpixel((0,im.height-1)),(246,247,250))
