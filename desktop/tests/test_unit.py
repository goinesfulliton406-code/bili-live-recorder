"""Unit tests for Bilibili live danmaku recorder and burn_danmaku.py compatibility."""

from __future__ import annotations

import html
import json
import re
import tempfile
import unittest
import xml.etree.ElementTree as ET
import zlib
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlparse

import brotli

from bili_danmaku.bili_api import compute_mixin_key, parse_live_time, sign_wbi
from bili_danmaku.config import load_config, parse_cookie_string
from bili_danmaku.parser import (
    DanmakuEvent,
    GiftEvent,
    SuperChatEvent,
    build_xml_filename,
    parse_live_command,
)
from bili_danmaku.protocol import (
    OP_AUTH_REPLY,
    OP_HEARTBEAT_REPLY,
    OP_SEND_MSG_REPLY,
    PROTO_BROTLI,
    PROTO_JSON,
    PROTO_ZLIB,
    build_auth_packet,
    build_heartbeat_packet,
    pack_packet,
    unpack_packets,
)
from bili_danmaku.xml_writer import XmlSessionWriter, recover_orphaned_sessions

IMAGE_RE = re.compile(r"\[(https?://[^\]\s]+)\]")
PREPARE_D_RE = re.compile(r'<d\s+p="([^"]+)"[^>]*>(.*?)</d>', re.S)


def validate_xml_compatible_with_burn_danmaku(xml_path: Path) -> dict[str, int]:
    """Run exact XML validations mirroring burn_danmaku.py and prepare.py."""
    raw = xml_path.read_text(encoding="utf-8-sig")

    # 1. Direct strict XML parse (must succeed without repairs)
    direct_tree = ET.fromstring(raw)

    # 2. burn_danmaku.py repair regex + ET.fromstring
    repaired = re.sub(
        r"(<(?:d|sc)\b[^>]*>)(.*?)(</(?:d|sc)>)",
        lambda m: m[1] + html.escape(html.unescape(m[2]), quote=False) + m[3],
        raw,
        flags=re.S,
    )
    tree = ET.fromstring(repaired)
    assert tree.tag == "i"
    assert direct_tree.tag == "i"

    # 3. Metadata checks
    meta = tree.find("metadata")
    assert meta is not None
    required_meta = (
        "user_name",
        "room_id",
        "room_title",
        "area",
        "parent_area",
        "live_start_time",
        "record_start_time",
        "live_end_time",
        "recorder",
    )
    for tag in required_meta:
        el = meta.find(tag)
        assert el is not None, f"Missing metadata tag: {tag}"
        if tag in ("live_start_time", "record_start_time", "live_end_time"):
            val = (el.text or "").strip()
            assert val.endswith("Z"), f"{tag} must end with Z: {val}"
            datetime.fromisoformat(val.replace("Z", "+00:00"))

    # 4. burn_danmaku.py <d> and <sc> parsing rules
    d_count = 0
    emote_count = 0
    for d in tree.iter("d"):
        p = d.attrib["p"].split(",")
        assert len(p) >= 5
        assert int(p[1]) == 1, f"p[1] must be 1, got {p[1]}"
        float(p[0])
        int(p[3])
        body = "".join(d.itertext())
        for m in IMAGE_RE.finditer(body):
            emote_count += 1
            host = urlparse(m[1]).hostname
            assert host in ("i0.hdslb.com", "i1.hdslb.com", "i2.hdslb.com"), f"Unexpected emote host: {m[1]}"
        d_count += 1

    sc_count = 0
    for sc in tree.iter("sc"):
        float(sc.attrib["ts"])
        float(sc.attrib["price"])
        sc_count += 1

    gift_count = sum(1 for _ in tree.iter("gift"))

    # 5. prepare.py regex extraction check
    entries = PREPARE_D_RE.findall(raw)
    assert len(entries) == d_count
    for p_str, _body in entries:
        float(p_str.split(",")[0])

    return {"d": d_count, "emotes": emote_count, "sc": sc_count, "gift": gift_count}


class TestConfigAndWbi(unittest.TestCase):
    def test_cookie_parsing_and_config_loading(self) -> None:
        cookies = parse_cookie_string("Cookie: SESSDATA=secret123; buvid3=ABC-123; empty=; DedeUserID=42")
        self.assertEqual(cookies["SESSDATA"], "secret123")
        self.assertEqual(cookies["buvid3"], "ABC-123")
        self.assertEqual(cookies["DedeUserID"], "42")

        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "cookie.txt").write_text("# comment\nSESSDATA=tok\nDedeUserID=999\n", encoding="utf-8")
            cfg_path = root / "config.json"
            cfg_path.write_text(
                json.dumps(
                    {
                        "rooms": [{"room_id": 1967212929, "uid": 1848752274, "alias": "沐毛Meme"}],
                        "output_dir": "out",
                        "cookie_file": "cookie.txt",
                    }
                ),
                encoding="utf-8",
            )
            cfg = load_config(cfg_path)
            self.assertEqual(cfg.output_dir, (root / "out").resolve())
            self.assertEqual(cfg.rooms[0].room_id, 1967212929)
            loaded = cfg.load_cookies()
            self.assertEqual(loaded["SESSDATA"], "tok")
            self.assertEqual(loaded["DedeUserID"], "999")

    def test_wbi_mixin_and_sign(self) -> None:
        img = "https://i0.hdslb.com/bfs/wbi/7cd084941338484aae1ad9425b84077c.png"
        sub = "https://i0.hdslb.com/bfs/wbi/4932caff0ff746eab6f01bf08b70ac45.png"
        mixin = compute_mixin_key(img, sub)
        self.assertEqual(mixin, "ea1db124af3c7062474693fa704f4ff8")
        qs = sign_wbi({"id": 1967212929, "type": 0, "note": "a!b'c()*"}, mixin, wts=1700000000)
        self.assertIn("id=1967212929", qs)
        self.assertIn("note=abc", qs)
        self.assertIn("wts=1700000000", qs)
        self.assertIn("w_rid=", qs)

    def test_parse_live_time(self) -> None:
        dt_epoch = parse_live_time(1794968031)
        self.assertEqual(dt_epoch, datetime(2026, 11, 18, 2, 13, 51, tzinfo=timezone.utc))
        dt_cst = parse_live_time("2026-11-18 10:13:51")
        self.assertEqual(dt_cst, datetime(2026, 11, 18, 2, 13, 51, tzinfo=timezone.utc))
        self.assertIsNone(parse_live_time("0000-00-00 00:00:00"))
        self.assertIsNone(parse_live_time(-62170012800))


class TestProtocol(unittest.TestCase):
    def test_auth_and_heartbeat_packets(self) -> None:
        pkt = build_auth_packet(1967212929, "tok123", uid=0, buvid="b3")
        self.assertGreater(len(pkt), 16)
        hb = build_heartbeat_packet()
        self.assertEqual(len(hb), 16 + len(b"[object Object]"))

    def test_unpack_json_zlib_brotli_and_auth(self) -> None:
        msg1 = pack_packet(json.dumps({"cmd": "DANMU_MSG", "info": []}).encode("utf-8"), OP_SEND_MSG_REPLY, PROTO_JSON)
        msg2 = pack_packet(json.dumps({"cmd": "LIVE", "roomid": 1}).encode("utf-8"), OP_SEND_MSG_REPLY, PROTO_JSON)
        combined = msg1 + msg2

        z_pkt = pack_packet(zlib.compress(combined), OP_SEND_MSG_REPLY, PROTO_ZLIB)
        br_pkt = pack_packet(brotli.compress(combined), OP_SEND_MSG_REPLY, PROTO_BROTLI)
        auth_reply = pack_packet(b'{"code":0}', OP_AUTH_REPLY, PROTO_JSON)
        hb_reply = pack_packet((12345).to_bytes(4, "big"), OP_HEARTBEAT_REPLY, 1)

        out = unpack_packets(auth_reply + hb_reply + z_pkt + br_pkt)
        self.assertEqual(out[0], (OP_AUTH_REPLY, {"code": 0}))
        self.assertEqual(out[1], (OP_HEARTBEAT_REPLY, 12345))
        self.assertEqual(len(out), 6)
        self.assertEqual(out[2][1]["cmd"], "DANMU_MSG")
        self.assertEqual(out[5][1]["cmd"], "LIVE")

    def test_unpack_corrupt_graceful(self) -> None:
        bad_json = pack_packet(b"{bad json", OP_SEND_MSG_REPLY, PROTO_JSON)
        good_json = pack_packet(b'{"cmd":"PREPARING"}', OP_SEND_MSG_REPLY, PROTO_JSON)
        out = unpack_packets(bad_json + good_json)
        self.assertEqual(len(out), 1)
        self.assertEqual(out[0][1]["cmd"], "PREPARING")


class TestParserAndXmlWriter(unittest.TestCase):
    def setUp(self) -> None:
        self.live_start = datetime(2026, 11, 18, 2, 13, 51, tzinfo=timezone.utc)
        self.live_start_ms = int(self.live_start.timestamp() * 1000)

    def test_filename_cst_and_sanitization(self) -> None:
        fn = build_xml_filename("沐毛Meme", 1848752274, self.live_start, '标题:<测试>/a|b?"*')
        self.assertTrue(fn.startswith("沐毛Meme_1848752274_20261118-101351_"))
        self.assertTrue(fn.endswith(".xml"))
        for bad in '<>:"/\\|?*':
            self.assertNotIn(bad, fn)

    def test_danmaku_text_emote_color_mode_escaping(self) -> None:
        # Mode 5 (top) must still serialize p[1] == 1; < & control chars sanitized
        ev = parse_live_command(
            {
                "cmd": "DANMU_MSG:4:0:2:2:2:0",
                "info": [
                    [0, 5, 25, 16772431, self.live_start_ms + 25434, 0, 0, "", 0, 0, 0, "", 0, "{}"],
                    "a < b & c\x00\x0b\n[dog]",
                    [1623429100, '赖"空&寂'],
                ],
            },
            self.live_start_ms,
        )
        self.assertIsInstance(ev, DanmakuEvent)
        assert isinstance(ev, DanmakuEvent)
        line = ev.to_xml_line()
        self.assertIn('p="25.434,1,25,16772431,', line)
        self.assertIn("a &lt; b &amp; c [dog]", line)
        self.assertNotIn("\x00", line)
        self.assertNotIn("\x0b", line)
        self.assertIn('user="赖&quot;空&amp;寂"', line)

        # Standalone image emote (http -> https)
        emote_ev = parse_live_command(
            {
                "cmd": "DANMU_MSG",
                "info": [
                    [
                        0,
                        4,
                        25,
                        16777215,
                        self.live_start_ms + 52921,
                        0,
                        0,
                        "",
                        0,
                        0,
                        0,
                        "",
                        1,
                        {"url": "http://i0.hdslb.com/bfs/live/a8f6de4b84df7f9da4408e171265df0d20d75525.png"},
                    ],
                    "打call",
                    [487969126, "菁荭"],
                ],
            },
            self.live_start_ms,
        )
        assert isinstance(emote_ev, DanmakuEvent)
        self.assertEqual(
            emote_ev.body,
            "[https://i0.hdslb.com/bfs/live/a8f6de4b84df7f9da4408e171265df0d20d75525.png]",
        )

    def test_sc_gift_guard_and_writer_compatibility(self) -> None:
        sc1 = parse_live_command(
            {
                "cmd": "SUPER_CHAT_MESSAGE",
                "data": {
                    "id": 99001,
                    "start_time": self.live_start_ms / 1000.0 + 120.5,
                    "uid": 190214234,
                    "user_info": {"uname": "没睡人"},
                    "price": 30,
                    "message": "测试 <SC> & 换行\n第二行",
                },
            },
            self.live_start_ms,
        )
        sc_dup = parse_live_command(
            {
                "cmd": "SUPER_CHAT_MESSAGE_JPN",
                "data": {
                    "id": 99001,
                    "start_time": self.live_start_ms / 1000.0 + 120.5,
                    "uid": 190214234,
                    "user_info": {"uname": "没睡人"},
                    "price": 30,
                    "message": "测试 <SC> & 换行\n第二行",
                },
            },
            self.live_start_ms,
        )
        gift = parse_live_command(
            {
                "cmd": "SEND_GIFT",
                "data": {
                    "tid": "gift-1",
                    "timestamp": int(self.live_start_ms / 1000) + 35,
                    "uid": 1623429100,
                    "uname": "赖空寂",
                    "giftName": "粉丝团灯牌",
                    "num": 2,
                    "coin_type": "gold",
                    "total_coin": 200,
                },
            },
            self.live_start_ms,
        )
        guard = parse_live_command(
            {
                "cmd": "GUARD_BUY",
                "data": {
                    "start_time": int(self.live_start_ms / 1000) + 90,
                    "uid": 3546898013096205,
                    "username": "FX战士小柴胡",
                    "gift_name": "舰长",
                    "num": 1,
                    "price": 138000,
                },
            },
            self.live_start_ms,
        )
        assert isinstance(sc1, SuperChatEvent)
        assert isinstance(sc_dup, SuperChatEvent)
        assert isinstance(gift, GiftEvent)
        assert isinstance(guard, GiftEvent)

        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td)
            writer = XmlSessionWriter.open_or_resume(
                out_dir,
                room_id=1967212929,
                uid=1848752274,
                user_name="沐毛Meme",
                room_title="和小只芋酸角洲O.o",
                area="三角洲行动",
                parent_area="网游",
                live_start_utc=self.live_start,
            )
            dm_text = DanmakuEvent(
                ts_ms=self.live_start_ms + 10000,
                rel_sec=10.0,
                color=16777215,
                uid="123",
                user="观众A<1>",
                body="早上好 <3 & [dog]",
                dedup_key=(self.live_start_ms + 10000, "123", "早上好 <3 & [dog]"),
            )
            dm_emote = DanmakuEvent(
                ts_ms=self.live_start_ms + 20000,
                rel_sec=20.0,
                color=16777215,
                uid="456",
                user="观众B",
                body="[https://i0.hdslb.com/bfs/live/b0ae9c22b69db3fb10f7904c5980c6abac0b726b.png]",
                dedup_key=(
                    self.live_start_ms + 20000,
                    "456",
                    "[https://i0.hdslb.com/bfs/live/b0ae9c22b69db3fb10f7904c5980c6abac0b726b.png]",
                ),
            )
            self.assertTrue(writer.write_event(dm_text))
            self.assertFalse(writer.write_event(dm_text))  # dedup
            self.assertTrue(writer.write_event(dm_emote))
            self.assertTrue(writer.write_event(sc1))
            self.assertFalse(writer.write_event(sc_dup))  # dedup _JPN
            self.assertTrue(writer.write_event(gift))
            self.assertTrue(writer.write_event(guard))

            final_path = writer.finalize(datetime(2026, 11, 18, 5, 35, 6, 125000, tzinfo=timezone.utc))
            self.assertTrue(final_path.exists())
            self.assertEqual(final_path.name, "沐毛Meme_1848752274_20261118-101351_和小只芋酸角洲O.o.xml")
            stats = validate_xml_compatible_with_burn_danmaku(final_path)
            self.assertEqual(stats, {"d": 2, "emotes": 1, "sc": 1, "gift": 2})

    def test_orphan_recovery(self) -> None:
        with tempfile.TemporaryDirectory() as td:
            out_dir = Path(td)
            writer = XmlSessionWriter.open_or_resume(
                out_dir,
                room_id=1967212929,
                uid=1848752274,
                user_name="沐毛Meme",
                room_title="断点测试",
                area="网游",
                parent_area="网游",
                live_start_utc=self.live_start,
            )
            writer.write_event(
                DanmakuEvent(
                    ts_ms=self.live_start_ms + 5000,
                    rel_sec=5.0,
                    color=16777215,
                    uid="1",
                    user="u",
                    body="crash test",
                    dedup_key=(self.live_start_ms + 5000, "1", "crash test"),
                )
            )
            writer.flush_meta()
            writer._fp.close()  # Simulate abrupt crash without finalize()

            recovered = recover_orphaned_sessions(out_dir)
            self.assertEqual(len(recovered), 1)
            stats = validate_xml_compatible_with_burn_danmaku(recovered[0])
            self.assertEqual(stats["d"], 1)


if __name__ == "__main__":
    unittest.main()
