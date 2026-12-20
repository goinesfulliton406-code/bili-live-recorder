"""Unit tests for Desktop highlight analysis, XML->ASS conversion, and burn_tool CLI."""

from __future__ import annotations

import io
import os
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

from PIL import Image

from bili_danmaku.danmaku_tools import (
    analyze_highlights,
    convert_xml_to_ass,
    encode_image_to_vector_emote,
    format_highlights_text,
    is_allowed_emote_url,
    load_danmaku_xml,
    parse_danmaku_xml_text,
    parse_time_spec,
)
import burn_tool


class TestDanmakuTools(unittest.TestCase):
    def test_xml_parsing_metadata_offset_and_repair(self) -> None:
        raw = "\ufeff" + """<i>
  <metadata>
    <user_name>沐毛Meme</user_name>
    <room_id>1967212929</room_id>
    <room_title>测试 &lt;切片&gt;</room_title>
    <live_start_time>2026-11-18T02:00:00.000Z</live_start_time>
    <record_start_time>2026-11-18T02:10:00.000Z</record_start_time>
    <live_end_time>2026-11-18T03:00:00.000Z</live_end_time>
  </metadata>
  <d p="610.500,1,25,16777215,1794968056434,0,,-1" uid="1" user="A">1 < 2 &amp; Q&A</d>
  <d p="615.000,1,25,16746496,1794968061000,0,,-1" uid="2" user="B">你好 [https://i0.hdslb.com/bfs/live/e1.png]</d>
  <sc ts="620.000" uid="3" user="老板" price="50">加油 & 冲呀</sc>
  <gift ts="621.000" uid="4" user="路人" giftname="辣条" giftcount="1" cointype="silver" price="100"></gift>
</i>"""
        doc = parse_danmaku_xml_text(raw)
        self.assertEqual(doc.metadata.user_name, "沐毛Meme")
        self.assertEqual(doc.metadata.room_title, "测试 <切片>")
        self.assertAlmostEqual(doc.metadata.auto_record_offset_sec, 600.0)
        self.assertAlmostEqual(doc.duration_sec, 3600.0)
        self.assertEqual(len(doc.danmakus), 2)
        self.assertEqual(doc.danmakus[0].body, "1 < 2 & Q&A")
        self.assertEqual(doc.danmakus[1].color, 16746496)
        self.assertEqual(len(doc.super_chats), 1)
        self.assertEqual(doc.super_chats[0].message, "加油 & 冲呀")
        self.assertEqual(doc.gift_count, 1)
        self.assertEqual(doc.image_emote_count, 1)

    def test_highlight_analysis_and_hotwords(self) -> None:
        parts = [
            "<i><metadata>",
            "<room_title>高能切片测试</room_title>",
            "<live_start_time>2026-11-18T02:00:00Z</live_start_time>",
            "<record_start_time>2026-11-18T02:01:00Z</record_start_time>",
            "<live_end_time>2026-11-18T02:10:00Z</live_end_time>",
            "</metadata>",
        ]
        for i in range(18):
            t = 120.0 + i * 0.4
            body = "哈哈哈哈 [https://i0.hdslb.com/bfs/live/test.png]" if i % 3 == 0 else "哈哈哈哈哈"
            parts.append(f'<d p="{t:.3f},1,25,16777215,1700000000000,0,,-1" uid="{i}" user="U{i}">{body}</d>')
        parts.append('<sc ts="125.0" uid="99" user="金主" price="100">太好笑了</sc>')
        for i in range(10):
            t = 320.0 + i * 0.6
            parts.append(f'<d p="{t:.3f},1,25,16777215,1700000000000,0,,-1" uid="5{i}" user="V{i}">草草草 [dog]</d>')
        parts.append("</i>")

        doc = parse_danmaku_xml_text("\n".join(parts))
        report = analyze_highlights(doc, use_record_offset=True, top_n=5)
        self.assertAlmostEqual(report.record_offset_sec, 60.0)
        self.assertGreaterEqual(len(report.moments), 2)

        top1 = report.moments[0]
        self.assertEqual(top1.rank, 1)
        self.assertTrue(110.0 <= top1.peak_xml_sec <= 135.0)
        self.assertTrue(top1.display_start_sec < top1.xml_start_sec)
        self.assertTrue(any("哈哈" in w for w in top1.hotwords))
        self.assertFalse(any("https://" in w for w in top1.hotwords))

        top2 = report.moments[1]
        self.assertTrue(any(w in ("草", "[dog]") for w in top2.hotwords))

        summary = format_highlights_text(report, "高能切片测试")
        self.assertIn("Top ", summary)
        self.assertIn("¥100", summary)

    def test_ass_conversion_offline_burst_slice_and_vector_emote(self) -> None:
        self.assertTrue(is_allowed_emote_url("https://i0.hdslb.com/bfs/live/abc.png"))
        self.assertFalse(is_allowed_emote_url("http://i0.hdslb.com/bfs/live/abc.png"))
        self.assertFalse(is_allowed_emote_url("https://evil.example/a.png"))

        # Synthetic 6x4 RGBA emote image
        im = Image.new("RGBA", (6, 4), (0, 0, 0, 0))
        for x in range(0, 4):
            im.putpixel((x, 1), (255, 0, 0, 255))
        for x in range(2, 6):
            im.putpixel((x, 2), (0, 128, 255, 200))
        asset = encode_image_to_vector_emote(im, emote_size=52)
        self.assertIsNotNone(asset)
        assert asset is not None
        self.assertEqual(asset["width"], 10)
        self.assertEqual(len(asset["drawings"]), 2)

        xml_lines = [
            "<i><metadata><room_title>ASS 测试</room_title></metadata>",
            '<d p="10.0,1,25,16746496,1700000000000,0,,-1" uid="1" user="A">{hello} [https://i0.hdslb.com/bfs/live/e1.png]</d>',
            '<d p="11.0,1,25,16777215,1700000001000,0,,-1" uid="2" user="B">[https://i0.hdslb.com/bfs/live/e1.png]</d>',
            '<sc ts="12.0" uid="3" user="老板" price="50">加油</sc>',
        ]
        for i in range(36):
            xml_lines.append(f'<d p="30.0,1,25,16777215,1700000030000,0,,-1" uid="b{i}" user="U{i}">爆屏弹幕{i}</d>')
        xml_lines.append("</i>")
        doc = parse_danmaku_xml_text("\n".join(xml_lines))

        offline = convert_xml_to_ass(doc, lanes=6, enable_emotes=False)
        self.assertEqual(offline.comment_count, 38)
        self.assertEqual(offline.sc_count, 1)
        self.assertEqual(offline.fallback_emote_count, 2)
        self.assertIn(r"\c&H0088FF&", offline.ass_content)
        self.assertIn("｛hello｝ [表情]", offline.ass_content)
        self.assertIn("SC(¥50) 老板：加油", offline.ass_content)

        hide_pure = convert_xml_to_ass(doc, lanes=6, enable_emotes=False, hide_pure_emote=True)
        self.assertEqual(hide_pure.comment_count, 37)

        with tempfile.TemporaryDirectory() as tmp:
            ass_out = Path(tmp) / "slice.ass"
            sliced = convert_xml_to_ass(
                doc,
                out_ass_path=ass_out,
                start_sec=10.0,
                end_sec=15.0,
                enable_emotes=True,
                preloaded_assets={"https://i0.hdslb.com/bfs/live/e1.png": asset},
            )
            self.assertEqual(sliced.comment_count, 2)
            self.assertEqual(sliced.sc_count, 1)
            self.assertEqual(sliced.vector_emote_count, 2)
            self.assertIn("Dialogue: 0,0:00:00.00,", sliced.ass_content)
            self.assertIn("Dialogue: 1,0:00:00.00,", sliced.ass_content)
            self.assertIn(r"\p1}", sliced.ass_content)
            self.assertNotIn("爆屏弹幕", sliced.ass_content)
            raw_bytes = ass_out.read_bytes()
            self.assertEqual(raw_bytes[:3], b"\xef\xbb\xbf")

    def test_parse_time_spec_and_cli_modes(self) -> None:
        self.assertIsNone(parse_time_spec(""))
        self.assertAlmostEqual(parse_time_spec("75.5") or 0.0, 75.5)
        self.assertAlmostEqual(parse_time_spec("02:15") or 0.0, 135.0)
        self.assertAlmostEqual(parse_time_spec("1:01:05.5") or 0.0, 3665.5)
        with self.assertRaises(ValueError):
            parse_time_spec("-5")

        with tempfile.TemporaryDirectory() as tmp:
            tmp_dir = Path(tmp)
            xml_file = tmp_dir / "sample.xml"
            xml_file.write_text(
                """<i>
  <metadata>
    <room_title>CLI 测试</room_title>
    <live_start_time>2026-11-18T02:00:00Z</live_start_time>
    <record_start_time>2026-11-18T02:00:00Z</record_start_time>
    <live_end_time>2026-11-18T02:03:00Z</live_end_time>
  </metadata>
  <d p="12.0,1,25,16777215,1700000012000,0,,-1" uid="1" user="A">哈哈哈哈</d>
  <d p="13.0,1,25,16777215,1700000013000,0,,-1" uid="2" user="B">哈哈哈哈</d>
</i>""",
                encoding="utf-8",
            )
            buf = io.StringIO()
            with redirect_stdout(buf):
                rc = burn_tool.main(["--xml", str(xml_file), "--highlights"])
            self.assertEqual(rc, 0)
            self.assertIn("Top ", buf.getvalue())

            ass_file = tmp_dir / "cli_out.ass"
            buf2 = io.StringIO()
            with redirect_stdout(buf2):
                rc2 = burn_tool.main(["--xml", str(xml_file), "--ass-only", "--no-emotes", "-o", str(ass_file)])
            self.assertEqual(rc2, 0)
            self.assertTrue(ass_file.is_file())
            self.assertIn("ASS 已导出", buf2.getvalue())

    def test_real_sample_xml_if_present(self) -> None:
        sample_env = os.environ.get("BILI_SAMPLE_XML", "").strip()
        if not sample_env:
            return
        sample = Path(sample_env)
        if not sample.is_file():
            return
        doc = load_danmaku_xml(sample)
        self.assertGreater(len(doc.danmakus), 1000)
        report = analyze_highlights(doc)
        self.assertGreater(len(report.moments), 0)
        res = convert_xml_to_ass(doc, enable_emotes=False)
        self.assertGreater(res.comment_count, 1000)


if __name__ == "__main__":
    unittest.main()
