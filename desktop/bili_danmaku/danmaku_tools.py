"""Danmaku highlight analysis, XML->ASS conversion (with optional Bilibili vector emotes),
and one-click FFmpeg danmaku burning utilities.
"""

from __future__ import annotations

import json
import hashlib
import html
import math
import os
import re
import shutil
import subprocess
import tempfile
import threading
import urllib.request
import xml.etree.ElementTree as ET
from collections import defaultdict
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from typing import Callable
from urllib.parse import urlparse

try:
    from PIL import Image, ImageFont

    HAS_PILLOW = True
except ImportError:
    Image = None  # type: ignore[assignment]
    ImageFont = None  # type: ignore[assignment]
    HAS_PILLOW = False

IMAGE_EMOTE_RE = re.compile(r"\[(https?://[^\]\s]+)\]")
_CONTROL_XML_RE = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
_REPAIR_BODY_RE = re.compile(r"(<(?:d|sc)\b[^>]*>)(.*?)(</(?:d|sc)>)", re.S)

_LAUGH_RUN_RE = re.compile(r"哈{2,}")
_GRASS_RUN_RE = re.compile(r"[草艹]{2,}")
_QMARK_RUN_RE = re.compile(r"[？?]{2,}")
_SIX_RUN_RE = re.compile(r"\b6{2,}\b")
_TWO33_RUN_RE = re.compile(r"\b233+\b")
_W_RUN_RE = re.compile(r"\bw{3,}\b", re.I)
_AWSL_RE = re.compile(r"\bawsl\b", re.I)
_TEXT_EMOTE_RE = re.compile(r"\[[^\]\s]{1,12}\]")
_CJK_RUN_RE = re.compile(r"[\u4e00-\u9fff]{2,12}")
_EDGE_PUNCT_RE = re.compile(r"^[\s.,!?:;~`\"'()（）【】、。，！？：；…·—\-]+|[\s.,!?:;~`\"'()（）【】、。，！？：；…·—\-]+$")

_STOPWORDS = frozenset({
    "这个", "那个", "什么", "怎么", "为什么", "不是", "就是", "可以", "有没有",
    "一下", "你们", "我们", "自己", "现在", "已经", "还是", "觉得", "感觉",
    "其实", "时候", "如果", "因为", "所以", "虽然", "但是", "然后", "应该",
    "可能", "大家", "今天", "昨天", "明天", "一个", "没有", "这样", "那样",
    "这么", "那么", "知道", "出来", "起来", "下去", "过来", "有点", "不会",
    "不能", "不要", "的话", "而且", "只是", "一样", "一直", "或者", "确实",
    "表情",
})

_MAX_EMOTE_BYTES = 2 * 1024 * 1024
_EMOTE_SIZE_DEFAULT = 52


@dataclass(slots=True)
class XmlMetadata:
    user_name: str = ""
    room_id: int = 0
    room_title: str = ""
    area: str = ""
    parent_area: str = ""
    live_start_raw: str = ""
    record_start_raw: str = ""
    live_end_raw: str = ""
    recorder: str = ""
    live_start_dt: datetime | None = None
    record_start_dt: datetime | None = None
    live_end_dt: datetime | None = None

    @property
    def auto_record_offset_sec(self) -> float:
        if self.live_start_dt and self.record_start_dt and self.record_start_dt > self.live_start_dt:
            return (self.record_start_dt - self.live_start_dt).total_seconds()
        return 0.0

    @property
    def metadata_duration_sec(self) -> float | None:
        if self.live_start_dt and self.live_end_dt and self.live_end_dt > self.live_start_dt:
            return (self.live_end_dt - self.live_start_dt).total_seconds()
        return None


@dataclass(slots=True)
class DanmakuItem:
    time_sec: float
    mode: int
    font_size: int
    color: int
    ts_ms: int
    uid: str
    user: str
    body: str
    index: int


@dataclass(slots=True)
class SuperChatItem:
    time_sec: float
    uid: str
    user: str
    price_raw: str
    price_value: float
    message: str
    index: int


@dataclass(slots=True)
class DanmakuDocument:
    metadata: XmlMetadata
    danmakus: list[DanmakuItem]
    super_chats: list[SuperChatItem]
    gift_count: int
    image_emote_count: int
    duration_sec: float


@dataclass(slots=True)
class HighlightMoment:
    rank: int
    xml_start_sec: float
    xml_end_sec: float
    display_start_sec: float
    display_end_sec: float
    peak_xml_sec: float
    danmaku_count: int
    sc_count: int
    peak_rate_per_min: float
    score: float
    hotwords: list[str] = field(default_factory=list)


@dataclass(slots=True)
class HighlightReport:
    total_danmaku: int
    total_sc: int
    total_gifts: int
    total_image_emotes: int
    duration_sec: float
    bucket_sec: int
    record_offset_sec: float
    moments: list[HighlightMoment]
    top_super_chats: list[SuperChatItem]


@dataclass(slots=True)
class AssConvertResult:
    ass_content: str
    event_count: int
    comment_count: int
    sc_count: int
    vector_emote_count: int
    fallback_emote_count: int
    ass_path: Path | None = None


def parse_utc_iso(raw: str) -> datetime | None:
    s = raw.strip()
    if not s:
        return None
    try:
        if s.endswith("Z"):
            s = s[:-1] + "+00:00"
        return datetime.fromisoformat(s)
    except ValueError:
        return None


def format_clock_sec(sec: float) -> str:
    total = max(0, round(sec))
    h, rem = divmod(total, 3600)
    m, s = divmod(rem, 60)
    if h > 0:
        return f"{h}:{m:02d}:{s:02d}"
    return f"{m:02d}:{s:02d}"


def parse_time_spec(raw: str) -> float | None:
    s = raw.strip()
    if not s:
        return None
    if ":" not in s:
        val = float(s)
        if not math.isfinite(val) or val < 0:
            raise ValueError(f"时间不能为负数: {raw}")
        return val
    parts = s.split(":")
    if len(parts) not in (2, 3):
        raise ValueError(f"无效时间格式 (支持 秒 或 MM:SS / HH:MM:SS): {raw}")
    nums = [float(p) for p in parts]
    if any(not math.isfinite(x) or x < 0 for x in nums):
        raise ValueError(f"无效时间数值: {raw}")
    if len(nums) == 2:
        return nums[0] * 60.0 + nums[1]
    return nums[0] * 3600.0 + nums[1] * 60.0 + nums[2]


def parse_danmaku_xml_text(raw: str) -> DanmakuDocument:
    cleaned = _CONTROL_XML_RE.sub("", raw.lstrip("\ufeff"))
    repaired = _REPAIR_BODY_RE.sub(
        lambda m: m[1] + html.escape(html.unescape(m[2]), quote=False) + m[3],
        cleaned,
    )
    root = ET.fromstring(repaired)

    meta_el = root.find("metadata")
    metadata = XmlMetadata()
    if meta_el is not None:
        def _txt(tag: str) -> str:
            el = meta_el.find(tag)
            return (el.text or "").strip() if el is not None else ""

        room_str = _txt("room_id")
        live_raw = _txt("live_start_time")
        rec_raw = _txt("record_start_time")
        end_raw = _txt("live_end_time")
        metadata = XmlMetadata(
            user_name=_txt("user_name"),
            room_id=int(room_str) if room_str.isdigit() else 0,
            room_title=_txt("room_title"),
            area=_txt("area"),
            parent_area=_txt("parent_area"),
            live_start_raw=live_raw,
            record_start_raw=rec_raw,
            live_end_raw=end_raw,
            recorder=_txt("recorder"),
            live_start_dt=parse_utc_iso(live_raw),
            record_start_dt=parse_utc_iso(rec_raw),
            live_end_dt=parse_utc_iso(end_raw),
        )

    danmakus: list[DanmakuItem] = []
    super_chats: list[SuperChatItem] = []
    image_emote_count = 0
    max_event_sec = 0.0

    for d in root.iter("d"):
        p_parts = d.attrib.get("p", "").split(",")
        if not p_parts or not p_parts[0].strip():
            continue
        try:
            t = max(0.0, float(p_parts[0]))
        except ValueError:
            continue
        if not math.isfinite(t):
            continue
        mode = int(p_parts[1]) if len(p_parts) > 1 and p_parts[1].strip().lstrip("-").isdigit() else 1
        font_size = int(p_parts[2]) if len(p_parts) > 2 and p_parts[2].strip().isdigit() else 25
        color = int(p_parts[3]) if len(p_parts) > 3 and p_parts[3].strip().lstrip("-").isdigit() else 16777215
        ts_ms = int(p_parts[4]) if len(p_parts) > 4 and p_parts[4].strip().isdigit() else 0
        body = "".join(d.itertext())
        image_emote_count += len(IMAGE_EMOTE_RE.findall(body))
        danmakus.append(
            DanmakuItem(
                time_sec=t,
                mode=mode,
                font_size=font_size,
                color=color,
                ts_ms=ts_ms,
                uid=d.attrib.get("uid", ""),
                user=d.attrib.get("user", ""),
                body=body,
                index=len(danmakus),
            )
        )
        if t > max_event_sec:
            max_event_sec = t

    for sc in root.iter("sc"):
        try:
            t = max(0.0, float(sc.attrib.get("ts", "")))
        except ValueError:
            continue
        if not math.isfinite(t):
            continue
        price_raw = (sc.attrib.get("price") or "0").strip() or "0"
        try:
            price_val = max(0.0, float(price_raw))
        except ValueError:
            price_val = 0.0
        super_chats.append(
            SuperChatItem(
                time_sec=t,
                uid=sc.attrib.get("uid", ""),
                user=sc.attrib.get("user", ""),
                price_raw=price_raw,
                price_value=price_val,
                message="".join(sc.itertext()),
                index=len(super_chats),
            )
        )
        if t > max_event_sec:
            max_event_sec = t

    gift_count = sum(1 for _ in root.iter("gift"))
    duration_sec = max(metadata.metadata_duration_sec or 0.0, max_event_sec)
    return DanmakuDocument(
        metadata=metadata,
        danmakus=danmakus,
        super_chats=super_chats,
        gift_count=gift_count,
        image_emote_count=image_emote_count,
        duration_sec=duration_sec,
    )


def load_danmaku_xml(xml_path: Path) -> DanmakuDocument:
    raw = xml_path.read_text(encoding="utf-8-sig")
    return parse_danmaku_xml_text(raw)


def _choose_bucket_seconds(duration_sec: float) -> int:
    if duration_sec <= 180.0:
        return 5
    if duration_sec <= 900.0:
        return 10
    if duration_sec <= 3600.0:
        return 20
    return 30


def _normalize_hotword_text(raw: str) -> str:
    s = IMAGE_EMOTE_RE.sub(" ", raw)
    s = " ".join(s.split())
    s = _EDGE_PUNCT_RE.sub("", s)
    if not s:
        return ""
    s = _LAUGH_RUN_RE.sub("哈哈哈哈", s)
    s = _GRASS_RUN_RE.sub("草", s)
    s = _QMARK_RUN_RE.sub("？", s)
    s = _SIX_RUN_RE.sub("666", s)
    s = _TWO33_RUN_RE.sub("2333", s)
    s = _W_RUN_RE.sub("www", s)
    s = _AWSL_RE.sub("AWSL", s)
    if s == "?":
        s = "？"
    return s.strip()


def extract_hotwords(items: list[DanmakuItem], max_words: int = 3) -> list[str]:
    if not items:
        return []
    counts: dict[str, int] = defaultdict(int)
    seen = set()
    for item in items:
        cleaned = _normalize_hotword_text(item.body)
        user = item.uid if item.uid and item.uid!="0" else item.user
        if not cleaned or (user,cleaned) in seen:
            continue
        seen.add((user,cleaned))
        for emote in _TEXT_EMOTE_RE.findall(cleaned):
            counts[emote] += 2
        without_emotes = " ".join(_TEXT_EMOTE_RE.sub(" ", cleaned).split())
        if without_emotes and len(without_emotes) <= 16 and without_emotes not in _STOPWORDS:
            counts[without_emotes] += 2
        for run in _CJK_RUN_RE.findall(without_emotes):
            if len(run) <= 4:
                if run not in _STOPWORDS:
                    counts[run] += 1
            else:
                for n in (2, 3, 4):
                    for start in range(len(run) - n + 1):
                        gram = run[start : start + n]
                        if gram not in _STOPWORDS:
                            counts[gram] += 1

    ranked = sorted(
        ((k, v) for k, v in counts.items() if v >= 2),
        key=lambda kv: (-kv[1], -min(len(kv[0]), 8), kv[0]),
    )
    picked: list[str] = []
    for word, _score in ranked:
        if len(picked) >= max_words:
            break
        if any(existing in word or word in existing for existing in picked):
            continue
        picked.append(word)
    return picked


def _engagement(items, singing):
    n = len(items)
    if not n:
        return 0.0
    users = {d.uid if d.uid and d.uid != "0" else d.user for d in items} - {""}
    texts = [d.body.strip().lower() for d in items]
    distinct = len(set(texts))
    speakers = len(users) or distinct
    diversity = distinct / n
    if n >= 8 and speakers <= 2 and diversity <= .25:
        return 0.0
    support = sum(bool(re.search("好听|好聽|安可|开口跪|天籁|打call|应援|encore|🎵|🎶|👏", t)) for t in texts) / n if singing else 0
    return min(n, speakers * 3) * (.55 + .30 * min(1, speakers/n) + .15 * diversity) * (1 + .35 * support)


def analyze_highlights(
    doc: DanmakuDocument,
    use_record_offset: bool = True,
    top_n: int = 5,
    preset: str = "standard",
) -> HighlightReport:
    if preset not in ("standard", "singing"):
        raise ValueError("未知分析预设")
    offset_sec = doc.metadata.auto_record_offset_sec if use_record_offset else 0.0
    max_d = max((d.time_sec for d in doc.danmakus), default=0.0)
    max_sc = max((sc.time_sec for sc in doc.super_chats), default=0.0)
    timeline_end = max(doc.duration_sec, max_d, max_sc)
    bucket_sec = _choose_bucket_seconds(timeline_end)

    top_scs = sorted(doc.super_chats, key=lambda s: (-s.price_value, s.time_sec))[:10]
    if not doc.danmakus and not doc.super_chats:
        return HighlightReport(
            total_danmaku=0,
            total_sc=0,
            total_gifts=doc.gift_count,
            total_image_emotes=doc.image_emote_count,
            duration_sec=timeline_end,
            bucket_sec=bucket_sec,
            record_offset_sec=offset_sec,
            moments=[],
            top_super_chats=[],
        )

    num_buckets = max(1, math.ceil(max(timeline_end, float(bucket_sec)) / bucket_sec))
    buckets = [[] for _ in range(num_buckets)]
    d_counts = [0] * num_buckets
    sc_counts = [0] * num_buckets
    sc_prices = [0.0] * num_buckets

    for d in doc.danmakus:
        idx = min(num_buckets - 1, max(0, int(d.time_sec // bucket_sec)))
        buckets[idx].append(d)
        d_counts[idx] += 1
    for sc in doc.super_chats:
        idx = min(num_buckets - 1, max(0, int(sc.time_sec // bucket_sec)))
        sc_counts[idx] += 1
        sc_prices[idx] += sc.price_value

    raw_scores = [_engagement(buckets[i], preset == "singing") + sc_counts[i] * 3.0 + sc_prices[i] / 30.0 for i in range(num_buckets)]
    smoothed = [
        0.25 * (raw_scores[i - 1] if i > 0 else raw_scores[i])
        + 0.5 * raw_scores[i]
        + 0.25 * (raw_scores[i + 1] if i + 1 < num_buckets else raw_scores[i])
        for i in range(num_buckets)
    ]

    if preset == "singing":
        smoothed = [sum(raw_scores[min(num_buckets-1, max(0, i+j))]*(3-abs(j))
                        for j in range(-2, 3))/9 for i in range(num_buckets)]
    candidates = [i for i in range(num_buckets) if raw_scores[i] > 0]
    candidates.sort(key=lambda i: (-smoothed[i], -raw_scores[i], i))

    min_gap = max(bucket_sec * 2.0, 15.0) if timeline_end < 300.0 else max(bucket_sec * 3.0, 60.0)
    selected_peaks: list[int] = []
    for idx in candidates:
        if len(selected_peaks) >= top_n:
            break
        center = (idx + 0.5) * bucket_sec
        if all(abs(center - (picked + 0.5) * bucket_sec) >= min_gap for picked in selected_peaks):
            selected_peaks.append(idx)

    effective_dur = max(timeline_end, float(bucket_sec))
    moments: list[HighlightMoment] = []
    for rank, peak_idx in enumerate(selected_peaks, start=1):
        peak_start = peak_idx * float(bucket_sec)
        peak_end = min(effective_dur, (peak_idx + 1) * float(bucket_sec))
        win_start = max(0.0, peak_start - bucket_sec)
        win_end = min(effective_dur, peak_end + bucket_sec)
        win_danmaku = [d for d in doc.danmakus if win_start <= d.time_sec <= win_end]
        win_sc = sum(1 for sc in doc.super_chats if win_start <= sc.time_sec <= win_end)
        disp_start = max(0.0, win_start - offset_sec)
        disp_end = max(disp_start, win_end - offset_sec)
        moments.append(
            HighlightMoment(
                rank=rank,
                xml_start_sec=win_start,
                xml_end_sec=win_end,
                display_start_sec=disp_start,
                display_end_sec=disp_end,
                peak_xml_sec=peak_start + bucket_sec * 0.5,
                danmaku_count=len(win_danmaku),
                sc_count=win_sc,
                peak_rate_per_min=d_counts[peak_idx] * (60.0 / bucket_sec),
                score=smoothed[peak_idx],
                hotwords=extract_hotwords(win_danmaku, max_words=3),
            )
        )

    return HighlightReport(
        total_danmaku=len(doc.danmakus),
        total_sc=len(doc.super_chats),
        total_gifts=doc.gift_count,
        total_image_emotes=doc.image_emote_count,
        duration_sec=timeline_end,
        bucket_sec=bucket_sec,
        record_offset_sec=offset_sec,
        moments=moments,
        top_super_chats=top_scs,
    )


def format_highlights_text(report: HighlightReport, title: str = "") -> str:
    lines: list[str] = []
    if title.strip():
        lines.append(title.strip())
    summary = (
        f"总时长 {format_clock_sec(report.duration_sec)} · "
        f"弹幕 {report.total_danmaku} 条 · SC {report.total_sc} 条 · 礼物 {report.total_gifts} 次"
    )
    if report.record_offset_sec > 0.5:
        summary += f"（已按录播起点对齐 -{round(report.record_offset_sec)}s）"
    lines.append(summary)

    if not report.moments:
        lines.append("暂无高能弹幕片段")
    else:
        lines.append("")
        lines.append(f"Top {len(report.moments)} 高能时刻：")
        for m in report.moments:
            s_str = format_clock_sec(m.display_start_sec)
            e_str = format_clock_sec(m.display_end_sec)
            row = f"{m.rank}. [{s_str} - {e_str}] {m.danmaku_count}条弹幕"
            if m.sc_count > 0:
                row += f" · {m.sc_count}条SC"
            row += f"（峰值 {round(m.peak_rate_per_min)}条/分）"
            if m.hotwords:
                row += f" · 热词: {' / '.join(m.hotwords)}"
            lines.append(row)

    if report.top_super_chats:
        lines.append("")
        lines.append("醒目留言 (SC)：")
        for sc in report.top_super_chats[:5]:
            ts = format_clock_sec(max(0.0, sc.time_sec - report.record_offset_sec))
            user = sc.user.strip() or "匿名"
            lines.append(f"- [{ts}] ¥{sc.price_raw} {user}: {sc.message}")
    return "\n".join(lines)


def is_allowed_emote_url(url: str) -> bool:
    try:
        parsed = urlparse(url.strip())
    except Exception:
        return False
    if parsed.scheme.lower() != "https" or not parsed.hostname:
        return False
    host = parsed.hostname.lower()
    return host == "hdslb.com" or host.endswith(".hdslb.com")


def encode_image_to_vector_emote(image_obj, emote_size: int = _EMOTE_SIZE_DEFAULT) -> dict | None:
    if not HAS_PILLOW or Image is None:
        return None
    im = image_obj.convert("RGBA")
    im.thumbnail((emote_size, emote_size), Image.Resampling.LANCZOS)
    width, height = im.size
    if width <= 0 or height <= 0:
        return None
    quant = im.quantize(colors=40, method=Image.Quantize.FASTOCTREE, dither=Image.Dither.NONE).convert("RGBA")
    runs: dict[tuple[int, int, int, int], list[tuple[int, int, int, int]]] = defaultdict(list)
    px = quant.load()
    for y in range(height):
        x = 0
        while x < width:
            rgba = px[x, y]
            x1 = x + 1
            while x1 < width and px[x1, y] == rgba:
                x1 += 1
            if rgba[3] >= 24:
                runs[rgba].append((x, y, x1, y + 1))
            x = x1

    drawings = []
    for rgba, rects in runs.items():
        left = min(a for a, _, _, _ in rects)
        top = min(b for _, b, _, _ in rects)
        parts = [
            f"m {x0 - left} {y0 - top} l {x1 - left} {y0 - top} {x1 - left} {y1 - top} {x0 - left} {y1 - top} {x0 - left} {y0 - top}"
            for x0, y0, x1, y1 in rects
        ]
        drawings.append(
            {
                "rgb": rgba[:3],
                "alpha": 255 - rgba[3],
                "dx": left,
                "dy": top,
                "path": " ".join(parts),
            }
        )
    return {"width": width + 4, "height": height, "drawings": drawings}


def load_emote_assets(
    urls: list[str],
    cache_dir: Path,
    emote_size: int = _EMOTE_SIZE_DEFAULT,
    progress_cb: Callable[[str], None] | None = None,
    cancel_event: threading.Event | None = None,
) -> dict[str, dict]:
    if not HAS_PILLOW or Image is None or not urls:
        return {}
    allowed = []
    seen = set()
    for u in urls:
        u = u.strip()
        if u not in seen and is_allowed_emote_url(u):
            seen.add(u)
            allowed.append(u)
    if not allowed:
        return {}

    cache_dir.mkdir(parents=True, exist_ok=True)
    assets: dict[str, dict] = {}
    total = len(allowed)
    done_lock = threading.Lock()
    done_count = 0

    def _fetch_one(url: str) -> tuple[str, dict | None]:
        nonlocal done_count
        if cancel_event and cancel_event.is_set():
            return url, None
        digest = hashlib.sha256(url.encode("utf-8")).hexdigest()
        cache_file = cache_dir / f"{digest}.img"
        if not cache_file.is_file():
            try:
                req = urllib.request.Request(
                    url,
                    headers={
                        "Referer": "https://live.bilibili.com/",
                        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                    },
                )
                with urllib.request.urlopen(req, timeout=12) as resp:
                    raw_bytes = resp.read(_MAX_EMOTE_BYTES + 1)
                if len(raw_bytes) <= _MAX_EMOTE_BYTES:
                    cache_file.write_bytes(raw_bytes)
            except Exception:
                pass

        asset = None
        if cache_file.is_file() and not (cancel_event and cancel_event.is_set()):
            try:
                with Image.open(cache_file) as img:
                    asset = encode_image_to_vector_emote(img, emote_size=emote_size)
            except Exception:
                asset = None

        with done_lock:
            done_count += 1
            if progress_cb:
                progress_cb(f"正在下载并矢量化 B 站表情 ({done_count}/{total})…")
        return url, asset if (asset and asset.get("drawings")) else None

    with ThreadPoolExecutor(max_workers=4) as pool:
        futures = [pool.submit(_fetch_one, u) for u in allowed]
        for fut in as_completed(futures):
            if cancel_event and cancel_event.is_set():
                for pending in futures:
                    pending.cancel()
                raise RuntimeError("已取消压制")
            u, asset = fut.result()
            if asset is not None:
                assets[u] = asset
    return assets


def _ass_timestamp(t: float) -> str:
    cs = max(0, round(t * 100))
    h, cs = divmod(cs, 360000)
    m, cs = divmod(cs, 6000)
    s, cs = divmod(cs, 100)
    return f"{h}:{m:02}:{s:02}.{cs:02}"


def _safe_ass_text(text: str) -> str:
    return " ".join(text.split()).replace("\\", "＼").replace("{", "｛").replace("}", "｝")


def _rgb_to_bgr_hex(rgb_int: int) -> str:
    r = (rgb_int >> 16) & 255
    g = (rgb_int >> 8) & 255
    b = rgb_int & 255
    return f"{b:02X}{g:02X}{r:02X}"


def _resolve_measure_fn(font_size: int) -> Callable[[str], int]:
    if HAS_PILLOW and ImageFont is not None:
        font_candidates = [
            Path(r"C:\Windows\Fonts\msyh.ttc"),
            Path(r"C:\Windows\Fonts\msyhbd.ttc"),
            Path(r"C:\Windows\Fonts\simhei.ttf"),
        ]
        for cand in font_candidates:
            if cand.is_file():
                try:
                    font = ImageFont.truetype(str(cand), font_size)
                    return lambda txt: math.ceil(font.getlength(txt))
                except Exception:
                    pass

    def _estimate(txt: str) -> int:
        total = 0.0
        for ch in txt:
            code = ord(ch)
            if 0x20 <= code <= 0x7E:
                total += font_size * 0.56
            elif code >= 0x1F000:
                total += font_size * 1.1
            else:
                total += font_size * 1.0
        return math.ceil(total)

    return _estimate


def convert_xml_to_ass(
    doc: DanmakuDocument,
    out_ass_path: Path | None = None,
    *,
    font_size: int = 60,
    lanes: int = 8,
    speed: float = 340.0,
    gap: int = 65,
    time_offset_sec: float = 0.0,
    start_sec: float | None = None,
    end_sec: float | None = None,
    include_sc: bool = True,
    enable_emotes: bool = True,
    hide_pure_emote: bool = False,
    emote_cache_dir: Path | None = None,
    preloaded_assets: dict[str, dict] | None = None,
    progress_cb: Callable[[str], None] | None = None,
    cancel_event: threading.Event | None = None,
) -> AssConvertResult:
    font_size = max(28, min(96, int(font_size)))
    lane_count = max(1, min(16, int(lanes)))
    speed = max(80.0, float(speed))
    gap = max(16, int(gap))
    lane_height = max(36, round(font_size * 0.87))
    emote_size = max(32, min(80, round(font_size * 0.87)))
    width, height = 1920, 1080

    # Video timeline slicing uses [start_sec, end_sec] shifted by time_offset_sec to XML coordinates.
    if start_sec is not None or end_sec is not None:
        v_start = max(0.0, start_sec or 0.0)
        xml_start: float | None = v_start + time_offset_sec
        xml_end: float | None = (end_sec + time_offset_sec) if end_sec is not None else None
        effective_offset = xml_start
    else:
        xml_start = None
        xml_end = None
        effective_offset = time_offset_sec

    events: list[tuple[float, int, int, str, str, int]] = []
    for d in doc.danmakus:
        if xml_start is not None and d.time_sec < xml_start:
            continue
        if xml_end is not None and d.time_sec >= xml_end:
            continue
        events.append((d.time_sec, 0, d.index, d.body, "Danmaku", d.color))

    if include_sc:
        for sc in doc.super_chats:
            if xml_start is not None and sc.time_sec < xml_start:
                continue
            if xml_end is not None and sc.time_sec >= xml_end:
                continue
            user = sc.user.strip() or "观众"
            events.append((sc.time_sec, 1, sc.index, f"SC(¥{sc.price_raw}) {user}：{sc.message}", "SC", 0xFFD56A))

    events.sort(key=lambda item: (item[0], item[1], item[2]))

    assets: dict[str, dict] = dict(preloaded_assets or {})
    if enable_emotes and HAS_PILLOW and not assets:
        urls: list[str] = []
        seen_urls: set[str] = set()
        for _t, is_sc, _idx, body, _style, _col in events:
            if is_sc:
                continue
            for m in IMAGE_EMOTE_RE.finditer(body):
                u = m.group(1)
                if u not in seen_urls:
                    seen_urls.add(u)
                    urls.append(u)
        if urls:
            cdir = emote_cache_dir or (Path(__file__).resolve().parent.parent / ".emote_cache")
            assets = load_emote_assets(
                urls,
                cdir,
                emote_size=emote_size,
                progress_cb=progress_cb,
                cancel_event=cancel_event,
            )

    measure = _resolve_measure_fn(font_size)
    raw_title = (doc.metadata.room_title or doc.metadata.user_name or "B站直播弹幕").replace("\r", " ").replace("\n", " ").strip()

    header = f"""[Script Info]
Title: {raw_title}
ScriptType: v4.00+
PlayResX: {width}
PlayResY: {height}
ScaledBorderAndShadow: yes
WrapStyle: 2
YCbCr Matrix: TV.709

[V4+ Styles]
Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
Style: Danmaku,Microsoft YaHei,{font_size},&H00FFFFFF,&H00FFFFFF,&H00000000,&H70000000,0,0,0,0,100,100,0,0,1,2.4,0.5,7,0,0,0,1
Style: Emote,Microsoft YaHei,{font_size},&H00FFFFFF,&H00FFFFFF,&HFF000000,&HFF000000,0,0,0,0,100,100,0,0,1,0,0,7,0,0,0,1
Style: SC,Microsoft YaHei,{font_size},&H006AD5FF,&H006AD5FF,&H00000000,&H80000000,-1,0,0,0,100,100,0,0,1,2.6,0.8,7,0,0,0,1

[Events]
Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
"""

    lane_free = [-math.inf] * lane_count
    next_lane = 0
    lines: list[str] = []
    comment_count = 0
    sc_count = 0
    vector_emote_count = 0
    fallback_emote_count = 0

    for t_xml, is_sc, _idx, raw_body, style_name, color in events:
        rel_sec = t_xml - effective_offset
        safe = _safe_ass_text(raw_body)
        if not safe:
            continue

        raw_pieces: list[dict] = []
        cursor = 0
        for m in IMAGE_EMOTE_RE.finditer(safe):
            if m.start() > cursor:
                seg = safe[cursor : m.start()]
                if seg.strip():
                    raw_pieces.append({"type": "text", "text": seg, "width": measure(seg)})
            url = m.group(1)
            if enable_emotes and url in assets and assets[url].get("drawings"):
                raw_pieces.append({"type": "emote", "asset": assets[url], "width": assets[url]["width"]})
                vector_emote_count += 1
            elif not hide_pure_emote:
                ph = "[表情]"
                raw_pieces.append({"type": "text", "text": ph, "width": measure(ph)})
                fallback_emote_count += 1
            cursor = m.end()
        if cursor < len(safe):
            tail = safe[cursor:]
            if tail.strip():
                raw_pieces.append({"type": "text", "text": tail, "width": measure(tail)})

        if not raw_pieces:
            continue

        pieces: list[dict] = []
        for p in raw_pieces:
            if p["type"] == "text" and pieces and pieces[-1]["type"] == "text":
                merged = pieces[-1]["text"] + p["text"]
                pieces[-1] = {"type": "text", "text": merged, "width": measure(merged)}
            else:
                pieces.append(p)

        text_width = sum(p["width"] for p in pieces) + 16
        life = (width + text_width + 16.0) / speed
        start = max(0.0, rel_sec)
        end = rel_sec + life
        if end <= start:
            continue

        available = [i for i, free in enumerate(lane_free) if free <= start]
        if available:
            lane = min(available, key=lambda i: (i - next_lane) % lane_count)
        else:
            lane = min(range(lane_count), key=lambda i: (lane_free[i], (i - next_lane) % lane_count))
        next_lane = (lane + 1) % lane_count
        lane_free[lane] = start + (text_width + gap) / speed

        x0 = width + 8.0 - speed * (start - rel_sec)
        x1 = width + 8.0 - speed * (end - rel_sec)
        y = 8 + lane_height * lane
        s_ts = _ass_timestamp(start)
        e_ts = _ass_timestamp(end)
        color_hex = _rgb_to_bgr_hex(color)

        dx = 0
        for piece in pieces:
            if piece["type"] == "text":
                tags = f"{{\\an7\\q2\\c&H{color_hex}&\\move({x0 + dx:.2f},{y},{x1 + dx:.2f},{y})}}"
                lines.append(f"Dialogue: 0,{s_ts},{e_ts},{style_name},,0,0,0,,{tags}{piece['text']}\n")
            else:
                asset = piece["asset"]
                dy_center = max(0, round((font_size - asset["height"]) * 0.15))
                for draw in asset["drawings"]:
                    r, g, b = draw["rgb"]
                    bgr = f"{b:02X}{g:02X}{r:02X}"
                    px = dx + draw["dx"]
                    py = y + dy_center + draw["dy"]
                    tags = (
                        f"{{\\an7\\bord0\\shad0\\blur0\\1c&H{bgr}&"
                        f"\\1a&H{draw['alpha']:02X}&"
                        f"\\move({x0 + px:.2f},{py},{x1 + px:.2f},{py})\\p1}}"
                    )
                    lines.append(f"Dialogue: 1,{s_ts},{e_ts},Emote,,0,0,0,,{tags}{draw['path']}\n")
            dx += piece["width"]

        if is_sc:
            sc_count += 1
        else:
            comment_count += 1

    ass_content = header + "".join(lines)
    if out_ass_path is not None:
        out_ass_path.parent.mkdir(parents=True, exist_ok=True)
        out_ass_path.write_text(ass_content, encoding="utf-8-sig")

    return AssConvertResult(
        ass_content=ass_content,
        event_count=len(lines),
        comment_count=comment_count,
        sc_count=sc_count,
        vector_emote_count=vector_emote_count,
        fallback_emote_count=fallback_emote_count,
        ass_path=out_ass_path,
    )


def find_ffmpeg() -> str | None:
    which = shutil.which("ffmpeg")
    if which:
        return which
    candidates = [
        Path(os.environ.get("LOCALAPPDATA", "")) / "Programs" / "ffmpeg" / "bin" / "ffmpeg.exe",
        Path(r"C:\ffmpeg\bin\ffmpeg.exe"),
        Path(__file__).resolve().parent.parent / "ffmpeg.exe",
    ]
    for cand in candidates:
        if cand.is_file():
            return str(cand)
    return None


def probe_video_duration(video_path: Path, ffmpeg_path: str | None = None) -> float | None:
    ff = ffmpeg_path or find_ffmpeg()
    if not ff:
        return None
    ffprobe = Path(ff).with_name("ffprobe.exe" if ff.lower().endswith(".exe") else "ffprobe")
    if ffprobe.is_file():
        try:
            proc = subprocess.run(
                [
                    str(ffprobe),
                    "-v",
                    "error",
                    "-show_entries",
                    "format=duration",
                    "-of",
                    "default=noprint_wrappers=1:nokey=1",
                    str(video_path),
                ],
                capture_output=True,
                text=True,
                timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            if proc.returncode == 0 and proc.stdout.strip():
                val = float(proc.stdout.strip())
                if math.isfinite(val) and val > 0:
                    return val
        except Exception:
            pass
    try:
        proc = subprocess.run(
            [ff, "-hide_banner", "-i", str(video_path)],
            capture_output=True,
            text=True,
            encoding="utf-8",
            errors="replace",
            timeout=15, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        m = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)", proc.stderr or "")
        if m:
            return int(m[1]) * 3600 + int(m[2]) * 60 + float(m[3])
    except Exception:
        pass
    return None


def burn_danmaku_video(
    video_path: Path,
    xml_path: Path,
    output_path: Path,
    *,
    font_size: int = 60,
    lanes: int = 8,
    time_offset_sec: float = 0.0,
    start_sec: float | None = None,
    end_sec: float | None = None,
    include_sc: bool = True,
    enable_emotes: bool = True,
    hide_pure_emote: bool = False,
    emote_cache_dir: Path | None = None,
    ffmpeg_path: str | None = None,
    progress_cb: Callable[[float | None, str], None] | None = None,
    cancel_event: threading.Event | None = None,
) -> AssConvertResult:
    ff = ffmpeg_path or find_ffmpeg()
    if not ff:
        raise FileNotFoundError("未找到 ffmpeg，请先安装 FFmpeg 并加入 PATH")
    if not video_path.is_file():
        raise FileNotFoundError(f"视频文件不存在: {video_path}")
    if not xml_path.is_file():
        raise FileNotFoundError(f"弹幕 XML 不存在: {xml_path}")
    if start_sec is not None and end_sec is not None and end_sec <= start_sec:
        raise ValueError("结束时间必须大于开始时间")

    if progress_cb:
        progress_cb(None, "正在解析弹幕 XML…")
    doc = load_danmaku_xml(xml_path)

    total_duration = probe_video_duration(video_path, ff)
    if start_sec is not None or end_sec is not None:
        v_start = max(0.0, start_sec or 0.0)
        if end_sec is not None:
            expected_dur = max(0.1, end_sec - v_start)
        elif total_duration is not None:
            expected_dur = max(0.1, total_duration - v_start)
        else:
            expected_dur = None
    else:
        expected_dur = total_duration

    # FFmpeg runs in this directory and sees only the relative ASCII filter path.
    with tempfile.TemporaryDirectory(prefix="bili_burn_") as tmp_dir_str:
        tmp_dir = Path(tmp_dir_str)
        ass_tmp = tmp_dir / "danmaku.ass"

        def _on_emote_msg(msg: str) -> None:
            if progress_cb:
                progress_cb(None, msg)

        if progress_cb:
            progress_cb(None, "正在生成 ASS 字幕（含表情矢量化）…" if enable_emotes else "正在生成 ASS 字幕…")

        result = convert_xml_to_ass(
            doc,
            out_ass_path=ass_tmp,
            font_size=font_size,
            lanes=lanes,
            time_offset_sec=time_offset_sec,
            start_sec=start_sec,
            end_sec=end_sec,
            include_sc=include_sc,
            enable_emotes=enable_emotes,
            hide_pure_emote=hide_pure_emote,
            emote_cache_dir=emote_cache_dir,
            progress_cb=_on_emote_msg,
            cancel_event=cancel_event,
        )

        if cancel_event and cancel_event.is_set():
            raise RuntimeError("已取消压制")

        output_path.parent.mkdir(parents=True, exist_ok=True)
        cmd = [ff, "-hide_banner", "-y"]
        if start_sec is not None:
            cmd.extend(["-ss", f"{max(0.0, start_sec):.3f}"])
        cmd.extend(["-i", str(video_path.resolve())])
        if end_sec is not None:
            clip_len = max(0.1, end_sec - max(0.0, start_sec or 0.0))
            cmd.extend(["-t", f"{clip_len:.3f}"])
        cmd.extend(
            [
                "-vf",
                "ass=danmaku.ass",
                "-fps_mode", "vfr", "-enc_time_base", "1:90000",
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-crf",
                "20",
                "-pix_fmt",
                "yuv420p",
                "-c:a",
                "aac",
                "-b:a",
                "192k",
                "-movflags",
                "+faststart",
                "-progress",
                "pipe:1",
                "-nostats",
                "-loglevel",
                "error",
                str(output_path.resolve()),
            ]
        )

        if progress_cb:
            progress_cb(0.0, "正在调用 FFmpeg 压制视频…")

        creationflags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        err_log_path = tmp_dir / "ffmpeg_err.log"
        with err_log_path.open("w", encoding="utf-8", errors="replace") as err_file:
            proc = subprocess.Popen(
                cmd,
                cwd=str(tmp_dir),
                stdout=subprocess.PIPE,
                stderr=err_file,
                text=True,
                encoding="utf-8",
                errors="replace",
                creationflags=creationflags,
            )

            try:
                assert proc.stdout is not None
                for raw_line in proc.stdout:
                    if cancel_event and cancel_event.is_set():
                        proc.terminate()
                        raise RuntimeError("已取消压制")
                    line = raw_line.strip()
                    if line.startswith("out_time_us=") or line.startswith("out_time_ms="):
                        val_str = line.split("=", 1)[1]
                        if val_str.lstrip("-").isdigit():
                            sec_done = max(0.0, int(val_str) / 1_000_000.0)
                            frac = min(0.99, sec_done / expected_dur) if expected_dur and expected_dur > 0 else None
                            if progress_cb:
                                pct = f" ({round(frac * 100)}%)" if frac is not None else ""
                                progress_cb(frac, f"正在压制弹幕视频{pct} · {format_clock_sec(sec_done)}")
                ret = proc.wait()
                if cancel_event and cancel_event.is_set():
                    raise RuntimeError("已取消压制")
                if ret != 0:
                    stderr_text = err_log_path.read_text(encoding="utf-8", errors="replace") if err_log_path.is_file() else ""
                    raise RuntimeError(f"FFmpeg 退出码 {ret}: {stderr_text.strip() or '未知错误'}")
            except Exception:
                if proc.poll() is None:
                    proc.kill()
                    proc.wait()
                if output_path.exists() and (cancel_event and cancel_event.is_set()):
                    try:
                        output_path.unlink()
                    except OSError:
                        pass
                raise
            finally:
                if proc.stdout is not None:
                    proc.stdout.close()

        if progress_cb:
            progress_cb(1.0, f"压制完成：{output_path.name}")
        return result


@dataclass(frozen=True)
class Clip:
    time_sec: float
    start_sec: float
    end_sec: float
    title: str
    manual: bool = False
    danmaku_count: int = 0
    peak_per_min: int = 0
    source: Session | None = field(default=None,compare=False,repr=False)

    @classmethod
    def from_row(cls, row, manual):
        time = float(row.get("time_sec", row.get("start_sec", 0)))
        start = float(row.get("start_sec", max(0, time - 45)))
        end = float(row.get("end_sec", time + 15))
        if not all(math.isfinite(v) and 0 <= v < 360000 for v in (time, start, end)) or end <= start:
            raise ValueError("无效切片区间")
        label = row.get("title") or row.get("label") or ("手动打点" if manual else "高能时刻")
        return cls(time, start, end, " ".join(str(label).split()), manual,
                   int(row.get("danmaku_count", 0)), int(row.get("peak_per_min", 0)))


def report_clips(report):
    return [Clip(max(0, m.peak_xml_sec - report.record_offset_sec), m.display_start_sec, m.display_end_sec,
                 " / ".join(m.hotwords) or f"高能时刻 {m.rank}", False, m.danmaku_count, round(m.peak_rate_per_min))
            for m in report.moments if m.display_end_sec > m.display_start_sec]


@dataclass
class Session:
    xml: Path
    video: Path | None
    clips: list[Clip]
    offset: float
    data: dict


def load_session(path: Path) -> Session:
    path = path.resolve()
    data = json.loads(path.read_text(encoding="utf-8-sig"))
    if data.get("schema_version") not in (1, 2):
        raise ValueError("仅支持 schema_version 1 / 2")

    def sibling(name, extensions):
        if not name:
            return None
        if not isinstance(name, str) or re.search(r'[\\/:]', name) or Path(name).suffix.lower() not in extensions:
            raise ValueError("关联文件必须是同目录文件名")
        item = (path.parent / name).resolve()
        if item.parent != path.parent:
            raise ValueError("关联文件越界")
        return item if item.is_file() else None

    xml = sibling(data.get("xml_file"), (".xml",))
    if not xml:
        raise FileNotFoundError("请将场次 XML 与 session.json 放在同一目录")
    video = sibling(data.get("video_file"), (".mp4", ".flv", ".mkv"))
    stems = [xml.stem, xml.stem + "_p01"]
    if data.get("video_file"):
        stems.insert(0, Path(data["video_file"]).stem)
    if not video:
        video = next((v for stem in stems for ext in (".mp4", ".flv", ".mkv")
                      if (v := sibling(stem + ext, (ext,)))), None)
    offset = float(data.get("record_offset_sec", 0))
    if not math.isfinite(offset):
        raise ValueError("无效的录制偏移")
    clips = [Clip.from_row(row, key == "bookmarks") for key in ("bookmarks", "highlights")
             for row in data.get(key, [])]
    if data.get("analysis_preset","standard") not in ("standard","singing"):
        raise ValueError("无效的分析预设")
    for part in data.get("segments", []):
        item = sibling(part["video_file"], (".mp4", ".flv", ".mkv"))
        if video is None:
            video = item
        if not part["video_file"]:
            raise ValueError("分段缺少视频文件名")
        start, end = float(part["xml_start_sec"]), float(part["xml_end_sec"])
        part["xml_start_sec"],part["xml_end_sec"] = start,end
        part["record_offset_sec"] = float(part.get("record_offset_sec",start))
        if "video_duration_sec" in part:
            length = float(part["video_duration_sec"])
            if not math.isfinite(length) or length<0:
                raise ValueError("无效分段时长")
            part["video_duration_sec"] = length
        if not (math.isfinite(start) and math.isfinite(end) and start < end and
                math.isfinite(float(part.get("record_offset_sec",start)))):
            raise ValueError("无效的分段时间轴")
    for row in data.get("gaps",[]):
        for key in ("start_sec","end_sec"):
            val = float(row["video_"+key]) if "video_"+key in row else float(row[key])-offset
            if not math.isfinite(val):
                raise ValueError("无效缺口时间")
            row["video_"+key] = val
        if row["video_start_sec"]>=row["video_end_sec"]:
            raise ValueError("无效缺口区间")
    for row in data.get("chapters",[]):
        if not math.isfinite(float(row["time_sec"])):
            raise ValueError("无效章节时间")
    return Session(xml, video, clips, offset, data)


def clip_clock(seconds):
    n = int(max(0, seconds))
    return f"{n // 3600:02}:{n // 60 % 60:02}:{n % 60:02}"


@dataclass(frozen=True)
class Route:
    xml: Path
    video: Path | None
    start: float
    end: float
    offset: float
    warning: str = ""


def route_clip(session, clip):
    s = clip.source or session
    a, b = clip.start_sec, clip.end_sec
    left, right = a+s.offset, b+s.offset

    def blocked(reason):
        return Route(s.xml, None, a, b, s.offset, reason)

    for gap in s.data.get("gaps", []):
        low = gap["video_start_sec"] if "video_start_sec" in gap else gap["start_sec"]-s.offset
        high = gap["video_end_sec"] if "video_end_sec" in gap else gap["end_sec"]-s.offset
        if a < high and b > low:
            return blocked("跨缺口 · 断流缺画面")
    parts = s.data.get("segments", [])
    if not parts:
        return Route(s.xml, s.video, a, b, s.offset, "" if s.video and s.video.is_file() else "缺画面 · 未关联视频")
    for row in parts:
        if left >= row["xml_start_sec"]-1e-5 and right <= row["xml_end_sec"]+1e-5:
            base = row.get("record_offset_sec", row["xml_start_sec"])
            video = (s.xml.parent/row["video_file"]).resolve()
            if video.parent != s.xml.parent.resolve():
                raise ValueError("分段文件越界")
            if not video.is_file():
                video = video.with_suffix(".mp4")
            if video.parent != video.resolve().parent or not video.is_file():
                return blocked("缺画面 · 分段未下载")
            if left < base-1e-5 or right > base+row.get("video_duration_sec",math.inf)+.001:
                return blocked("缺画面 · 超出分段")
            return Route(s.xml, video, max(0,left-base), right-base, base)
    return blocked("跨分段 / 缺画面")


def chapters(data):
    for row in data.get("chapters",[]):
        title = " · ".join(" ".join(str(row.get(key,"")).split()) for key in ("title","area") if row.get(key))
        yield float(row["time_sec"]), title


def timeline(clips, data=None):
    data = data or {}
    lines = [(sec, "【章节】"+title) for sec,title in chapters(data)]
    for c in clips:
        kind = "搜索" if c.source else "打点" if c.manual else "高能"
        text = f"【{kind}】{c.title}" if data.get("schema_version")==2 else c.title
        lines.append((c.time_sec,text))
    return "".join(f"{clip_clock(t)} {label}\n" for t,label in sorted(lines,key=lambda pair:pair[0]))


def cmx_edl(clips, video, fps=30, session=None):
    if fps not in (24, 25, 30, 50, 60):
        raise ValueError("仅支持整数帧率 24 / 25 / 30 / 50 / 60")
    def tc(frame):
        return f"{clip_clock(frame // fps)}:{frame % fps:02}"
    lines = ["TITLE: BILI LIVE", "FCM: NON-DROP FRAME", ""]
    if session:
        lines.extend(f"* CHAPTER: {tc(round(sec*fps))} {title}" for sec,title in chapters(session.data))
    cursor = 3600 * fps
    for i,c in enumerate(clips,1):
        start,end,file = c.start_sec,c.end_sec,video
        if c.source or (session and (session.data.get("segments") or session.data.get("gaps"))):
            route = route_clip(session,c)
            if route.warning:
                raise ValueError(f"第 {i} 段{route.warning}")
            start,end,file = route.start,route.end,route.video
        a = round(start*fps)
        b = max(a+1,round(end*fps))
        marker = cursor+min(b-a-1,max(0,round((c.time_sec-c.start_sec)*fps)))
        lines += [f"{i:03}  AX       V     C        {tc(a)} {tc(b)} {tc(cursor)} {tc(cursor+b-a)}",
                  f"* FROM CLIP NAME: {Path(file).name if file else 'LIVE.mp4'}",
                  f"* LOC: {tc(marker)} {'BLUE' if c.manual else 'PINK'} {c.title}"]
        for sec,title in chapters((c.source or session).data if c.source or session else {}):
            if c.start_sec <= sec < c.end_sec:
                lines.append(f"* LOC: {tc(cursor+round((sec-c.start_sec)*fps))} PURPLE 章节 {title}")
        lines.append("")
        cursor += b-a
    return "\n".join(lines)


def associated_session(xml, doc=None):
    for path in (xml.with_suffix(".session.json"),xml.parent/"session.json"):
        if path.is_file():
            try:
                session = load_session(path)
                if session.xml == xml.resolve():
                    return session
            except (ValueError, KeyError, OSError):
                if path == xml.with_suffix(".session.json"):
                    raise
    doc = doc or load_danmaku_xml(xml)
    video = next((v for stem in (xml.stem,xml.stem+"_p01") for ext in (".mp4",".flv",".mkv")
                  if (v := xml.with_name(stem+ext)).is_file()),None)
    return Session(xml,video,[],doc.metadata.auto_record_offset_sec,{})


@dataclass(frozen=True)
class ChatHit:
    session: Session
    sec: float
    user: str
    body: str
    sc: bool
    before: list[str]
    after: list[str]

    @property
    def text(self):
        return f"{clip_clock(self.sec)}  {'SC · ' if self.sc else ''}{self.user}   {self.body}"

    def clip(self, before=45, after=15):
        return Clip(self.sec,max(0,self.sec-before),self.sec+after," ".join(self.body.split()),True,source=self.session)


def search_xml(files, query, field="all", limit=500):
    term = query.casefold().strip()
    hits = []
    for path in files:
        try:
            doc = load_danmaku_xml(path)
            s = associated_session(path, doc)
        except (OSError, ValueError, ET.ParseError, KeyError):
            continue
        rows = sorted([(d.time_sec-s.offset,d.user,d.body,False) for d in doc.danmakus] +
                      [(sc.time_sec-s.offset,sc.user,sc.message,True) for sc in doc.super_chats],key=lambda x:x[0])
        def context(slice_):
            return [f"{clip_clock(sec)}  {'SC · ' if sc else ''}{user}   {body}" for sec,user,body,sc in slice_]
        for i,(sec,user,body,sc) in enumerate(rows):
            if field=="sc" and not sc:
                continue
            if ((field!="user" and term in body.casefold()) or (field!="text" and term in user.casefold())):
                hits.append(ChatHit(s,max(0,sec),user,body,sc,context(rows[max(0,i-2):i]),context(rows[i+1:i+3])))
                if len(hits)>=limit:
                    return hits
    return hits


def batch_burn(session, directory, **options):
    routes = [route_clip(session,c) for c in session.clips]
    for i,route in enumerate(routes,1):
        if route.warning:
            raise ValueError(f"第 {i} 段{route.warning}，请调整区间或补齐视频")
    if not session.clips:
        raise ValueError("请至少选择一个片段")
    directory.mkdir(exist_ok=True, parents=True)
    callback = options.pop("progress_cb", None)
    results = []
    total = len(session.clips)
    durations = {}
    for i, c in enumerate(session.clips, 1):
        if options.get("cancel_event") and options["cancel_event"].is_set():
            raise RuntimeError("已取消压制")
        route = routes[i-1]
        if route.video not in durations:
            durations[route.video] = probe_video_duration(route.video)
        duration = durations[route.video]
        if duration and route.start >= duration:
            raise ValueError(f"第 {i} 段起点超出视频时长")
        label = re.sub(r'[<>:"/\\|?*\x00-\x1f]+', "_", c.title)[:48].strip(". ")
        stem = f"{i:02}_{clip_clock(c.time_sec).replace(':', '')}_{label}"
        target = directory / (stem + ".mp4")
        index = 1
        while target.exists():
            index += 1
            target = directory / f"{stem}_{index}.mp4"

        def progress(frac, msg):
            if callback:
                callback((i - 1 + (frac or 0)) / total, f"{i}/{total}  {msg}")

        with tempfile.TemporaryDirectory(dir=directory) as staging:
            partial = Path(staging) / "clip.mp4"
            result = burn_danmaku_video(route.video, route.xml, partial, start_sec=route.start,
                                        end_sec=route.end, time_offset_sec=route.offset,
                                        progress_cb=progress, **options)
            partial.rename(target)
        results.append((target, result))
    return results


def recap_card(doc, target, clips=None, offset=None, data=None, preset="standard"):
    from .recap import render
    report = analyze_highlights(doc,preset=preset)
    render(doc, report, report_clips(report) if clips is None else clips, target,
           report.record_offset_sec if offset is None else offset, list(chapters(data or {})))
