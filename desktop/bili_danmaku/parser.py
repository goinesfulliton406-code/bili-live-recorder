"""Bilibili live message parser and strict XML formatter/sanitizer."""

from __future__ import annotations

import json
import re
import time
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from typing import Any
from xml.sax.saxutils import escape as _xml_escape

CST = timezone(timedelta(hours=8))

# Strip XML 1.0 illegal control chars, DEL, UTF-16 surrogates, and U+FFFE/U+FFFF
_ILLEGAL_XML_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f\ud800-\udfff\ufffe\uffff]")
_MULTI_LINE_RE = re.compile(r"[\r\n]+")
_WIN_INVALID_CHARS_RE = re.compile(r'[<>:"/\\|?*\x00-\x1f]')
_MULTI_SPACE_RE = re.compile(r"\s+")


@dataclass(slots=True)
class DanmakuEvent:
    ts_ms: int
    rel_sec: float
    color: int
    uid: str
    user: str
    body: str
    dedup_key: tuple[int, str, str]

    def to_xml_line(self) -> str:
        uid_esc = xml_escape_attr(self.uid)
        user_esc = xml_escape_attr(self.user)
        body_esc = xml_escape_text(self.body)
        return (
            f'  <d p="{self.rel_sec:.3f},1,25,{self.color},{self.ts_ms},0,,-1" '
            f'uid="{uid_esc}" user="{user_esc}">{body_esc}</d>\n'
        )


@dataclass(slots=True)
class SuperChatEvent:
    sc_id: str
    rel_sec: float
    uid: str
    user: str
    price: str
    message: str

    def to_xml_line(self) -> str:
        uid_esc = xml_escape_attr(self.uid)
        user_esc = xml_escape_attr(self.user)
        price_esc = xml_escape_attr(self.price)
        msg_esc = xml_escape_text(self.message)
        return (
            f'  <sc ts="{self.rel_sec:.3f}" uid="{uid_esc}" user="{user_esc}" '
            f'price="{price_esc}">{msg_esc}</sc>\n'
        )


@dataclass(slots=True)
class GiftEvent:
    dedup_key: tuple[str, str, str, int, int]
    rel_sec: float
    uid: str
    user: str
    giftname: str
    giftcount: int
    cointype: str
    price: int

    def to_xml_line(self) -> str:
        uid_esc = xml_escape_attr(self.uid)
        user_esc = xml_escape_attr(self.user)
        gift_esc = xml_escape_attr(self.giftname)
        coin_esc = xml_escape_attr(self.cointype)
        return (
            f'  <gift ts="{self.rel_sec:.3f}" uid="{uid_esc}" user="{user_esc}" '
            f'giftname="{gift_esc}" giftcount="{self.giftcount}" '
            f'cointype="{coin_esc}" price="{self.price}"></gift>\n'
        )


@dataclass(slots=True)
class RoomChangeEvent:
    title: str
    area: str
    parent_area: str


@dataclass(slots=True)
class StreamStateEvent:
    is_live: bool
    room_id: int
    live_time_sec: int | None = None


ParsedEvent = DanmakuEvent | SuperChatEvent | GiftEvent | RoomChangeEvent | StreamStateEvent


def strip_illegal_xml_chars(text: str) -> str:
    """Remove control characters and code points invalid in XML 1.0."""
    if not text:
        return ""
    return _ILLEGAL_XML_RE.sub("", text)


def normalize_single_line(text: str) -> str:
    """Strip illegal XML characters and collapse CR/LF line breaks into spaces."""
    cleaned = strip_illegal_xml_chars(text)
    return _MULTI_LINE_RE.sub(" ", cleaned)


def xml_escape_text(text: str) -> str:
    """Escape XML element text (<, >, &) after stripping illegal characters."""
    return _xml_escape(normalize_single_line(text))


def xml_escape_attr(text: str) -> str:
    """Escape XML attribute value (<, >, &, \", ') after stripping illegal characters."""
    return _xml_escape(normalize_single_line(text), {'"': "&quot;", "'": "&apos;"})


def format_utc_iso(dt: datetime) -> str:
    """Format a datetime as UTC ISO-8601 with millisecond precision and trailing Z."""
    utc_dt = dt.astimezone(timezone.utc)
    ms = utc_dt.microsecond // 1000
    return f"{utc_dt:%Y-%m-%dT%H:%M:%S}.{ms:03d}Z"


def sanitize_filename_part(text: str, max_len: int = 80) -> str:
    """Sanitize a string for safe inclusion in a Windows filename."""
    cleaned = strip_illegal_xml_chars(text)
    cleaned = _WIN_INVALID_CHARS_RE.sub("_", cleaned)
    cleaned = _MULTI_SPACE_RE.sub(" ", cleaned).strip().rstrip(". ")
    if not cleaned:
        return "untitled"
    if len(cleaned) > max_len:
        cleaned = cleaned[:max_len].rstrip(". ")
    return cleaned or "untitled"


def build_xml_filename(user_name: str, uid: int, live_start_utc: datetime, room_title: str) -> str:
    """Build filename matching danmakus.com convention: {anchor}_{uid}_{YYYYMMDD-HHMMSS}_{title}.xml."""
    cst_dt = live_start_utc.astimezone(CST)
    safe_user = sanitize_filename_part(user_name or str(uid), max_len=40)
    safe_title = sanitize_filename_part(room_title or "live", max_len=80)
    return f"{safe_user}_{int(uid)}_{cst_dt:%Y%m%d-%H%M%S}_{safe_title}.xml"


def _normalize_image_url(url: str) -> str:
    url = url.strip()
    if url.startswith("//"):
        return "https:" + url
    if url.startswith("http://"):
        return "https://" + url[7:]
    return url


def _extract_danmaku_body(info: list[Any]) -> str:
    """Extract danmaku text or [https://...] image emote URL matching danmakus.com format."""
    meta = info[0] if isinstance(info[0], list) else []
    raw_text = str(info[1]) if len(info) > 1 and info[1] is not None else ""
    dm_type = meta[12] if len(meta) > 12 else 0
    emoticon = meta[13] if len(meta) > 13 else None

    if isinstance(emoticon, str) and emoticon.strip().startswith("{"):
        try:
            emoticon = json.loads(emoticon)
        except json.JSONDecodeError:
            emoticon = None

    if isinstance(emoticon, dict) and emoticon.get("url"):
        url = _normalize_image_url(str(emoticon["url"]))
        if url:
            return f"[{url}]"

    if dm_type == 1 and len(meta) > 15 and isinstance(meta[15], dict):
        extra_raw = meta[15].get("extra")
        extra_obj: dict[str, Any] | None = None
        if isinstance(extra_raw, str) and extra_raw.strip().startswith("{"):
            try:
                extra_obj = json.loads(extra_raw)
            except json.JSONDecodeError:
                extra_obj = None
        elif isinstance(extra_raw, dict):
            extra_obj = extra_raw
        if isinstance(extra_obj, dict):
            emots = extra_obj.get("emots")
            if isinstance(emots, dict) and emots:
                if raw_text in emots and isinstance(emots[raw_text], dict) and emots[raw_text].get("url"):
                    return f"[{_normalize_image_url(str(emots[raw_text]['url']))}]"
                for val in emots.values():
                    if isinstance(val, dict) and val.get("url"):
                        return f"[{_normalize_image_url(str(val['url']))}]"

    return raw_text


def _normalize_ts_ms(raw_ts: Any) -> int:
    try:
        ts_val = int(raw_ts)
    except (TypeError, ValueError):
        return int(time.time() * 1000)
    if ts_val <= 0:
        return int(time.time() * 1000)
    if 1_000_000_000 <= ts_val < 10_000_000_000:
        return ts_val * 1000
    return ts_val


def _parse_color(raw_color: Any) -> int:
    try:
        c = int(raw_color)
    except (TypeError, ValueError):
        return 16777215
    if 0 <= c <= 0xFFFFFF:
        return c
    return 16777215


def _format_price(raw_price: Any) -> str:
    try:
        num = float(raw_price)
        if num.is_integer():
            return str(int(num))
        return f"{num:g}"
    except (TypeError, ValueError):
        return "0"


def parse_live_command(
    payload: dict[str, Any],
    live_start_ms: int,
    *,
    record_sc: bool = True,
    record_gifts: bool = True,
    record_guard_as_gift: bool = True,
) -> ParsedEvent | None:
    """Parse a Bilibili live OP_SEND_MSG_REPLY JSON object into a typed event."""
    cmd = str(payload.get("cmd") or "")
    if not cmd:
        return None

    if cmd == "DANMU_MSG" or cmd.startswith("DANMU_MSG:"):
        info = payload.get("info")
        if not isinstance(info, list) or len(info) < 3:
            return None
        meta = info[0] if isinstance(info[0], list) else []
        user_info = info[2] if isinstance(info[2], list) else []
        ts_ms = _normalize_ts_ms(meta[4] if len(meta) > 4 else None)
        rel_sec = max(0.0, (ts_ms - live_start_ms) / 1000.0)
        color = _parse_color(meta[3] if len(meta) > 3 else 16777215)
        uid = str(user_info[0]) if len(user_info) > 0 and user_info[0] is not None else "0"
        user = str(user_info[1]) if len(user_info) > 1 and user_info[1] is not None else ""
        body = _extract_danmaku_body(info)
        if not body.strip():
            return None
        return DanmakuEvent(
            ts_ms=ts_ms,
            rel_sec=rel_sec,
            color=color,
            uid=uid,
            user=user,
            body=body,
            dedup_key=(ts_ms, uid, body),
        )

    if cmd in ("SUPER_CHAT_MESSAGE", "SUPER_CHAT_MESSAGE_JPN"):
        if not record_sc:
            return None
        data = payload.get("data")
        if not isinstance(data, dict):
            return None
        sc_id = str(data.get("id") or "")
        try:
            ts_sec = float(data.get("start_time") or data.get("ts") or time.time())
        except (TypeError, ValueError):
            ts_sec = time.time()
        rel_sec = max(0.0, ts_sec - (live_start_ms / 1000.0))
        uid = str(data.get("uid") if data.get("uid") is not None else 0)
        user_obj = data.get("user_info") or {}
        user = str(user_obj.get("uname") or "")
        price = _format_price(data.get("price", 0))
        message = str(data.get("message") or "")
        if not sc_id:
            sc_id = f"{int(ts_sec)}:{uid}:{price}:{message}"
        return SuperChatEvent(
            sc_id=sc_id,
            rel_sec=rel_sec,
            uid=uid,
            user=user,
            price=price,
            message=message,
        )

    if cmd == "SEND_GIFT":
        if not record_gifts:
            return None
        data = payload.get("data")
        if not isinstance(data, dict):
            return None
        try:
            ts_sec = float(data.get("timestamp") or time.time())
        except (TypeError, ValueError):
            ts_sec = time.time()
        rel_sec = max(0.0, ts_sec - (live_start_ms / 1000.0))
        uid = str(data.get("uid") if data.get("uid") is not None else 0)
        user = str(data.get("uname") or "")
        giftname = str(data.get("giftName") or data.get("gift_name") or "")
        try:
            giftcount = int(data.get("num") or 1)
        except (TypeError, ValueError):
            giftcount = 1
        raw_coin = str(data.get("coin_type") or "")
        cointype = {"gold": "金瓜子", "silver": "银瓜子"}.get(raw_coin, raw_coin)
        try:
            total_coin = int(
                data.get("total_coin")
                if data.get("total_coin") is not None
                else int(data.get("price") or 0) * giftcount
            )
        except (TypeError, ValueError):
            total_coin = 0
        tid = str(data.get("tid") or f"{ts_sec:.3f}")
        return GiftEvent(
            dedup_key=(tid, uid, giftname, giftcount, total_coin),
            rel_sec=rel_sec,
            uid=uid,
            user=user,
            giftname=giftname,
            giftcount=giftcount,
            cointype=cointype,
            price=total_coin,
        )

    if cmd == "GUARD_BUY":
        if not (record_gifts and record_guard_as_gift):
            return None
        data = payload.get("data")
        if not isinstance(data, dict):
            return None
        try:
            ts_sec = float(data.get("start_time") or time.time())
        except (TypeError, ValueError):
            ts_sec = time.time()
        rel_sec = max(0.0, ts_sec - (live_start_ms / 1000.0))
        uid = str(data.get("uid") if data.get("uid") is not None else 0)
        user = str(data.get("username") or "")
        giftname = str(data.get("gift_name") or "舰长")
        try:
            giftcount = int(data.get("num") or 1)
        except (TypeError, ValueError):
            giftcount = 1
        try:
            price = int(data.get("price") or 0)
        except (TypeError, ValueError):
            price = 0
        return GiftEvent(
            dedup_key=(f"guard:{int(ts_sec)}", uid, giftname, giftcount, price),
            rel_sec=rel_sec,
            uid=uid,
            user=user,
            giftname=giftname,
            giftcount=giftcount,
            cointype=giftname,
            price=price,
        )

    if cmd == "ROOM_CHANGE":
        data = payload.get("data") or {}
        if not isinstance(data, dict):
            return None
        return RoomChangeEvent(
            title=str(data.get("title") or ""),
            area=str(data.get("area_name") or ""),
            parent_area=str(data.get("parent_area_name") or ""),
        )

    if cmd == "LIVE":
        roomid = int(payload.get("roomid") or 0)
        raw_lt = payload.get("live_time")
        lt = int(raw_lt) if str(raw_lt or "").isdigit() else None
        return StreamStateEvent(is_live=True, room_id=roomid, live_time_sec=lt)

    if cmd == "PREPARING":
        roomid = int(payload.get("roomid") or 0)
        return StreamStateEvent(is_live=False, room_id=roomid)

    return None
