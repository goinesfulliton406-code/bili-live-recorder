"""Crash-safe real-time XML session writer with bounded deduplication and orphan recovery."""

from __future__ import annotations

import json
import logging
import os
import time
from collections import deque
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from .parser import (
    DanmakuEvent,
    GiftEvent,
    SuperChatEvent,
    build_xml_filename,
    format_utc_iso,
    xml_escape_text,
)

LOGGER = logging.getLogger(__name__)

RECORDER_TAG = "bili-danmaku-recorder/1.0"
STAGING_DIR_NAME = ".recording"


class _BoundedDedup:
    """Bounded FIFO set preventing duplicate events on reconnect without unbounded RAM growth."""

    def __init__(self, maxlen: int = 500) -> None:
        self._maxlen = maxlen
        self._queue: deque[Any] = deque()
        self._seen: set[Any] = set()

    def seen_or_add(self, key: Any) -> bool:
        if key in self._seen:
            return True
        if len(self._queue) >= self._maxlen:
            oldest = self._queue.popleft()
            self._seen.discard(oldest)
        self._queue.append(key)
        self._seen.add(key)
        return False


@dataclass
class SessionMetadata:
    session_key: str
    user_name: str
    uid: int
    room_id: int
    room_title: str
    area: str
    parent_area: str
    live_start_time: str
    record_start_time: str
    last_event_time: str
    chapters: list[dict] = field(default_factory=list)
    counts: dict[str, int] = field(default_factory=lambda: {"d": 0, "sc": 0, "gift": 0})
    segments: list[dict] = field(default_factory=list)
    gaps: list[dict] = field(default_factory=list)
    bookmarks: list[dict] = field(default_factory=list)


def make_session_key(room_id: int, live_start_utc: datetime) -> str:
    """Deterministic key identifying a specific broadcast session."""
    return f"{int(room_id)}_{int(live_start_utc.timestamp())}"


def _atomic_write_json(path: Path, payload: dict[str, Any]) -> None:
    tmp = path.with_suffix(path.suffix + ".tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    os.replace(tmp, path)


def _unique_xml_path(output_dir: Path, filename: str) -> Path:
    candidate = output_dir / filename
    if not candidate.exists():
        return candidate
    stem = candidate.stem
    suffix = candidate.suffix
    idx = 2
    while True:
        alt = output_dir / f"{stem}_{idx}{suffix}"
        if not alt.exists():
            return alt
        idx += 1


def _render_xml_header(meta: SessionMetadata, live_end_iso: str) -> str:
    return (
        "<i>\n"
        "  <chatserver>chat.bilibili.com</chatserver>\n"
        "  <chatid>0</chatid>\n"
        "  <mission>0</mission>\n"
        "  <maxlimit>0</maxlimit>\n"
        "  <state>0</state>\n"
        "  <real_name>0</real_name>\n"
        "  <source>e-r</source>\n"
        "  <metadata>\n"
        f"    <user_name>{xml_escape_text(meta.user_name)}</user_name>\n"
        f"    <room_id>{int(meta.room_id)}</room_id>\n"
        f"    <room_title>{xml_escape_text(meta.room_title)}</room_title>\n"
        f"    <area>{xml_escape_text(meta.area)}</area>\n"
        f"    <parent_area>{xml_escape_text(meta.parent_area)}</parent_area>\n"
        f"    <live_start_time>{xml_escape_text(meta.live_start_time)}</live_start_time>\n"
        f"    <record_start_time>{xml_escape_text(meta.record_start_time)}</record_start_time>\n"
        f"    <live_end_time>{xml_escape_text(live_end_iso)}</live_end_time>\n"
        f"    <recorder>{RECORDER_TAG}</recorder>\n"
        "  </metadata>\n"
    )


def _assemble_xml_file(
    output_dir: Path,
    meta: SessionMetadata,
    events_part_path: Path,
    live_end_utc: datetime,
) -> Path:
    live_start_utc = datetime.fromisoformat(meta.live_start_time.replace("Z", "+00:00"))
    filename = build_xml_filename(meta.user_name, meta.uid, live_start_utc, meta.room_title)
    final_path = _unique_xml_path(output_dir, filename)
    assembling_path = final_path.with_name(final_path.name + ".assembling")

    header = _render_xml_header(meta, format_utc_iso(live_end_utc))
    with assembling_path.open("w", encoding="utf-8", newline="\n") as out_f:
        out_f.write(header)
        if events_part_path.exists():
            with events_part_path.open("r", encoding="utf-8") as part_f:
                while True:
                    chunk = part_f.read(65536)
                    if not chunk:
                        break
                    out_f.write(chunk)
        out_f.write("</i>\n")
        out_f.flush()
        os.fsync(out_f.fileno())

    os.replace(assembling_path, final_path)
    from .danmaku_tools import load_danmaku_xml, analyze_highlights, report_clips
    doc = load_danmaku_xml(final_path)
    report = analyze_highlights(doc)
    _atomic_write_json(final_path.with_suffix(".session.json"), dict(
        schema_version=2, room_id=meta.room_id, uid=meta.uid, user_name=meta.user_name,
        room_title=meta.room_title, live_start_time=meta.live_start_time, record_start_time=meta.record_start_time,
        record_offset_sec=report.record_offset_sec, segment_index=0, segments=meta.segments, gaps=meta.gaps,
        video_file=meta.segments[0]["video_file"] if meta.segments else "",
        analysis_preset="standard", xml_file=final_path.name, chapters=meta.chapters, bookmarks=meta.bookmarks,
        highlights=[{k:v for k,v in asdict(c).items() if k not in ("source","manual")} for c in report_clips(report)],
        super_chats=[dict(time_sec=sc.time_sec-report.record_offset_sec,price=sc.price_value,user=sc.user,
                          uid=sc.uid,message=sc.message) for sc in doc.super_chats]))
    return final_path


class XmlSessionWriter:
    """Manages real-time append-only recording and atomic XML finalization."""

    def __init__(
        self,
        output_dir: Path,
        meta: SessionMetadata,
        events_part_path: Path,
        meta_path: Path,
    ) -> None:
        self.output_dir = output_dir
        self.meta = meta
        self.events_part_path = events_part_path
        self.meta_path = meta_path
        self._fp = events_part_path.open("a", encoding="utf-8", newline="\n")
        self._danmaku_dedup = _BoundedDedup(500)
        self._sc_dedup = _BoundedDedup(500)
        self._gift_dedup = _BoundedDedup(500)
        self._events_since_meta_flush = 0
        self._last_meta_flush_mono = time.monotonic()
        self._closed = False
        _atomic_write_json(self.meta_path, asdict(self.meta))

    @classmethod
    def open_or_resume(
        cls,
        output_dir: Path,
        *,
        room_id: int,
        uid: int,
        user_name: str,
        room_title: str,
        area: str,
        parent_area: str,
        live_start_utc: datetime,
    ) -> "XmlSessionWriter":
        """Open a new session or resume an existing staging file for the same live_start_utc."""
        output_dir.mkdir(parents=True, exist_ok=True)
        staging = output_dir / STAGING_DIR_NAME
        staging.mkdir(parents=True, exist_ok=True)

        session_key = make_session_key(room_id, live_start_utc)
        events_part_path = staging / f"{session_key}.events.part"
        meta_path = staging / f"{session_key}.meta.json"
        now_iso = format_utc_iso(datetime.now(timezone.utc))

        if meta_path.exists():
            try:
                raw = json.loads(meta_path.read_text(encoding="utf-8"))
                meta = SessionMetadata(
                    session_key=session_key,
                    user_name=user_name or str(raw.get("user_name") or uid),
                    uid=int(uid or raw.get("uid") or 0),
                    room_id=int(room_id),
                    room_title=room_title or str(raw.get("room_title") or ""),
                    area=area or str(raw.get("area") or ""),
                    parent_area=parent_area or str(raw.get("parent_area") or ""),
                    live_start_time=str(raw.get("live_start_time") or format_utc_iso(live_start_utc)),
                    record_start_time=str(raw.get("record_start_time") or now_iso),
                    last_event_time=now_iso,
                    segments=list(raw.get("segments") or []), gaps=list(raw.get("gaps") or []),
                    bookmarks=list(raw.get("bookmarks") or []), chapters=list(raw.get("chapters") or []),
                    counts=dict(raw.get("counts") or {"d": 0, "sc": 0, "gift": 0}),
                )
                LOGGER.info(
                    "Resuming active staging session %s (existing events: d=%d, sc=%d, gift=%d)",
                    session_key,
                    meta.counts.get("d", 0),
                    meta.counts.get("sc", 0),
                    meta.counts.get("gift", 0),
                )
                return cls(output_dir, meta, events_part_path, meta_path)
            except Exception as exc:  # noqa: BLE001
                LOGGER.warning("Failed to resume %s, starting fresh metadata: %s", meta_path, exc)

        meta = SessionMetadata(
            session_key=session_key,
            user_name=user_name or str(uid),
            uid=int(uid),
            room_id=int(room_id),
            room_title=room_title,
            area=area,
            parent_area=parent_area,
            live_start_time=format_utc_iso(live_start_utc),
            record_start_time=now_iso,
            last_event_time=now_iso,
        )
        return cls(output_dir, meta, events_part_path, meta_path)

    @property
    def live_start_ms(self) -> int:
        dt = datetime.fromisoformat(self.meta.live_start_time.replace("Z", "+00:00"))
        return int(dt.timestamp() * 1000)

    def update_metadata(
        self,
        *,
        room_title: str | None = None,
        area: str | None = None,
        parent_area: str | None = None,
        user_name: str | None = None,
        chapter: bool = False,
    ) -> None:
        if self._closed:
            return
        changed = False
        if room_title is not None and room_title != self.meta.room_title:
            self.meta.room_title = room_title
            changed = True
        if area is not None and area != self.meta.area:
            self.meta.area = area
            changed = True
        if parent_area is not None and parent_area != self.meta.parent_area:
            self.meta.parent_area = parent_area
            changed = True
        if changed and chapter:
            zero = datetime.fromisoformat(self.meta.record_start_time.replace("Z","+00:00"))
            self.meta.chapters.append(dict(time_sec=max(0,(datetime.now(timezone.utc)-zero).total_seconds()),
                                           title=self.meta.room_title,area=self.meta.area,parent_area=self.meta.parent_area))
        if user_name is not None and user_name and user_name != self.meta.user_name:
            self.meta.user_name = user_name
            changed = True
        if changed:
            _atomic_write_json(self.meta_path, asdict(self.meta))

    def write_event(self, event: DanmakuEvent | SuperChatEvent | GiftEvent) -> bool:
        """Write an event line immediately and flush to disk. Returns False if deduplicated."""
        if self._closed:
            return False

        if isinstance(event, DanmakuEvent):
            if self._danmaku_dedup.seen_or_add(event.dedup_key):
                return False
            self.meta.counts["d"] = self.meta.counts.get("d", 0) + 1
        elif isinstance(event, SuperChatEvent):
            if self._sc_dedup.seen_or_add(event.sc_id):
                return False
            self.meta.counts["sc"] = self.meta.counts.get("sc", 0) + 1
        elif isinstance(event, GiftEvent):
            if self._gift_dedup.seen_or_add(event.dedup_key):
                return False
            self.meta.counts["gift"] = self.meta.counts.get("gift", 0) + 1

        self._fp.write(event.to_xml_line())
        self._fp.flush()
        self.meta.last_event_time = format_utc_iso(datetime.now(timezone.utc))
        self._events_since_meta_flush += 1
        now_mono = time.monotonic()
        if self._events_since_meta_flush >= 100 or (now_mono - self._last_meta_flush_mono) >= 30.0:
            _atomic_write_json(self.meta_path, asdict(self.meta))
            self._events_since_meta_flush = 0
            self._last_meta_flush_mono = now_mono
        return True

    def flush_meta(self) -> None:
        if not self._closed:
            _atomic_write_json(self.meta_path, asdict(self.meta))

    def finalize(self, live_end_utc: datetime | None = None) -> Path:
        """Close staging stream, write final XML atomically, and clean up staging files."""
        if self._closed:
            raise RuntimeError("XmlSessionWriter already finalized")
        self._closed = True
        try:
            self._fp.flush()
            os.fsync(self._fp.fileno())
        finally:
            self._fp.close()

        end_dt = live_end_utc or datetime.now(timezone.utc)
        self.meta.last_event_time = format_utc_iso(end_dt)
        final_path = _assemble_xml_file(self.output_dir, self.meta, self.events_part_path, end_dt)

        for staging_file in (self.events_part_path, self.meta_path):
            try:
                if staging_file.exists():
                    staging_file.unlink()
            except OSError as exc:
                LOGGER.warning("Failed to remove staging file %s: %s", staging_file, exc)

        return final_path


def recover_orphaned_sessions(
    output_dir: Path,
    active_session_keys: set[str] | None = None,
) -> list[Path]:
    """Finalize any crashed/orphaned staging sessions not belonging to an active stream."""
    staging = output_dir / STAGING_DIR_NAME
    if not staging.exists():
        return []

    recovered: list[Path] = []
    skip_keys = active_session_keys or set()
    for meta_file in sorted(staging.glob("*.meta.json")):
        try:
            raw = json.loads(meta_file.read_text(encoding="utf-8"))
            session_key = str(raw.get("session_key") or meta_file.name.replace(".meta.json", ""))
            if (meta_file.is_symlink() or session_key + ".meta.json" != meta_file.name
                    or (staging / f"{session_key}.events.part").is_symlink()):
                continue
            if session_key in skip_keys:
                continue

            events_part = staging / f"{session_key}.events.part"
            meta = SessionMetadata(
                session_key=session_key,
                user_name=str(raw.get("user_name") or raw.get("uid") or "unknown"),
                uid=int(raw.get("uid") or 0),
                room_id=int(raw.get("room_id") or 0),
                room_title=str(raw.get("room_title") or "live"),
                area=str(raw.get("area") or ""),
                parent_area=str(raw.get("parent_area") or ""),
                live_start_time=str(raw.get("live_start_time") or format_utc_iso(datetime.now(timezone.utc))),
                record_start_time=str(raw.get("record_start_time") or format_utc_iso(datetime.now(timezone.utc))),
                last_event_time=str(raw.get("last_event_time") or format_utc_iso(datetime.now(timezone.utc))),
                segments=list(raw.get("segments") or []), gaps=list(raw.get("gaps") or []),
                bookmarks=list(raw.get("bookmarks") or []), chapters=list(raw.get("chapters") or []),
                counts=dict(raw.get("counts") or {"d": 0, "sc": 0, "gift": 0}),
            )
            end_dt = datetime.fromisoformat(meta.last_event_time.replace("Z", "+00:00"))
            if events_part.exists():
                mtime_dt = datetime.fromtimestamp(events_part.stat().st_mtime, tz=timezone.utc)
                if mtime_dt > end_dt:
                    end_dt = mtime_dt
            final_path = _assemble_xml_file(output_dir, meta, events_part, end_dt)
            recovered.append(final_path)
            LOGGER.info("Recovered orphaned staging session %s -> %s", session_key, final_path)
            for f in (events_part, meta_file):
                if f.exists():
                    f.unlink()
        except Exception as exc:  # noqa: BLE001
            LOGGER.error("Failed to recover orphaned session %s: %s", meta_file, exc)

    return recovered
